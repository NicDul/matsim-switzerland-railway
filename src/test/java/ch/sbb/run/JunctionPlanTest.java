package ch.sbb.run;

import org.junit.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.Scenario;
import org.matsim.api.core.v01.network.Link;
import org.matsim.core.config.ConfigUtils;
import org.matsim.core.network.NetworkUtils;
import org.matsim.core.population.routes.RouteUtils;
import org.matsim.core.scenario.ScenarioUtils;
import org.matsim.pt.transitSchedule.api.Departure;
import org.matsim.pt.transitSchedule.api.TransitLine;
import org.matsim.pt.transitSchedule.api.TransitRoute;
import org.matsim.pt.transitSchedule.api.TransitRouteStop;
import org.matsim.pt.transitSchedule.api.TransitStopFacility;
import org.matsim.vehicles.VehicleType;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class JunctionPlanTest {
    private final Scenario scenario = ScenarioUtils.createScenario(ConfigUtils.createConfig());
    private int trains;

    /** Both directions of a track: "x" and "-x". */
    private void track(String id, double length, String zone) {
        var net = scenario.getNetwork();
        var a = NetworkUtils.createAndAddNode(net, Id.createNodeId(id + " a"), new Coord(0, 0));
        var b = NetworkUtils.createAndAddNode(net, Id.createNodeId(id + " b"), new Coord(length, 0));
        for (Link link : List.of(NetworkUtils.createAndAddLink(net, Id.createLinkId(id), a, b, length, 25, 1, 1),
                NetworkUtils.createAndAddLink(net, Id.createLinkId("-" + id), b, a, length, 25, 1, 1))) {
            ch.sbb.matsim.contrib.railsim.RailsimUtils.setResourceId(link, id);
            if (zone != null) link.getAttributes().putAttribute("clearanceZones", zone);
        }
    }

    /** A train that runs from the first to the last of these links without a stop. */
    private Id<Departure> train(double leaves, double arrives, String... links) {
        trains++;
        var vehicles = scenario.getTransitVehicles();
        var type = vehicles.getFactory().createVehicleType(Id.create(trains, VehicleType.class));
        type.setLength(100);
        type.setMaximumVelocity(25);
        vehicles.addVehicleType(type);
        var vehicle = vehicles.getFactory().createVehicle(Id.createVehicleId(trains), type);
        vehicles.addVehicle(vehicle);
        var schedule = scenario.getTransitSchedule();
        var f = schedule.getFactory();
        var stops = new ArrayList<TransitRouteStop>();
        for (boolean first : new boolean[]{true, false}) {
            var stop = f.createTransitStopFacility(Id.create(trains + "-" + first, TransitStopFacility.class), new Coord(0, 0), false);
            stop.setLinkId(Id.createLinkId(first ? links[0] : links[links.length - 1]));
            schedule.addStopFacility(stop);
            stops.add(f.createTransitRouteStop(stop, first ? 0 : arrives - leaves, first ? 0 : arrives - leaves));
        }
        var line = f.createTransitLine(Id.create(trains, TransitLine.class));
        var route = f.createTransitRoute(Id.create(trains, TransitRoute.class),
                RouteUtils.createNetworkRoute(Stream.of(links).map(Id::createLinkId).toList()), stops, "rail");
        var departure = f.createDeparture(Id.create(trains, Departure.class), leaves);
        departure.setVehicleId(vehicle.getId());
        route.addDeparture(departure);
        line.addRoute(route);
        schedule.addTransitLine(line);
        return departure.getId();
    }

    private Departure departure(Id<Departure> id) {
        return scenario.getTransitSchedule().getTransitLines().values().stream().flatMap(line -> line.getRoutes().values().stream())
                .map(route -> route.getDepartures().get(id)).filter(java.util.Objects::nonNull).findFirst().orElseThrow();
    }

    private static List<Id<Departure>> departures(List<JunctionPlan.Turn> turns) {
        return turns.stream().map(JunctionPlan.Turn::departure).toList();
    }

    @Test
    public void theTrainOnTheSingleTrackClearsItForTheOneThatWaits() {
        for (String platform : new String[]{"w1", "w2", "e1", "e2"}) track(platform, 400, null);
        track("west", 50, "W");
        track("line", 3000, null);
        track("east", 50, "E");
        var first = train(0, 300, "w1", "west", "line", "east", "e1");
        // Due to leave before the oncoming train has arrived at an even pace.
        var next = train(250, 550, "e2", "-east", "-line", "-west", "w2");
        var plan = JunctionPlan.of(scenario);

        var goals = plan.goals(departure(first), 1);
        assertEquals(1, goals.size());
        assertEquals(3, goals.getFirst().lastLink());
        assertEquals(250, goals.getFirst().deadline(), 0);
        assertTrue(plan.goals(departure(next), 1).isEmpty());
        assertEquals(List.of(first), departures(plan.waitsFor(next, "E", 1, 200)));
        assertTrue(plan.waitsFor(first, "E", 3, 200).isEmpty());
        assertTrue(plan.waitsFor(first, "W", 1, 0).isEmpty());
    }

    @Test
    public void theTrainDueFirstFurtherOnGoesFirstAtBothJunctions() {
        for (String branch : new String[]{"a", "b", "c", "d"}) track(branch, 400, null);
        track("in", 50, "IN");
        track("line", 10_000, null);
        track("out", 50, "OUT");
        // The slow train passes the first junction a little earlier but the second one much later.
        var slow = train(0, 1200, "a", "in", "line", "out", "c");
        var fast = train(10, 580, "b", "in", "line", "out", "d");
        var plan = JunctionPlan.of(scenario);

        assertTrue(plan.goals(departure(slow), 1).isEmpty());
        assertEquals(List.of(fast), departures(plan.waitsFor(slow, "IN", 1, 0)));
        assertTrue(plan.waitsFor(fast, "IN", 1, 10).isEmpty());
        assertEquals("has time to wait for a late train", List.of(fast), departures(plan.waitsFor(slow, "IN", 1, 100)));
        assertTrue("does not wait for ever", plan.waitsFor(slow, "IN", 1, 200).isEmpty());
        assertTrue("asks for another part of its route", plan.waitsFor(slow, "IN", 2, 0).isEmpty());
    }

    @Test
    public void aTrainHeldAtATimingPointAlsoLeavesTheJunctionLater() {
        for (String branch : new String[]{"a", "b", "c", "d"}) track(branch, 400, null);
        track("in", 50, "IN");
        track("line", 10_000, null);
        var held = train(0, 1200, "a", "in", "line", "c");
        departure(held).getAttributes().putAttribute("rail.timingPoint.1", "in@300");
        var next = train(305, 1800, "b", "in", "line", "d");
        var plan = JunctionPlan.of(scenario);

        // Without the hold it would be gone long before the next one comes.
        assertEquals(1, plan.goals(departure(held), 1).size());
        assertTrue(plan.goals(departure(held), 1).getFirst().deadline() >= 305);
        assertEquals(List.of(held), departures(plan.waitsFor(next, "IN", 1, 304)));
    }
}
