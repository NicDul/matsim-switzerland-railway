package ch.sbb.prepare.router;

import org.junit.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.pt.transitSchedule.TransitScheduleFactoryImpl;
import org.matsim.pt.transitSchedule.api.*;
import org.matsim.vehicles.Vehicle;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

import static org.junit.Assert.*;

public class BookedTrafficTest {
    // 0 --- 1 === 2 --- 3: single track, two parallel tracks, single track. Even links run
    // east, the next odd number is the same track westbound. The second track is 'far' metres away.
    private static final int WEST = 0, UPPER = 2, LOWER = 4, EAST = 8;
    private static final int[] BY_UPPER = {WEST, UPPER, EAST}, BY_LOWER = {WEST, LOWER, LOWER + 2, EAST};
    private final TransitScheduleFactory factory = new TransitScheduleFactoryImpl();
    private final Fleet.Train train = new Fleet.Train(50, 36, 1, 1);

    private static Net tracks(double far) {
        Net n = new Net();
        n.nNodes = 5;
        n.nLinks = 10;
        n.lFrom = new int[]{0, 1, 1, 2, 1, 4, 4, 2, 2, 3};
        n.lTo = new int[]{1, 0, 2, 1, 4, 1, 2, 4, 3, 2};
        n.rev = new int[]{1, 0, 3, 2, 5, 4, 7, 6, 9, 8};
        n.outStart = new int[]{0, 1, 4, 7, 8, 10};
        n.outLinks = new int[]{0, 1, 2, 4, 3, 7, 8, 9, 5, 6};
        // The upper track is slightly shorter, so it is the first choice of every train.
        n.lLen = new float[]{600, 600, 1190, 1190, 600, 600, 600, 600, 600, 600};
        n.lRouteSpeed = new float[10];
        java.util.Arrays.fill(n.lRouteSpeed, 10);
        n.lWay = new int[10];
        java.util.Arrays.fill(n.lWay, -1);
        n.nx = new double[]{0, 600, 1800, 2400, 1200};
        n.ny = new double[]{0, 0, 0, 0, far};
        n.isJunction = new boolean[5];
        n.inGraph = new boolean[10];
        java.util.Arrays.fill(n.inGraph, true);
        n.nbrCount = new int[5];
        return n;
    }

    private TransitRoute service(double departure, double... times) {
        var calls = new ArrayList<TransitRouteStop>();
        for (int i = 0; i < times.length; i += 2) {
            var stop = factory.createTransitStopFacility(Id.create("s" + i, TransitStopFacility.class), new Coord(0, 0), false);
            calls.add(factory.createTransitRouteStop(stop, times[i], times[i + 1]));
        }
        var route = factory.createTransitRoute(Id.create("r", TransitRoute.class), null, calls, "rail");
        var run = factory.createDeparture(Id.create("d", Departure.class), departure);
        run.setVehicleId(Id.create("v", Vehicle.class));
        route.addDeparture(run);
        return route;
    }

    private static int[] eastbound(Net n, BookedTraffic traffic, double departure) {
        var router = new Router(n, PassingTracks.directions(n, new BitSet()));
        router.train(Net.STANDARD, 10, List.of());
        var stops = List.of(List.of(new Router.Choice(WEST, 0)), List.of(new Router.Choice(EAST, 0)));
        assertArrayEquals(BY_UPPER, router.solve(stops, new boolean[1]).links());
        return router.solve(stops, new boolean[1], clock(traffic, departure)).links();
    }

    @Test public void trainsDueTogetherTakeSeparateTracksAndOthersKeepTheFirstChoice() {
        Net n = tracks(5);
        var traffic = new BookedTraffic(n);
        var plan = new Router.Plan(new int[]{EAST + 1, UPPER + 1, WEST + 1}, new int[]{0, 2}, 0);
        var westbound = service(3600, 0, 0, 240, 240);
        traffic.add(westbound, plan, train);
        assertArrayEquals(BY_LOWER, eastbound(n, traffic, 3600));
        assertArrayEquals(BY_UPPER, eastbound(n, traffic, 7200));
        traffic.remove(westbound, plan, train);
        assertArrayEquals(BY_UPPER, eastbound(n, traffic, 3600));
    }

