package ch.sbb.prepare;

import java.util.List;
import java.util.Set;

import org.junit.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.pt.transitSchedule.TransitScheduleFactoryImpl;
import org.matsim.pt.transitSchedule.api.TransitLine;
import org.matsim.pt.transitSchedule.api.TransitRoute;
import org.matsim.pt.transitSchedule.api.TransitStopFacility;

import static org.junit.Assert.assertEquals;

public class GenerateRailsimInputTest {

    @Test
    public void keepWholeCrossBorderTrainsWithAnyLocalStop() {
        var factory = new TransitScheduleFactoryImpl();
        var schedule = factory.createTransitSchedule();
        var outside = factory.createTransitStopFacility(Id.create("out", TransitStopFacility.class), new Coord(-1, 0), false);
        var inside = factory.createTransitStopFacility(Id.create("in", TransitStopFacility.class), new Coord(1, 0), false);
        schedule.addStopFacility(outside);
        schedule.addStopFacility(inside);
        var a = factory.createTransitRouteStop(outside, 0, 0);
        var b = factory.createTransitRouteStop(inside, 120, 120);
        for (String name : List.of("IC1", "S1", "R", "TGV", "bus", "abroad")) {
            var line = factory.createTransitLine(Id.create(name, TransitLine.class));
            line.setName(name);
            line.addRoute(factory.createTransitRoute(Id.create(name, TransitRoute.class), null,
                    name.equals("abroad") ? List.of(a) : List.of(a, b), name.equals("bus") ? "bus" : "rail"));
            schedule.addTransitLine(line);
        }

        GenerateRailsimInput.retainRail(schedule, coord -> coord.getX() > 0);
        assertEquals(Set.of("IC1", "S1", "R", "TGV"), schedule.getTransitLines().values().stream()
                .map(TransitLine::getName).collect(java.util.stream.Collectors.toSet()));
        assertEquals(2, schedule.getFacilities().size());
        for (var line : schedule.getTransitLines().values())
            assertEquals(List.of(a, b), line.getRoutes().values().iterator().next().getStops());

        GenerateRailsimInput.retainExpress(schedule);
        assertEquals(Set.of(Id.create("IC1", TransitLine.class)), schedule.getTransitLines().keySet());
    }
}
