package ch.sbb.run;

import ch.sbb.matsim.contrib.railsim.RailsimUtils;
import ch.sbb.matsim.contrib.railsim.config.RailsimConfigGroup;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.Scenario;
import org.matsim.api.core.v01.network.Link;
import org.matsim.core.config.ConfigUtils;
import org.matsim.pt.transitSchedule.api.Departure;
import org.matsim.pt.transitSchedule.api.TransitRoute;
import org.matsim.vehicles.VehicleType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Who needs which junction after whom, according to the timetable.
 * <p>
 * Every train is first driven alone on paper, on time and with its margin spread evenly over each leg. That
 * gives the second at which it needs each clearance zone ({@link FoulingPoints}) and the second at which it has
 * left it. Where the first train would still be in the zone when the next one needs it, the first gets a
 * deadline. {@link PunctualSpeedProfile} then clears the zone in time and spends the margin behind it.
 * Where a train asks for a zone so early that it would delay the one due there before it, it has to wait
 * ({@link #waitsFor}). Nothing here gives a train more track or lets it leave or arrive early.
 */
final class JunctionPlan {
    private static final Logger log = LogManager.getLogger(JunctionPlan.class);
    /** A train is not told to hurry for one that comes much later than planned here. Bounds the search only. */
    private static final double LONGEST_OVERLAP = 600;
    /** The next train asks for the zone this many metres before it would have to brake for it. */
    private static final double SIGHT = 20;

    /** Leave the zone that ends with this link of the route before that second. */
    record Goal(int lastLink, double deadline) {}

    /** {@code spare}: the time by which the train can leave late for this leg and still arrive on time. */
    private record Use(String zone, int train, int leg, int firstLink, int lastLink, double needed, double left, double spare) {}

    /**
     * This departure is due first in a zone, at that second. The zone begins with this link of its route. If it is
     * {@code ahead}, it also comes first at a later junction, so the other one cannot slip in before it.
     */
    record Turn(Id<Departure> departure, int firstLink, double needed, boolean ahead) {}

    /** One passage of a train through a zone, and who goes first there. */
    private record Entry(Use use, List<Turn> before) {}

    /** Under this name the scenario holds the plan for the dispatcher. */
    static final String ELEMENT = "junctionPlan";
    /** Trains this close to each other can swap if that costs less delay. */
    private static final double SWAP = 60;
    /** Nobody waits for a train that has not come this many seconds after its time ... */
    private static final double PATIENCE = 30;
    /** ... or up to this many more, if that takes no more than a fifth of the time the waiting train can lose. */
    private static final double MORE_PATIENCE = 90;
    /** A train does not slip in before another one that has to be ahead of it and comes within this many seconds. */
    private static final double AHEAD = 120;

    private final Map<Id<Departure>, Map<String, List<Entry>>> entries = new HashMap<>();

    /** The path of a train as links and as the tracks they belong to, and its zones in the order of the path. */
    private record Journey(List<Link> links, String[] tracks, List<Use> uses) {
        /** When it needs the first zone that touches this part of its path. */
        double enters(int from, int to) {
            for (Use use : uses) if (use.lastLink >= from - 1 && use.firstLink <= to + 1) return use.needed;
            return Double.POSITIVE_INFINITY;
        }
    }

    /** The departures this one has to let into the zone first. It asks for this link of its route. */
    List<Turn> waitsFor(Id<Departure> departure, String zone, int link, double time) {
        var turns = new ArrayList<Turn>(1);
        for (Entry entry : entries.getOrDefault(departure, Map.of()).getOrDefault(zone, List.of())) {
            Use use = entry.use;
            if (link < use.firstLink || link > use.lastLink) continue;
            // A fast train asks for the zone long before it gets there.
            double leaves = Math.max(time + use.left - use.needed, use.left);
            double patience = PATIENCE + Math.clamp(use.spare / 5, 0, MORE_PATIENCE);
            for (Turn turn : entry.before)
                if (time < turn.needed + patience && (turn.ahead ? time > turn.needed - AHEAD : leaves > turn.needed)) turns.add(turn);
        }
        return turns;
    }

    private final Map<Id<Departure>, Map<Integer, List<Goal>>> goals = new HashMap<>();

    private JunctionPlan() {}

    static JunctionPlan none() {
        return new JunctionPlan();
    }

    /** The goals of the leg that ends at this stop, or none. */
    List<Goal> goals(Departure departure, int stop) {
        return goals.getOrDefault(departure.getId(), Map.of()).getOrDefault(stop, List.of());
    }

    static JunctionPlan of(Scenario scenario) {
        var plan = new JunctionPlan();
        var config = ConfigUtils.addOrGetModule(scenario.getConfig(), RailsimConfigGroup.class);
        var uses = new HashMap<String, List<Use>>();
        var departures = new ArrayList<Departure>();
        var journeys = new ArrayList<Journey>();
        for (var line : scenario.getTransitSchedule().getTransitLines().values()) {
            for (var route : line.getRoutes().values()) {
                String[] tracks = null;
                for (var departure : route.getDepartures().values()) {
                    var type = scenario.getTransitVehicles().getVehicles().get(departure.getVehicleId()).getType();
                    departures.add(departure);
                    var run = new Run(scenario, route, departure, type, config, departures.size() - 1);
                    run.record(uses);
                    if (tracks == null) tracks = run.path.stream().map(JunctionPlan::track).toArray(String[]::new);
                    journeys.add(new Journey(run.path, tracks, new ArrayList<>()));
                }
            }
        }
        uses.values().forEach(list -> list.forEach(use -> journeys.get(use.train).uses.add(use)));
        journeys.forEach(journey -> journey.uses.sort(Comparator.comparingInt(Use::lastLink)));
        int count = 0;
        for (var list : uses.values()) {
            list.sort(Comparator.comparingDouble(Use::needed));
            double[] deadline = new double[list.size()];
            Arrays.fill(deadline, Double.POSITIVE_INFINITY);
            for (int i = 0; i < list.size(); i++) {
                Use one = list.get(i);
                for (int j = i + 1; j < list.size() && list.get(j).needed < one.needed + LONGEST_OVERLAP; j++) {
                    Use other = list.get(j);
                    if (other.train == one.train) continue;
                    // On a single track the one that is first at its end goes first at all junctions of this track.
                    int opposing = opposing(one, other, journeys);
                    boolean swap = opposing == 0 ? yields(one, other, journeys) : opposing > 0;
                    if (swap) {
                        plan.addTurn(other, one, departures, opposing == 0 && overtaken(one, other, journeys));
                        if (opposing > 0) deadline[j] = Math.min(deadline[j], one.needed);
                    } else {
                        plan.addTurn(one, other, departures, false);
                        deadline[i] = Math.min(deadline[i], other.needed);
                    }
                }
            }
            for (int i = 0; i < deadline.length; i++) {
                Use one = list.get(i);
                if (deadline[i] >= one.left || one.left - deadline[i] > LONGEST_OVERLAP) continue;
                plan.goals.computeIfAbsent(departures.get(one.train).getId(), id -> new HashMap<>())
                        .computeIfAbsent(one.leg, leg -> new ArrayList<>()).add(new Goal(one.lastLink, deadline[i]));
                count++;
            }
        }
        log.info("junction plan: {} deadlines for {} trains at {} zones", count, plan.goals.size(), uses.size());
        return plan;
    }

    /** The first train goes first in this zone; the next one has to wait for it. */
    private void addTurn(Use first, Use next, List<Departure> departures, boolean ahead) {
        var passages = entries.computeIfAbsent(departures.get(next.train).getId(), id -> new HashMap<>())
                .computeIfAbsent(next.zone, zone -> new ArrayList<>(1));
        if (passages.isEmpty() || passages.getLast().use != next) passages.add(new Entry(next, new ArrayList<>(2)));
        passages.getLast().before.add(new Turn(departures.get(first.train).getId(), first.firstLink, first.needed, ahead));
    }

    private static String track(Link link) {
        String id = RailsimUtils.getResourceId(link);
        return id == null ? link.getId().toString() : id;
    }

    /**
     * Do these trains meet on a single track beside this zone? Then 1 if the second one is first on this track,
     * -1 if the first one is, and 0 if they do not meet there.
     */
    private static int opposing(Use first, Use next, List<Journey> journeys) {
        Journey a = journeys.get(first.train), b = journeys.get(next.train);
        for (int i = Math.max(0, first.firstLink - 1); i <= Math.min(a.tracks.length - 1, first.lastLink + 1); i++) {
            for (int j = Math.max(0, next.firstLink - 1); j <= Math.min(b.tracks.length - 1, next.lastLink + 1); j++) {
                if (!a.tracks[i].equals(b.tracks[j]) || a.links.get(i).equals(b.links.get(j))) continue;
                int from = i, to = i, start = j, end = j;
                while (from > 0 && end < b.tracks.length - 1 && a.tracks[from - 1].equals(b.tracks[end + 1])) {
                    from--;
                    end++;
                }
                while (to < a.tracks.length - 1 && start > 0 && a.tracks[to + 1].equals(b.tracks[start - 1])) {
                    to++;
                    start--;
                }
                return b.enters(start, end) < a.enters(from, to) ? 1 : -1;
            }
        }
        return 0;
    }

    /** The train due first should let the next one go before it. */
    private static boolean yields(Use first, Use next, List<Journey> journeys) {
        if (overtaken(first, next, journeys)) return true;
        if (next.needed - first.needed > SWAP) return false;
        double keep = Math.max(0, first.left - next.needed - next.spare);
        double swap = Math.max(0, next.left - first.needed - first.spare);
        return swap < keep;
    }

    /**
     * Before the first train stops again and could let the second one pass, there is a junction where the second
     * one is due first. Then the first one must not rush in front of it here.
     */
    private static boolean overtaken(Use first, Use next, List<Journey> journeys) {
        var ahead = new HashMap<String, Double>();
        for (Use use : journeys.get(next.train).uses) if (use.lastLink > next.lastLink) ahead.putIfAbsent(use.zone, use.needed);
        for (Use use : journeys.get(first.train).uses) {
            if (use.lastLink <= first.lastLink || use.leg != first.leg) continue;
            Double due = ahead.get(use.zone);
            if (due != null && due < use.needed) return true;
        }
        return false;
    }

    /** One train alone on its route. */
    private static final class Run {
        final TransitRoute route;
        final Departure departure;
        final int train;
        final double length, vmax, a, d;
        final List<Link> path = new ArrayList<>();
        final double[] ends;
        final int[] stops;

        Run(Scenario scenario, TransitRoute route, Departure departure, VehicleType type, RailsimConfigGroup config, int train) {
            this.route = route;
            this.departure = departure;
            this.train = train;
            length = type.getLength();
            vmax = type.getMaximumVelocity();
            a = RailsimUtils.getTrainAcceleration(type, config);
            d = RailsimUtils.getTrainDeceleration(type, config);
            var links = scenario.getNetwork().getLinks();
            var ids = new ArrayList<Id<Link>>();
            ids.add(route.getRoute().getStartLinkId());
            ids.addAll(route.getRoute().getLinkIds());
            ids.add(route.getRoute().getEndLinkId());
            ids.forEach(id -> path.add(links.get(id)));
            ends = new double[path.size()];
            double x = 0;
            for (int i = 0; i < ends.length; i++) ends[i] = x += path.get(i).getLength();
            stops = new int[route.getStops().size()];
            for (int k = 0, i = 0; k < stops.length; k++, i++) {
                while (!ids.get(i).equals(route.getStops().get(k).getStopFacility().getLinkId())) i++;
                stops[k] = i;
            }
        }

        void record(Map<String, List<Use>> uses) {
            var open = new HashMap<String, double[]>(); // zone -> needed, index of its last and first link
            for (int leg = 1; leg < stops.length; leg++) {
                int first = stops[leg - 1], last = stops[leg];
                double begin = ends[first];
                double leaves = departure.getDepartureTime() + route.getStops().get(leg - 1).getDepartureOffset().orElse(0);
                double arrives = departure.getDepartureTime() + route.getStops().get(leg).getArrivalOffset().orElse(0);
                double stop = ends[last] - begin;
                if (stop < 1) continue;
                var limits = limits(first, last, leg);
                double available = arrives - leaves - PunctualSpeedProfile.DEFAULT_AIM;
                double cruise = cruise(limits, available);
                double spare = available - limits.time(0, 0, vmax, a, d);

                // Zones that are still under the train from the leg before are left on this one.
                var points = new ArrayList<Double>();
                var found = new ArrayList<Runnable>();
                double[][] times = new double[1][];
                var holds = holds(leg);
                for (Hold hold : holds) points.add(hold.link <= first ? 0 : ends[hold.link - 1] - begin);
                for (var entry : List.copyOf(open.entrySet())) {
                    int piece = (int) entry.getValue()[1];
                    if (zones(piece + 1).contains(entry.getKey())) continue;
                    leave(entry.getKey(), open, piece, leg, begin, stop, leaves, last, points, found, times, uses, spare);
                }
                for (int i = leg == 1 ? first : first + 1; i <= last; i++) {
                    for (String zone : zones(i)) {
                        double[] known = open.get(zone);
                        if (known != null && known[1] >= i - 1) {
                            known[1] = i;
                        } else {
                            double entry = i == first ? 0 : ends[i - 1] - begin;
                            double speed = Math.min(Math.min(vmax, cruise), limits.limitAt(Math.max(0, entry - 1e-3)));
                            double asks = entry - speed * speed / (2 * d) - SIGHT;
                            double[] use = {leaves, i, i};
                            open.put(zone, use);
                            double held = 0;
                            for (Hold hold : holds) if (hold.link <= i) held = Math.max(held, hold.until);
                            double earliest = held;
                            if (asks > 0) {
                                int at = points.size();
                                points.add(asks);
                                found.add(() -> use[0] = Math.max(earliest, times[0][at]));
                            } else use[0] = Math.max(held, leaves);
                        }
                        if (i == last || !zones(i + 1).contains(zone))
                            leave(zone, open, i, leg, begin, stop, leaves, last, points, found, times, uses, spare);
                    }
                }
                double[] at = points.stream().mapToDouble(Double::doubleValue).toArray();
                times[0] = limits.times(0, 0, cruise, a, d, at);
                for (int i = 0; i < at.length; i++) times[0][i] += leaves;
                wait(holds, times[0], arrives - PunctualSpeedProfile.DEFAULT_AIM);
                found.forEach(Runnable::run);
            }
        }

        /** Record the use of a zone once the tail has left it. If the train stops before that, the next leg decides. */
        private void leave(String zone, Map<String, double[]> open, int piece, int leg, double begin, double stop, double leaves,
                           int last, List<Double> points, List<Runnable> found, double[][] times, Map<String, List<Use>> uses, double spare) {
            double clear = ends[piece] + length - begin;
            // At the end of its run a train leaves the network.
            if (clear > stop && leg < stops.length - 1) return;
            double[] use = open.remove(zone);
            int at = points.size();
            points.add(Math.max(0, Math.min(clear, stop)));
            found.add(() -> uses.computeIfAbsent(zone, z -> new ArrayList<>())
                    .add(new Use(zone, train, leg, (int) use[2], piece, use[0], times[0][at], spare)));
        }

        private Set<String> zones(int i) {
            return i < path.size() ? FoulingPoints.zones(path.get(i)) : Set.of();
        }

        /** A timing point keeps the train out of this link of its route until that second. */
        private record Hold(int link, double until) {}

        private List<Hold> holds(int leg) {
            Object value = departure.getAttributes().getAttribute("rail.timingPoint." + leg);
            if (value == null) return List.of();
            var holds = new ArrayList<Hold>();
            for (String point : value.toString().split(";")) {
                int at = point.indexOf('@');
                for (int i = stops[leg - 1]; i <= stops[leg]; i++)
                    if (path.get(i).getId().toString().equals(point.substring(0, at)))
                        holds.add(new Hold(i, Double.parseDouble(point.substring(at + 1))));
            }
            holds.sort(Comparator.comparingInt(Hold::link));
            return holds;
        }

        /**
         * A train that waits at a timing point is late for everything behind it and makes up for that on the way to
         * its stop. The first of these times are those at which it would pass the timing points.
         */
        private static void wait(List<Hold> holds, double[] times, double arrives) {
            for (int h = 0; h < holds.size(); h++) {
                double from = times[h], until = holds.get(h).until;
                if (until <= from) continue;
                double pace = until < arrives ? (arrives - until) / (arrives - from) : 1;
                for (int i = h; i < times.length; i++) if (times[i] >= from) times[i] = until + (times[i] - from) * pace;
            }
        }

        private SpeedLimits limits(int first, int last, int leg) {
            int from = first;
            while (from > 0 && ends[first] - ends[from] < length) from--;
            double[] end = new double[last - from + 1], speed = new double[end.length], slowest = new double[end.length];
            double pace = PunctualSpeedProfile.pacingDistance(departure, leg);
            for (int i = from; i <= last; i++) {
                end[i - from] = ends[i] - ends[first];
                speed[i - from] = Math.min(vmax, path.get(i).getFreespeed());
                if (i > first && ends[last] - ends[i] > pace) slowest[i - from] = Double.POSITIVE_INFINITY;
            }
            return new SpeedLimits(end, speed, length, d, slowest, -length);
        }

        private double cruise(SpeedLimits limits, double available) {
            if (limits.time(0, 0, vmax, a, d) >= available) return vmax;
            double low = 0, high = vmax;
            for (int i = 0; i < 18; i++) {
                double middle = (low + high) / 2;
                if (limits.time(0, 0, middle, a, d) > available) low = middle;
                else high = middle;
            }
            return high;
        }
    }
}
