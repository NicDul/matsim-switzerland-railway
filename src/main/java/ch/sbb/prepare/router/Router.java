package ch.sbb.prepare.router;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Keep the cheapest way of reaching each possible platform. A single search from
 * all those platforms finds the choices at the next stop. Costs include the trip
 * so far exactly once. A change of direction is possible only at a booked stop.
 */
final class Router {
    record Choice(int link, double penalty) {}
    record Plan(int[] links, int[] stops, double cost) {}

    private record Arrival(Arrival previous, int[] leg, double cost) {
        int link() { return leg[leg.length - 1]; }

        Plan plan(int count) {
            int size = 0;
            for (Arrival a = this; a != null; a = a.previous) size += a.leg.length;
            int[] links = new int[size], stops = new int[count];
            for (Arrival a = this; a != null; a = a.previous) {
                stops[--count] = size - 1;
                size -= a.leg.length;
                System.arraycopy(a.leg, 0, links, size, a.leg.length);
            }
            return new Plan(links, stops, cost);
        }
    }

    // Waiting for an oncoming train costs far more than running on the other track. Charge
    // for the time on the shared track, so that meeting beside each other is always cheaper.
    private static final double ONCOMING = 10;
    // Passing a track where another train stands at its stop: running into it costs as much as
    // meeting it head on, so a train that does not stop there takes a free track if it has one.
    private static final double STANDING = 10;
    // A stopping track that is still occupied, in seconds.
    private static final double OCCUPIED = 300;
    /** Seconds charged for entering a passing place on the side normally left to the other direction. */
    static final double USUAL_SIDE = 120;
    // Size in metres of the squares that describe the line already chosen.
    private static final double TILE = 100;

    private record Visit(int link, double estimate, double elapsed) {}

    private final Net net;
    private final PassingTracks.Use[] passing;
    private final byte[] service;
    private final PriorityQueue<Visit> queue = new PriorityQueue<>(Comparator.comparingDouble(Visit::estimate));
    private final int[] seen, settled, previous, target;
    private final double[] cost;
    private int search;
    private int gauge;
    private boolean mappedService;
    private double speed;
    private double minX, maxX, minY, maxY;
    private Timetable timetable;
    private double legStart, pace;
    private BitSet openBothWays;
    private boolean[] missesMeeting;
    private double convention = 1;
    private final int[] tile;
    private final IntOpenHashSet corridor = new IntOpenHashSet();

    Router(Net net, PassingTracks.Use[] passing) {
        this.net = net;
        this.passing = passing;
        service = new byte[net.nWays];
        // Reuse space between legs. A search number avoids clearing a million entries per stop.
        seen = new int[net.nLinks];
        settled = new int[net.nLinks];
        previous = new int[net.nLinks];
        target = new int[net.nLinks];
        cost = new double[net.nLinks];
        tile = new int[net.nNodes];
        for (int i = 0; i < tile.length; i++) tile[i] = tile(net.nx[i], net.ny[i]);
    }

    private static int tile(double x, double y) {
        return (int) Math.floor(x / TILE) << 15 | (int) Math.floor(y / TILE) & 0x7fff;
    }

    /**
     * The path found without other trains, those trains, and when this one runs: its
     * departures, its calls relative to them, and the fastest run between calls on that path.
     */
    record Timetable(int[] path, BookedTraffic others, double[] departures, double[] arrive, double[] depart,
                     double[] fastest, double length) {}

    void train(int gauge, double maxSpeed, List<Integer> directions) {
        mappedService = !directions.isEmpty();
        timetable = null;
        openBothWays = null;
        this.gauge = gauge;
        speed = maxSpeed;
        java.util.Arrays.fill(service, (byte) 0);
        for (int item : directions) service[item >>> 1] |= (byte) (1 << (item & 1));
    }

