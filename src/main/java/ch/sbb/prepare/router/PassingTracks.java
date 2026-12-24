package ch.sbb.prepare.router;

import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.Set;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.PriorityQueue;

/** Prefer opposite sides of a passing place, without creating or reserving any extra track. */
final class PassingTracks {
    private PassingTracks() {}

    enum Use {
        ORDINARY, PREFERRED, OPPOSING, THROUGH, PLATFORM;

        boolean avoid() { return this == OPPOSING || this == PLATFORM; }
        boolean separatesStops() { return this == THROUGH || this == PLATFORM; }
    }

    private record Loop(int first, int last) {}

    // Each branch is followed along legal turns. Signed area distinguishes left from right
    // even on curves. Keep the nearest join, so a siding inside a loop doesn't hide it.
    private record Branch(Branch previous, int link, double length, double area) {
        Branch extend(Net n, int start, int out) {
            int a = n.lFrom[out], b = n.lTo[out];
            double cross = (n.nx[a] - n.nx[start]) * (n.ny[b] - n.ny[start])
                    - (n.nx[b] - n.nx[start]) * (n.ny[a] - n.ny[start]);
            return new Branch(this, out, length + n.lLen[out], area + cross);
        }

        // A route may be recorded in just one direction. Let it tell us which
        // side that train uses, and give the other side to the opposing train.
        double directionEvidence(Net n) {
            double metres = 0;
            for (Branch p = this; p.previous != null; p = p.previous) {
                int usage = n.wayRelDir[n.lWay[p.link]];
                if (usage != 0) metres += n.lLen[p.link] * (usage == (n.fwd[p.link] ? 1 : 2) ? 1 : -1);
            }
            return metres;
        }

        boolean servesPlatform(Net n, BitSet platforms) {
            for (Branch p = this; p.previous != null; p = p.previous) {
                if (platforms.get(n.lWay[p.link])) return true;
            }
            return false;
        }

        void mark(Net n, Use[] direction, Use forward, Use reverse) {
            for (Branch p = this; p.previous != null; p = p.previous) {
                direction[p.link] = forward;
                direction[n.rev[p.link]] = reverse;
            }
        }
    }

    static Use[] directions(Net n, BitSet platforms) {
        Use[] direction = new Use[n.nLinks];
        Arrays.fill(direction, Use.ORDINARY);
        var loops = new HashSet<Loop>();
        int count = 0;
        for (int start = 0; start < n.nNodes; start++) {
            if (n.nbrCount[start] != 3) continue;
            for (int i = n.outStart[start]; i < n.outStart[start + 1]; i++) {
                int x = n.outLinks[i];
                if (!usable(n, x)) continue;
                for (int j = i + 1; j < n.outStart[start + 1]; j++) {
                    int y = n.outLinks[j];
                    if (!usable(n, y) || !n.sharesGauge(x, y) || n.legal(start, n.lTo[x], n.lTo[y])) continue;
                    if (markLoop(n, start, x, y, direction, platforms, loops)) count++;
                }
            }
        }
        System.out.println("Passing places: " + count);
        return direction;
    }

    // On a multi-track main line a pair of switches can look exactly like a
    // passing place. Check that both approaches really allow two-way running.
    private static boolean sharedApproach(Net n, int node, int a, int b) {
        for (int k = n.outStart[node]; k < n.outStart[node + 1]; k++) {
            int link = n.outLinks[k];
            if (link != a && link != b && usable(n, link)) return n.wayBoth[n.lWay[link]];
        }
        return false;
    }

    private static boolean markLoop(Net n, int start, int x, int y, Use[] direction,
                                    BitSet platforms, Set<Loop> loops) {
        var first = follow(n, start, x);
        var second = follow(n, start, y);
        Branch a = null, b = null;
        for (var entry : first.entrySet()) {
            int end = entry.getKey();
            Branch p = entry.getValue(), q = second.get(end);
            if (q == null || n.nbrCount[end] < 3 || n.lFrom[p.link] == n.lFrom[q.link]) continue;
            if (n.legal(end, n.lFrom[p.link], n.lFrom[q.link])) continue;
            double spacing = Math.abs(p.area - q.area) / (p.length + q.length);
            if (spacing < 1 || spacing > 15) continue;
            if (a == null || p.length + q.length < a.length + b.length) {
                a = p;
                b = q;
            }
        }
        if (a == null) return false;
        // A siding can hide a join from one end. Deduplicate loops actually found,
        // rather than assuming the lower-numbered switch has already found it.
        int end = n.lTo[a.link];
        if (!loops.add(new Loop(Math.min(start, end), Math.max(start, end)))) return false;
        boolean standard = n.supports(x, Net.STANDARD);
        if (standard && (!sharedApproach(n, start, x, y)
                || !sharedApproach(n, end, n.rev[a.link], n.rev[b.link]))) return false;
        boolean stopA = a.servesPlatform(n, platforms), stopB = b.servesPlatform(n, platforms);
        if (stopA != stopB) {
            (stopA ? a : b).mark(n, direction, Use.PLATFORM, Use.PLATFORM);
            (stopA ? b : a).mark(n, direction, Use.THROUGH, Use.THROUGH);
        } else {
            double evidence = a.directionEvidence(n) - b.directionEvidence(n);
            boolean preferFirst = evidence == 0 ? a.area < b.area : evidence > 0;
            (preferFirst ? a : b).mark(n, direction, Use.PREFERRED, Use.OPPOSING);
            (preferFirst ? b : a).mark(n, direction, Use.OPPOSING, Use.PREFERRED);
        }
        return true;
    }

    // A freight connection alongside a single passenger track is not a
    // passenger passing loop. Leave the routing graph itself untouched.
    static boolean usable(Net n, int link) {
        int way = n.lWay[link];
        return n.inGraph[link] && n.rev[link] >= 0 && way >= 0 && !n.wayFreightOnly[way];
    }

    private static Map<Integer, Branch> follow(Net n, int start, int link) {
        var at = new HashMap<Integer, Branch>();
        var seen = new HashSet<Integer>();
        var queue = new PriorityQueue<>(Comparator.comparingDouble(Branch::length));
        queue.add(new Branch(null, -1, 0, 0).extend(n, start, link));
        while (!queue.isEmpty()) {
            Branch path = queue.remove();
            int a = n.lFrom[path.link], b = n.lTo[path.link];
            if (b == start || !seen.add(path.link)) continue;
            if (n.nbrCount[b] != 2) {
                at.putIfAbsent(b, path);
                // Follow short branches through intermediate siding switches.
                if (path.length > 850) continue;
            }
            for (int k = n.outStart[b]; k < n.outStart[b + 1]; k++) {
                int out = n.outLinks[k];
                if (!usable(n, out) || n.lTo[out] == a || !n.sharesGauge(link, out)) continue;
                if (n.legal(b, a, n.lTo[out])) queue.add(path.extend(n, start, out));
            }
        }
        return at;
    }
}
