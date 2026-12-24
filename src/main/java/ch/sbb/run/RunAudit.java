package ch.sbb.run;

import ch.sbb.matsim.contrib.railsim.RailsimUtils;
import ch.sbb.matsim.contrib.railsim.events.RailsimLinkStateChangeEvent;
import ch.sbb.matsim.contrib.railsim.events.RailsimTrainStateEvent;
import ch.sbb.matsim.contrib.railsim.qsimengine.resources.ResourceState;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.Scenario;
import org.matsim.api.core.v01.events.Event;
import org.matsim.api.core.v01.events.VehicleLeavesTrafficEvent;
import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.network.Node;
import org.matsim.core.events.algorithms.EventWriterXML;
import org.matsim.core.events.handler.BasicEventHandler;
import org.matsim.vehicles.Vehicle;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Check ownership while events are in order. Remember one owner per physical track
 * and one cursor per trip, so a full day uses the same memory as a short run.
 * The run passes only if every scheduled train was followed to the end of its route.
 * Trains that share a crossing are always counted. They fail the run only if it uses clearance zones,
 * because nothing else in the program keeps them apart (see {@link FoulingPoints}).
 * Only the calls needed to replay punctuality are written to the event file.
 */
final class RunAudit implements BasicEventHandler, AutoCloseable {
    private static final Logger log = LogManager.getLogger(RunAudit.class);
    private static final double EPSILON = 1e-4;
    /** RailSim rounds the exact time of a position to a millisecond. */
    private static final double CLOCK = 1e-3;
    private static final int EXAMPLES = 20;

    /** Names are the keys in audit.json. Any count above zero fails the run, except as noted above. */
    private enum Violation {
        conflicting_owners, unreserved, released_under_train, open_at_end, off_route, wrong_length, jumps, shared_crossings, fouled_zones,
        unfinished_trains
    }

    private final Map<Id<Link>, Track> tracks = new HashMap<>();
    private final Map<Id<Vehicle>, Journey> journeys = new HashMap<>();
    private final long[] violations = new long[Violation.values().length];
    private final Path output;
    private final boolean writeCalls;
    private final int physicalTracks, crossings, clearanceZones;
    private EventWriterXML calls;
    private long changes, states, covered, open, finished, examples;

    private static final class Track {
        Id<Vehicle> owner;
        final List<List<Track>> zones = new ArrayList<>(0);
    }

    /** A node where two trains can meet without sharing a track, such as a diamond crossing. */
    private static final class Crossing {
        final List<Journey> bodies = new ArrayList<>(2);
    }

    /** The crossing, if any, lies at the start of the segment. */
    private record Segment(Id<Link> id, double length, Track track, Crossing crossing) {}

    private static final class Journey {
        final Segment[] path;
        final double length;
        final double maxSpeed;
        int head;
        double position;
        double time = Double.NaN;
        boolean finished;

        Journey(Segment[] path, double length, double maxSpeed) {
            this.path = path;
            this.length = length;
            this.maxSpeed = maxSpeed;
        }
    }

    RunAudit(Scenario scenario, boolean writeCalls) {
        this.writeCalls = writeCalls;
        output = Path.of(scenario.getConfig().controller().getOutputDirectory());
        var resources = new HashMap<String, Track>();
        var segments = new HashMap<Id<Link>, Segment>();
        for (var link : scenario.getNetwork().getLinks().values()) {
            if (RailsimUtils.getTrainCapacity(link) != 1)
                throw new IllegalArgumentException("The streaming audit requires unit capacity on every track");
            String key = Objects.requireNonNull(RailsimUtils.getResourceId(link));
            Track track = resources.computeIfAbsent(key, ignored -> new Track());
            tracks.put(link.getId(), track);
        }
        var zones = new HashMap<String, List<Track>>();
        var nodes = new HashMap<Id<Node>, Crossing>();
        for (var link : scenario.getNetwork().getLinks().values()) {
            var node = link.getFromNode();
            var crossing = isCrossing(node) ? nodes.computeIfAbsent(node.getId(), ignored -> new Crossing()) : null;
            Track track = tracks.get(link.getId());
            for (String name : FoulingPoints.zones(link)) {
                var zone = zones.computeIfAbsent(name, ignored -> new ArrayList<>());
                if (zone.contains(track)) continue;
                zone.add(track);
                track.zones.add(zone);
            }
            segments.put(link.getId(), new Segment(link.getId(), link.getLength(), track, crossing));
        }
        physicalTracks = resources.size();
        crossings = nodes.size();
        clearanceZones = zones.size();
        var vehicles = scenario.getTransitVehicles().getVehicles();
        for (var line : scenario.getTransitSchedule().getTransitLines().values()) {
            for (var route : line.getRoutes().values()) {
                var ids = new ArrayList<Id<Link>>();
                ids.add(route.getRoute().getStartLinkId());
                ids.addAll(route.getRoute().getLinkIds());
                ids.add(route.getRoute().getEndLinkId());
                var path = ids.stream().map(segments::get).map(Objects::requireNonNull).toArray(Segment[]::new);
                for (var departure : route.getDepartures().values()) {
                    var id = departure.getVehicleId();
                    var type = vehicles.get(id).getType();
                    if (journeys.put(id, new Journey(path, type.getLength(), type.getMaximumVelocity())) != null)
                        throw new IllegalArgumentException("Expected one vehicle per trip: " + id);
                }
            }
        }
    }

