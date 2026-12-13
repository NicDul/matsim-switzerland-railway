package ch.sbb.prepare.router;

import ch.sbb.prepare.GenerateRailsimInput;
import org.matsim.utils.gis.shp2matsim.ShpGeometryUtils;
import org.matsim.vehicles.VehicleUtils;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVPrinter;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.network.Network;
import org.matsim.api.core.v01.network.Node;
import org.matsim.core.config.ConfigUtils;
import org.matsim.core.network.NetworkUtils;
import org.matsim.core.network.io.NetworkWriter;
import org.matsim.core.population.routes.RouteUtils;
import org.matsim.core.scenario.ScenarioUtils;
import org.matsim.pt.transitSchedule.api.*;
import org.matsim.vehicles.MatsimVehicleWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** Attach the published stops to real track, keeping every departure and time. */
public final class TrackRouter {
    private final Net net;
    private final Stops platforms;
    private final StopPositions positions;
    private final Map<String, List<Integer>> directions;

    private record Job(TransitLine line, TransitRoute route, int gauge, Fleet.Train train,
                       List<Stops.Options> options) {}

    private TrackRouter(String network, Path tables) throws Exception {
        net = Net.load(network, tables.toString(), true);
        platforms = new Stops(net, tables.resolve("A03a/platform_tracks.csv"));
        positions = new StopPositions(net, platforms);
        directions = readDirections(tables.resolve("A06"));
    }

    private record Service(Job job, Router.Plan plan) {}

    public static void main(String[] args) throws Exception {
        Path root = Path.of("matsim_input");
        String selection = "all";
        Path gtfs = Path.of("original_data/gtfs/gtfs_fp2024_2024-03-20_04-15.zip");
        int threads = 4;
        for (int i = 0; i < args.length; i += 2) {
            if (i + 1 == args.length) throw new IllegalArgumentException(args[i]);
            switch (args[i]) {
                case "--out" -> root = Path.of(args[i + 1]);
                case "--gtfs" -> gtfs = Path.of(args[i + 1]);
                case "--threads" -> threads = Integer.parseInt(args[i + 1]);
                case "--case" -> selection = args[i + 1];
                default -> throw new IllegalArgumentException(args[i]);
            }
        }
        var cases = List.of("olten", "switzerland", "olten_express", "switzerland_express");
        if (!selection.equals("all")) {
            if (!cases.contains(selection)) throw new IllegalArgumentException("Unknown case " + selection);
            cases = List.of(selection);
        }
        var fleet = new Fleet(Path.of("prepare/corrections/rolling_stock.csv"), gtfs);
        var engine = new TrackRouter(root.resolve("tmp/network_osm.xml.gz").toString(), root.resolve("tables"));
        engine.run(root, cases, fleet, threads);
    }

    private void run(Path root, List<String> cases, Fleet fleet, int threads) throws Exception {
        var scenario = ScenarioUtils.createScenario(ConfigUtils.createConfig());
        new TransitScheduleReader(scenario).readFile(root.resolve("tmp/schedule_rail.xml.gz").toString());
        var jobs = new ArrayList<Job>();
        for (TransitLine line : scenario.getTransitSchedule().getTransitLines().values()) {
            int gauge = platforms.gauge(line);
            var train = fleet.select(line.getId().toString(), line.getName(), gauge);
            for (TransitRoute route : line.getRoutes().values()) {
                var options = route.getStops().stream().map(s -> platforms.choices(s.getStopFacility(), gauge)).toList();
                jobs.add(new Job(line, route, gauge, train, options));
            }
        }
        if (jobs.isEmpty()) throw new IllegalArgumentException("Empty rail timetable");
        // Route once, then take subsets. A train crossing Olten has the same track in both runs.
        var services = solve(jobs, threads);
        for (String name : cases) {
            var selected = name.endsWith("_express") ? services.stream()
                    .filter(s -> GenerateRailsimInput.isExpress(s.job.line)).toList() : services;
            if (name.startsWith("olten")) selected = olten(selected, name.equals("olten_express"));
            write(root.resolve(name), selected);
        }
    }

