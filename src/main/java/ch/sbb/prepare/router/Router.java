package ch.sbb.prepare.router;

import java.util.ArrayList;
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

    private record Visit(int link, double estimate, double elapsed) {}

    private final Net net;
    private final PassingTracks.Use[] passing;
    private final byte[] service;
    private final PriorityQueue<Visit> queue = new PriorityQueue<>(Comparator.comparingDouble(Visit::estimate));
    private final int[] seen, settled, previous, target;
    private final double[] cost;
    private int search;
    private int gauge;
    private boolean baseTunnel;
    private boolean mappedService;
    private double speed;
    private double minX, maxX, minY, maxY;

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
    }

    void train(int gauge, double maxSpeed, List<Integer> directions, boolean baseTunnel) {
        this.baseTunnel = baseTunnel;
        mappedService = !directions.isEmpty();
        this.gauge = gauge;
        speed = maxSpeed;
        java.util.Arrays.fill(service, (byte) 0);
        for (int item : directions) service[item >>> 1] |= (byte) (1 << (item & 1));
    }

    Plan solve(List<List<Choice>> stops, boolean[] preferTime) {
        var arrivals = new ArrayList<Arrival>();
        for (Choice c : stops.getFirst()) {
            arrivals.add(new Arrival(null, new int[]{c.link}, linkCost(c.link) + platformCost(c)));
        }
        for (int i = 1; i < stops.size(); i++) {
            arrivals = next(arrivals, stops.get(i), i > 1, preferTime[i - 1]);
            if (arrivals.isEmpty()) throw new IllegalStateException("No legal path to stop " + i);
        }
        return arrivals.stream().min(Comparator.comparingDouble(Arrival::cost)).orElseThrow().plan(stops.size());
    }

    private ArrayList<Arrival> next(List<Arrival> starts, List<Choice> ends, boolean reverse, boolean preferTime) {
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
                int way = net.lWay[out];
                if (!baseTunnel && way >= 0 && net.wayBaseTunnel[way]) continue;
                double weight = linkCost(out) + entryCost(link, out);
                // When the normal path misses its slot, use direction as a tie breaker.
                if (preferTime) weight = 0.97 * time(out) + 0.03 * weight;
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
            results.add(new Arrival(source, leg, cost[end.link] + platformCost(end)));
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
        return net.lLen[link] / Math.min(speed, net.lRouteSpeed[link]);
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
        if (againstTraffic(link)) factor *= 8;
        else if (net.wayUnknownPenalty[w]) factor *= 1.5;
        return time(link) * factor;
    }

    private double entryCost(int prev, int link) {
        double penalty = passing[link].avoid() && !passing[prev].avoid() ? 120 : 0;
        int w = net.lWay[link], before = net.lWay[prev];
        if (againstTraffic(link) && (w != before || !againstTraffic(prev))) penalty += 120;
        if (w >= 0 && net.wayKlass[w] == Net.K_CROSS && (before < 0 || net.wayKlass[before] != Net.K_CROSS))
            penalty += 30;
        return penalty;
    }
}