    /** Four tracks meet, so two trains can pass with no track in common. At a simple switch both need the stem. */
    static boolean isCrossing(Node node) {
        return Stream.concat(node.getInLinks().values().stream(), node.getOutLinks().values().stream())
                .map(RailsimUtils::getResourceId).distinct().limit(4).count() == 4;
    }

    @Override
    public void handleEvent(Event event) {
        switch (event) {
            case RailsimLinkStateChangeEvent change -> reservation(change);
            case RailsimTrainStateEvent state -> checkBody(state);
            default -> {
                if (event instanceof VehicleLeavesTrafficEvent leave) finish(leave);
                if (writeCalls) switch (event.getEventType()) {
                    case "TransitDriverStarts", "VehicleArrivesAtFacility", "VehicleDepartsAtFacility",
                            "vehicle enters traffic", "vehicle leaves traffic", "stuckAndAbort" -> {
                        // MATSim creates and cleans the output folder during startup.
                        if (calls == null) calls = new EventWriterXML(output.resolve("calls.events.xml.gz").toString());
                        calls.handleEvent(event);
                    }
                }
            }
        }
    }

    private void violation(Violation kind, double time, Object train, Object where) {
        violations[kind.ordinal()]++;
        if (examples++ < EXAMPLES) log.error("Rail audit: {} at {} s, train {}, {}", kind, time, train, where);
    }

    private void reservation(RailsimLinkStateChangeEvent event) {
        if (Boolean.TRUE.equals(event.getDLA())) return;
        changes++;
        var vehicle = event.getVehicleId();
        Track track = tracks.get(event.getLinkId());
        if (track.owner != null && !track.owner.equals(vehicle))
            violation(Violation.conflicting_owners, event.getTime(), vehicle, event.getLinkId() + " held by " + track.owner);
        // Releasing a track reports EMPTY for both directions of the same resource.
        var next = event.getState() == ResourceState.EMPTY ? null : vehicle;
        if (track.owner == null && next != null) open++;
        if (track.owner != null && next == null) {
            open--;
            if (vehicle.equals(track.owner) && standsOn(journeys.get(vehicle), track))
                violation(Violation.released_under_train, event.getTime(), vehicle, event.getLinkId());
        }
        track.owner = next;
        if (next != null) for (var zone : track.zones) for (Track beside : zone)
            if (beside.owner != null && !beside.owner.equals(next))
                violation(Violation.fouled_zones, event.getTime(), vehicle, event.getLinkId() + " beside " + beside.owner);
    }

    /** The engine reports a position just before it gives a track back, so the last body is current. */
    private static boolean standsOn(Journey trip, Track track) {
        if (trip == null || trip.finished || Double.isNaN(trip.time)) return false;
        double front = trip.position;
        double remaining = trip.length;
        for (int i = trip.head; i >= 0 && remaining > EPSILON; i--) {
            if (trip.path[i].track == track && Math.min(front, remaining) > EPSILON) return true;
            remaining -= front;
            if (i != 0) front = trip.path[i - 1].length;
        }
        return false;
    }

