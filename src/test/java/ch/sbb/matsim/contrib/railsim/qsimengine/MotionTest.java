package ch.sbb.matsim.contrib.railsim.qsimengine;

import java.util.List;

import org.junit.Test;
import org.matsim.api.core.v01.Id;

import static org.junit.Assert.assertEquals;

public class MotionTest {
    private static TrainState motion(double from, double to, double acceleration) {
        var state = new TrainState(null, new TrainInfo(null, 100, 40, 1, 1, 1, 0), 0,
                Id.createLinkId("track"), List.of());
        state.speed = from;
        state.targetSpeed = to;
        state.acceleration = acceleration;
        return state;
    }

    @Test
    public void brakingToACruiseContinuesAtTargetSpeed() {
        var train = motion(20, 10, -1);
        // Ten seconds braking cover 150 m, then five seconds at 10 m/s cover another 50 m.
        assertEquals(15, RailsimCalc.calcRequiredTime(train, 200), 1e-8);
        assertEquals(200, RailsimCalc.projectedDistance(15, train), 1e-8);
    }

    @Test
    public void stopExactlyAtEndOfReservationDespiteRoundOff() {
        var train = motion(10, 0, -1);
        train.approvedDist = 50 - 7e-11;
        double time = RailsimCalc.calcRequiredTime(train, train.approvedDist);
        assertEquals(0, RailsimCalc.project(time, train).speed(), 0);
    }

    @Test
    public void aReservationPollJustBeforeStoppingCannotSkipTheLastBrakingStep() {
        // A poll 0.69 ms before a signal left less than a micrometre to travel.
        var train = motion(5.149975807157148e-4, 0, -0.75);
        train.approvedDist = 1.768470117013976e-7;
        double time = RailsimCalc.calcRequiredTime(train, 1.7684700992504077e-7);
        var stopped = RailsimCalc.project(time, train);
        assertEquals(0, stopped.speed(), 0);
        assertEquals(train.speed * train.speed / (2 * 0.75), stopped.distance(), 1e-16);
    }

    @Test
    public void twoCoincidentEventsDoNotEnterAnUnreservedBlock() {
        // RE33 at 10:03:45. The tail event left the head 4 pm past the signal,
        // with 5 microseconds of braking left before the next head event.
        var train = motion(4.197979302844601e-6, 0, -0.85);
        train.approvedDist = 0;
        for (double left : new double[]{-4.064304448547773e-12, 0, 4e-12}) {
            double time = RailsimCalc.calcRequiredTime(train, left);
            assertEquals(0, RailsimCalc.project(time, train).speed(), 0);
        }
        train.approvedDist = 30;
        assertEquals(0, RailsimCalc.calcRequiredTime(train, 0), 0);
    }

    @Test
    public void elapsedTimeAndDistanceAgreeAcrossACruiseOrStop() {
        for (var train : List.of(motion(0, 10, 1), motion(10, 0, -1), motion(10, 10, 0), motion(20, 10, -1))) {
            for (double t : new double[]{0, 0.1, 1, 5, 9.999, 10, 10.001, 11, 25, 80}) {
                double distance = RailsimCalc.projectedDistance(t, train);
                double elapsed = train.targetSpeed == 0 ? Math.min(10, t) : t;
                assertEquals(elapsed, RailsimCalc.calcRequiredTime(train, distance), 1e-6);
            }
        }
    }
}
