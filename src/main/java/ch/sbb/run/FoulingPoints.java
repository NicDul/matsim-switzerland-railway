package ch.sbb.run;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.Scenario;
import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.network.Network;
import org.matsim.api.core.v01.network.Node;
import org.matsim.core.population.routes.NetworkRoute;
import org.matsim.core.population.routes.RouteUtils;
import org.matsim.pt.transitSchedule.api.Departure;
import org.matsim.pt.transitSchedule.api.TransitRoute;
import org.matsim.pt.transitSchedule.api.TransitStopFacility;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Keep trains clear of one another where tracks meet.
 * <p>
 * A link pair is one resource, so two trains cannot share a link. Beside a switch that is not enough:
 * a train standing just past the points, or with its nose on them, would be hit by a train on the other
 * branch. On a diamond crossing the two paths have no link in common at all. This class finds, for each
 * branch of a junction, the fouling point: the place where the neighbouring track is far enough away.
 * It cuts the link there. All pieces between the junction and its fouling points form one clearance zone,
 * which only one train may hold ({@link SectionLockDeadlockAvoidance}, checked by {@link RunAudit}).
 * <p>
 * A cut link keeps its id on the part between the fouling points. Stops stay on that part, so a train
 * calling there waits in front of the fouling point and not on the points. If its body would still stand
 * in a zone although it fits between two, the stop moves along the same track. Only track that a scheduled
 * train uses is considered. A zone ends at the next junction at the latest.
 */
final class FoulingPoints {
    private static final Logger log = LogManager.getLogger(FoulingPoints.class);
    static final String ZONES = "clearanceZones";
    /** Set to true on track that carries no standard-gauge trains. */
    static final String NARROW = "narrowGauge";
    /** Search this far from a junction. Flat high-speed turnouts separate after about 100 m. */
    private static final double REACH = 120;
    /** Do not create a shorter piece of track than this. */
    private static final double SHORTEST = 1;
    /** Move a stop by this much at most. Farther along, the train could leave its platform. */
    private static final double SHIFT = 60;
    /** The limit while the stop stays on the same mapped track, usually the length of the platform track. */
    private static final double SHIFT_ON_TRACK = 200;

    private final Network network;
    private final double separation, narrow;
    private final Set<Node> wide = new HashSet<>();
    private final Map<Node, Set<Node>> neighbours = new LinkedHashMap<>();
    private final Map<Id<Link>, Double> longestStart = new HashMap<>();
    private final Map<Id<Link>, Cut> cuts = new HashMap<>();
    private final Set<Id<Link>> used = new HashSet<>();

    /** Metres at either end of a link that lie inside the clearance zone of its from or to node. */
    private static final class Cut {
        double from, to;
    }

    private record Line(List<Coord> points, double length) {}

    private FoulingPoints(Scenario scenario, double separation, double narrow) {
        network = scenario.getNetwork();
        this.separation = separation;
        this.narrow = narrow;
        var links = network.getLinks();
        for (var line : scenario.getTransitSchedule().getTransitLines().values()) {
            for (var route : line.getRoutes().values()) {
                for (var id : ids(route.getRoute())) {
                    var link = links.get(id);
                    neighbours.computeIfAbsent(link.getFromNode(), n -> new LinkedHashSet<>()).add(link.getToNode());
                    neighbours.computeIfAbsent(link.getToNode(), n -> new LinkedHashSet<>()).add(link.getFromNode());
                    used.add(id);
                    if (!Boolean.TRUE.equals(link.getAttributes().getAttribute(NARROW))) wide.addAll(List.of(link.getFromNode(), link.getToNode()));
                    for (Link other : opposites(link)) used.add(other.getId());
                }
                for (var departure : route.getDepartures().values()) {
                    double length = scenario.getTransitVehicles().getVehicles().get(departure.getVehicleId()).getType().getLength();
                    longestStart.merge(route.getRoute().getStartLinkId(), length, Math::max);
                }
            }
        }
    }

    /** Cut the network and the routes of a scenario. Vehicles must have their final lengths. */
    static void apply(Scenario scenario, double separation, double narrow) {
        var points = new FoulingPoints(scenario, separation, narrow);
        int zones = points.findZones();
        points.split();
        points.reroute(scenario);
        points.placeStops(scenario);
        log.info("clearance={} m, narrow gauge {} m: {} zones, {} links cut", separation, narrow, zones, points.cuts.values().stream()
                .filter(c -> c.from > 0 || c.to > 0).count());
    }