    private void checkBody(RailsimTrainStateEvent event) {
        states++;
        var vehicle = event.getVehicleId();
        var trip = journeys.get(vehicle);
        int head = trip == null || trip.finished ? Integer.MAX_VALUE : trip.head;
        // Reversing puts the head at the previous tail and can skip several links.
        while (trip != null && head < trip.path.length && !trip.path[head].id.equals(event.getHeadLink())) head++;
        if (trip == null || head >= trip.path.length || event.getHeadPosition() > trip.path[head].length + EPSILON) {
            violation(Violation.off_route, event.getTime(), vehicle, event.getHeadLink());
            return;
        }
        if (jumped(trip, head, event)) violation(Violation.jumps, event.getTime(), vehicle, event.getHeadLink());
        int previous = trip.head;
        trip.head = head;
        trip.position = event.getHeadPosition();
        trip.time = event.getExactTime();
        for (int i = previous + 1; i <= head; i++) enterCrossing(trip, i, event);

        double front = event.getHeadPosition();
        double length = 0;
        for (int i = trip.head; i >= 0; i--) {
            var piece = trip.path[i];
            boolean tail = piece.id.equals(event.getTailLink());
            double back = tail ? event.getTailPosition() : 0;
            length += front - back;
            // At insertion the tail may still lie behind the first mapped link.
            if (Math.min(front, piece.length) > Math.max(back, 0) + EPSILON) {
                covered++;
                if (!vehicle.equals(piece.track.owner))
                    violation(Violation.unreserved, event.getTime(), vehicle, piece.id + " held by " + piece.track.owner);
            }
            if (tail) {
                if (!(Math.abs(length - trip.length) < EPSILON))
                    violation(Violation.wrong_length, event.getTime(), vehicle, length + " m instead of " + trip.length);
                return;
            }
            if (i != 0) front = trip.path[i - 1].length;
        }
        violation(Violation.off_route, event.getTime(), vehicle, event.getTailLink());
    }

    /** Count each meeting once, when the second head reaches the crossing. */
    private void enterCrossing(Journey trip, int index, RailsimTrainStateEvent event) {
        Crossing crossing = trip.path[index].crossing;
        if (crossing == null || !covers(trip, crossing)) return;
        crossing.bodies.removeIf(other -> other == trip || !covers(other, crossing));
        if (!crossing.bodies.isEmpty())
            violation(Violation.shared_crossings, event.getTime(), event.getVehicleId(),
                    trip.path[index].id + " with a train on " + crossing.bodies.getFirst().path[crossing.bodies.getFirst().head].id);
        crossing.bodies.add(trip);
    }

    /** From the moment the head reaches the crossing until the tail has passed it. Turning round there is no passage. */
    private static boolean covers(Journey trip, Crossing crossing) {
        if (trip.finished) return false;
        double behind = trip.position;
        for (int i = trip.head; i > 0 && behind < trip.length - EPSILON; i--) {
            if (trip.path[i].crossing == crossing && trip.path[i].track != trip.path[i - 1].track) return true;
            behind += trip.path[i - 1].length;
        }
        return false;
    }

    /** A head may only advance by what the train can drive. Turning round moves it by the train length. */
    private static boolean jumped(Journey trip, int head, RailsimTrainStateEvent event) {
        if (Double.isNaN(trip.time)) return head != 0;
        double moved = event.getHeadPosition() - trip.position;
        for (int i = trip.head; i < head; i++) {
            moved += trip.path[i].length;
            if (trip.path[i].track == trip.path[i + 1].track && i == trip.head)
                moved -= 2 * (trip.path[i].length - trip.position) + trip.length;
        }
        double possible = trip.maxSpeed * (event.getExactTime() - trip.time + CLOCK);
        return !(moved >= -EPSILON && moved <= possible + EPSILON);
    }

    private void finish(VehicleLeavesTrafficEvent event) {
        var trip = journeys.get(event.getVehicleId());
        if (trip == null || trip.finished || trip.head != trip.path.length - 1) return;
        trip.finished = true;
        finished++;
    }

    @Override
    public void close() {
        if (calls != null) calls.closeFile();
        violations[Violation.open_at_end.ordinal()] = open;
        violations[Violation.unfinished_trains.ordinal()] = journeys.size() - finished;
        boolean passed = !journeys.isEmpty() && states > 0 && changes > 0 && covered > 0;
        var faults = new StringBuilder();
        for (var kind : Violation.values()) {
            passed &= violations[kind.ordinal()] == 0 || kind == Violation.shared_crossings && clearanceZones == 0;
            faults.append(String.format(Locale.ROOT, ",%n  \"%s\": %d", kind, violations[kind.ordinal()]));
        }
        String summary = String.format(Locale.ROOT, """
                {
                  "passed": %b,
                  "scheduled_trains": %d, "finished_trains": %d, "physical_tracks": %d, "crossings": %d, "clearance_zones": %d,
                  "train_states": %d, "track_updates": %d, "occupied_segments": %d%s
                }
                """, passed, journeys.size(), finished, physicalTracks, crossings, clearanceZones, states, changes, covered, faults);
        try {
            Files.writeString(output.resolve("audit.json"), summary);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (!passed) throw new IllegalStateException("Rail audit failed: " + summary);
    }
}
