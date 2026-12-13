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
import org.matsim.core.config.ConfigUtils;
import org.matsim.core.network.NetworkUtils;
import org.matsim.core.population.routes.RouteUtils;
import org.matsim.core.scenario.ScenarioUtils;
import org.matsim.pt.transitSchedule.api.Departure;
import org.matsim.pt.transitSchedule.api.TransitLine;
import org.matsim.pt.transitSchedule.api.TransitRoute;
import org.matsim.vehicles.VehicleType;

import java.util.List;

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
        return new RunAudit(scenario);
    }

    private RailsimLinkStateChangeEvent reservation(int link, int train, ResourceState state) {
        return new RailsimLinkStateChangeEvent(1, Id.createLinkId(link), Id.createVehicleId(train), state);
    }

    private RailsimTrainStateEvent body() {
        return new RailsimTrainStateEvent(1, 1, Id.createVehicleId(1),
                Id.createLinkId(3), 20, Id.createLinkId(1), 40, 10, 0, 10, 0);
    }

    @Test public void oppositeDirectionsShareOnePhysicalTrack() {
        var audit = audit();
        audit.handleEvent(reservation(1, 1, ResourceState.EXHAUSTED));
        audit.handleEvent(reservation(3, 1, ResourceState.EXHAUSTED));
        audit.handleEvent(body());
        audit.handleEvent(reservation(1, 1, ResourceState.EMPTY));
        audit.handleEvent(reservation(2, 1, ResourceState.EMPTY));
        audit.handleEvent(reservation(3, 1, ResourceState.EMPTY));
        audit.close();
    }

    @Test public void aFreeHeadDoesNotExcuseAnUnreservedTail() {
        var audit = audit();
        audit.handleEvent(reservation(1, 1, ResourceState.EXHAUSTED));
        audit.handleEvent(reservation(3, 1, ResourceState.EXHAUSTED));
        audit.handleEvent(reservation(2, 2, ResourceState.EXHAUSTED));
        audit.handleEvent(body());
        var error = assertThrows(IllegalStateException.class, audit::close);
        assertTrue(error.getMessage().contains("\"unreserved\": 1"));
        assertTrue(error.getMessage().contains("\"conflicting_owners\": 1"));
        assertTrue(error.getMessage().contains("\"open_at_end\": 2"));
    }
}
