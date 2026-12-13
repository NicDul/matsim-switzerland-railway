package ch.sbb.matsim.contrib.railsim.qsimengine.resources;

import java.lang.reflect.Proxy;
import java.util.List;

import ch.sbb.matsim.contrib.railsim.qsimengine.TrainInfo;
import ch.sbb.matsim.contrib.railsim.qsimengine.TrainPosition;
import ch.sbb.run.SectionLockDeadlockAvoidance;
import org.junit.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.core.config.ConfigUtils;
import org.matsim.core.mobsim.framework.MobsimDriverAgent;
import org.matsim.core.network.NetworkUtils;
import org.matsim.core.scenario.ScenarioUtils;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Exercises the reservation callbacks using the same capacity-one resources as RailSim. */
public class SectionLockTest {
    private final SectionLockDeadlockAvoidance lock =
            new SectionLockDeadlockAvoidance(ScenarioUtils.createScenario(ConfigUtils.createConfig()));
    private final RailLink west = track("west", 500);
    private final RailLink east = track("east", 500);

    private static RailLink track(String id, double length) {
        var net = NetworkUtils.createNetwork();
        var a = NetworkUtils.createAndAddNode(net, Id.createNodeId("a"), new Coord(0, 0));
        var b = NetworkUtils.createAndAddNode(net, Id.createNodeId("b"), new Coord(length, 0));
        var link = NetworkUtils.createAndAddLink(net, Id.createLinkId(id), a, b, length, 10, 1, 1);
        var other = NetworkUtils.createAndAddLink(net, Id.createLinkId(id + "-back"), b, a, length, 10, 1, 1);
        var out = new RailLink(link, other);
        var back = new RailLink(other, link);
        var resource = new FixedBlockResource(Id.create(id, RailResource.class), List.of(out, back));
        out.setResource(resource);
        back.setResource(resource);
        return out;
    }

    private static RailLink reverse(RailLink link) {
        return link.getResource().getLinks().getLast();
    }

    private static TrainPosition train(RailLink... path) {
        var driver = Proxy.newProxyInstance(SectionLockTest.class.getClassLoader(), new Class<?>[]{MobsimDriverAgent.class},
                (self, method, args) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    default -> null;
                });
        var info = new TrainInfo(null, 100, 40, 1, 1, 1, 0);
        return (TrainPosition) Proxy.newProxyInstance(SectionLockTest.class.getClassLoader(),
                new Class<?>[]{TrainPosition.class}, (self, method, args) -> switch (method.getName()) {
                    case "getRoute" -> path[(int) args[0]];
                    case "getRouteSize" -> path.length;
                    case "getRouteIndex" -> 0;
                    case "getDriver" -> driver;
                    case "getTrain" -> info;
                    default -> throw new AssertionError(method);
                });
    }

    private void enter(TrainPosition train) {
        var first = train.getRoute(0);
        assertTrue(lock.checkLink(0, first, train));
        lock.onReserve(0, first.getResource(), train);
    }

    @Test
    public void preventOpposingTrainsFromEnteringUntilThereIsSpaceToPass() {
        var a = train(west, track("siding", 99), east);
        var b = train(reverse(east), reverse(west));
        enter(a);
        assertFalse(lock.checkLink(1, reverse(east), b));
        assertFalse(lock.isReserved(east.getResource()));
        assertTrue(lock.isReserved(west.getResource()));
        lock.onReleaseLink(2, west, a.getDriver());
        lock.onRelease(2, west.getResource(), a.getDriver());
        assertFalse(lock.isReserved(west.getResource()));
        enter(b);
    }

    @Test
    public void aTrainCanFitAcrossTwoAdjacentLengthsOfFreeTrack() {
        enter(train(west, track("one", 40), track("two", 60), east));
        enter(train(reverse(east), reverse(west)));
    }

    @Test
    public void reversingDoesNotDoubleTheLengthOfAPassingPlace() {
        var pocket = track("pocket", 50);
        enter(train(west, pocket, reverse(pocket), east));
        assertFalse(lock.checkLink(1, reverse(east), train(reverse(east), reverse(west))));
    }

    @Test
    public void threeTrainsCanBlockOneAnotherWithoutAnyHeadOnPair() {
        var north = track("north", 500);
        enter(train(west, east));
        enter(train(east, north));
        var c = train(north, west);
        assertFalse(lock.checkLink(1, north, c));
        assertFalse(lock.checkLink(2, north, c));
        assertFalse(lock.isReserved(north.getResource()));
    }
}
