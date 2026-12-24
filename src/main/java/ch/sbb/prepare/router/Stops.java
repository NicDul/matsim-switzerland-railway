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

    // A published platform point this close to the middle of a track lies on it. Tracks are about 4 m apart.
    private static final double ON_TRACK = 3;
    // An unnumbered line track this close to a published platform point runs beside its track.
    private static final double BESIDE = 12;
    private static final Platform UNKNOWN = new Platform("", "none", Set.of());
    private final Net n;
    private final Map<String, Platform> platforms = new LinkedHashMap<>();
    private final Map<String, List<Platform>> station = new HashMap<>();
    private final Map<String, List<Integer>> nearby = new HashMap<>();
    private final Map<Integer, Map<String, Options>> options = new HashMap<>();

    record Options(List<Choice> normal, List<Choice> adjacent) {}

    Stops(Net net, Path file) throws IOException {
        n = net;
        var published = new HashMap<String, Map<String, Coord>>();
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
                if (split > 0 && row.isMapped("x") && !platform.code.isBlank()) {
                    published.computeIfAbsent(id.substring(0, split), key -> new TreeMap<>())
                            .put(id, new Coord(Double.parseDouble(row.get("x")), Double.parseDouble(row.get("y"))));
                }
            }
        }
        published.values().forEach(this::renumber);
        platforms.forEach((id, platform) -> {
            int split = id.indexOf(':');
            if (split > 0 && !platform.ways.isEmpty())
                station.computeIfAbsent(id.substring(0, split), key -> new ArrayList<>()).add(platform);
        });
    }

    /**
     * The map can be newer than the timetable, with the tracks of a station renumbered. Then one
     * published number is missing and another points to the wrong track. If every published platform
     * lies on a numbered track of its own, and the missing one on a track matched to another number,
     * their positions are right and the numbers are old.
     */
    private void renumber(Map<String, Coord> calls) {
        if (calls.keySet().stream().allMatch(id -> platform(id).matched())) return;
        var claimed = new HashMap<Integer, String>();
        for (String id : calls.keySet()) {
            if (platform(id).method.equals("track_ref")) platform(id).ways.forEach(way -> claimed.put(way, id));
        }
        if (claimed.isEmpty()) return;
        var actual = new HashMap<String, Platform>();
        var numbers = new HashSet<String>();
        boolean conflict = false;
        for (var call : calls.entrySet()) {
            Coord point = call.getValue();
            var nearest = n.near(point.getX(), point.getY(), ON_TRACK).stream().filter(l -> !n.wayTrackRef[n.lWay[l]].isBlank())
                    .min(Comparator.comparingDouble(l -> distance(l, point)));
            if (nearest.isEmpty()) return;
            int way = n.lWay[nearest.get()];
            if (!numbers.add(n.wayTrackRef[way])) return;
            actual.put(call.getKey(), new Platform(n.wayTrackRef[way], "track_ref", Set.of(way)));
            conflict |= !platform(call.getKey()).matched() && claimed.containsKey(way);
        }
        if (!conflict) return;
        System.out.println("Renumbered platforms: " + calls.keySet());
        platforms.putAll(actual);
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

    /**
     * Other numbered tracks beside a stop whose station publishes a single platform code, or whose
     * codes all lie on the same track. Such a code names the station, not a track, so it cannot
     * place two trains that meet there. The map must still show where the second train can stand.
     * A track without a number counts when it is a line track right beside the published point
     * (Oron: one published platform, a platform on each track of the double line).
     */
    /**
     * The other published platforms of the station. Two trains of a single-track line can both be
     * published on one platform where they cross (Sembrancher: two R81 on track 1). One of them
     * must stand on another track of the station.
     */
    List<Choice> otherPlatforms(TransitStopFacility stop, int gauge, double penalty) {
        String id = stop.getId().toString();
        Platform p = platform(id);
        int split = id.indexOf(':');
        if (split < 0) return List.of();
        String prefix = id.substring(0, split + 1);
        var ways = new HashSet<Integer>();
        for (var other : platforms.entrySet()) {
            var o = other.getValue();
            if (other.getKey().startsWith(prefix) && o.matched() && !o.code.equals(p.code)) ways.addAll(o.ways);
        }
        ways.removeAll(p.ways);
        var links = new LinkedHashSet<Integer>();
        for (int link : near(stop)) {
            if (!ways.contains(n.lWay[link]) || !n.supports(link, gauge) || distance(link, stop.getCoord()) > 150) continue;
            links.add(link);
            if (n.rev[link] >= 0) links.add(n.rev[link]);
        }
        return links.stream().map(link -> new Choice(link, penalty)).toList();
    }

    List<Choice> besideOnlyPlatform(TransitStopFacility stop, int gauge, double penalty) {
        String id = stop.getId().toString();
        Platform p = platform(id);
        int split = id.indexOf(':');
        if (split < 0 || !p.matched()) return List.of();
        String prefix = id.substring(0, split + 1);
        // Another code on the same track does not separate trains either (Courtemaîche: platforms 1
        // and 2 both lie on the through track, and the loop beside them is unnumbered in the timetable).
        for (var other : platforms.entrySet()) {
            var o = other.getValue();
            if (other.getKey().startsWith(prefix) && !o.code.isBlank() && !o.code.equals(p.code)
                    && !(o.matched() && p.ways.containsAll(o.ways)))
                return List.of();
        }
        var found = new ArrayList<Choice>();
        var used = new HashSet<Integer>(p.ways);
        var tracks = near(stop).stream().sorted(Comparator.comparingDouble(l -> distance(l, stop.getCoord()))).toList();
        for (int link : tracks) {
            int way = n.lWay[link];
            double d = distance(link, stop.getCoord());
            boolean line = (n.wayKlass[way] == Net.K_MAIN || n.wayKlass[way] == Net.K_BRANCH) && d <= BESIDE;
            if (!n.supports(link, gauge) || n.wayTrackRef[way].isBlank() && !line || d > 150 || !used.add(way)) continue;
            found.add(new Choice(link, penalty));
            if (n.rev[link] >= 0) found.add(new Choice(n.rev[link], penalty));
        }
        return found;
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
        return new Options(choices(stopping(primary, point)), choices(stopping(extended, point)));
    }

    /** Distance a train stopping at the end of this link would stand from the platform. */
    private double overshoot(int link, Coord p) {
        int end = n.lTo[link];
        return Math.hypot(n.nx[end] - p.getX(), n.ny[end] - p.getY());
    }

    private Map<Integer, Double> stopping(Map<Integer, Double> choices, Coord point) {
        Map<Integer, Double> moved = new LinkedHashMap<>();
        choices.forEach((link, cost) -> moved.merge(stoppingLink(link, point), cost, Math::min));
        return moved;
    }

    /**
     * A train stops at the end of its stop link. When the platform lies near the start of a long
     * link (Niederweningen Dorf: 1.1 km), the train would stop far beyond it. Use the link before,
     * which ends at the platform, if the track continues there without a switch.
     */
    int stoppingLink(int link, Coord point) {
        for (int step = 0; step < 8; step++) {
            double here = overshoot(link, point);
            if (here <= MAX_OVERSHOOT) return link;
            int node = n.lFrom[link], before = -1;
            for (int q = n.inStart[node]; q < n.inStart[node + 1]; q++) {
                int m = n.inLinks[q];
                if (m == n.rev[link] || !n.inGraph[m]) continue;
                if (before >= 0) return link;
                before = m;
            }
            if (before < 0 || !n.sharesGauge(before, link) || overshoot(before, point) >= here) return link;
            link = before;
        }
        return link;
    }

    static final double MAX_OVERSHOOT = 150;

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
