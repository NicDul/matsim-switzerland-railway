package ch.sbb.prepare.router;

import java.util.List;
import java.util.stream.IntStream;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

public class RouterTest {

    @Test
    public void industrialConnectionDoesNotEstablishAPassengerPassingLoop() {
        Net net = new Net();
        net.inGraph = new boolean[]{true, true, true, true};
        net.rev = new int[]{1, 0, 3, 2};
        net.lWay = new int[]{0, 0, 1, 1};
        net.wayFreightOnly = new boolean[]{false, true};
        for (int link = 0; link < 4; link++) {
            assertEquals(link < 2, PassingTracks.usable(net, link));
        }
    }

    @Test
    public void onlyTheOtherPlatformHasAThroughTrack() {
        // Two short parallel approaches. The preferred platform ends in a buffer.
        // A large preference accumulated before this leg must not turn a 10 s
        // trip to the other platform into a supposedly distant detour.
        Net net = new Net();
        net.nLinks = 5;
        net.nNodes = 7;
        net.lFrom = new int[]{0, 1, 3, 4, 5};
        net.lTo = new int[]{1, 2, 4, 5, 6};
        net.outStart = new int[]{0, 1, 2, 2, 3, 4, 5, 5};
        net.outLinks = new int[]{0, 1, 2, 3, 4};
        net.lLen = new float[]{100, 100, 100, 100, 100};
        net.lRouteSpeed = new float[]{10, 10, 10, 10, 10};
        net.lWay = new int[]{-1, -1, -1, -1, -1};
        net.rev = new int[]{-1, -1, -1, -1, -1};
        net.nx = new double[]{0, 100, 200, 0, 100, 200, 300};
        net.ny = new double[]{0, 0, 0, 5, 5, 5, 5};
        net.isJunction = new boolean[net.nNodes];
        net.inGraph = new boolean[]{true, true, true, true, true};
        net.nbrCount = new int[net.nNodes];
        var router = new Router(net, PassingTracks.directions(net, new java.util.BitSet()));
        router.train(Net.STANDARD, 20, List.of());
        var inputs = List.of(
                List.of(new Router.Choice(0, 0), new Router.Choice(2, 1200)),
                List.of(new Router.Choice(1, 0), new Router.Choice(3, 0)),
                List.of(new Router.Choice(4, 0)));
        assertArrayEquals(new int[]{2, 3, 4}, router.solve(inputs, new boolean[2]).links());
    }

    @Test
    public void fourTenSecondLinksCostFortySecondsRegardlessOfIntermediateStops() {
        Net net = new Net();
        net.nLinks = 4;
        net.nNodes = 5;
        net.lFrom = new int[]{0, 1, 2, 3};
        net.lTo = new int[]{1, 2, 3, 4};
        net.outStart = new int[]{0, 1, 2, 3, 4, 4};
        net.outLinks = new int[]{0, 1, 2, 3};
        net.lLen = new float[]{100, 100, 100, 100};
        net.lRouteSpeed = new float[]{10, 10, 10, 10};
        net.lWay = new int[]{-1, -1, -1, -1};
        net.rev = new int[]{-1, -1, -1, -1};
        net.nx = new double[]{0, 100, 200, 300, 400};
        net.ny = new double[net.nNodes];
        net.isJunction = new boolean[net.nNodes];
        net.inGraph = new boolean[]{true, true, true, true};
        net.nbrCount = new int[net.nNodes];
        var router = new Router(net, PassingTracks.directions(net, new java.util.BitSet()));
        router.train(Net.STANDARD, 20, List.of());
        for (int[] stops : new int[][]{{0, 3}, {0, 1, 2, 3}}) {
            var candidates = IntStream.of(stops).mapToObj(i ->
                    List.of(new Router.Choice(i, 0))).toList();
            var plan = router.solve(candidates, new boolean[stops.length - 1]);
            assertArrayEquals(new int[]{0, 1, 2, 3}, plan.links());
            assertEquals(40, plan.cost(), 0.0001);
        }
    }

    @Test
    public void anIntermediateStopAtABufferMustBeApproachedBeforeReversing() {
        // 0 -- 1 -- 2 (buffer). The published trip is 0 -> 2 -> 0.
        Net net = new Net();
        net.nLinks = 4;
        net.nNodes = 3;
        net.lFrom = new int[]{0, 1, 2, 1};
        net.lTo = new int[]{1, 2, 1, 0};
        net.outStart = new int[]{0, 1, 3, 4};
        net.outLinks = new int[]{0, 1, 3, 2};
        net.lLen = new float[]{100, 100, 100, 100};
        net.lRouteSpeed = new float[]{10, 10, 10, 10};
        net.lWay = new int[]{-1, -1, -1, -1};
        net.rev = new int[]{3, 2, 1, 0};
        net.nx = new double[]{0, 100, 200};
        net.ny = new double[net.nNodes];
        net.isJunction = new boolean[net.nNodes];
        net.inGraph = new boolean[]{true, true, true, true};
        net.nbrCount = new int[net.nNodes];
        var router = new Router(net, PassingTracks.directions(net, new java.util.BitSet()));
        router.train(Net.STANDARD, 20, List.of());
        var candidates = List.of(List.of(new Router.Choice(0, 0)),
                List.of(new Router.Choice(1, 0), new Router.Choice(2, 0)),
                List.of(new Router.Choice(3, 0)));
        var plan = router.solve(candidates, new boolean[2]);
        assertArrayEquals(new int[]{0, 1, 2, 3}, plan.links());
        assertArrayEquals(new int[]{0, 1, 3}, plan.stops());

        var positions = new StopPositions(net, null);
        assertEquals(200, positions.retraced(plan.links(), 1), 1e-6);
        assertEquals(100, positions.retraced(new int[]{0, 1, 2, 0}, 1), 1e-6);
        org.junit.Assert.assertThrows(IllegalStateException.class, () -> router.solve(
                List.of(candidates.getFirst(), candidates.getLast()), new boolean[1]));
    }
}
