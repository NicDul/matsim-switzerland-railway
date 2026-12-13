package ch.sbb.prepare.router;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.matsim.api.core.v01.Coord;
import org.matsim.pt.transitSchedule.api.TransitLine;
import org.matsim.pt.transitSchedule.api.TransitStopFacility;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

import static ch.sbb.prepare.router.Router.Choice;

/** Match a complete service to one gauge, then find possible tracks at each of its stops. */
final class Stops {
    record Platform(String code, String method, Set<Integer> ways) {
        boolean matched() { return method.equals("track_ref") || method.equals("stop_node"); }
    }

    private static final Platform UNKNOWN = new Platform("", "none", Set.of());
    private final Net n;
    private final Map<String, Platform> platforms = new HashMap<>();
    private final Map<String, List<Platform>> station = new HashMap<>();
    private final Map<String, List<Integer>> nearby = new HashMap<>();
    private final Map<Integer, Map<String, Options>> options = new HashMap<>();

    record Options(List<Choice> normal, List<Choice> adjacent) {}

    Stops(Net net, Path file) throws IOException {
        n = net;
        try (var rows = CSVParser.parse(file, StandardCharsets.UTF_8, CSVFormat.DEFAULT.withFirstRecordAsHeader())) {
            for (var row : rows) {
                var ways = new LinkedHashSet<Integer>();
                for (String item : row.get("way_ids").split(";")) {
                    if (item.isBlank()) continue;
                    int way = n.wayIndex(Long.parseLong(item.trim()));
                    if (way >= 0) ways.add(way);
                }
                String id = row.get("stop_id");
                var platform = new Platform(row.get("platform_code"), row.get("method"), ways);
                platforms.put(id, platform);
                int split = id.indexOf(':');
                if (split > 0 && !ways.isEmpty()) {
                    station.computeIfAbsent(id.substring(0, split), key -> new ArrayList<>()).add(platform);
                }
            }
        }
    }

    // A metre-gauge stop marker can serve two tracks. Leave a side for
    // stopping trains only if a track number identifies it. Standard-gauge
    // stops can also be pinned to a single mapped stop node.
    BitSet solePlatformWays() {
        var ways = new BitSet(n.nWays);
        for (var list : station.values()) {
            if (list.size() != 1) continue;
            Platform stop = list.getFirst();
            if (!stop.matched()) continue;
            for (int way : stop.ways) {
                if (stop.method.equals("track_ref") || n.standardGauge(way)) ways.set(way);
            }
        }
        return ways;
    }

    Platform platform(String id) { return platforms.getOrDefault(id, UNKNOWN); }

    int gauge(TransitLine line) {
        // Interchanges can serve e.g. both SBB and RhB. A matching platform is
        // stronger evidence than the mere presence of a track near a station.
        int best = 0, bestScore = 0;
        for (int gauge : new int[]{Net.STANDARD, Net.METRE, Net.M1200}) {
            int score = 0;
            for (var route : line.getRoutes().values()) {
                for (var stop : route.getStops()) score += evidence(stop.getStopFacility(), gauge);
            }
            if (score > bestScore) {
                best = gauge;
                bestScore = score;
            }
        }
        if (best == 0) throw new IllegalArgumentException("No compatible tracks for " + line.getId());
        return best;
    }

    private List<Integer> near(TransitStopFacility stop) {
        return nearby.computeIfAbsent(stop.getId().toString(), id -> n.near(stop.getCoord().getX(), stop.getCoord().getY()));
    }

    private int evidence(TransitStopFacility stop, int gauge) {
        Platform p = platform(stop.getId().toString());
        int score = 0;
        for (int link : near(stop)) {
            if (!n.supports(link, gauge)) continue;
            double dist = distance(link, stop.getCoord());
            if (dist <= 100) score = 1;
            if (dist <= 150 && p.ways.contains(n.lWay[link])) return 2;
        }
        return score;
    }

    Options choices(TransitStopFacility stop, int gauge) {
        return options.computeIfAbsent(gauge, g -> new HashMap<>())
                .computeIfAbsent(stop.getId().toString(), id -> compute(id, stop, gauge));
    }

    private Options compute(String id, TransitStopFacility stop, int gauge) {
        Coord point = stop.getCoord();
        Platform p = platform(id);
        List<Integer> tracks = near(stop).stream().filter(l -> n.supports(l, gauge))
                .sorted(Comparator.comparingDouble(l -> distance(l, point))).toList();
        if (tracks.isEmpty()) {
            throw new IllegalArgumentException("No compatible track within 250 m of " + id + " " + stop.getName());
        }
        Map<Integer, Double> primary = new LinkedHashMap<>();
        Map<Integer, Double> closest = closest(id, p, point, tracks);
        if (p.matched()) {
            List<Integer> found = tracks.stream().filter(l -> p.ways.contains(n.lWay[l])).toList();
            if (!found.isEmpty()) {
                int first = found.getFirst();
                select(primary, found, point, codes(p.code).size() > 1);
                // A stop node can be shared by trains passing on opposite sides.
                boolean numbered = !yard(first) && p.method.equals("track_ref") && !Collections.disjoint(codes(p.code), codes(n.wayTrackRef[n.lWay[first]]));
                if (!numbered && (distance(first, point) > 30 || yard(first) || (gauge == Net.METRE && p.method.equals("stop_node")))) {
                    // Two different numbers pointing to separate tracks are stronger
                    // evidence than a single station marker between two tracks.
                    double penalty = separatePlatforms(id, p, first) ? 300 : gauge == Net.METRE ? 30 : 60;
                    closest.forEach((link, cost) -> primary.putIfAbsent(link, penalty + 2 * cost));
                }
            }
        }
        if (primary.isEmpty()) {
            primary.putAll(closest);
            // An unnumbered call can use any known platform of the same station.
            for (Platform other : station.getOrDefault(id, List.of())) {
                for (int link : tracks) {
                    if (other.ways.contains(n.lWay[link])) primary.putIfAbsent(link, 2 * distance(link, point));
                }
            }
        }
        Map<Integer, Double> extended = new LinkedHashMap<>(primary);
        closest.forEach((link, cost) -> {
            if (distance(link, point) <= 150) extended.putIfAbsent(link, cost + 120);
        });
        return new Options(choices(primary), choices(extended));
    }