    /** The zones of a link, or none. */
    static Set<String> zones(Link link) {
        Object value = link.getAttributes().getAttribute(ZONES);
        return value == null ? Set.of() : Set.of(value.toString().split(" "));
    }

    private static List<Id<Link>> ids(NetworkRoute route) {
        var ids = new ArrayList<Id<Link>>();
        ids.add(route.getStartLinkId());
        ids.addAll(route.getLinkIds());
        // A route may start and end on one link.
        if (!route.getLinkIds().isEmpty() || !route.getStartLinkId().equals(route.getEndLinkId())) ids.add(route.getEndLinkId());
        return ids;
    }

    private int findZones() {
        int zones = 0;
        for (var entry : neighbours.entrySet()) {
            Node junction = entry.getKey();
            if (entry.getValue().size() < 3) continue;
            var ways = new LinkedHashMap<Node, Line>();
            for (Node next : entry.getValue()) ways.put(next, line(junction, next));
            var clear = new LinkedHashMap<Node, Double>();
            for (var a : ways.entrySet()) {
                for (var b : ways.entrySet()) {
                    if (a == b || !converge(junction.getCoord(), a.getValue(), b.getValue())) continue;
                    clear.merge(a.getKey(), foulingPoint(a.getValue(), b.getValue(), wide.contains(junction) ? separation : narrow), Math::max);
                }
            }
            if (clear.isEmpty()) continue;
            zones++;
            clear.forEach((next, metres) -> mark(junction, next, metres));
        }
        return zones;
    }

    /** Follow the track away from a junction, taking the straightest branch at the next one. */
    private Line line(Node from, Node next) {
        var points = new ArrayList<Coord>(List.of(from.getCoord()));
        double length = 0;
        Node last = from;
        var seen = new HashSet<Node>(List.of(from));
        while (next != null && seen.add(next)) {
            points.add(next.getCoord());
            length += distance(last.getCoord(), next.getCoord());
            if (length >= REACH) break;
            Node best = null;
            double straightest = 0;
            for (Node option : neighbours.get(next)) {
                double cosine = cosine(last.getCoord(), next.getCoord(), next.getCoord(), option.getCoord());
                if (option != last && cosine > straightest) {
                    straightest = cosine;
                    best = option;
                }
            }
            last = next;
            next = best;
        }
        return new Line(points, length);
    }

    private static boolean converge(Coord junction, Line a, Line b) {
        return cosine(junction, at(a, 10), junction, at(b, 10)) > 0;
    }

    /**
     * Distance along {@code a} from the junction to where {@code b} is far enough away. Some parallel tracks are
     * drawn closer together than that. There the place counts where they have reached 95 % of their final distance.
     */
    private static double foulingPoint(Line a, Line b, double separation) {
        double reach = Math.min(REACH, a.length);
        double widest = 0;
        for (double s = 0; s < reach; s += 1) {
            double apart = distance(at(a, s), b);
            if (apart >= separation) return s;
            widest = Math.max(widest, apart);
        }
        for (double s = 0; s < reach; s += 1) if (distance(at(a, s), b) >= .95 * widest) return s;
        return reach;
    }

    /** Put the pieces up to the fouling point into the zone, but stop at the next junction. */
    private void mark(Node junction, Node next, double metres) {
        Node from = junction;
        while (metres > 0) {
            Node here = from;
            for (Node[] pair : new Node[][]{{here, next}, {next, here}}) {
                for (var link : pair[0].getOutLinks().values()) {
                    if (link.getToNode() != pair[1]) continue;
                    double scale = link.getLength() / Math.max(1e-6, distance(pair[0].getCoord(), pair[1].getCoord()));
                    var cut = cuts.computeIfAbsent(link.getId(), id -> new Cut());
                    double inside = Math.min(link.getLength(), metres * scale);
                    if (pair[0] == here) cut.from = Math.max(cut.from, inside);
                    else cut.to = Math.max(cut.to, inside);
                    addZone(link, (pair[0] == here ? "<" : ">") + junction.getId());
                }
            }
            metres -= distance(here.getCoord(), next.getCoord());
            if (neighbours.get(next).size() != 2) return;
            from = next;
            next = neighbours.get(next).stream().filter(n -> n != here).findFirst().orElseThrow();
        }
    }

