package ch.sbb.matsim.contrib.railsim.qsimengine;

import java.lang.reflect.Proxy;
import java.util.List;

import ch.sbb.matsim.contrib.railsim.qsimengine.resources.RailLink;
import org.junit.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.core.mobsim.framework.MobsimDriverAgent;
import org.matsim.core.mobsim.qsim.qnetsimengine.QVehicleImpl;
import org.matsim.core.network.NetworkUtils;
import org.matsim.vehicles.VehicleType;
import org.matsim.vehicles.VehicleUtils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TrainLengthTest {
    private final RailLink a = link("a", 45);
    private final RailLink b = link("b", 100);
    private final RailLink c = link("c", 70);

    private static RailLink link(String id, double length) {
        return link(id, length, 10);
    }

    private static RailLink link(String id, double length, double speed) {
        var factory = NetworkUtils.createNetwork().getFactory();
        var from = factory.createNode(Id.createNodeId(id + "0"), new Coord(0, 0));
        var to = factory.createNode(Id.createNodeId(id + "1"), new Coord(length, 0));
        var link = factory.createLink(Id.createLinkId(id), from, to);
        link.setLength(length);
        link.setFreespeed(speed);
        return new RailLink(link, null);
    }

    private TrainState train(List<RailLink> route, double length) {
        var train = new TrainInfo(null, length, 40, .7, .7, .7, 0);
        return new TrainState(null, train, 0, route.getFirst().getLinkId(), route);
    }

    @Test
    public void reversalReservesEveryLinkUnderTheTrainInTheNewDirection() {
        var network = NetworkUtils.createNetwork();
        var from = NetworkUtils.createAndAddNode(network, Id.createNodeId("A"), new Coord(0, 0));
        var to = NetworkUtils.createAndAddNode(network, Id.createNodeId("B"), new Coord(20, 0));
        var in = NetworkUtils.createAndAddLink(network, Id.createLinkId("in"), from, to, 20, 10, 1, 1);
        var out = NetworkUtils.createAndAddLink(network, Id.createLinkId("out"), to, from, 20, 10, 1, 1);
        var head = new RailLink(in, out);
        var back = new RailLink(out, in);
        var state = train(List.of(b, a, head, back, a, b, c), 85);
        state.routeIdx = 3;
        state.headLink = head.getLinkId();
        state.headPosition = 20;
        assertEquals(List.of(back, a, b), RailsimCalc.calcLinksToBlock(state, head, 10));
    }

    @Test
    public void reversingOnOnePlatformMovesBothEndsToTheReturnDirection() {
        var network = NetworkUtils.createNetwork();
        var from = NetworkUtils.createAndAddNode(network, Id.createNodeId("A"), new Coord(0, 0));
        var to = NetworkUtils.createAndAddNode(network, Id.createNodeId("B"), new Coord(240, 0));
        var in = NetworkUtils.createAndAddLink(network, Id.createLinkId("in"), from, to, 240, 20, 1, 1);
        var out = NetworkUtils.createAndAddLink(network, Id.createLinkId("out"), to, from, 240, 20, 1, 1);
        var back = new RailLink(out, in);
        var state = train(List.of(new RailLink(in, out), back), 100);
        var reversed = RailsimEngine.computeReverseGeometry(state, back, 2, in.getId(), 240, in.getId(), 140);
        assertEquals(out.getId(), reversed.headLink());
        assertEquals(100, reversed.headPosition(), 0);
        assertEquals(out.getId(), reversed.tailLink());
        assertEquals(0, reversed.tailPosition(), 0);
    }

    @Test
    public void brakingWindowFollowsTheTrain() {
        var type = VehicleUtils.createVehicleType(Id.create("express", VehicleType.class));
        type.setMaximumVelocity(40);
        var vehicle = new QVehicleImpl(VehicleUtils.createVehicle(Id.createVehicleId("express"), type));
        var driver = (MobsimDriverAgent) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{MobsimDriverAgent.class}, (self, method, args) -> vehicle);
        var slow = link("slow", 2000, 10);
        var fast = link("fast", 2000, 40);
        var train = new TrainInfo(null, 150, 40, 1, 1, 1, 0);
        var state = new TrainState(driver, train, 0, slow.getLinkId(), List.of(slow, fast));
        state.allowedMaxSpeed = 10;
        state.routeIdx = 1;
        assertEquals(50, RailsimCalc.calcReservationDistance(state, slow), 1e-7);
        state.headPosition = 1990;
        assertEquals(800, RailsimCalc.calcReservationDistance(state, slow), 1e-7);
        state.headLink = fast.getLinkId();
        state.headPosition = 200;
        state.routeIdx = 2;
        assertEquals(800, RailsimCalc.calcReservationDistance(state, fast), 1e-7);
    }

    @Test
    public void insertionAndCirculationCanSpanTheRouteBoundary() {
        var state = train(List.of(a, b, c), 150);
        state.headPosition = 45;
        state.tailPosition = -105;
        assertTrue(RailsimCalc.checkTrainLength(state));

        state.routeIdx = 3;
        state.headLink = c.getLinkId();
        state.headPosition = 15;
        state.tailPosition = 10;
        assertTrue(RailsimCalc.checkTrainLength(state));
        state.tailPosition += 1;
        assertFalse(RailsimCalc.checkTrainLength(state));

        var next = train(List.of(c), 150);
        next.previousRoute.addAll(List.of(a, b));
        next.headPosition = 15;
        next.tailLink = a.getLinkId();
        next.tailPosition = 10;
        assertTrue(RailsimCalc.checkTrainLength(next));
        next.headPosition = Double.NaN;
        assertFalse(RailsimCalc.checkTrainLength(next));
    }

    @Test
    public void repeatedLinkMustMatchTheCurrentHeadOccurrence() {
        var state = train(List.of(a, b, c, a, b), 60);
        state.headLink = b.getLinkId();
        state.headPosition = 15;
        state.tailPosition = 0;
        state.routeIdx = 2;
        assertTrue(RailsimCalc.checkTrainLength(state));
        state.tailLink = c.getLinkId();
        state.tailPosition = 70;
        // A future occurrence of b cannot justify a tail that the train has not reached.
        assertFalse(RailsimCalc.checkTrainLength(state));
    }
}
