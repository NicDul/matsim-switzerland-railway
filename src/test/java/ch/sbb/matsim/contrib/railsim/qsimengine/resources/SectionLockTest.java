package ch.sbb.matsim.contrib.railsim.qsimengine.resources;

import java.lang.reflect.Proxy;
import java.util.List;

import ch.sbb.matsim.contrib.railsim.qsimengine.PunctualProfileHook;
import ch.sbb.matsim.contrib.railsim.qsimengine.RailsimTransitDriverAgent;
import ch.sbb.matsim.contrib.railsim.qsimengine.TrainInfo;
import ch.sbb.matsim.contrib.railsim.qsimengine.TrainPosition;
import ch.sbb.run.SectionLockDeadlockAvoidance;
import org.junit.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.Scenario;
import org.matsim.core.config.ConfigUtils;
import org.matsim.core.mobsim.framework.MobsimDriverAgent;
import org.matsim.core.network.NetworkUtils;
import org.matsim.core.scenario.ScenarioUtils;
import org.matsim.pt.transitSchedule.TransitScheduleFactoryImpl;
import org.matsim.pt.transitSchedule.api.Departure;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Exercises the reservation callbacks using the same capacity-one resources as RailSim. */
public class SectionLockTest {
    private final Scenario scenario = ScenarioUtils.createScenario(ConfigUtils.createConfig());
    private final SectionLockDeadlockAvoidance lock = new SectionLockDeadlockAvoidance(scenario);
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

    private static int trains;

    private static TrainPosition train(RailLink... path) {
        return train(null, path);
    }