    @Test public void oneMeetingADayIsReasonEnoughToUseTheOtherSideOfALoop() {
        Net n = tracks(5);
        // Eastbound trains normally keep to the upper side of this passing place.
        var sides = new PassingTracks.Use[n.nLinks];
        java.util.Arrays.fill(sides, PassingTracks.Use.ORDINARY);
        sides[UPPER] = PassingTracks.Use.PREFERRED;
        sides[LOWER] = sides[LOWER + 2] = PassingTracks.Use.OPPOSING;
        var traffic = new BookedTraffic(n);
        traffic.add(service(3600, 0, 0, 240, 240),
                new Router.Plan(new int[]{EAST + 1, UPPER + 1, WEST + 1}, new int[]{0, 2}, 0), train);
        var router = new Router(n, sides);
        router.train(Net.STANDARD, 10, List.of());
        var stops = List.of(List.of(new Router.Choice(WEST, 0)), List.of(new Router.Choice(EAST, 0)));
        double[] departures = new double[20];
        for (int i = 0; i < departures.length; i++) departures[i] = 7200 + 3600 * i;
        assertArrayEquals(BY_UPPER, router.solve(stops, new boolean[1], clock(traffic, departures)).links());
        departures[0] = 3600;
        var clock = clock(traffic, departures);
        var usual = router.solve(stops, new boolean[1], clock);
        assertArrayEquals(BY_UPPER, usual.links());
        double[] missed = router.conflicts(usual, clock);
        // Only the departure that meets a train pays for it.
        double[] each = router.conflictsByDeparture(usual, clock);
        assertTrue(each[0] >= Router.USUAL_SIDE);
        assertEquals(0, each[1], 0);
        var other = router.solveMeetings(stops, new boolean[1], clock, missed);
        assertArrayEquals(BY_LOWER, other.links());
        assertTrue(router.conflicts(other, clock)[1] < missed[1]);
        assertArrayEquals("nothing is in the way", BY_UPPER, router.solveMeetings(stops, new boolean[1], clock, new double[2]).links());
    }

    private static Router.Timetable clock(BookedTraffic traffic, double... departures) {
        return new Router.Timetable(BY_UPPER, traffic, departures, new double[]{0, 240}, new double[]{0, 240}, new double[]{0, 179}, 50);
    }

    @Test public void proofOfBothDirectionsLetsATrainPassOnTheOtherTrack() throws Exception {
        Net n = tracks(5);
        // The lower track is normally westbound.
        var ways = Files.createTempFile("ways", ".csv");
        Files.writeString(ways, """
                way_id,klass,railway,gauge,maxspeed,maxspeed_forward,maxspeed_backward,track_ref,usage,passenger_lines,ref,operator,service
                10,main,rail,1435,,,,,,,,,
                11,main,rail,1435,,,,,,,,,
                """);
        n.readWays(ways.toString());
        Files.delete(ways);
        for (int link = 0; link < n.nLinks; link++) n.lWay[link] = n.wayIndex(link >= LOWER && link < EAST ? 10 : 11);
        n.wayDir = new byte[]{-1, 0};
        n.wayDirConf = new float[]{0.9f, 0};
        n.wayRelDir = new byte[2];
        n.wayUnknownPenalty = new boolean[2];
        n.wayBoth = new boolean[2];
        n.wayDirSrc = new byte[2];
        n.fwd = new boolean[]{true, false, true, false, true, false, true, false, true, false};
        n.nbrCount = new int[]{1, 3, 3, 1, 2};
        n.signalled = new boolean[n.nLinks];
        n.signal(4, 0, false);

        var traffic = new BookedTraffic(n);
        traffic.add(service(3600, 0, 0, 144, 144),
                new Router.Plan(new int[]{EAST + 1, UPPER + 1, WEST + 1}, new int[]{0, 2}, 0), new Fleet.Train(50, 180, 1, 1));
        for (int link = UPPER; link < EAST; link++) n.lRouteSpeed[link] = 50;
        var router = new Router(n, PassingTracks.directions(n, new BitSet()));
        router.train(Net.STANDARD, 50, List.of());
        var stops = List.of(List.of(new Router.Choice(WEST, 0)), List.of(new Router.Choice(EAST, 0)));
        var meeting = new Router.Timetable(BY_UPPER, traffic, new double[]{3600}, new double[]{0, 144}, new double[]{0, 144},
                new double[]{0, 83.8}, 50);
        assertArrayEquals("no signal for eastbound trains", BY_UPPER, router.solveEitherSide(stops, new boolean[1], meeting, new BitSet()).links());
        // A published platform names the lower track. That overrules a guess, but not evidence.
        var published = new BitSet();
        published.set(0);
        n.wayDirSrc = new byte[]{1, 0};
        assertArrayEquals("known direction", BY_UPPER, router.solveEitherSide(stops, new boolean[1], meeting, published).links());
        n.wayDirSrc[0] = 2;
        assertArrayEquals("guessed direction", BY_LOWER, router.solveEitherSide(stops, new boolean[1], meeting, published).links());
        assertArrayEquals("not published", BY_UPPER, router.solveEitherSide(stops, new boolean[1], meeting, new BitSet()).links());
        n.signal(4, 0, true);
        assertArrayEquals("the usual search keeps the usual side", BY_UPPER, router.solve(stops, new boolean[1], meeting).links());
        var other = router.solveEitherSide(stops, new boolean[1], meeting, new BitSet());
        assertArrayEquals(BY_LOWER, other.links());
        var usual = new Router.Plan(BY_UPPER, new int[]{0, 2}, 0);
        assertTrue(router.conflicts(other, meeting)[1] < router.conflicts(usual, meeting)[1]);
        var alone = new Router.Timetable(BY_UPPER, traffic, new double[]{7200}, new double[]{0, 144}, new double[]{0, 144},
                new double[]{0, 83.8}, 50);
        assertArrayEquals("no meeting, no change", BY_UPPER, router.solveEitherSide(stops, new boolean[1], alone, new BitSet()).links());
        assertEquals(0, router.conflicts(usual, alone)[1], 0);
    }

