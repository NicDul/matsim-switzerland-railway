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

    /** The train may not go slower than 10 m/s until its tail is 10 m past the first link. */
    @Test
    public void theLowestCruiseSpeedHoldsUntilTheTailHasCleared() {
        var track = new SpeedLimits(new double[]{100, 1000}, new double[]{20, 20}, 50, 1, new double[]{10, 0}, 10);
        assertEquals(10, track.floorAt(0), 0);
        assertEquals(10, track.floorAt(159.99), 0);
        assertEquals(0, track.floorAt(160), 0);
        assertEquals(20, track.limitAt(500), 0);
        // 16 s at 10 m/s, 5 s to brake to 5 m/s in 37.5 m, cruise, then 5 s to stop in 12.5 m.
        assertEquals(16 + 5 + (840 - 37.5 - 12.5) / 5 + 5, track.time(0, 10, 5, 1, 1), 1e-9);
        // A cruise speed above the floor is not affected.
        var plain = new SpeedLimits(new double[]{100, 1000}, new double[]{20, 20}, 50, 1);
        assertEquals(plain.time(0, 0, 15, 1, 1), track.time(0, 0, 15, 1, 1), 1e-9);
    }

    @Test
    public void theLowestCruiseSpeedNeverExceedsTheTrackLimit() {
        double[] end = {100, 300, 1000}, speed = {20, 8, 20};
        var plain = new SpeedLimits(end, speed, 50, 1);
        var track = new SpeedLimits(end, speed, 50, 1,
                new double[]{Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY}, 10);
        for (double cruise : new double[]{1, 5, 30})
            assertEquals(plain.time(0, 0, 30, 1, 1), track.time(0, 0, cruise, 1, 1), 1e-9);
        for (double x = 0; x < 1000; x += 7) assertEquals(plain.limitAt(x), track.limitAt(x), 0);
    }

    /** The time at every place must rise steadily and end at the total travel time. */
    @Test
    public void timesOnTheWayAgreeWithTheTotal() {
        var random = new Random(23);
        for (int trial = 0; trial < 200; trial++) {
            double[] end = new double[12], speed = new double[12];
            double x = 0;
            for (int i = 0; i < end.length; i++) {
                x += 5 + random.nextInt(400);
                end[i] = x;
                speed[i] = 5 + random.nextInt(40);
            }
            var track = new SpeedLimits(end, speed, random.nextInt(200), .6);
            double cruise = .3 + random.nextInt(30);
            double[] places = new double[2000];
            for (int i = 0; i < places.length; i++) places[i] = x * (i + 1) / places.length;
            double[] times = track.times(0, 0, cruise, .5, .6, places);
            assertEquals(track.time(0, 0, cruise, .5, .6), times[places.length - 1], 1e-6);
            double before = 0;
            for (int i = 0; i < places.length; i++) {
                double fastest = (places[i] - (i == 0 ? 0 : places[i - 1])) / Math.min(cruise, 45);
                org.junit.Assert.assertTrue(times[i] - before >= fastest - 1e-6);
                before = times[i];
            }
        }
    }

    @Test
    public void timesOfEachPhase() {
        var track = new SpeedLimits(new double[]{1000}, new double[]{30}, 0, 1);
        // Reach 20 m/s after 200 m, cruise until 800 m, brake.
        org.junit.Assert.assertArrayEquals(new double[]{0, 10, 20, 35, 50, 60, 70},
                track.times(0, 0, 20, 1, 1, new double[]{0, 50, 200, 500, 800, 950, 1000}), 1e-9);
    }
}