    private boolean separatePlatforms(String id, Platform p, int first) {
        int split = id.indexOf(':');
        if (split < 0 || !p.method.equals("stop_node") || p.code.isBlank() || yard(first)) return false;
        return station.getOrDefault(id.substring(0, split), List.of()).stream()
                .anyMatch(other -> !other.code.equals(p.code) && other.matched()
                        && Collections.disjoint(other.ways, p.ways));
    }

    private static List<Choice> choices(Map<Integer, Double> weights) {
        return weights.entrySet().stream().map(e -> new Choice(e.getKey(), e.getValue())).toList();
    }

    private double distance(int link, Coord p) {
        return n.distToLink(link, p.getX(), p.getY());
    }

    private boolean yard(int link) {
        byte type = n.wayKlass[n.lWay[link]];
        return type == Net.K_YARD || type == Net.K_SPUR;
    }

    private Map<Integer, Double> closest(String id, Platform p, Coord point, List<Integer> tracks) {
        Map<Integer, Double> choices = new LinkedHashMap<>();
        Set<Integer> seen = new HashSet<>();
        for (int link : tracks) {
            int way = n.lWay[link];
            // Some metre-gauge passenger services terminate on tracks tagged as yard.
            if (yard(link) && (!n.supports(link, Net.METRE) || n.wayRelDir[way] == 0)) continue;
            if (!seen.add(way)) continue;
            double dist = distance(link, point);
            choices.put(link, 2 * dist);
            int reverse = n.rev[link];
            if (reverse >= 0 && n.lWay[reverse] == way) choices.put(reverse, 2 * dist);
            // A missing numbered platform may have been renumbered in a later map.
            // Keep its nearest distinct track only if no published call already names it.
            if (seen.size() == 1 && dist <= 15 && !p.matched() && id.contains(":")
                    && p.code.matches("[1-9][0-9]?") && n.supports(link, Net.STANDARD)) {
                var other = station.get(id.substring(0, id.indexOf(':')));
                var numbers = codes(n.wayTrackRef[way]);
                if (other != null && !numbers.isEmpty()
                        && other.stream().noneMatch(s -> !Collections.disjoint(codes(s.code), numbers))) break;
            }
            if (seen.size() >= 20) break;
        }
        if (choices.isEmpty()) {
            int link = tracks.getFirst();
            choices.put(link, 2 * distance(link, point));
            if (n.rev[link] >= 0) choices.put(n.rev[link], 2 * distance(link, point));
        }
        return choices;
    }

    // One candidate per direction and track number. An island platform can have two numbers.
    private void select(Map<Integer, Double> out, List<Integer> tracks, Coord stop, boolean island) {
        double limit = Math.max(150, distance(tracks.getFirst(), stop) + 100);
        for (int link : tracks) {
            if (distance(link, stop) > limit) break;
            boolean duplicate = out.keySet().stream().anyMatch(b -> sameDirection(b, link)
                    && (!island || Objects.equals(n.wayTrackRef[n.lWay[b]], n.wayTrackRef[n.lWay[link]])));
            if (!duplicate) out.put(link, 0.0);
            if (out.size() >= 6) break;
        }
        if (island) {
            for (int link : out.keySet()) {
                for (int other : out.keySet()) {
                    if (sameDirection(link, other) && left(other, stop) > left(link, stop)) out.put(link, 30.0);
                }
            }
        }
    }

    private boolean sameDirection(int a, int b) {
        double diff = Math.abs(n.bearing(a) - n.bearing(b));
        return diff < 45 || diff > 315;
    }

    private double left(int link, Coord stop) {
        int a = n.lFrom[link], b = n.lTo[link];
        double dx = n.nx[b] - n.nx[a], dy = n.ny[b] - n.ny[a];
        return (dx * (n.ny[a] - stop.getY()) - dy * (n.nx[a] - stop.getX())) / Math.hypot(dx, dy);
    }

    static Set<String> codes(String ref) {
        Set<String> result = new HashSet<>();
        for (String part : ref.split("[;/|]")) {
            String code = part.trim().replaceFirst("^0+", "");
            if (!code.isEmpty()) result.add(code);
        }
        return result;
    }
}