    private List<Service> olten(List<Service> services, boolean benchmark) throws IOException {
        var area = ShpGeometryUtils.loadPreparedGeometries(Path.of("original_data/shp/olten/olten.shp").toUri().toURL());
        // Only the historical benchmark uses the frozen through-train list. The full
        // case uses every journey that actually crosses the study area, even non-stop.
        Set<String> through = new HashSet<>();
        if (benchmark) {
            try (var rows = csv(Path.of("prepare/corrections/olten_case_routes.csv"))) {
                for (var row : rows) through.add(row.get("route_id"));
            }
        }
        BitSet inside = new BitSet(net.nNodes);
        if (!benchmark) {
            for (int i = 0; i < net.nNodes; i++) {
                if (ShpGeometryUtils.isCoordInPreparedGeometries(new Coord(net.nx[i], net.ny[i]), area))
                    inside.set(i);
            }
        }
        return services.stream().filter(service -> {
            var route = service.job.route;
            for (var stop : route.getStops()) {
                if (ShpGeometryUtils.isCoordInPreparedGeometries(stop.getStopFacility().getCoord(), area)) return true;
            }
            if (benchmark) return through.contains(route.getId().toString());
            for (int link : service.plan.links()) {
                if (inside.get(net.lFrom[link]) || inside.get(net.lTo[link])) return true;
            }
            return false;
        }).toList();
    }

    private void write(Path folder, List<Service> services) throws IOException {
        if (services.isEmpty()) throw new IllegalArgumentException("No trains for " + folder);
        var factory = new org.matsim.pt.transitSchedule.TransitScheduleFactoryImpl();
        var reference = factory.createTransitSchedule();
        var mapped = factory.createTransitSchedule();
        var vehicles = VehicleUtils.createVehiclesContainer();
        var trains = new TreeMap<String, Fleet.Train>();
        Path out = Files.createDirectories(folder.resolve("routed"));
        try (var report = new CSVPrinter(Files.newBufferedWriter(out.resolve("routing_report.csv")), CSVFormat.DEFAULT)) {
            report.printRecord("line_id", "line", "route", "gauge_mm", "n_departures", "n_stops", "path_km", "n_reversals");
            for (var service : services) {
                var job = service.job;
                trains.put(job.line.getId().toString(), job.train);
                line(reference, job.line).addRoute(job.route);
                for (var call : job.route.getStops()) {
                    var stop = call.getStopFacility();
                    if (!reference.getFacilities().containsKey(stop.getId())) reference.addStopFacility(stop);
                }
                attach(mapped, job, service.plan, report);
            }
        }
        for (var line : mapped.getTransitLines().values()) trains.get(line.getId().toString()).addTo(vehicles, line);
        new TransitScheduleWriter(reference).writeFile(folder.resolve("unmapped_schedule.xml.gz").toString());
        new TransitScheduleWriter(mapped).writeFile(out.resolve("transitSchedule.xml.gz").toString());
        // Save the published route first. Only the optional working copy has adjusted clocks.
        int changed = 0;
        for (var service : services) {
            var job = service.job;
            var line = mapped.getTransitLines().get(job.line.getId());
            var route = line.getRoutes().get(job.route.getId());
            var calls = route.getStops();
            var working = WorkingTimetable.reconstruct(calls, factory, net, service.plan, job.train);
            if (working == calls) continue;
            var adjusted = factory.createTransitRoute(route.getId(), route.getRoute(), working, route.getTransportMode());
            route.getDepartures().values().forEach(adjusted::addDeparture);
            line.removeRoute(route);
            line.addRoute(adjusted);
            changed += adjusted.getDepartures().size();
        }
        if (changed > 0) {
            new TransitScheduleWriter(mapped).writeFile(out.resolve("workingSchedule.xml.gz").toString());
            System.out.printf("%s: reconstructed clocks on %d departures%n", folder.getFileName(), changed);
        }
        new MatsimVehicleWriter(vehicles).writeFile(out.resolve("transitVehicles.xml.gz").toString());
        new NetworkWriter(network(services)).write(out.resolve("transitNetwork.xml.gz").toString());
        Fleet.report(folder.resolve("vehicles_fs1.csv"), trains);
        System.out.printf("%s: %d routes, %d trains%n", folder.getFileName(), services.size(), vehicles.getVehicles().size());
    }