    /** While searching, a leading sign tells which end of the link the zone is at. */
    private static void addZone(Link link, String zone) {
        Object value = link.getAttributes().getAttribute(ZONES);
        if (value == null) link.getAttributes().putAttribute(ZONES, zone);
        else if (!zones(link).contains(zone)) link.getAttributes().putAttribute(ZONES, value + " " + zone);
    }

    private static String zonesAt(Collection<String> zones, char end) {
        return zones.stream().filter(z -> end == '*' || z.charAt(0) == end).map(z -> z.substring(1)).distinct()
                .sorted().collect(Collectors.joining(" "));
    }

    /** Links that are too short to cut, or that a starting train fills, lie in the zone from end to end. */
    private void chooseCuts() {
        var whole = new ArrayList<Id<Link>>();
        for (var entry : cuts.entrySet()) {
            var link = network.getLinks().get(entry.getKey());
            var cut = entry.getValue();
            // Both directions must be cut alike. A train that starts here must keep all the track it stands on.
            double starting = longestStart.getOrDefault(link.getId(), 0.);
            for (Link other : opposites(link)) starting = Math.max(starting, longestStart.getOrDefault(other.getId(), 0.));
            double rest = link.getLength() - (cut.from + cut.to);
            // The rest of its body can stand on a dead end behind it. Nobody gets there without passing this train.
            if (rest < SHORTEST || (link.getLength() >= starting && rest + deadEnd(link, cut) < starting)) whole.add(link.getId());
        }
        for (var id : whole) cuts.put(id, new Cut());
        for (var cut : cuts.values()) {
            if (cut.from < SHORTEST) cut.from = 0;
            if (cut.to < SHORTEST) cut.to = 0;
        }
    }

    /** Length of the plain track to a buffer stop beyond the end of a link that lies outside the zone. Zero if there is none. */
    private double deadEnd(Link link, Cut cut) {
        if (cut.from > 0 && cut.to > 0) return 0;
        Node here = cut.to > 0 ? link.getToNode() : link.getFromNode(), next = cut.to > 0 ? link.getFromNode() : link.getToNode();
        double length = 0;
        while (neighbours.get(next).size() == 2) {
            Node before = here;
            here = next;
            next = neighbours.get(here).stream().filter(n -> n != before).findFirst().orElseThrow();
            for (Link step : here.getOutLinks().values()) if (step.getToNode() == next && used.contains(step.getId())) {
                // Another junction's zone ends the room.
                if (cuts.containsKey(step.getId())) return 0;
                length += step.getLength();
                break;
            }
        }
        return neighbours.get(next).size() == 1 ? length : 0;
    }

    private void split() {
        chooseCuts();
        var middle = new HashMap<String, Node>();
        for (var entry : cuts.entrySet()) {
            var link = network.getLinks().get(entry.getKey());
            var cut = entry.getValue();
            var zones = zones(link);
            double length = link.getLength();
            if (cut.from == 0 && cut.to == 0) {
                link.getAttributes().putAttribute(ZONES, zonesAt(zones, '*'));
                continue;
            }
            Node from = link.getFromNode(), to = link.getToNode();
            Node a = cut.from > 0 ? node(middle, from, to, cut.from / length, "") : from;
            Node b = cut.to > 0 ? node(middle, to, from, cut.to / length, "") : to;
            if (cut.from > 0) piece(link, "<", from, a, cut.from, zonesAt(zones, '<'));
            if (cut.to > 0) piece(link, ">", b, to, cut.to, zonesAt(zones, '>'));
            link.getAttributes().removeAttribute(ZONES);
            network.removeLink(link.getId());
            link.setFromNode(a);
            link.setToNode(b);
            link.setLength(length - (cut.from + cut.to)); // The same sum in both directions.
            network.addLink(link);
        }
    }

    private static List<Link> opposites(Link link) {
        return link.getToNode().getOutLinks().values().stream().map(l -> (Link) l)
                .filter(l -> l.getToNode() == link.getFromNode()).toList();
    }

