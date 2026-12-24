/* *********************************************************************** *
 * project: org.matsim.*
 * *********************************************************************** *
 *                                                                         *
 * copyright       : (C) 2016 by the members listed in the COPYING,        *
 *                   LICENSE and WARRANTY file.                            *
 * email           : info at matsim dot org                                *
 *                                                                         *
 * *********************************************************************** *
 *                                                                         *
 *   This program is free software; you can redistribute it and/or modify  *
 *   it under the terms of the GNU General Public License as published by  *
 *   the Free Software Foundation; either version 2 of the License, or     *
 *   (at your option) any later version.                                   *
 *   See also COPYING, LICENSE and WARRANTY file                           *
 *                                                                         *
 * *********************************************************************** */

package ch.sbb.prepare;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.pt.transitSchedule.api.TransitLine;
import org.matsim.pt.transitSchedule.api.TransitRoute;
import org.matsim.pt.transitSchedule.api.TransitRouteStop;
import org.matsim.pt.transitSchedule.api.TransitSchedule;
import org.matsim.pt.transitSchedule.api.TransitStopFacility;
import org.matsim.pt2matsim.config.OsmConverterConfigGroup;
import org.matsim.pt2matsim.gtfs.GtfsConverter;
import org.matsim.pt2matsim.gtfs.GtfsFeedImpl;
import org.matsim.pt2matsim.gtfs.lib.StopTime;
import org.matsim.pt2matsim.gtfs.lib.Trip;
import org.matsim.pt2matsim.run.Osm2MultimodalNetwork;
import org.matsim.pt2matsim.tools.ScheduleTools;
import org.matsim.pt2matsim.tools.debug.ScheduleCleaner;
import org.matsim.utils.gis.shp2matsim.ShpGeometryUtils;

/** Convert the source feed once. A cross-border train keeps its entire journey. */
public final class GenerateRailsimInput {
    private static final String CRS = "EPSG:2056";
    private static final String USAGE = "GenerateRailsimInput --gtfs ZIP --date YYYYMMDD --osm FILE [--area SHP] [--out DIR]";
    private static final List<String> EXPRESS = List.of("IC", "IR", "EC", "RE");

    private GenerateRailsimInput() {}

    public static void main(String[] args) throws IOException {
        String gtfs = null, osm = null, date = null;
        Path folder = Path.of("matsim_input/tmp");
        Path polygon = Path.of("original_data/shp/switzerland/switzerland.shp");
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--gtfs" -> gtfs = args[++i];
                case "--osm" -> osm = args[++i];
                case "--out" -> folder = Path.of(args[++i]);
                case "--area" -> polygon = Path.of(args[++i]);
                case "--date" -> date = args[++i];
                case "-h", "--help" -> {
                    System.out.println(USAGE);
                    return;
                }
                default -> throw new IllegalArgumentException(args[i]);
            }
        }
        if (gtfs == null || osm == null || date == null) throw new IllegalArgumentException(USAGE);
        Files.createDirectories(folder);
        schedule(gtfs, polygon, folder, date);
        network(osm, folder);
    }

    private static void schedule(String file, Path polygon, Path out, String date) throws IOException {
        var feed = new GtfsFeedImpl(file);
        var converter = new GtfsConverter(feed) {
            @Override
            protected TransitRouteStop createTransitRouteStop(StopTime time, Trip trip,
                    Map<Id<TransitStopFacility>, TransitStopFacility> facilities) {
                // pt2matsim normally sets the last departure offset to zero. Use the
                // published offsets at every call, including same-minute stops.
                int start = trip.getStopTimes().first().getDepartureTime();
                var stop = scheduleFactory.createTransitRouteStop(facilities.get(createStopFacilityId(time.getStop())),
                        time.getArrivalTime() - start, time.getDepartureTime() - start);
                stop.setAwaitDepartureTime(true);
                return stop;
            }
        };
        var area = ShpGeometryUtils.loadPreparedGeometries(polygon.toUri().toURL());
        var schedule = converter.convert(date, CRS);
        retainRail(schedule, coord -> ShpGeometryUtils.isCoordInPreparedGeometries(coord, area));
        ScheduleTools.writeTransitSchedule(schedule, out.resolve("schedule_rail.xml.gz").toString());

        // The optional pt2matsim platform mapper consumes the original express subset.
        retainExpress(schedule);
        ScheduleTools.writeTransitSchedule(schedule, out.resolve("schedule_gtfs_filtered.xml.gz").toString());
        ScheduleTools.writeVehicles(converter.getVehicles(), out.resolve("vehicles_gtfs.xml.gz").toString());
    }

    static void retainRail(TransitSchedule schedule, Predicate<Coord> inArea) {
        for (TransitLine line : List.copyOf(schedule.getTransitLines().values())) {
            for (TransitRoute route : List.copyOf(line.getRoutes().values())) {
                if (!"rail".equals(route.getTransportMode()) || route.getStops().stream()
                        .noneMatch(stop -> inArea.test(stop.getStopFacility().getCoord()))) {
                    line.removeRoute(route);
                }
            }
            if (line.getRoutes().isEmpty())
                schedule.removeTransitLine(line);
        }
        ScheduleCleaner.removeNotUsedStopFacilities(schedule);
        ScheduleCleaner.removeNotUsedMinimalTransferTimes(schedule);
    }

    public static boolean isExpress(TransitLine line) {
        return line.getName() != null && EXPRESS.stream().anyMatch(line.getName()::startsWith);
    }

    static void retainExpress(TransitSchedule schedule) {
        for (TransitLine line : List.copyOf(schedule.getTransitLines().values())) {
            if (!isExpress(line))
                schedule.removeTransitLine(line);
        }
        ScheduleCleaner.removeNotUsedStopFacilities(schedule);
        ScheduleCleaner.removeNotUsedMinimalTransferTimes(schedule);
    }

    private static void network(String file, Path out) {
        var config = OsmConverterConfigGroup.createDefaultConfig();
        config.setOsmFile(file);
        config.setOutputCoordinateSystem(CRS);
        config.setOutputNetworkFile(out.resolve("network_osm.xml.gz").toString());
        config.setKeepPaths(true);
        // Some commuter trains share tram track. As for rail, assume two-way
        // operation in the absence of a one-way tag. The router checks the gauge.
        for (var group : config.getParameterSets().values()) {
            for (var item : group) {
                if (item instanceof OsmConverterConfigGroup.OsmWayParams way && "tram".equals(way.getOsmValue()))
                    way.setOneway(false);
            }
        }
        config.addParameterSet(new OsmConverterConfigGroup.OsmWayParams(
                "railway", "narrow_gauge", 1, 80.0 / 3.6, 1, 9999, false, Set.of("rail")));
        Osm2MultimodalNetwork.run(config);
    }
}
