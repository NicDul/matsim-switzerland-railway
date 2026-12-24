package ch.sbb.matsim.contrib.railsim.qsimengine.resources;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import ch.sbb.matsim.contrib.railsim.qsimengine.TrainInfo;
import ch.sbb.matsim.contrib.railsim.qsimengine.TrainPosition;
import ch.sbb.run.SectionLockDeadlockAvoidance;
import org.junit.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.Scenario;
import org.matsim.api.core.v01.network.Link;
import org.matsim.core.config.ConfigUtils;
import org.matsim.core.mobsim.framework.MobsimDriverAgent;
import org.matsim.core.network.NetworkUtils;
import org.matsim.core.scenario.ScenarioUtils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Random railways with random trains that ask for track in random order. Whatever the dispatcher grants, every
 * train must reach the end of its route, and nobody may share a track or a clearance zone.
 */
public class SectionLockFuzzTest {
    private static final double LENGTH = 100;

    private final Random random;
    private final Scenario scenario = ScenarioUtils.createScenario(ConfigUtils.createConfig());
    private final SectionLockDeadlockAvoidance lock = new SectionLockDeadlockAvoidance(scenario);
    private final Map<Id<Link>, RailLink> links = new HashMap<>();
    private final Map<String, RailLink> tracks = new HashMap<>();
    private final Map<RailResource, Train> holders = new HashMap<>();
    private final Map<RailResource, String> zones = new HashMap<>();

    public SectionLockFuzzTest() {
        this(0);
    }

    private SectionLockFuzzTest(long seed) {
        random = new Random(seed);
    }

    /** One train. {@code front} is the last link it holds, {@code tail} the first. */
    private final class Train {
        final RailLink[] path;
        final MobsimDriverAgent driver;
        final TrainPosition position;
        int front = -1, tail = 0, turned = 0;