    private static TransitLine line(TransitSchedule schedule, TransitLine original) {
        var line = schedule.getTransitLines().get(original.getId());
        if (line == null) {
            line = schedule.getFactory().createTransitLine(original.getId());
            line.setName(original.getName());
            schedule.addTransitLine(line);
        }
        return line;
    }

    private List<Service> solve(List<Job> jobs, int threads) throws Exception {
        var passing = PassingTracks.directions(net, platforms.solePlatformWays());
        var router = ThreadLocal.withInitial(() -> new Router(net, passing));
        var done = new AtomicInteger();
        List<Callable<Router.Plan>> tasks = new ArrayList<>();
        for (Job job : jobs) tasks.add(() -> {
            try {
                return route(job, router.get());
            } catch (RuntimeException e) {
                System.err.println(job.route.getId() + ": " + e.getMessage());
                throw new IllegalStateException("Cannot map " + job.route.getId(), e);
            } finally {
                int n = done.incrementAndGet();
                if (n % 100 == 0 || n == jobs.size()) System.out.printf("Routed %d/%d%n", n, jobs.size());
            }
        });
        var result = new ArrayList<Service>(jobs.size());
        try (var pool = Executors.newFixedThreadPool(threads)) {
            var futures = pool.invokeAll(tasks);
            for (int i = 0; i < jobs.size(); i++) result.add(new Service(jobs.get(i), futures.get(i).get()));
        }
        return result;
    }

    // Friday 8 March 2024: only the seven southbound paths taking 53 or 54
    // minutes used the base tunnel. The mountain route took at least 104.
    // Match the stop times so the rule works across operators and train numbers.
    // https://mailing.sbb.ch/images1/Press/Dokumente/GBT_Fahrplaene/GBT_Fahrplan_de.pdf
    static boolean usesBaseTunnel(List<TransitRouteStop> calls) {
        double start = Double.NaN;
        for (var call : calls) {
            String name = call.getStopFacility().getName();
            if ("Arth-Goldau".equals(name)) start = call.getDepartureOffset().seconds();
            if ("Bellinzona".equals(name)) {
                double travel = call.getArrivalOffset().seconds() - start;
                return travel > 0 && travel <= 3600;
            }
        }
        return false;
    }

    private Router.Plan route(Job job, Router search) {
        search.train(job.gauge, job.train.kmh() / 3.6, directions.getOrDefault(job.route.getId().toString(), List.of()),
                usesBaseTunnel(job.route.getStops()));
        var options = new ArrayList<>(job.options.stream().map(Stops.Options::normal).toList());
        boolean[] preferTime = new boolean[options.size() - 1];
        Router.Plan plan = search.solve(options, preferTime);
        // One chance to resolve a detour caused by the wrong end of a station.
        // A minute accommodates rounding of the published stop times.
        boolean retry = false;
        var calls = job.route.getStops();
        for (int i = 0; i < preferTime.length; i++) {
            double budget = calls.get(i + 1).getArrivalOffset().seconds() - calls.get(i).getDepartureOffset().seconds();
            double fastest = 0;
            for (int j = plan.stops()[i] + 1; j <= plan.stops()[i + 1]; j++) fastest += search.time(plan.links()[j]);
            if (fastest <= budget + 60) continue;
            preferTime[i] = true;
            retry = true;
            for (int k = Math.max(0, i - 1); k < Math.min(options.size(), i + 3); k++)
                options.set(k, job.options.get(k).adjacent());
        }
        if (retry) plan = search.solve(options, preferTime);
        return positions.position(plan, job.route, job.train.length());
    }