    /** {@code timingPoint} is a value of rail.timingPoint.1, or null. */
    private static TrainPosition train(String timingPoint, RailLink... path) {
        var id = Id.create("train" + ++trains, org.matsim.api.core.v01.population.Person.class);
        var driver = Proxy.newProxyInstance(SectionLockTest.class.getClassLoader(), new Class<?>[]{MobsimDriverAgent.class},
                (self, method, args) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    case "getId" -> id;
                    default -> null;
                });
        var info = new TrainInfo(null, 100, 40, 1, 1, 1, 0);
        var pt = timingPoint == null ? null : timetable(timingPoint);
        return (TrainPosition) Proxy.newProxyInstance(SectionLockTest.class.getClassLoader(),
                new Class<?>[]{TrainPosition.class}, (self, method, args) -> switch (method.getName()) {
                    case "getRoute" -> path[(int) args[0]];
                    case "getRouteSize" -> path.length;
                    case "getRouteIndex" -> 0;
                    case "getDriver" -> driver;
                    case "getPt" -> pt;
                    case "getTrain" -> info;
                    default -> throw new AssertionError(method);
                });
    }

    private static Object timetable(String timingPoint) {
        var departure = new TransitScheduleFactoryImpl().createDeparture(Id.create("d", Departure.class), 0);
        departure.getAttributes().putAttribute("rail.timingPoint.1", timingPoint);
        return Proxy.newProxyInstance(SectionLockTest.class.getClassLoader(), new Class<?>[]{RailsimTransitDriverAgent.class},
                (self, method, args) -> switch (method.getName()) {
                    case "getDeparture" -> departure;
                    case "getCurrentStopIndex" -> 1;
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

    /** Put tracks into one clearance zone. The names of the links must be known to the scenario. */
    private void zone(RailLink... links) {
        var network = scenario.getNetwork();
        var known = new java.util.HashMap<Id<org.matsim.api.core.v01.network.Link>, RailLink>();
        for (var one : links) for (var link : one.getResource().getLinks()) {
            known.put(link.getLinkId(), link);
            var a = NetworkUtils.createAndAddNode(network, Id.createNodeId(link.getLinkId() + "a"), new Coord(0, 0));
            var b = NetworkUtils.createAndAddNode(network, Id.createNodeId(link.getLinkId() + "b"), new Coord(1, 0));
            var copy = NetworkUtils.createAndAddLink(network, link.getLinkId(), a, b, 1, 1, 1, 1);
            copy.getAttributes().putAttribute("clearanceZones", "zone");
        }
        lock.initResources((RailResourceManager) Proxy.newProxyInstance(SectionLockTest.class.getClassLoader(),
                new Class<?>[]{RailResourceManager.class}, (self, method, args) -> switch (method.getName()) {
                    case "getLink" -> known.get(args[0]);
                    default -> throw new AssertionError(method);
                }));
    }

    private void leave(RailLink link, TrainPosition train) {
        lock.onReleaseLink(9, link, train.getDriver());
        lock.onRelease(9, link.getResource(), train.getDriver());
    }

    @Test
    public void aCrossingBelongsToOneTrainUntilItsTailHasPassed() {
        var in = track("in", 30);
        var out = track("out", 30);
        var up = track("up", 30);
        var down = track("down", 30);
        zone(in, out, up, down);
        var a = train(west, in, out, east);
        var b = train(track("south", 500), up, down, track("north", 500));
        enter(a);
        enter(b);
        assertTrue(lock.checkLink(1, in, a));
        lock.onReserve(1, in.getResource(), a);
        assertFalse(lock.checkLink(2, up, b));
        assertTrue(lock.checkLink(2, out, a));
        lock.onReserve(2, out.getResource(), a);
        leave(west, a);
        leave(in, a);
        assertFalse(lock.checkLink(3, up, b));
        leave(out, a);
        assertTrue(lock.checkLink(4, up, b));
    }

    /** The occupying train learns which track to clear, until it has cleared it. */
    @Test
    public void aWaitingTrainAsksTheOccupierToClearTheCrossing() {
        PunctualProfileHook.reset(true);
        var in = track("in", 30);
        var up = track("up", 30);
        zone(in, up);
        var a = train(west, in, east);
        var b = train(track("south", 500), up, track("north", 500));
        enter(a);
        enter(b);
        assertTrue(lock.checkLink(1, in, a));
        lock.onReserve(1, in.getResource(), a);
        assertNull(PunctualProfileHook.wanted(a.getDriver().getId()));
        assertFalse(lock.checkLink(2, up, b));
        var wanted = PunctualProfileHook.wanted(a.getDriver().getId());
        assertTrue(wanted.contains(in.getLinkId()) && wanted.contains(up.getLinkId()));
        assertNull(PunctualProfileHook.wanted(b.getDriver().getId()));
        leave(west, a);
        leave(in, a);
        assertNull(PunctualProfileHook.wanted(a.getDriver().getId()));
    }

    /** The timing point is at the switch. The train must not stop in the zone, where the other one could not pass. */
    @Test
    public void aTrainHeldAtASwitchWaitsInFrontOfTheZone() {
        var in = track("in", 30);
        var up = track("up", 30);
        zone(in, up);
        var a = train("east@100", west, in, east);
        var b = train(track("south", 500), up, track("north", 500));
        enter(a);
        enter(b);
        assertFalse(lock.checkLink(99, in, a));
        assertTrue(lock.checkLink(99, up, b));
        assertTrue(lock.checkLink(100, in, a));
    }

    /** The loop is long enough, but only if the train may stand beside the points. */
    @Test
    public void aTrainInAClearanceZoneIsNotOutOfTheWay() {
        var mouth = track("mouth", 40);
        var other = track("other", 40);
        zone(mouth, other);
        enter(train(west, mouth, track("siding", 80), east));
        assertFalse(lock.checkLink(1, reverse(east), train(reverse(east), reverse(other), reverse(west))));
    }

    @Test
    public void aTrainBetweenTheClearanceZonesIsOutOfTheWay() {
        var mouth = track("mouth", 40);
        var other = track("other", 40);
        zone(mouth, other);
        enter(train(west, mouth, track("siding", 100), east));
        assertTrue(lock.checkLink(1, reverse(east), train(reverse(east), reverse(other), reverse(west))));
    }
}
