package ch.sbb.run;

import ch.sbb.matsim.contrib.railsim.RailsimUtils;
import ch.sbb.matsim.contrib.railsim.events.RailsimLinkStateChangeEvent;
import ch.sbb.matsim.contrib.railsim.events.RailsimTrainStateEvent;
import ch.sbb.matsim.contrib.railsim.qsimengine.resources.ResourceState;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.Scenario;
import org.matsim.api.core.v01.events.Event;
import org.matsim.api.core.v01.network.Link;
import org.matsim.core.events.algorithms.EventWriterXML;
import org.matsim.core.events.handler.BasicEventHandler;
import org.matsim.vehicles.Vehicle;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Check ownership while events are in order. Remember one owner per physical track
 * and one cursor per trip, so a full day uses the same memory as a short run.
 * Only the calls needed to replay punctuality are written to the event file.
 */
final class RunAudit implements BasicEventHandler, AutoCloseable {
    private static final double EPSILON = 1e-4;
    private final Map<Id<Link>, Track> tracks = new HashMap<>();
    private final Map<Id<Vehicle>, Journey> journeys = new HashMap<>();
    private final Path output;
    private EventWriterXML calls;
    private long changes, states, covered, unreserved, conflicts, offRoute, badLength, open;

    private static final class Track {
        Id<Vehicle> owner;
    }

    private record Segment(Id<Link> id, double length, Track track) {}

    private static final class Journey {
        final Segment[] path;
        final double length;
        int head;

        Journey(Segment[] path, double length) {
            this.path = path;
            this.length = length;
        }
    }

    RunAudit(Scenario scenario) {
        output = Path.of(scenario.getConfig().controller().getOutputDirectory());
        var resources = new HashMap<String, Track>();
        var segments = new HashMap<Id<Link>, Segment>();
        for (var link : scenario.getNetwork().getLinks().values()) {
            if (RailsimUtils.getTrainCapacity(link) != 1)
                throw new IllegalArgumentException("The streaming audit requires unit capacity on every track");
            String key = Objects.requireNonNull(RailsimUtils.getResourceId(link));
            Track track = resources.computeIfAbsent(key, ignored -> new Track());
            tracks.put(link.getId(), track);
            segments.put(link.getId(), new Segment(link.getId(), link.getLength(), track));
        }
        var vehicles = scenario.getTransitVehicles().getVehicles();
        for (var line : scenario.getTransitSchedule().getTransitLines().values()) {
            for (var route : line.getRoutes().values()) {
                var ids = new ArrayList<Id<Link>>();
                ids.add(route.getRoute().getStartLinkId());
                ids.addAll(route.getRoute().getLinkIds());
                ids.add(route.getRoute().getEndLinkId());
                var path = ids.stream().map(segments::get).toArray(Segment[]::new);
                for (var departure : route.getDepartures().values()) {
                    var id = departure.getVehicleId();
                    var journey = new Journey(path, vehicles.get(id).getType().getLength());
                    if (journeys.put(id, journey) != null)
                        throw new IllegalArgumentException("Expected one vehicle per trip: " + id);
                }
            }
        }
    }

    @Override
    public void handleEvent(Event event) {
        switch (event) {
            case RailsimLinkStateChangeEvent change -> reservation(change);
            case RailsimTrainStateEvent state -> checkBody(state);
            default -> {
                switch (event.getEventType()) {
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

    private void reservation(RailsimLinkStateChangeEvent event) {
        if (Boolean.TRUE.equals(event.getDLA())) return;
        changes++;
        Track track = tracks.get(event.getLinkId());
        if (track.owner != null && !track.owner.equals(event.getVehicleId())) conflicts++;
        // Releasing a track reports EMPTY for both directions of the same resource.
        var next = event.getState() == ResourceState.EMPTY ? null : event.getVehicleId();
        if (track.owner == null && next != null) open++;
        if (track.owner != null && next == null) open--;
        track.owner = next;
    }

    private void checkBody(RailsimTrainStateEvent event) {
        states++;
        var vehicle = event.getVehicleId();
        var trip = journeys.get(vehicle);
        // Reversing puts the head at the previous tail and can skip several links.
        while (trip.head < trip.path.length && !trip.path[trip.head].id.equals(event.getHeadLink())) trip.head++;
        if (trip.head == trip.path.length) {
            offRoute++;
            return;
        }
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
                if (!vehicle.equals(piece.track.owner)) unreserved++;
            }
            if (tail) {
                if (!(Math.abs(length - trip.length) < EPSILON)) badLength++;
                return;
            }
            if (i != 0) front = trip.path[i - 1].length;
        }
        offRoute++;
    }

    @Override
    public void close() {
        if (calls != null) calls.closeFile();
        String summary = """
                {
                  "train_states": %d, "track_updates": %d, "occupied_segments": %d,
                  "conflicting_owners": %d, "unreserved": %d, "open_at_end": %d,
                  "off_route": %d, "wrong_length": %d
                }
                """.formatted(states, changes, covered, conflicts, unreserved, open, offRoute, badLength);
        try {
            Files.writeString(output.resolve("audit.json"), summary);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (states == 0 || changes == 0 || covered == 0 || conflicts + unreserved + offRoute + badLength + open != 0)
            throw new IllegalStateException("Rail audit failed: " + summary);
    }
}
