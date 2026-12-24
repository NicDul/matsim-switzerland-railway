package ch.sbb.run;

import org.junit.Test;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.Scenario;
import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.network.Node;
import org.matsim.core.config.ConfigUtils;
import org.matsim.core.network.NetworkUtils;
import org.matsim.core.population.routes.RouteUtils;
import org.matsim.core.scenario.ScenarioUtils;
import org.matsim.pt.transitSchedule.api.Departure;
import org.matsim.pt.transitSchedule.api.TransitLine;
import org.matsim.pt.transitSchedule.api.TransitRoute;
import org.matsim.pt.transitSchedule.api.TransitStopFacility;
import org.matsim.vehicles.VehicleType;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class FoulingPointsTest {
    private final Scenario scenario = ScenarioUtils.createScenario(ConfigUtils.createConfig());
    private int trains;

    private void node(String id, double x, double y) {
        NetworkUtils.createAndAddNode(scenario.getNetwork(), Id.createNodeId(id), new Coord(x, y));
    }

    /** Both directions of a track, named after their nodes. */
    private void track(String a, String b) {
        var nodes = scenario.getNetwork().getNodes();
        Node from = nodes.get(Id.createNodeId(a)), to = nodes.get(Id.createNodeId(b));
        double length = NetworkUtils.getEuclideanDistance(from.getCoord(), to.getCoord());
        NetworkUtils.createAndAddLink(scenario.getNetwork(), Id.createLinkId(a + b), from, to, length, 20, 1, 1);
        NetworkUtils.createAndAddLink(scenario.getNetwork(), Id.createLinkId(b + a), to, from, length, 20, 1, 1);
    }

    private Departure train(double length, String... links) {
        trains++;
        var vehicles = scenario.getTransitVehicles();
        var type = vehicles.getFactory().createVehicleType(Id.create(trains, VehicleType.class));
        type.setLength(length);
        vehicles.addVehicleType(type);
        var vehicle = vehicles.getFactory().createVehicle(Id.createVehicleId(trains), type);
        vehicles.addVehicle(vehicle);
        var f = scenario.getTransitSchedule().getFactory();
        var line = f.createTransitLine(Id.create(trains, TransitLine.class));
        var path = RouteUtils.createNetworkRoute(Stream.of(links).map(Id::createLinkId).toList());
        var route = f.createTransitRoute(Id.create(trains, TransitRoute.class), path, List.of(), "rail");
        var departure = f.createDeparture(Id.create(trains, Departure.class), 0);
        departure.setVehicleId(vehicle.getId());
        route.addDeparture(departure);
        line.addRoute(route);
        scenario.getTransitSchedule().addTransitLine(line);
        return departure;
    }

    private Link link(String id) {
        return scenario.getNetwork().getLinks().get(Id.createLinkId(id));
    }

    private List<String> path(int train) {
        var route = scenario.getTransitSchedule().getTransitLines().get(Id.create(train, TransitLine.class))
                .getRoutes().get(Id.create(train, TransitRoute.class)).getRoute();
        return Stream.of(Stream.of(route.getStartLinkId()), route.getLinkIds().stream(), Stream.of(route.getEndLinkId()))
                .flatMap(s -> s).map(Object::toString).toList();
    }

    /** The branch leaves at 1 in 10: the tracks are 3.5 m apart after 35 m on the main track. */
    private void turnout() {
        node("A", -500, 0);
        node("S", 0, 0);
        node("B", 1000, 0);
        node("C", 1000, 100);
        track("A", "S");
        track("S", "B");
        track("S", "C");
    }

    @Test public void aTurnoutIsCutWhereTheBranchesAreClear() {
        turnout();
        train(100, "AS", "SB");
        train(100, "CS", "SA");
        FoulingPoints.apply(scenario, 3.5, 3);
        assertEquals(36, link("SB<").getLength(), 1.01);
        assertEquals(link("SB<").getLength(), link("BS>").getLength(), 0);
        assertEquals(1000, link("SB<").getLength() + link("SB").getLength(), 1e-9);
        assertEquals(link("SB").getLength(), link("BS").getLength(), 0);
        assertEquals(Set.of("S"), FoulingPoints.zones(link("SB<")));
        assertEquals(Set.of("S"), FoulingPoints.zones(link("CS>")));
        // Both trains need the stem anyway.
        assertEquals(Set.of(), FoulingPoints.zones(link("AS")));
        assertEquals(Set.of(), FoulingPoints.zones(link("SB")));
        assertEquals(List.of("AS", "SB<", "SB"), path(1));
        assertEquals(List.of("CS", "CS>", "SA"), path(2));
    }

    @Test public void trackWithoutTrainsDoesNotCount() {
        turnout();
        train(100, "AS", "SB");
        FoulingPoints.apply(scenario, 3.5, 3);
        assertEquals(6, scenario.getNetwork().getLinks().size());
        assertEquals(List.of("AS", "SB"), path(1));
    }

    @Test public void allArmsOfADiamondFormOneZone() {
        node("A", -500, 0);
        node("B", 500, 0);
        node("C", -500, -100);
        node("D", 500, 100);
        node("X", 0, 0);
        for (String end : List.of("A", "B", "C", "D")) track("X", end);
        train(100, "AX", "XB");
        train(100, "CX", "XD");
        FoulingPoints.apply(scenario, 3.5, 3);
        for (String piece : List.of("AX>", "XB<", "CX>", "XD<")) assertEquals(Set.of("X"), FoulingPoints.zones(link(piece)));
        assertEquals(List.of("AX", "AX>", "XB<", "XB"), path(1));
    }

    @Test public void aTrainTurningRoundStaysInFrontOfThePoints() {
        turnout();
        train(100, "AS", "SB");
        train(100, "SC", "CS", "SC", "CS", "SA");
        FoulingPoints.apply(scenario, 3.5, 3);
        assertEquals(List.of("SC", "CS", "SC", "CS", "CS>", "SA"), path(2));
    }

    @Test public void aStartingTrainKeepsTheTrackItStandsOn() {
        turnout();
        train(100, "AS", "SB");
        train(980, "SB");
        train(100, "CS", "SA");
        FoulingPoints.apply(scenario, 3.5, 3);
        assertEquals(1000, link("SB").getLength(), 0);
        assertEquals(1000, link("BS").getLength(), 0);
        assertEquals(Set.of("S"), FoulingPoints.zones(link("SB")));
        assertTrue(link("CS").getLength() < 1000);
    }

    /** The train is longer than the track left on its link, but its tail can stand in front of the buffer stop. */
    @Test public void aStartingTrainUsesTheDeadEndBehindIt() {
        node("A", -500, 0);
        node("S", 0, 0);
        node("B", 1000, 0);
        node("P", 60, 6);
        node("Q", 120, 12);
        track("A", "S");
        track("S", "B");
        track("S", "P");
        track("P", "Q");
        train(100, "AS", "SB");
        train(55, "PS", "SA");
        train(55, "AS", "SP", "PQ");
        FoulingPoints.apply(scenario, 3.5, 3);
        assertEquals(Set.of("S"), FoulingPoints.zones(link("PS>")));
        assertEquals(Set.of(), FoulingPoints.zones(link("PS")));
        assertEquals(List.of("PS", "PS>", "SA"), path(2));
    }

    @Test public void aTimingPointHoldsTheTrainInFrontOfTheWholeLink() {
        turnout();
        var held = train(100, "AS", "SB");
        train(100, "CS", "SA");
        held.getAttributes().putAttribute("rail.timingPoint.1", "SB@600;AS@30");
        FoulingPoints.apply(scenario, 3.5, 3);
        assertEquals("SB<@600;AS@30", held.getAttributes().getAttribute("rail.timingPoint.1"));
    }

    @Test public void everyRouteStaysConnected() {
        turnout();
        node("E", 1500, 0);
        track("B", "E");
        node("F", 0, -100);
        track("F", "B");
        train(100, "AS", "SB", "BE");
        train(100, "EB", "BF");
        train(100, "CS", "SA");
        FoulingPoints.apply(scenario, 3.5, 3);
        for (int train = 1; train <= 2; train++) {
            var ids = path(train);
            assertEquals(ids.size(), new HashSet<>(ids).size());
            for (int i = 1; i < ids.size(); i++)
                assertEquals(link(ids.get(i - 1)).getToNode(), link(ids.get(i)).getFromNode());
        }
        // Between two junctions both ends are cut.
        assertTrue(path(1).containsAll(List.of("SB<", "SB", "SB>")));
    }

    @Test public void narrowTrainsAreClearEarlier() {
        turnout();
        train(100, "AS", "SB");
        train(100, "CS", "SA");
        scenario.getNetwork().getLinks().values().forEach(l -> l.getAttributes().putAttribute(FoulingPoints.NARROW, true));
        FoulingPoints.apply(scenario, 3.5, 3);
        assertEquals(31, link("SB<").getLength(), 1.01);
    }

    private TransitStopFacility stop(int train, String link) {
        var f = scenario.getTransitSchedule().getFactory();
        var facility = f.createTransitStopFacility(Id.create("stop" + train, TransitStopFacility.class), new Coord(0, 0), false);
        facility.setLinkId(Id.createLinkId(link));
        scenario.getTransitSchedule().addStopFacility(facility);
        var line = scenario.getTransitSchedule().getTransitLines().get(Id.create(train, TransitLine.class));
        var old = line.getRoutes().get(Id.create(train, TransitRoute.class));
        var first = f.createTransitStopFacility(Id.create("start" + train, TransitStopFacility.class), new Coord(0, 0), false);
        first.setLinkId(old.getRoute().getStartLinkId());
        var end = f.createTransitStopFacility(Id.create("end" + train, TransitStopFacility.class), new Coord(0, 0), false);
        end.setLinkId(old.getRoute().getEndLinkId());
        scenario.getTransitSchedule().addStopFacility(first);
        scenario.getTransitSchedule().addStopFacility(end);
        var route = f.createTransitRoute(old.getId(), old.getRoute(),
                Stream.of(first, facility, end).map(s -> f.createTransitRouteStop(s, 0, 0)).toList(), "rail");
        old.getDepartures().values().forEach(route::addDeparture);
        line.removeRoute(old);
        line.addRoute(route);
        return facility;
    }

    /** The stop lies 120 m past the switch, so the last 16 m of the train would stand beside the branch. */
    @Test public void aStopMovesUntilTheTailIsClear() {
        node("A", -500, 0);
        node("S", 0, 0);
        node("P", 120, 0);
        node("B", 1000, 0);
        node("C", 1000, 100);
        track("A", "S");
        track("S", "P");
        track("P", "B");
        track("S", "C");
        train(100, "AS", "SP", "PB");
        train(100, "CS", "SA");
        var stop = stop(1, "SP");
        FoulingPoints.apply(scenario, 3.5, 3);
        assertEquals("PB|1", stop.getLinkId().toString());
        assertEquals(List.of("AS", "SP<", "SP", "PB|1", "PB"), path(1));
        assertEquals(100, link("SP").getLength() + link("PB|1").getLength(), 1e-6);
        assertEquals(880, link("PB|1").getLength() + link("PB").getLength(), 1e-9);
        assertEquals(link("PB").getLength(), link("BP|1").getLength(), 0);
    }

    /** Another train starts on the same track in the other direction. It stands back to make room for the cut. */
    @Test public void aStartingTrainMakesRoomForAStop() {
        node("A", -500, 0);
        node("S", 0, 0);
        node("P", 120, 0);
        node("B", 1000, 0);
        node("C", 1000, 100);
        for (String t : List.of("AS", "SP", "PB", "SC")) track(t.substring(0, 1), t.substring(1));
        train(100, "AS", "SP", "PB");
        train(100, "CS", "SA");
        train(100, "BP", "PS", "SA");
        train(100, "AS", "SP", "PB");
        var stop = stop(1, "SP");
        var start = stop(3, "PS");
        var first = scenario.getTransitSchedule().getFacilities().get(Id.create("start3", TransitStopFacility.class));
        FoulingPoints.apply(scenario, 3.5, 3);
        assertEquals("PB|1", stop.getLinkId().toString());
        assertEquals("BP|1", first.getLinkId().toString());
        assertTrue(link("BP|1").getLength() >= 100);
        assertEquals(List.of("BP|1", "BP", "PS", "PS>", "SA"), path(3));
        assertEquals("PS", start.getLinkId().toString());
        assertEquals(List.of("AS", "SP<", "SP", "PB|1", "PB"), path(1));
    }

    @Test public void aStopStaysWhereTheTrainDoesNotFit() {
        node("A", -500, 0);
        node("S", 0, 0);
        node("T", 150, 0);
        node("B", 1000, 0);
        node("C", 1000, 100);
        node("D", -850, 100);
        for (String t : List.of("AS", "ST", "TB", "SC", "DT")) track(t.substring(0, 1), t.substring(1));
        train(100, "AS", "ST", "TB");
        train(100, "CS", "SA");
        train(100, "DT", "TB");
        var stop = stop(1, "ST");
        FoulingPoints.apply(scenario, 3.5, 3);
        assertEquals("ST", stop.getLinkId().toString());
    }
}
