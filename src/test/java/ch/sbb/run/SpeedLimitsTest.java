package ch.sbb.run;

import java.util.Random;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class SpeedLimitsTest {

    @Test
    public void accelerateCruiseAndBrake() {
        var track = new SpeedLimits(new double[]{1000}, new double[]{30}, 0, 1);
        // At 1 m/s² the two ramps to 20 m/s each consume 200 m and 20 s.
        assertEquals(70, track.time(0, 0, 20, 1, 1), 1e-9);
        assertEquals(20, track.time(900, 0, 20, 1, 1), 1e-9);
        assertEquals(10, track.time(950, 10, 20, 1, 1), 1e-9);
        assertEquals(0, track.time(1000, 0, 20, 1, 1), 1e-9);
    }

    @Test
    public void higherLimitStartsWhenTheTailClears() {
        var track = new SpeedLimits(new double[]{100, 1000}, new double[]{10, 20}, 100, 1);
        assertEquals(10, track.limitAt(199.99), 0);
        assertEquals(20, track.limitAt(200), 0);
        // 25 s to cover 200 m, 10 s to reach 20 m/s, 22.5 s to cruise, 20 s to stop.
        assertEquals(77.5, track.time(0, 0, 30, 1, 1), 1e-9);
    }

    @Test
    public void bodyLimitAgreesWithEveryOccupiedLink() {
        var random = new Random(817);
        for (int trial = 0; trial < 100; trial++) {
            double[] end = new double[30], speed = new double[30];
            double length = random.nextInt(400);
            double distance = -length;
            for (int i = 0; i < end.length; i++) {
                distance += 1 + random.nextInt(100);
                end[i] = distance;
                speed[i] = 10 + random.nextInt(11);
            }
            var track = new SpeedLimits(end, speed, length, 1);
            for (double x = 0; x < distance; x += 3.5) {
                double expected = Double.POSITIVE_INFINITY;
                for (int i = 0; i < end.length && (i == 0 || end[i - 1] <= x); i++)
                    if (end[i] + length > x) expected = Math.min(speed[i], expected);
                assertEquals(expected, track.limitAt(x), 0);
            }
        }
    }
}