    /** The two directions of a track share their cutting points. */
    private Node node(Map<String, Node> middle, Node near, Node far, double share, String suffix) {
        return middle.computeIfAbsent(near.getId() + "~" + far.getId() + suffix, id -> {
            Coord a = near.getCoord(), b = far.getCoord();
            var node = network.getFactory().createNode(Id.createNodeId(id),
                    new Coord(a.getX() + share * (b.getX() - a.getX()), a.getY() + share * (b.getY() - a.getY())));
            network.addNode(node);
            return node;
        });
    }

    private void piece(Link whole, String end, Node from, Node to, double length, String zones) {
        var link = network.getFactory().createLink(Id.createLinkId(whole.getId() + end), from, to);
        link.setLength(length);
        link.setFreespeed(whole.getFreespeed());
        link.setCapacity(whole.getCapacity());
        link.setNumberOfLanes(whole.getNumberOfLanes());
        link.setAllowedModes(whole.getAllowedModes());
        whole.getAttributes().getAsMap().forEach(link.getAttributes()::putAttribute);
        if (zones == null) link.getAttributes().removeAttribute(ZONES);
        else link.getAttributes().putAttribute(ZONES, zones);
        network.addLink(link);
        if (used.contains(whole.getId())) used.add(link.getId());
    }

    private void reroute(Scenario scenario) {
        var parts = new HashMap<Id<Link>, Id<Link>>();
        cuts.forEach((id, cut) -> { if (cut.from > 0) parts.put(id, Id.createLinkId(id + "<")); });
        for (var line : scenario.getTransitSchedule().getTransitLines().values()) {
            for (var route : line.getRoutes().values()) {
                var old = ids(route.getRoute());
                var path = new ArrayList<Id<Link>>(old.size() + 16);
                for (int i = 0; i < old.size(); i++) {
                    var id = old.get(i);
                    var cut = cuts.get(id);
                    boolean turnsBefore = i > 0 && opposite(old.get(i - 1), id);
                    boolean turnsAfter = i + 1 < old.size() && opposite(id, old.get(i + 1));
                    // The stop is on the middle piece. A train that turns round there does not go on to the junction.
                    if (cut != null && cut.from > 0 && i > 0 && !turnsBefore) path.add(Id.createLinkId(id + "<"));
                    path.add(id);
                    if (cut != null && cut.to > 0 && i + 1 < old.size() && !turnsAfter) path.add(Id.createLinkId(id + ">"));
                }
                route.setRoute(RouteUtils.createNetworkRoute(path));
                route.getDepartures().values().forEach(d -> moveTimingPoints(d, parts));
            }
        }
    }

    /** One call of one route: the route, and the place of the stop in its path. */
    private record Call(TransitRoute route, int stop, double length) {}

    private void placeStops(Scenario scenario) {
        var calls = new LinkedHashMap<TransitStopFacility, List<Call>>();
        var paths = new HashMap<TransitRoute, List<Id<Link>>>();
        for (var line : scenario.getTransitSchedule().getTransitLines().values()) {
            for (var route : line.getRoutes().values()) {
                paths.put(route, new ArrayList<>(ids(route.getRoute())));
                double length = route.getDepartures().values().stream().mapToDouble(d -> scenario.getTransitVehicles()
                        .getVehicles().get(d.getVehicleId()).getType().getLength()).max().orElse(0);
                for (int i = 0; i < route.getStops().size(); i++)
                    calls.computeIfAbsent(route.getStops().get(i).getStopFacility(), f -> new ArrayList<>())
                            .add(new Call(route, i, length));
            }
        }
        // One link can need several cuts, for trains of different length.
        for (int pass = 1; pass <= 4 && cutAtStops(calls, paths, "|" + pass); pass++);
        int moved = 0, tooLong = 0, tooFar = 0, left = 0;
        var changed = new HashSet<TransitRoute>();
        for (var entry : calls.entrySet()) {
            var facility = entry.getKey();
            var room = new Room(facility, longest(entry.getValue()));
            if (room.clear()) continue;
            int best = -1;
            for (int i = 0; i < room.ends.length; i++) {
                if (room.ends[i] < room.first - 1e-6 || room.ends[i] > room.last + 1e-6) continue;
                if (best < 0 || room.shift(i) < room.shift(best)) best = i;
            }
            if (room.first > room.last) {
                tooLong++;
                log.info("clearance: {} {} has {} m between the fouling points, {} m too short", facility.getName(),
                        facility.getId(), Math.round(room.last - room.first + longest(entry.getValue())), Math.round(room.first - room.last));
            }
            else if (best < 0 || room.shift(best) > room.limit(best) + 1e-6) {
                tooFar++;
                log.info("clearance: {} {} would have to move {} m", facility.getName(), facility.getId(),
                        Math.round(room.ends[room.at] < room.first ? room.first - room.ends[room.at] : room.last - room.ends[room.at]));
            }
            else if (move(entry.getValue(), paths, facility, room.track, room.at, best, changed)) moved++;
            else left++;
        }
        for (var route : changed) route.setRoute(RouteUtils.createNetworkRoute(paths.get(route)));
        log.info("clearance: {} stops moved between the fouling points, {} have no room for their train, "
                + "{} would move too far, {} are used in different ways", moved, tooLong, tooFar, left);
    }