        Train(int number, List<RailLink> route) {
            path = route.toArray(RailLink[]::new);
            var id = Id.create("train" + number, org.matsim.api.core.v01.population.Person.class);
            driver = (MobsimDriverAgent) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{MobsimDriverAgent.class},
                    (self, method, args) -> switch (method.getName()) {
                        case "hashCode" -> System.identityHashCode(self);
                        case "equals" -> self == args[0];
                        case "getId" -> id;
                        default -> null;
                    });
            var info = new TrainInfo(null, LENGTH, 40, 1, 1, 1, 0);
            position = (TrainPosition) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{TrainPosition.class},
                    (self, method, args) -> switch (method.getName()) {
                        case "getRoute" -> path[(int) args[0]];
                        case "getRouteSize" -> path.length;
                        case "getRouteIndex" -> front + 1;
                        case "getDriver" -> driver;
                        case "getPt" -> null;
                        case "getTrain" -> info;
                        default -> throw new AssertionError(method);
                    });
        }

        boolean done() {
            return front == path.length - 1;
        }

        boolean advance() {
            var next = path[front + 1];
            var resource = next.getResource();
            var holder = holders.get(resource);
            if (holder != null && holder != this || !lock.checkLink(0, next, position)) return false;
            String zone = zones.get(resource);
            if (zone != null) holders.forEach((other, train) ->
                    assertTrue("two trains in one zone", train == this || !zone.equals(zones.get(other))));
            lock.onReserve(0, resource, position);
            holders.put(resource, this);
            front++;
            if (front > 0 && path[front].getResource() == path[front - 1].getResource()) turned = front;
            if (done()) while (tail < path.length) release();
            else if (turned <= tail || front > turned) {
                // After turning round the train stands on both platform links in the new direction.
                while (tail < turned) release();
                double behind = 0;
                int last = front;
                while (last > tail && (behind += path[last].getLength()) < LENGTH) last--;
                while (tail < last) release();
            }
            return true;
        }

        private void release() {
            var link = path[tail++];
            lock.onReleaseLink(0, link, driver);
            for (int i = tail; i <= front; i++) if (path[i].getResource() == link.getResource()) return;
            lock.onRelease(0, link.getResource(), driver);
            holders.remove(link.getResource());
        }
    }

    private RailLink track(String id, double length, String zone, boolean forward) {
        var out = tracks.computeIfAbsent(id, name -> {
            var net = scenario.getNetwork();
            var a = NetworkUtils.createAndAddNode(net, Id.createNodeId(name + "a"), new Coord(0, 0));
            var b = NetworkUtils.createAndAddNode(net, Id.createNodeId(name + "b"), new Coord(length, 0));
            var link = NetworkUtils.createAndAddLink(net, Id.createLinkId(name), a, b, length, 10, 1, 1);
            var back = NetworkUtils.createAndAddLink(net, Id.createLinkId(name + "-back"), b, a, length, 10, 1, 1);
            if (zone != null) for (var one : List.of(link, back)) one.getAttributes().putAttribute("clearanceZones", zone);
            var pair = List.of(new RailLink(link, back), new RailLink(back, link));
            var resource = new FixedBlockResource(Id.create(name, RailResource.class), pair);
            pair.forEach(one -> {
                one.setResource(resource);
                links.put(one.getLinkId(), one);
            });
            if (zone != null) zones.put(resource, zone);
            return pair.getFirst();
        });
        return forward ? out : out.getResource().getLinks().getLast();
    }

    /** Stations in a row, each with parallel tracks, joined by one or two tracks. */
    private void run() {
        int stations = 3 + random.nextInt(4);
        int[] platforms = random.ints(stations, 1, 4).toArray();
        int[] lines = random.ints(stations, 1, 3).toArray();
        int[] pieces = random.ints(stations, 1, 4).toArray();
        var trains = new ArrayList<Train>();
        int count = 2 + random.nextInt(9);
        for (int n = 0; n < count; n++) {
            var route = new ArrayList<RailLink>();
            int at = random.nextInt(stations), turns = random.nextInt(4) == 0 ? 1 : 0;
            boolean east = at == 0 || at < stations - 1 && random.nextBoolean();
            int platform = random.nextInt(platforms[at]);
            platform(route, at, platform, east);
            for (int legs = 1 + random.nextInt(stations); legs > 0; legs--) {
                if (at == (east ? stations - 1 : 0)) {
                    if (turns-- <= 0) break;
                    east = !east;
                    platform(route, at, platform, east);
                }
                int section = east ? at : at - 1;
                int line = lines[section] == 1 ? 0 : random.nextInt(8) == 0 ? random.nextInt(2) : east ? 0 : 1;
                route.add(track("mouth" + at + (east ? "e" : "w") + platform + line, 30, "zone" + at + (east ? "e" : "w"), east));
                for (int i = 0; i < pieces[section]; i++)
                    route.add(track("line" + section + "/" + line + "/" + (east ? i : pieces[section] - 1 - i), 60 + 25 * pieces[section], null, east));
                at += east ? 1 : -1;
                platform = random.nextInt(platforms[at]);
                route.add(track("mouth" + at + (east ? "w" : "e") + platform + line, 30, "zone" + at + (east ? "w" : "e"), east));
                platform(route, at, platform, east);
            }
            trains.add(new Train(n, route));
        }
        lock.initResources((RailResourceManager) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{RailResourceManager.class}, (self, method, args) -> switch (method.getName()) {
                    case "getLink" -> links.get(args[0]);
                    default -> throw new AssertionError(method);
                }));
        var active = new ArrayList<>(trains);
        while (!active.isEmpty()) {
            Collections.shuffle(active, random);
            int moved = 0;
            for (var train : active)
                for (int steps = 1 + random.nextInt(5); steps > 0 && !train.done() && train.advance(); steps--) moved++;
            active.removeIf(Train::done);
            assertTrue(active.size() + " trains are stuck", moved > 0 || active.isEmpty());
        }
        assertEquals(0, holders.size());
    }

    private void platform(List<RailLink> route, int station, int platform, boolean east) {
        // Short ones do not hold a train that has to keep clear of the points.
        double half = station % 3 == 2 ? 45 : 60;
        for (int i = 0; i < 2; i++) route.add(track("platform" + station + "/" + platform + "/" + (east ? i : 1 - i), half, null, east));
    }

    @Test
    public void everyTrainArrives() {
        for (long seed = 0; seed < 4000; seed++) {
            try {
                new SectionLockFuzzTest(seed).run();
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError("seed " + seed, e);
            }
        }
    }
}
