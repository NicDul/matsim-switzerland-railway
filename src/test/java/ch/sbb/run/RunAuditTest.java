package ch.sbb.run;

import ch.sbb.matsim.contrib.railsim.RailsimUtils;
import ch.sbb.matsim.contrib.railsim.events.RailsimLinkStateChangeEvent;
import ch.sbb.matsim.contrib.railsim.events.RailsimTrainStateEvent;
import ch.sbb.matsim.contrib.railsim.qsimengine.resources.ResourceState;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.events.VehicleLeavesTrafficEvent;
import org.matsim.core.config.ConfigUtils;
import org.matsim.core.network.NetworkUtils;
import org.matsim.core.population.routes.RouteUtils;
import org.matsim.core.scenario.ScenarioUtils;
import org.matsim.pt.transitSchedule.api.Departure;
import org.matsim.pt.transitSchedule.api.TransitLine;
import org.matsim.pt.transitSchedule.api.TransitRoute;
import org.matsim.vehicles.VehicleType;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class RunAuditTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private RunAudit audit() {
        var config = ConfigUtils.createConfig();
        config.controller().setOutputDirectory(folder.getRoot().toString());
        var scenario = ScenarioUtils.createScenario(config);
        var network = scenario.getNetwork();
        var a = NetworkUtils.createAndAddNode(network, Id.createNodeId(1), new Coord(0, 0));
        var b = NetworkUtils.createAndAddNode(network, Id.createNodeId(2), new Coord(100, 0));
        var c = NetworkUtils.createAndAddNode(network, Id.createNodeId(3), new Coord(200, 0));
        var first = NetworkUtils.createAndAddLink(network, Id.createLinkId(1), a, b, 100, 20, 1, 1);
        var reverse = NetworkUtils.createAndAddLink(network, Id.createLinkId(2), b, a, 100, 20, 1, 1);
        var last = NetworkUtils.createAndAddLink(network, Id.createLinkId(3), b, c, 100, 20, 1, 1);
        RailsimUtils.setResourceId(first, "A");
        RailsimUtils.setResourceId(reverse, "A");
        RailsimUtils.setResourceId(last, "B");
        var vehicles = scenario.getTransitVehicles();
        var type = vehicles.getFactory().createVehicleType(Id.create(1, VehicleType.class));
        type.setLength(80);
        type.setMaximumVelocity(20);
        vehicles.addVehicleType(type);
        var train = vehicles.getFactory().createVehicle(Id.createVehicleId(1), type);
        vehicles.addVehicle(train);
        var schedule = scenario.getTransitSchedule();
        var f = schedule.getFactory();
        var line = f.createTransitLine(Id.create(1, TransitLine.class));
        var path = RouteUtils.createLinkNetworkRouteImpl(first.getId(), List.of(), last.getId());
        var route = f.createTransitRoute(Id.create(1, TransitRoute.class), path, List.of(), "rail");
        var trip = f.createDeparture(Id.create(1, Departure.class), 0);
        trip.setVehicleId(train.getId());
        route.addDeparture(trip);
        line.addRoute(route);
        schedule.addTransitLine(line);
        return new RunAudit(scenario, true);
    }

    private RailsimLinkStateChangeEvent reservation(int link, int train, ResourceState state) {
        return new RailsimLinkStateChangeEvent(1, Id.createLinkId(link), Id.createVehicleId(train), state);
    }

    private RailsimTrainStateEvent at(double time, int headLink, double head, int tailLink, double tail) {
        return new RailsimTrainStateEvent(time, time, Id.createVehicleId(1),
                Id.createLinkId(headLink), head, Id.createLinkId(tailLink), tail, 10, 0, 10, 0);
    }

    private RailsimTrainStateEvent body() {
        return at(2, 3, 20, 1, 40);
    }

    /** Start at the beginning of the route, then drive until both tracks are occupied. */
    private RunAudit onBothTracks() {
        var audit = audit();
        audit.handleEvent(reservation(1, 1, ResourceState.EXHAUSTED));
        audit.handleEvent(reservation(3, 1, ResourceState.EXHAUSTED));
        audit.handleEvent(at(0, 1, 85, 1, 5));
        audit.handleEvent(body());
        return audit;
    }

    private VehicleLeavesTrafficEvent leaves() {
        return new VehicleLeavesTrafficEvent(6, Id.createPersonId(1), Id.createLinkId(3), Id.createVehicleId(1), "rail", 1);
    }

    private void assertOnly(RunAudit audit, String... expected) throws IOException {
        var error = assertThrows(IllegalStateException.class, audit::close);
        String saved = Files.readString(folder.getRoot().toPath().resolve("audit.json"));
        assertTrue(error.getMessage().contains(saved));
        assertTrue(saved, saved.contains("\"passed\": false"));
        for (String count : expected) assertTrue(count + saved, saved.contains(count));
        long faults = saved.lines().filter(l -> l.matches("  \"\\w+\": [1-9]\\d*,?")).count();
        assertEquals(saved, expected.length, faults);
    }

    @Test public void oppositeDirectionsShareOnePhysicalTrack() throws IOException {
        var usual = Locale.getDefault();
        // These digits are not JSON.
        Locale.setDefault(Locale.forLanguageTag("ar-EG-u-nu-arab"));
        try {
            var audit = onBothTracks();
            audit.handleEvent(at(5, 3, 80, 3, 0));
            audit.handleEvent(reservation(1, 1, ResourceState.EMPTY));
            audit.handleEvent(reservation(2, 1, ResourceState.EMPTY));
            audit.handleEvent(leaves());
            audit.handleEvent(reservation(3, 1, ResourceState.EMPTY));
            audit.close();
        } finally {
            Locale.setDefault(usual);
        }
        String saved = Files.readString(folder.getRoot().toPath().resolve("audit.json"));
        assertTrue(saved, saved.contains("\"passed\": true"));
        assertTrue(saved, saved.contains("\"finished_trains\": 1"));
        assertTrue(saved, saved.contains("\"physical_tracks\": 2"));
        assertTrue(saved, saved.contains("\"train_states\": 3"));
    }

    @Test public void aFreeHeadDoesNotExcuseAnUnreservedTail() throws IOException {
        var audit = audit();
        audit.handleEvent(reservation(1, 1, ResourceState.EXHAUSTED));
        audit.handleEvent(reservation(3, 1, ResourceState.EXHAUSTED));
        audit.handleEvent(at(0, 1, 85, 1, 5));
        audit.handleEvent(reservation(2, 2, ResourceState.EXHAUSTED));
        audit.handleEvent(body());
        assertOnly(audit, "\"conflicting_owners\": 1", "\"unreserved\": 1", "\"open_at_end\": 2", "\"unfinished_trains\": 1");
    }

    @Test public void aTrackCannotBeReleasedUnderTheTail() throws IOException {
        var audit = onBothTracks();
        // The next position is clear of the first track. Only the release itself is wrong.
        audit.handleEvent(reservation(1, 1, ResourceState.EMPTY));
        audit.handleEvent(at(6, 3, 100, 3, 20));
        audit.handleEvent(leaves());
        audit.handleEvent(reservation(3, 1, ResourceState.EMPTY));
        assertOnly(audit, "\"released_under_train\": 1");
    }

    @Test public void aTrainCannotJumpAhead() throws IOException {
        var audit = onBothTracks();
        audit.handleEvent(at(3, 3, 100, 3, 20));
        audit.handleEvent(leaves());
        audit.handleEvent(reservation(1, 1, ResourceState.EMPTY));
        audit.handleEvent(reservation(3, 1, ResourceState.EMPTY));
        assertOnly(audit, "\"jumps\": 1");
    }

    @Test public void aTrainThatNeverRanFailsTheAudit() throws IOException {
        assertOnly(audit(), "\"unfinished_trains\": 1");
    }

    @Test public void leavingTrafficBeforeTheLastTrackIsNotAFinish() throws IOException {
        var audit = audit();
        audit.handleEvent(reservation(1, 1, ResourceState.EXHAUSTED));
        audit.handleEvent(at(0, 1, 85, 1, 5));
        audit.handleEvent(leaves());
        audit.handleEvent(reservation(1, 1, ResourceState.EMPTY));
        assertOnly(audit, "\"unfinished_trains\": 1", "\"released_under_train\": 1");
    }

    /** Two trains on the two arms of a diamond, which share node X only. */
    private RunAudit diamond(boolean zones) {
        var config = ConfigUtils.createConfig();
        config.controller().setOutputDirectory(folder.getRoot().toString());
        var scenario = ScenarioUtils.createScenario(config);
        var network = scenario.getNetwork();
        var x = NetworkUtils.createAndAddNode(network, Id.createNodeId("X"), new Coord(0, 0));
        var vehicles = scenario.getTransitVehicles();
        var type = vehicles.getFactory().createVehicleType(Id.create(1, VehicleType.class));
        type.setLength(80);
        type.setMaximumVelocity(20);
        vehicles.addVehicleType(type);
        var f = scenario.getTransitSchedule().getFactory();
        var line = f.createTransitLine(Id.create(1, TransitLine.class));
        for (int train = 1; train <= 2; train++) {
            var a = NetworkUtils.createAndAddNode(network, Id.createNodeId("a" + train), new Coord(-100, train));
            var b = NetworkUtils.createAndAddNode(network, Id.createNodeId("b" + train), new Coord(100, -train));
            var in = NetworkUtils.createAndAddLink(network, Id.createLinkId(10 * train + 1), a, x, 100, 20, 1, 1);
            var out = NetworkUtils.createAndAddLink(network, Id.createLinkId(10 * train + 2), x, b, 100, 20, 1, 1);
            for (var link : List.of(in, out)) {
                RailsimUtils.setResourceId(link, link.getId().toString());
                if (zones) link.getAttributes().putAttribute(FoulingPoints.ZONES, "X");
            }
            var vehicle = vehicles.getFactory().createVehicle(Id.createVehicleId(train), type);
            vehicles.addVehicle(vehicle);
            var path = RouteUtils.createLinkNetworkRouteImpl(in.getId(), List.of(), out.getId());
            var route = f.createTransitRoute(Id.create(train, TransitRoute.class), path, List.of(), "rail");
            var trip = f.createDeparture(Id.create(train, Departure.class), 0);
            trip.setVehicleId(vehicle.getId());
            route.addDeparture(trip);
            line.addRoute(route);
        }
        scenario.getTransitSchedule().addTransitLine(line);
        return new RunAudit(scenario, false);
    }

    private void cross(RunAudit audit, int train, double from) {
        int in = 10 * train + 1, out = 10 * train + 2;
        var id = Id.createVehicleId(train);
        audit.handleEvent(reservation(in, train, ResourceState.EXHAUSTED));
        audit.handleEvent(new RailsimTrainStateEvent(from, from, id, Id.createLinkId(in), 100, Id.createLinkId(in), 20, 10, 0, 10, 0));
        audit.handleEvent(reservation(out, train, ResourceState.EXHAUSTED));
        audit.handleEvent(new RailsimTrainStateEvent(from, from, id, Id.createLinkId(out), 0, Id.createLinkId(in), 20, 10, 0, 10, 0));
    }

    private void clear(RunAudit audit, int train, double from) {
        int in = 10 * train + 1, out = 10 * train + 2;
        var id = Id.createVehicleId(train);
        audit.handleEvent(new RailsimTrainStateEvent(from + 8, from + 8, id, Id.createLinkId(out), 80, Id.createLinkId(out), 0, 10, 0, 10, 0));
        audit.handleEvent(reservation(in, train, ResourceState.EMPTY));
        audit.handleEvent(new RailsimTrainStateEvent(from + 10, from + 10, id, Id.createLinkId(out), 100, Id.createLinkId(out), 20, 10, 0, 10, 0));
        audit.handleEvent(new VehicleLeavesTrafficEvent(from + 10, Id.createPersonId(train), Id.createLinkId(out), id, "rail", 1));
        audit.handleEvent(reservation(out, train, ResourceState.EMPTY));
    }

    @Test public void trainsMayUseADiamondOneAfterTheOther() throws IOException {
        var audit = diamond(true);
        for (int train = 1; train <= 2; train++) {
            cross(audit, train, 20 * train);
            clear(audit, train, 20 * train);
        }
        audit.close();
        String saved = Files.readString(folder.getRoot().toPath().resolve("audit.json"));
        assertTrue(saved, saved.contains("\"crossings\": 1, \"clearance_zones\": 1"));
    }

    @Test public void twoTrainsOnOneDiamondAreCountedOnce() throws IOException {
        var audit = diamond(false);
        cross(audit, 1, 10);
        cross(audit, 2, 11);
        clear(audit, 1, 10);
        clear(audit, 2, 11);
        audit.close();
        String saved = Files.readString(folder.getRoot().toPath().resolve("audit.json"));
        // Without clearance zones nothing keeps them apart. The count is a finding, not a failure.
        assertTrue(saved, saved.contains("\"passed\": true"));
        assertTrue(saved, saved.contains("\"shared_crossings\": 1"));
    }

    @Test public void withClearanceZonesASharedDiamondFails() throws IOException {
        var audit = diamond(true);
        cross(audit, 1, 10);
        cross(audit, 2, 11);
        clear(audit, 1, 10);
        clear(audit, 2, 11);
        assertOnly(audit, "\"shared_crossings\": 1", "\"fouled_zones\": 4");
    }

    @Test public void aTrainBesideAnOccupiedZoneIsReported() throws IOException {
        var audit = diamond(true);
        cross(audit, 1, 10);
        // The second train only stands in front of the crossing.
        audit.handleEvent(reservation(21, 2, ResourceState.EXHAUSTED));
        audit.handleEvent(reservation(21, 2, ResourceState.EMPTY));
        clear(audit, 1, 10);
        cross(audit, 2, 30);
        clear(audit, 2, 30);
        assertOnly(audit, "\"fouled_zones\": 2");
    }

    @Test public void wrongLengthAndUnknownPositionAreReported() throws IOException {
        var audit = onBothTracks();
        audit.handleEvent(at(3, 3, 30, 1, 40));
        audit.handleEvent(at(4, 3, Double.NaN, 1, 40));
        audit.handleEvent(new RailsimTrainStateEvent(4, 4, Id.createVehicleId(9),
                Id.createLinkId(3), 20, Id.createLinkId(1), 40, 10, 0, 10, 0));
        assertOnly(audit, "\"wrong_length\": 2", "\"jumps\": 1", "\"off_route\": 1", "\"open_at_end\": 2",
                "\"unfinished_trains\": 1");
    }
}