    @Test public void aSignalCountsOnlyForItsDirectionAndUpToTheNextSwitches() {
        Net n = tracks(5);
        java.util.Arrays.fill(n.lWay, 0);
        n.fwd = new boolean[]{true, false, true, false, true, false, true, false, true, false};
        n.nbrCount = new int[]{1, 3, 3, 1, 2};
        n.signalled = new boolean[n.nLinks];
        n.signal(4, 0, true);
        for (int link = 0; link < n.nLinks; link++)
            assertEquals("link " + link, link == LOWER || link == LOWER + 2, n.signalled[link]);
    }

    @Test public void aTrainAheadInTheSameDirectionIsFollowed() {
        Net n = tracks(5);
        var traffic = new BookedTraffic(n);
        traffic.add(service(3600, 0, 0, 240, 240), new Router.Plan(BY_UPPER, new int[]{0, 2}, 0), train);
        assertArrayEquals(BY_UPPER, eastbound(n, traffic, 3600));
    }

    @Test public void anotherLineIsNotAnotherTrack() {
        Net n = tracks(400);
        var traffic = new BookedTraffic(n);
        traffic.add(service(3600, 0, 0, 240, 240),
                new Router.Plan(new int[]{EAST + 1, UPPER + 1, WEST + 1}, new int[]{0, 2}, 0), train);
        assertArrayEquals(BY_UPPER, eastbound(n, traffic, 3600));
    }

    @Test public void aStandingTrainKeepsItsTrackUntilItsTailHasLeft() {
        Net n = tracks(5);
        var traffic = new BookedTraffic(n);
        // Arrive on the upper track at 10:05, leave at 10:15 and reach the end of the next at 10:20.
        traffic.add(service(36000, 0, 0, 300, 900, 1200, 1200), new Router.Plan(BY_UPPER, new int[]{0, 1, 2}, 0), train);
        assertFalse(traffic.uses(UPPER, 35800, 35850));
        assertTrue(traffic.uses(UPPER, 36600, 36600));
        assertTrue(traffic.uses(UPPER, 36900, 36900));
        assertFalse(traffic.uses(UPPER, 37300, 37300));
        assertFalse(traffic.uses(UPPER + 1, 36600, 36600));
        assertFalse(traffic.uses(LOWER, 36600, 36600));
    }

    @Test public void aPublishedPlatformIsKept() throws Exception {
        Net n = new Net();
        n.nWays = 3;
        n.lWay = new int[]{0, 1, 2};
        n.wayTrackRef = new String[]{"1", "2", ""};
        var file = Files.createTempFile("platforms", ".csv");
        Files.writeString(file, "stop_id,platform_code,method,way_ids\ns0,1,track_ref,\ns2,,none,\n");
        var positions = new StopPositions(n, new Stops(n, file));
        Files.delete(file);
        var route = service(0, 0, 0, 60, 60);
        var first = new Router.Choice(0, 0);
        var both = List.of(first, new Router.Choice(1, 0));
        assertEquals(List.of(first), positions.keepPlatform(both, route, 0, at(0, 0)));
        // The map did not have the published platform, or none was published.
        assertEquals(both, positions.keepPlatform(both, route, 0, at(1, 0)));
        assertEquals(both, positions.keepPlatform(both, route, 1, at(1, 0)));
        // The train stopped on link 2, a track without a number, and was moved forward to platform 1.
        // Its own choice must stay: the other one on the platform may be out of reach (Bubikon).
        var unnumbered = new Router.Choice(2, 0);
        var moved = new Router.Plan(new int[]{2, 0}, new int[]{1, 1}, 0);
        var opposite = List.of(new Router.Choice(1, 0), unnumbered);
        assertEquals(List.of(unnumbered), positions.keepPlatform(opposite, route, 0, moved));
    }

    private static Router.Plan at(int first, int second) {
        return new Router.Plan(new int[]{first, second}, new int[]{0, 1}, 0);
    }
}