    private static double longest(List<Call> calls) {
        return calls.stream().mapToDouble(Call::length).max().orElseThrow();
    }

    /** Where the head may stand so that the body is clear of the zones at both ends of its track. */
    private final class Room {
        final List<Link> track;
        final int at;
        final double[] ends;
        final double first, last;

        Room(TransitStopFacility facility, double length) {
            var link = network.getLinks().get(facility.getLinkId());
            track = plainTrack(link);
            at = track.indexOf(link);
            ends = new double[track.size()];
            double start = 0, stop = 0;
            for (int i = 0; i < ends.length; i++) {
                ends[i] = (i == 0 ? 0 : ends[i - 1]) + track.get(i).getLength();
                boolean free = zones(track.get(i)).isEmpty();
                if (!free && stop == 0) start = ends[i];
                if (free) stop = ends[i];
            }
            first = start + length;
            last = stop;
        }

        boolean clear() {
            return first <= ends[at] && ends[at] <= last;
        }

        double limit(int i) {
            Object way = track.get(at).getAttributes().getAttribute("osm:way:id");
            for (int j = Math.min(i, at); j <= Math.max(i, at); j++)
                if (way == null || !way.equals(track.get(j).getAttributes().getAttribute("osm:way:id"))) return SHIFT;
            return SHIFT_ON_TRACK;
        }

        double shift(int i) {
            return Math.abs(ends[i] - ends[at]);
        }
    }

    /** Make a link end where a stop has to move to, if there is none nearby. */
    private boolean cutAtStops(Map<TransitStopFacility, List<Call>> calls, Map<TransitRoute, List<Id<Link>>> paths, String suffix) {
        var parts = new HashMap<Id<Link>, Id<Link>>();
        var backwards = new HashSet<Id<Link>>();
        for (var entry : calls.entrySet()) {
            var room = new Room(entry.getKey(), longest(entry.getValue()));
            if (room.clear() || room.first > room.last) continue;
            // The tail has to move on: a head beyond the last clear place already has a link end there.
            if (room.ends[room.at] > room.last) continue;
            int i = 0;
            while (room.ends[i] < room.first - 1e-6) i++;
            if (room.first - room.ends[room.at] > room.limit(i)) continue;
            Link link = room.track.get(i);
            double before = Math.max(SHORTEST, room.first - (i == 0 ? 0 : room.ends[i - 1])), after = link.getLength() - before;
            if (after < SHORTEST || parts.containsKey(link.getId())) continue;
            var back = opposites(link);
            // Trains that start on this link must keep the track under them.
            // The rest of a track cut in this pass waits for the next one.
            if (back.size() != 1 || parts.containsKey(back.getFirst().getId()) || longestStart.getOrDefault(link.getId(), 0.) > after) continue;
            var other = back.getFirst();
            double starting = longestStart.getOrDefault(other.getId(), 0.);
            // Trains that start in the other direction can stand back behind the cut, if they fit there.
            boolean standBack = starting > before;
            if (standBack && (starting > after || before > SHIFT || paths.values().stream().anyMatch(p -> turnsAt(p, other.getId())))) continue;
            if (standBack) {
                var first = Id.createLinkId(other.getId() + suffix);
                backwards.add(other.getId());
                longestStart.remove(other.getId());
                longestStart.put(first, starting);
                for (var facility : calls.keySet()) if (facility.getLinkId().equals(other.getId())) facility.setLinkId(first);
            }
            Node from = link.getFromNode(), to = link.getToNode();
            Node node = node(new HashMap<>(), from, to, before / link.getLength(), suffix);
            for (Link whole : List.of(link, other)) {
                boolean ahead = whole == link;
                Object zone = whole.getAttributes().getAttribute(ZONES);
                piece(whole, suffix, whole.getFromNode(), node, ahead ? before : after, zone == null ? null : zone.toString());
                network.removeLink(whole.getId());
                whole.setFromNode(node);
                whole.setLength(ahead ? after : before);
                network.addLink(whole);
                parts.put(whole.getId(), Id.createLinkId(whole.getId() + suffix));
            }
        }
        for (var entry : paths.entrySet()) {
            var old = entry.getValue();
            if (old.stream().noneMatch(parts::containsKey)) continue;
            var path = new ArrayList<Id<Link>>(old.size() + 4);
            for (int i = 0; i < old.size(); i++) {
                var id = old.get(i);
                // A train that turns round at the end of a link comes back over both parts.
                if (parts.containsKey(id) && (i > 0 || backwards.contains(id))) path.add(parts.get(id));
                if (i < old.size() - 1 || !backwards.contains(id)) path.add(id);
            }
            entry.setValue(path);
            entry.getKey().setRoute(RouteUtils.createNetworkRoute(path));
            entry.getKey().getDepartures().values().forEach(d -> moveTimingPoints(d, parts));
        }
        log.info("clearance: {} links cut at a stop", parts.size() / 2);
        return !parts.isEmpty();
    }

