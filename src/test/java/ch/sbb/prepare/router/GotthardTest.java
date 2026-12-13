package ch.sbb.prepare.router;

import org.junit.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.pt.transitSchedule.TransitScheduleFactoryImpl;
import org.matsim.pt.transitSchedule.api.TransitRouteStop;
import org.matsim.pt.transitSchedule.api.TransitStopFacility;

import java.util.List;

import static org.junit.Assert.*;

public class GotthardTest {
    private static TransitRouteStop call(String name, int minute) {
        var factory = new TransitScheduleFactoryImpl();
        var stop = factory.createTransitStopFacility(Id.create(name, TransitStopFacility.class), new Coord(0, 0), false);
        stop.setName(name);
        return factory.createTransitRouteStop(stop, minute * 60, minute * 60);
    }

    @Test
    public void limitedServiceOnFridayMarch8() {
        var start = call("Arth-Goldau", 0);
        assertTrue(TrackRouter.usesBaseTunnel(List.of(start, call("Bellinzona", 54))));
        assertTrue(TrackRouter.usesBaseTunnel(List.of(start, call("Altdorf UR", 19), call("Bellinzona", 53))));
        assertFalse(TrackRouter.usesBaseTunnel(List.of(start, call("Bellinzona", 104))));
        assertFalse(TrackRouter.usesBaseTunnel(List.of(call("Bellinzona", 0), call("Arth-Goldau", 54))));
        assertFalse(TrackRouter.usesBaseTunnel(List.of(start, call("Flüelen", 31))));
    }
}