    /** Choose tracks again, now that the paths and times of the other trains are known. */
    Plan solve(List<List<Choice>> stops, boolean[] preferTime, Timetable timetable) {
        this.timetable = timetable;
        // Another track of the same line, not another line.
        corridor.clear();
        for (int link : timetable.path) {
            int a = net.lFrom[link], b = net.lTo[link];
            int parts = 1 + (int) (net.lLen[link] / TILE);
            for (int i = 0; i <= parts; i++) {
                double x = net.nx[a] + (net.nx[b] - net.nx[a]) * i / parts, y = net.ny[a] + (net.ny[b] - net.ny[a]) * i / parts;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dy = -1; dy <= 1; dy++) corridor.add(tile(x + dx * TILE, y + dy * TILE));
                }
            }
        }
        return solve(stops, preferTime);
    }

    /**
     * As above, but a train may use a track against its usual direction where there is proof
     * that it can: main signals facing both ways, or a published platform that names the track
     * when its direction was only guessed from the track beside it.
     */
    Plan solveEitherSide(List<List<Choice>> stops, boolean[] preferTime, Timetable timetable, BitSet published) {
        openBothWays = published;
        try {
            return solve(stops, preferTime, timetable);
        } finally {
            openBothWays = null;
        }
    }

    /**
     * As above, for a plan that still meets other trains on one track. Which side of a passing
     * place a service takes is a convention, chosen once for all its departures. Charging it to
     * each of them means that a service with many departures never gives way for the few that
     * meet a train. So charge it once where the plan has a conflict, and in full elsewhere.
     */
    Plan solveMeetings(List<List<Choice>> stops, boolean[] preferTime, Timetable timetable, double[] conflicts) {
        missesMeeting = new boolean[conflicts.length];
        for (int i = 1; i < conflicts.length; i++) {
            // The side a train leaves a station on was chosen when it arrived, one leg earlier.
            missesMeeting[i] = conflicts[i] > 0 || i + 1 < conflicts.length && conflicts[i + 1] > 0;
        }
        try {
            return solve(stops, preferTime, timetable);
        } finally {
            missesMeeting = null;
            convention = 1;
        }
    }

    /**
     * What the search charges for trains in the way, oncoming ones and occupied stopping places,
     * for each stop together with the way to it.
     */
    double[] conflicts(Plan plan, Timetable timetable) {
        this.timetable = timetable;
        double[] cost = new double[plan.stops.length];
        cost[0] = OCCUPIED * occupied(plan.links[plan.stops[0]], 0);
        for (int i = 1; i < plan.stops.length; i++) {
            startLeg(i);
            double elapsed = 0;
            for (int k = plan.stops[i - 1] + 1; k <= plan.stops[i]; k++) {
                double time = time(plan.links[k]);
                cost[i] += ONCOMING * oncoming(plan.links[k], elapsed) * time;
                if (k < plan.stops[i]) cost[i] += STANDING * standing(plan.links[k], elapsed) * time;
                elapsed += time;
            }
            cost[i] += OCCUPIED * occupied(plan.links[plan.stops[i]], i);
        }
        return cost;
    }

    /** The same charge for each departure by itself. */
    double[] conflictsByDeparture(Plan plan, Timetable t) {
        return java.util.Arrays.stream(t.departures).map(departure -> java.util.Arrays.stream(conflicts(plan,
                new Timetable(t.path, t.others, new double[]{departure}, t.arrive, t.depart, t.fastest, t.length))).sum()).toArray();
    }

    /** Another train is due at this stopping place while the service stands there. */
    boolean occupied(int link, int stop, Timetable timetable) {
        this.timetable = timetable;
        return occupied(link, stop) > 0;
    }

    private void startLeg(int stop) {
        legStart = timetable.depart[stop - 1];
        pace = (timetable.arrive[stop] - legStart) / timetable.fastest[stop];
        convention = missesMeeting != null && missesMeeting[stop] ? 1.0 / timetable.departures.length : 1;
    }

    Plan solve(List<List<Choice>> stops, boolean[] preferTime) {
        var arrivals = new ArrayList<Arrival>();
        for (Choice c : stops.getFirst()) {
            arrivals.add(new Arrival(null, new int[]{c.link}, linkCost(c.link) + platformCost(c) + OCCUPIED * occupied(c.link, 0)));
        }
        for (int i = 1; i < stops.size(); i++) {
            if (timetable != null) startLeg(i);
            arrivals = next(arrivals, stops.get(i), i > 1, preferTime[i - 1], i);
            if (arrivals.isEmpty()) throw new IllegalStateException("No legal path to stop " + i);
        }
        return arrivals.stream().min(Comparator.comparingDouble(Arrival::cost)).orElseThrow().plan(stops.size());
    }

    private ArrayList<Arrival> next(List<Arrival> starts, List<Choice> ends, boolean reverse, boolean preferTime, int stop) {
        search++;
        queue.clear();
        minX = minY = Double.POSITIVE_INFINITY;
        maxX = maxY = Double.NEGATIVE_INFINITY;
        for (Choice end : ends) {
            target[end.link] = search;
            int node = net.lFrom[end.link];
            minX = Math.min(minX, net.nx[node]);
            maxX = Math.max(maxX, net.nx[node]);
            minY = Math.min(minY, net.ny[node]);
            maxY = Math.max(maxY, net.ny[node]);
        }
        for (int i = 0; i < starts.size(); i++) {
            Arrival a = starts.get(i);
            int link = a.link();
            // A negative predecessor encodes the platform we started from.
            visit(link, ~i, a.cost, 0);
            int back = net.rev[link];
            if (reverse && back >= 0 && net.supports(back, gauge)) {
                boolean betweenSwitches = net.isJunction[net.lFrom[link]] && net.isJunction[net.lTo[link]];
                visit(back, ~i, a.cost + (betweenSwitches ? 600 : 300) + linkCost(back), 0);
            }
        }

        int remaining = ends.size();
        double limit = Double.POSITIVE_INFINITY;
        while (!queue.isEmpty()) {
            Visit v = queue.remove();
            int link = v.link;
            if (settled[link] == search) continue;
            // Limit detours by running time on THIS leg. The queue is ordered by
            // whole-trip cost, so another approach may still be physically close.
            double remainingTime = v.estimate - cost[link];
            if (v.elapsed + remainingTime > limit) continue;
            settled[link] = search;
            if (target[link] == search) {
                if (--remaining == 0) break;
                // A distant way round to the back of a buffer is not a second platform.
                limit = Math.min(limit, 2 * v.elapsed + 300);
            }
            int from = net.lFrom[link], node = net.lTo[link];
            for (int k = net.outStart[node]; k < net.outStart[node + 1]; k++) {
                int out = net.outLinks[k], to = net.lTo[out];
                if (from == to || !net.inGraph[out] || !net.supports(out, gauge) || !net.legal(node, from, to)) continue;
                if (timetable != null && !corridor.contains(tile[to])) continue;
                int way = net.lWay[out];
                double weight = linkCost(out) + entryCost(link, out);
                // When the normal path misses its slot, use direction as a tie breaker.
                if (preferTime) weight = 0.97 * time(out) + 0.03 * weight;
                weight += ONCOMING * oncoming(out, v.elapsed) * time(out);
                if (target[out] != search) weight += STANDING * standing(out, v.elapsed) * time(out);
                visit(out, link, cost[link] + weight, v.elapsed + time(out));
            }
        }
        var results = new ArrayList<Arrival>();
        for (Choice end : ends) {
            if (settled[end.link] != search) continue;
            int start = end.link, length = 0;
            while (previous[start] >= 0) {
                length++;
                start = previous[start];
            }
            Arrival source = starts.get(~previous[start]);
            if (start != source.link()) length++; // include the return side of the platform
            if (length == 0) continue;
            int[] leg = new int[length];
            for (int link = end.link; length > 0; link = previous[link]) leg[--length] = link;
            results.add(new Arrival(source, leg, cost[end.link] + platformCost(end) + OCCUPIED * occupied(end.link, stop)));
        }
        return results;
    }

    private void visit(int link, int from, double seconds, double elapsed) {
        if (seen[link] == search && cost[link] <= seconds) return;
        seen[link] = search;
        cost[link] = seconds;
        previous[link] = from;
        // Lower bound to the box containing all candidate platforms (A* search).
        int node = net.lTo[link];
        double dx = Math.max(0, Math.max(minX - net.nx[node], net.nx[node] - maxX));
        double dy = Math.max(0, Math.max(minY - net.ny[node], net.ny[node] - maxY));
        double lowerBound = target[link] == search ? 0 : Math.sqrt(dx * dx + dy * dy) / speed;
        queue.add(new Visit(link, seconds + lowerBound, elapsed));
    }

    double time(int link) {
        return net.time(link, speed);
    }

    /** Share of this service's departures due on a track while a train comes the other way. */
    private double oncoming(int link, double elapsed) {
        if (timetable == null || net.rev[link] < 0) return 0;
        double enter = legStart + pace * elapsed;
        double leave = enter + pace * time(link) + timetable.length / Math.min(speed, net.lRouteSpeed[link]);
        int count = 0;
        for (double departure : timetable.departures) {
            if (timetable.others.uses(net.rev[link], departure + enter, departure + leave)) count++;
        }
        return (double) count / timetable.departures.length;
    }

    /** Share of this service's departures that pass a train standing on the track. */
    private double standing(int link, double elapsed) {
        if (timetable == null) return 0;
        double enter = legStart + pace * elapsed;
        double leave = enter + pace * time(link) + timetable.length / Math.min(speed, net.lRouteSpeed[link]);
        int count = 0;
        for (double departure : timetable.departures) {
            if (timetable.others.stands(link, departure + enter, departure + leave)) count++;
        }
        return (double) count / timetable.departures.length;
    }

    /** Share of departures that find another train, in either direction, at this stopping place. */
    /** A train coming the other way is due on this stop track while this one stands there: they cross. */
    boolean crossed(int link, int stop, Timetable timetable) {
        if (net.rev[link] < 0) return false;
        for (double departure : timetable.departures) {
            double from = departure + timetable.arrive[stop], to = departure + timetable.depart[stop];
            if (timetable.others.uses(net.rev[link], from, to)) return true;
        }
        return false;
    }

    private double occupied(int link, int stop) {
        if (timetable == null) return 0;
        int count = 0;
        for (double departure : timetable.departures) {
            double from = departure + timetable.arrive[stop], to = departure + timetable.depart[stop];
            if (timetable.others.uses(link, from, to)
                    || (net.rev[link] >= 0 && timetable.others.uses(net.rev[link], from, to))) count++;
        }
        return (double) count / timetable.departures.length;
    }

    private double platformCost(Choice c) {
        int way = net.lWay[c.link];
        if (way < 0) return c.penalty;
        // If there is no mapped path for this service, leave numbered tracks
        // used by other services free where an alternative platform exists.
        if (!mappedService && gauge == Net.STANDARD && net.wayRelDir[way] != 0 && !net.wayTrackRef[way].isBlank())
            return c.penalty + 360;
        if (gauge != Net.METRE) return c.penalty;
        int direction = net.fwd[c.link] ? 1 : 2;
        boolean assigned = net.wayRelDir[way] == direction && (service[way] & direction) != 0;
        return c.penalty + (assigned ? 0 : 90);
    }

    private boolean againstTraffic(int link) {
        int w = net.lWay[link];
        return !passing[link].separatesStops() && w >= 0 && net.wayDir[w] != 0 && net.wayDirConf[w] >= 0.6
                && (net.fwd[link] ? 1 : -1) != net.wayDir[w];
    }

    private boolean optional(int link) {
        return openBothWays != null && (net.signalled[link]
                || openBothWays.get(net.lWay[link]) && net.directionIsGuess(net.lWay[link]));
    }

    private double linkCost(int link) {
        int w = net.lWay[link];
        if (w < 0) return time(link);
        double factor = passing[link] == PassingTracks.Use.PREFERRED || passing[link] == PassingTracks.Use.THROUGH ? 1 : switch (net.wayKlass[w]) {
            case Net.K_SIDING -> 1.5;
            case Net.K_CROSS -> 1.3;
            case Net.K_YARD, Net.K_SPUR -> 6;
            default -> 1;
        };
        if (net.wayFreightOnly[w]) factor *= 4;
        if (passing[link].separatesStops()) return time(link) * factor;
        int direction = net.fwd[link] ? 1 : 2;
        boolean used = (service[w] & direction) != 0;
        if (net.supports(link, Net.METRE) && !net.supports(link, Net.STANDARD)) {
            if (net.wayRelDir[w] != 0 && net.wayRelDir[w] != direction) factor *= 3;
            else if (!used) factor *= 1.75;
        } else if (!used) factor *= 1.25;
        if (againstTraffic(link)) factor *= optional(link) ? 1.5 : 8;
        else if (net.wayUnknownPenalty[w]) factor *= 1.5;
        return time(link) * factor;
    }

    private double entryCost(int prev, int link) {
        double penalty = passing[link].avoid() && !passing[prev].avoid() ? USUAL_SIDE * convention : 0;
        int w = net.lWay[link], before = net.lWay[prev];
        if (againstTraffic(link) && !optional(link) && (w != before || !againstTraffic(prev))) penalty += 120;
        if (w >= 0 && net.wayKlass[w] == Net.K_CROSS && (before < 0 || net.wayKlass[before] != Net.K_CROSS))
            penalty += 30;
        return penalty;
    }
}