    private boolean turnsAt(List<Id<Link>> path, Id<Link> id) {
        for (int i = 0; i < path.size(); i++) {
            if (!path.get(i).equals(id)) continue;
            if (path.size() == 1 || i > 0 && opposite(path.get(i - 1), id) || i + 1 < path.size() && opposite(id, path.get(i + 1))) return true;
        }
        return false;
    }

    /** The links in running direction from the junction behind a link to the junction ahead. */
    private List<Link> plainTrack(Link link) {
        var track = new ArrayDeque<Link>(List.of(link));
        for (Link next; (next = only(track.getLast().getToNode().getOutLinks().values(), track.getLast())) != null
                && !track.contains(next); ) track.addLast(next);
        for (Link next; (next = only(track.getFirst().getFromNode().getInLinks().values(), track.getFirst())) != null
                && !track.contains(next); ) track.addFirst(next);
        return new ArrayList<>(track);
    }

    /** The one used link that continues the track at a plain node, or null at a junction or a dead end. */
    private Link only(Collection<? extends Link> options, Link from) {
        Link result = null;
        for (Link link : options) {
            boolean back = link.getFromNode() == from.getToNode() && link.getToNode() == from.getFromNode();
            if (back || !used.contains(link.getId())) continue;
            if (result != null) return null;
            result = link;
        }
        return result;
    }

    /** Move a stop from one link of its track to another, and with it every route that starts, ends or turns there. */
    private boolean move(List<Call> calls, Map<TransitRoute, List<Id<Link>>> paths, TransitStopFacility facility,
                         List<Link> track, int from, int to, Set<TransitRoute> changed) {
        var forward = track.subList(Math.min(from, to) + 1, Math.max(from, to) + 1).stream().<Id<Link>>map(Link::getId).toList();
        var results = new HashMap<TransitRoute, List<Id<Link>>>();
        for (var call : calls) {
            var path = results.computeIfAbsent(call.route, route -> new ArrayList<>(paths.get(route)));
            int at = position(call.route, call.stop, path);
            if (at < 0) return false;
            boolean first = at == 0, last = at == path.size() - 1;
            boolean turns = !last && opposite(path.get(at), path.get(at + 1));
            if (!first && opposite(path.get(at - 1), path.get(at))) return false;
            if (to > from) {
                if (first) for (int i = 0; i < forward.size(); i++) {
                    if (path.size() == 1 || !path.getFirst().equals(track.get(from + i).getId())) return false;
                    path.removeFirst();
                } else if (last) path.addAll(forward);
                else if (turns) {
                    var there = new ArrayList<>(forward);
                    for (var id : forward.reversed()) there.add(back(id));
                    path.addAll(at + 1, there);
                } else if (path.size() < at + 1 + forward.size()
                        || !path.subList(at + 1, at + 1 + forward.size()).equals(forward)) return false;
            } else {
                if (first) {
                    path.addAll(0, track.subList(to, from).stream().<Id<Link>>map(Link::getId).toList());
                    continue;
                }
                int begin = at + 1 - forward.size();
                if (begin < 1 || !path.subList(begin, at + 1).equals(forward)) return false;
                if (last) path.subList(begin, at + 1).clear();
                else if (turns) {
                    if (path.size() < at + 2 + forward.size()) return false;
                    path.subList(begin, at + 1 + forward.size()).clear();
                }
            }
        }
        // The stops of each route must still follow one another along its path.
        var old = facility.getLinkId();
        facility.setLinkId(track.get(to).getId());
        for (var result : results.entrySet()) {
            if (position(result.getKey(), result.getKey().getStops().size() - 1, result.getValue()) == result.getValue().size() - 1
                    && result.getValue().getFirst().equals(result.getKey().getStops().getFirst().getStopFacility().getLinkId())) continue;
            facility.setLinkId(old);
            return false;
        }
        paths.putAll(results);
        changed.addAll(results.keySet());
        return true;
    }

