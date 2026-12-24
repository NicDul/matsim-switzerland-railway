package ch.sbb.run;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.core.config.ConfigUtils;
import org.matsim.core.config.ConfigWriter;
import org.matsim.core.network.NetworkUtils;
import org.matsim.core.network.io.NetworkWriter;
import org.matsim.core.population.routes.RouteUtils;
import org.matsim.core.scenario.ScenarioUtils;
import org.matsim.pt.transitSchedule.api.Departure;
import org.matsim.pt.transitSchedule.api.TransitLine;
import org.matsim.pt.transitSchedule.api.TransitRoute;
import org.matsim.pt.transitSchedule.api.TransitScheduleWriter;
import org.matsim.pt.transitSchedule.api.TransitStopFacility;
import org.matsim.vehicles.MatsimVehicleWriter;
import org.matsim.vehicles.VehicleType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** Run the entry point used by scripts/run_case.sh on two stations, 3 km apart. */
public class RunSwitzerlandRailwayTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();
    private Path root;

    @Before public void writeCase() throws IOException {
        root = folder.getRoot().toPath();
        var scenario = ScenarioUtils.createScenario(ConfigUtils.createConfig());
        var network = scenario.getNetwork();
        var nodes = new org.matsim.api.core.v01.network.Node[4];
        for (int i = 0; i < nodes.length; i++)
            nodes[i] = NetworkUtils.createAndAddNode(network, Id.createNodeId(i), new Coord(1000 * i, 0));
        for (int i = 1; i < nodes.length; i++) {
            NetworkUtils.createAndAddLink(network, Id.createLinkId(i), nodes[i - 1], nodes[i], 1000, 30, 1, 1)
                    .setAllowedModes(Set.of("rail"));
            NetworkUtils.createAndAddLink(network, Id.createLinkId(-i), nodes[i], nodes[i - 1], 1000, 30, 1, 1)
                    .setAllowedModes(Set.of("rail"));
        }
        new NetworkWriter(network).write(root.resolve("network.xml").toString());

        var schedule = scenario.getTransitSchedule();
        var f = schedule.getFactory();
        var start = f.createTransitStopFacility(Id.create("a", TransitStopFacility.class), new Coord(0, 0), false);
        start.setLinkId(Id.createLinkId(1));
        var end = f.createTransitStopFacility(Id.create("b", TransitStopFacility.class), new Coord(3000, 0), false);
        end.setLinkId(Id.createLinkId(3));
        schedule.addStopFacility(start);
        schedule.addStopFacility(end);
        var path = RouteUtils.createLinkNetworkRouteImpl(Id.createLinkId(1), List.of(Id.createLinkId(2)), Id.createLinkId(3));
        var route = f.createTransitRoute(Id.create("r", TransitRoute.class), path, List.of(
                f.createTransitRouteStop(start, 0, 0), f.createTransitRouteStop(end, 300, 300)), "rail");
        route.getStops().forEach(stop -> stop.setAwaitDepartureTime(true));
        var vehicles = scenario.getTransitVehicles();
        var type = vehicles.getFactory().createVehicleType(Id.create("t", VehicleType.class));
        vehicles.addVehicleType(type);
        for (int i = 0; i < 2; i++) {
            var train = vehicles.getFactory().createVehicle(Id.createVehicleId(i), type);
            vehicles.addVehicle(train);
            var trip = f.createDeparture(Id.create(i, Departure.class), 600 + 900 * i);
            trip.setVehicleId(train.getId());
            route.addDeparture(trip);
        }
        var line = f.createTransitLine(Id.create("l", TransitLine.class));
        line.setName("S1");
        line.addRoute(route);
        schedule.addTransitLine(line);
        new TransitScheduleWriter(schedule).writeFile(root.resolve("schedule.xml").toString());
        new MatsimVehicleWriter(vehicles).writeFile(root.resolve("vehicles.xml").toString());

        var config = ConfigUtils.createConfig();
        config.network().setInputFile("network.xml");
        config.transit().setTransitScheduleFile("schedule.xml");
        config.transit().setVehiclesFile("vehicles.xml");
        config.transit().setUseTransit(true);
        config.controller().setLastIteration(0);
        config.controller().setOutputDirectory(root.resolve("output").toString());
        new ConfigWriter(config).write(root.resolve("config.xml").toString());
    }

    @After public void reset() {
        System.clearProperty("rail.compact");
        System.clearProperty("rail.audit");
    }

    private String run(String endTime) throws IOException {
        Files.writeString(root.resolve("run.properties"), """
                vehicles=realistic
                pollInterval=5
                deadlockAvoidance=sectionLock
                speedProfile=punctual
                punctual.aim=0.5
                endTime=%s
                """.formatted(endTime));
        RunSwitzerlandRailway.main(new String[]{root.resolve("config.xml").toString()});
        return audit();
    }

    private String audit() throws IOException {
        return Files.readString(root.resolve("output/audit.json"));
    }

    @Test public void theDefaultRunAuditsEveryScheduledTrain() throws IOException {
        System.setProperty("rail.compact", "true");
        String audit = run("02:00:00");
        assertTrue(audit, audit.contains("\"passed\": true"));
        assertTrue(audit, audit.contains("\"scheduled_trains\": 2, \"finished_trains\": 2, \"physical_tracks\": 3"));
        assertTrue(Files.size(root.resolve("output/calls.events.xml.gz")) > 0);
    }

    @Test public void fullEventsKeepTheSameAudit() throws IOException {
        System.setProperty("rail.audit", "true");
        String audit = run("02:00:00");
        assertTrue(audit, audit.contains("\"passed\": true"));
        assertFalse(Files.exists(root.resolve("output/calls.events.xml.gz")));
    }

    @Test public void aDayThatEndsTooSoonFails() throws IOException {
        System.setProperty("rail.compact", "true");
        // The first train finishes and the second never starts.
        var error = assertThrows(IllegalStateException.class, () -> run("00:20:00"));
        assertTrue(error.getMessage(), error.getMessage().contains("\"unfinished_trains\": 1"));
        assertTrue(audit(), audit().contains("\"passed\": false"));
    }

    /** A tram-like network of its own: tracks by name, trains by path, all calls at the end of a link. */
    private Path special(double[][] nodes, int[][] tracks, int[][] paths, int[][] stops, int[] starts) throws IOException {
        var scenario = ScenarioUtils.createScenario(ConfigUtils.createConfig());
        var network = scenario.getNetwork();
        for (int i = 0; i < nodes.length; i++)
            NetworkUtils.createAndAddNode(network, Id.createNodeId(i), new Coord(nodes[i][0], nodes[i][1]));
        for (int i = 0; i < tracks.length; i++) {
            var a = network.getNodes().get(Id.createNodeId(tracks[i][0]));
            var b = network.getNodes().get(Id.createNodeId(tracks[i][1]));
            double length = NetworkUtils.getEuclideanDistance(a.getCoord(), b.getCoord());
            NetworkUtils.createAndAddLink(network, Id.createLinkId(i + 1), a, b, length, 20, 1, 1).setAllowedModes(Set.of("rail"));
            NetworkUtils.createAndAddLink(network, Id.createLinkId(-i - 1), b, a, length, 20, 1, 1).setAllowedModes(Set.of("rail"));
        }
        new NetworkWriter(network).write(root.resolve("network.xml").toString());
        var schedule = scenario.getTransitSchedule();
        var f = schedule.getFactory();
        var vehicles = scenario.getTransitVehicles();
        var type = vehicles.getFactory().createVehicleType(Id.create("t", VehicleType.class));
        vehicles.addVehicleType(type);
        for (int t = 0; t < paths.length; t++) {
            var calls = new java.util.ArrayList<org.matsim.pt.transitSchedule.api.TransitRouteStop>();
            for (int i = 0; i < stops[t].length; i += 2) {
                var place = f.createTransitStopFacility(Id.create(t + "-" + i, TransitStopFacility.class), new Coord(0, 0), false);
                place.setLinkId(Id.createLinkId(stops[t][i]));
                schedule.addStopFacility(place);
                var call = f.createTransitRouteStop(place, stops[t][i + 1], stops[t][i + 1]);
                call.setAwaitDepartureTime(true);
                calls.add(call);
            }
            var ids = java.util.Arrays.stream(paths[t]).mapToObj(Id::createLinkId).toList();
            var route = f.createTransitRoute(Id.create(t, TransitRoute.class), RouteUtils.createNetworkRoute(ids), calls, "rail");
            var train = vehicles.getFactory().createVehicle(Id.createVehicleId(t), type);
            vehicles.addVehicle(train);
            var trip = f.createDeparture(Id.create(t, Departure.class), starts[t]);
            trip.setVehicleId(train.getId());
            route.addDeparture(trip);
            var line = f.createTransitLine(Id.create(t, TransitLine.class));
            line.setName("S" + t);
            line.addRoute(route);
            schedule.addTransitLine(line);
        }
        new TransitScheduleWriter(schedule).writeFile(root.resolve("schedule.xml").toString());
        new MatsimVehicleWriter(vehicles).writeFile(root.resolve("vehicles.xml").toString());
        return root;
    }

    /** An S-Bahn train is 100 m long. Its tail leaves the link before in the moment it stops. */
    @Test public void aTrainThatExactlyFillsItsPlatformStillStops() throws IOException {
        special(new double[][]{{0, 0}, {500, 0}, {2000, 0}, {2100, 0}, {4000, 0}},
                new int[][]{{0, 1}, {1, 2}, {2, 3}, {3, 4}},
                new int[][]{{1, 2, 3, 4}}, new int[][]{{1, 0, 3, 120, 4, 300}}, new int[]{600});
        System.setProperty("rail.compact", "true");
        assertTrue(run("02:00:00").contains("\"passed\": true"));
    }

    /** Two lines cross on the level and are booked to meet on the crossing. */
    private String diamond(String extra) throws IOException {
        special(new double[][]{{-2000, 0}, {-1000, 0}, {0, 0}, {1000, 0}, {2000, 0},
                        {-2000, -400}, {-1000, -200}, {1000, 200}, {2000, 400}},
                new int[][]{{0, 1}, {1, 2}, {2, 3}, {3, 4}, {5, 6}, {6, 2}, {2, 7}, {7, 8}},
                new int[][]{{1, 2, 3, 4}, {5, 6, 7, 8}},
                new int[][]{{1, 0, 4, 200}, {5, 0, 8, 200}}, new int[]{600, 600});
        System.setProperty("rail.compact", "true");
        return run("02:00:00" + extra);
    }

    @Test public void clearanceKeepsTrainsApartOnADiamond() throws IOException {
        String audit = diamond("");
        assertTrue(audit, audit.contains("\"shared_crossings\": 1"));
        audit = diamond("\nclearance=3.5");
        assertTrue(audit, audit.contains("\"passed\": true"));
        assertTrue(audit, audit.contains("\"clearance_zones\": 1"));
        assertTrue(audit, audit.contains("\"shared_crossings\": 0"));
    }
}