    private void attach(TransitSchedule schedule, Job job, Router.Plan plan, CSVPrinter report) throws IOException {
        var route = job.route;
        int[] links = plan.links();
        List<Id<Link>> path = new ArrayList<>(links.length);
        double length = 0;
        int reversals = 0;
        for (int i = 0; i < links.length; i++) {
            int link = links[i];
            if (!net.supports(link, job.gauge)) throw new IllegalStateException("Wrong gauge on " + net.linkId[link]);
            if (i > 0 && net.rev[links[i - 1]] == link) reversals++;
            path.add(Id.createLinkId(net.linkId[link]));
            if (i > 0) length += net.lLen[link];
        }
        var track = RouteUtils.createLinkNetworkRouteImpl(path.getFirst(), path.subList(1, path.size() - 1), path.getLast());
        var profile = new ArrayList<TransitRouteStop>();
        for (int i = 0; i < plan.stops().length; i++) {
            var call = route.getStops().get(i);
            var original = call.getStopFacility();
            Id<Link> link = path.get(plan.stops()[i]);
            var id = Id.create(original.getId() + ".link:" + link, TransitStopFacility.class);
            var mapped = schedule.getFacilities().get(id);
            if (mapped == null) {
                mapped = schedule.getFactory().createTransitStopFacility(id, original.getCoord(), original.getIsBlockingLane());
                mapped.setName(original.getName());
                mapped.setLinkId(link);
                mapped.setStopAreaId(original.getStopAreaId());
                schedule.addStopFacility(mapped);
            }
            var stop = schedule.getFactory().createTransitRouteStop(mapped, call.getArrivalOffset().seconds(),
                    call.getDepartureOffset().seconds());
            stop.setAwaitDepartureTime(call.isAwaitDepartureTime());
            profile.add(stop);
        }
        var run = schedule.getFactory().createTransitRoute(route.getId(), track, profile, route.getTransportMode());
        for (var dep : route.getDepartures().values()) {
            run.addDeparture(schedule.getFactory().createDeparture(dep.getId(), dep.getDepartureTime()));
        }
        line(schedule, job.line).addRoute(run);
        int mm = switch (job.gauge) {
            case Net.STANDARD -> 1435;
            case Net.METRE -> 1000;
            case Net.M1200 -> 1200;
            default -> throw new IllegalArgumentException("Unknown gauge " + job.gauge);
        };
        report.printRecord(job.line.getId(), job.line.getName(), route.getId(), mm,
                route.getDepartures().size(), plan.stops().length, length / 1000, reversals);
    }

    private Network network(List<Service> services) {
        Network network = NetworkUtils.createNetwork();
        var nodes = new Node[net.nNodes];
        var used = new BitSet(net.nLinks);
        for (var service : services) {
            for (int link : service.plan.links()) {
                used.set(link);
                if (net.rev[link] >= 0) used.set(net.rev[link]);
            }
        }
        for (int link = used.nextSetBit(0); link >= 0; link = used.nextSetBit(link + 1)) {
            int from = net.lFrom[link], to = net.lTo[link];
            if (nodes[from] == null) nodes[from] = node(network, from);
            if (nodes[to] == null) nodes[to] = node(network, to);
            var track = NetworkUtils.createAndAddLink(network, Id.createLinkId(net.linkId[link]),
                    nodes[from], nodes[to], net.lLen[link], net.lRouteSpeed[link], 9999, 1);
            track.setAllowedModes(Set.of("rail"));
            track.getAttributes().putAttribute("osm:way:id", net.wayId[net.lWay[link]]);
        }
        return network;
    }

    private Node node(Network network, int index) {
        return NetworkUtils.createAndAddNode(network, Id.createNodeId(net.nodeId[index]), new Coord(net.nx[index], net.ny[index]));
    }

    // OSM route relations give evidence for the direction of travel of a specific service.
    private Map<String, List<Integer>> readDirections(Path folder) throws IOException {
        Map<String, List<Integer>> routes = new HashMap<>(), relations = new HashMap<>();
        try (var matches = csv(folder.resolve("match.csv"))) {
            for (var r : matches) {
                if (r.get("good").equals("1") && r.get("direction_ok").equals("1")
                        && Double.parseDouble(r.get("match_score")) >= 0.8)
                    routes.put(r.get("transit_route_id"), relations.computeIfAbsent(r.get("rel_id"), id -> new ArrayList<>()));
            }
        }
        try (var ways = csv(folder.resolve("relation_ways.csv"))) {
            for (var r : ways) {
                var selected = relations.get(r.get("rel_id"));
                if (selected == null) continue;
                int way = net.wayIndex(Long.parseLong(r.get("way_id")));
                if (way < 0) continue;
                switch (r.get("travel_dir")) {
                    case "forward" -> selected.add(2 * way);
                    case "backward" -> selected.add(2 * way + 1);
                }
            }
        }
        return routes;
    }

    private static CSVParser csv(Path path) throws IOException {
        return CSVParser.parse(path, StandardCharsets.UTF_8, CSVFormat.DEFAULT.withFirstRecordAsHeader());
    }
}