    private Id<Link> back(Id<Link> id) {
        return opposites(network.getLinks().get(id)).stream().filter(l -> used.contains(l.getId())).findFirst().orElseThrow().getId();
    }

    /** Where in the path a stop lies: the first match after the stop before it. */
    private static int position(TransitRoute route, int stop, List<Id<Link>> path) {
        int at = -1;
        for (int i = 0; i <= stop; i++) {
            var link = route.getStops().get(i).getStopFacility().getLinkId();
            at++;
            while (at < path.size() && !path.get(at).equals(link)) at++;
            if (at == path.size()) return -1;
        }
        return at;
    }

    private boolean opposite(Id<Link> a, Id<Link> b) {
        var first = network.getLinks().get(a);
        var second = network.getLinks().get(b);
        return first.getFromNode() == second.getToNode() && first.getToNode() == second.getFromNode();
    }

    /** A train held at a timing point waits in front of the whole link, so the point moves to its first part. */
    private static void moveTimingPoints(Departure departure, Map<Id<Link>, Id<Link>> firstParts) {
        for (var entry : departure.getAttributes().getAsMap().entrySet()) {
            if (!entry.getKey().startsWith("rail.timingPoint.")) continue;
            var points = new ArrayList<String>();
            for (String point : entry.getValue().toString().split(";")) {
                int at = point.indexOf('@');
                var first = at < 1 ? null : firstParts.get(Id.createLinkId(point.substring(0, at)));
                points.add(first == null ? point : first + point.substring(at));
            }
            departure.getAttributes().putAttribute(entry.getKey(), String.join(";", points));
        }
    }

    // ---------------------------------------------------------------- geometry

    private static double distance(Coord a, Coord b) {
        return Math.hypot(a.getX() - b.getX(), a.getY() - b.getY());
    }

    private static double cosine(Coord a, Coord b, Coord c, Coord d) {
        double size = distance(a, b) * distance(c, d);
        return size == 0 ? 0 : ((b.getX() - a.getX()) * (d.getX() - c.getX()) + (b.getY() - a.getY()) * (d.getY() - c.getY())) / size;
    }

    private static Coord at(Line line, double metres) {
        for (int i = 1; i < line.points.size(); i++) {
            Coord a = line.points.get(i - 1), b = line.points.get(i);
            double length = distance(a, b);
            if (metres <= length || i == line.points.size() - 1) {
                double f = length == 0 ? 0 : Math.min(1, metres / length);
                return new Coord(a.getX() + f * (b.getX() - a.getX()), a.getY() + f * (b.getY() - a.getY()));
            }
            metres -= length;
        }
        return line.points.getFirst();
    }

    private static double distance(Coord p, Line line) {
        double nearest = Double.POSITIVE_INFINITY;
        for (int i = 1; i < line.points.size(); i++) {
            Coord a = line.points.get(i - 1), b = line.points.get(i);
            double dx = b.getX() - a.getX(), dy = b.getY() - a.getY(), square = dx * dx + dy * dy;
            double f = square == 0 ? 0 : Math.clamp(((p.getX() - a.getX()) * dx + (p.getY() - a.getY()) * dy) / square, 0, 1);
            nearest = Math.min(nearest, Math.hypot(a.getX() + f * dx - p.getX(), a.getY() + f * dy - p.getY()));
        }
        return nearest;
    }
}
