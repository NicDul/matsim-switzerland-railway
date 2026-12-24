package ch.sbb.prepare.router;

import org.junit.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.pt.transitSchedule.api.TransitRouteStop;
import org.matsim.pt.transitSchedule.api.TransitScheduleFactory;
import org.matsim.pt.transitSchedule.api.TransitStopFacility;
import org.matsim.pt.transitSchedule.TransitScheduleFactoryImpl;

import java.util.List;

import static org.junit.Assert.*;

public class WorkingTimetableTest {
    private final TransitScheduleFactory factory = new TransitScheduleFactoryImpl();
    private final Fleet.Train train = new Fleet.Train(40, 36, 1, 1);
    private final Router.Plan plan = new Router.Plan(new int[]{0, 1, 2, 3}, new int[]{0, 1, 2, 3}, 0);

    private TransitRouteStop stop(String name, int arrival, int departure) {
        var facility = factory.createTransitStopFacility(Id.create(name, TransitStopFacility.class), new Coord(0, 0), false);
        facility.setName(name);
        var stop = factory.createTransitRouteStop(facility, arrival, departure);
        stop.setAwaitDepartureTime(true);
        return stop;
    }

    private Net tracks() {
        Net n = new Net();
        n.lLen = new float[]{80, 101, 100, 100};
        n.lRouteSpeed = new float[]{15, 15, 15, 15};
        n.rev = new int[]{-1, -1, -1, -1};
        return n;
    }

    @Test public void useOnlySlackThatExistsAndLeaveTheSourceUntouched() {
        var raw = List.of(stop("A", 0, 0), stop("B", 0, 0), stop("C", 60, 90), stop("D", 120, 120));
        var fixed = WorkingTimetable.reconstruct(raw, factory, tracks(), plan, train);
        assertSame(raw.getFirst(), fixed.getFirst());
        // 10 s up, 0.1 s at line speed, 10 s down. The working clock rounds up.
        assertEquals(21, fixed.get(1).getArrivalOffset().seconds(), 0);
        assertEquals(36, fixed.get(1).getDepartureOffset().seconds(), 0);
        assertTrue(fixed.get(1).isAwaitDepartureTime());
        assertSame(raw.get(1).getStopFacility(), fixed.get(1).getStopFacility());
        assertEquals(0, raw.get(1).getArrivalOffset().seconds(), 0);
        assertEquals(60, fixed.get(2).getArrivalOffset().seconds(), 0);
        assertEquals(90, fixed.get(2).getDepartureOffset().seconds(), 0);
        assertEquals(120, fixed.getLast().getArrivalOffset().seconds(), 0);
    }

    @Test public void zeroDwellAloneDoesNotQualifyAndAnImpossibleFinishIsReportedHonestly() {
        var raw = List.of(stop("A", 0, 0), stop("B", 60, 60), stop("C", 120, 120), stop("D", 180, 180));
        assertSame(raw, WorkingTimetable.reconstruct(raw, factory, tracks(), plan, train));
        var tied = List.of(raw.getFirst(), raw.get(1), raw.get(2), stop("D", 120, 120));
        var fixed = WorkingTimetable.reconstruct(tied, factory, tracks(), plan, train);
        assertEquals(155, fixed.getLast().getArrivalOffset().seconds(), 0);
        assertEquals(155, fixed.getLast().getDepartureOffset().seconds(), 0);
    }

    @Test public void aTailOnASlowTrackAndAReversalChangeTheMinimum() {
        var n = tracks();
        n.lRouteSpeed[0] = 4;
        assertTrue(WorkingTimetable.seconds(n, plan, train, 1) > 21);
        n.lRouteSpeed[0] = 15;
        n.rev[0] = 1;
        // After a reversal the train restarts at its old tail, 40 metres ahead.
        assertEquals(16, WorkingTimetable.seconds(n, plan, train, 1));
    }
}
