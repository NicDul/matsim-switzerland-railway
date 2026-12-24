package ch.sbb.prepare.router;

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

    // The stopping tracks and cost choice used for the final search of a service.
    private record Search(List<List<Router.Choice>> options, boolean[] preferTime, Router.Plan plan) {}

    public static void main(String[] args) throws Exception {
        Path root = Path.of("matsim_input");
        Path gtfs = null, stock = null;
        int threads = 4;
        // Folder below --out, and the study area that selects its trains. No area: every train.
        var cases = new LinkedHashMap<String, Path>();
        for (int i = 0; i < args.length; i += 2) {
            if (i + 1 == args.length) throw new IllegalArgumentException(args[i]);
            switch (args[i]) {
                case "--out" -> root = Path.of(args[i + 1]);
                case "--gtfs" -> gtfs = Path.of(args[i + 1]);
                case "--fleet" -> stock = Path.of(args[i + 1]);
                case "--threads" -> threads = Integer.parseInt(args[i + 1]);
                case "--case" -> {
                    String[] parts = args[i + 1].split("=", 2);
                    cases.put(parts[0], parts.length == 1 ? null : Path.of(parts[1]));
                }
                default -> throw new IllegalArgumentException(args[i]);
            }
        }
        if (gtfs == null || stock == null || cases.isEmpty())
            throw new IllegalArgumentException("--gtfs ZIP --fleet CSV --case NAME[=AREA.shp] ... [--out DIR] [--threads N]");
        var fleet = new Fleet(stock, gtfs);
        var engine = new TrackRouter(root.resolve("tmp/network_osm.xml.gz").toString(), root.resolve("tables"));
        engine.run(root, cases, fleet, threads);
    }

    private void run(Path root, Map<String, Path> cases, Fleet fleet, int threads) throws Exception {
        var scenario = ScenarioUtils.createScenario(ConfigUtils.createConfig());
        new TransitScheduleReader(scenario).readFile(root.resolve("tmp/schedule_rail.xml.gz").toString());
        var jobs = new ArrayList<Job>();
        // Name every gap of the map at once, so that a new map needs one correction and not one per station.
        var gaps = new TreeSet<String>();
        for (TransitLine line : scenario.getTransitSchedule().getTransitLines().values()) {
            int gauge;
            try {
                gauge = platforms.gauge(line);
            } catch (IllegalArgumentException e) {
                gaps.add(e.getMessage());
                continue;
            }
            var train = fleet.select(line.getId().toString(), line.getName(), gauge);
            for (TransitRoute route : line.getRoutes().values()) {
                var options = new ArrayList<Stops.Options>();
                for (var stop : route.getStops()) {
                    try {
                        options.add(platforms.choices(stop.getStopFacility(), gauge));
                    } catch (IllegalArgumentException e) {
                        gaps.add(e.getMessage() + ", line " + line.getName());
                    }
                }
                if (options.size() == route.getStops().size()) jobs.add(new Job(line, route, gauge, train, options));
            }
        }
        if (!gaps.isEmpty()) throw new IllegalArgumentException("The map lacks tracks:\n" + String.join("\n", gaps));
        if (jobs.isEmpty()) throw new IllegalArgumentException("Empty rail timetable");
        // Route once, then take subsets. A train has the same track in every case.
        var services = solve(jobs, threads);
        for (var entry : cases.entrySet())
            write(root.resolve(entry.getKey()), entry.getValue() == null ? services : crossing(services, entry.getValue()));
    }

    /** Every journey with a stop or any track inside the area, so non-stop trains too. */
    private List<Service> crossing(List<Service> services, Path shape) throws IOException {
        var area = ShpGeometryUtils.loadPreparedGeometries(shape.toUri().toURL());
        BitSet inside = new BitSet(net.nNodes);
        for (int i = 0; i < net.nNodes; i++) {
            if (ShpGeometryUtils.isCoordInPreparedGeometries(new Coord(net.nx[i], net.ny[i]), area)) inside.set(i);
        }
        return services.stream().filter(service -> {
            for (var stop : service.job.route.getStops()) {
                if (ShpGeometryUtils.isCoordInPreparedGeometries(stop.getStopFacility().getCoord(), area)) return true;
            }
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
        List<Callable<Search>> tasks = new ArrayList<>();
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
        var found = new ArrayList<Search>(jobs.size());
        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (var future : pool.invokeAll(tasks)) found.add(future.get());
        }
        return separate(jobs, found, router.get());
    }

    /**
     * The first search knows the map but not the clock, so two trains that meet on a double
     * track can be given the same side. Take each service in turn and search again with every
     * other train at its published times. One round is enough; few choices change after it.
     */
    private List<Service> separate(List<Job> jobs, List<Search> found, Router router) {
        var traffic = new BookedTraffic(net);
        for (int i = 0; i < jobs.size(); i++) traffic.add(jobs.get(i).route, found.get(i).plan, jobs.get(i).train);
        var result = new ArrayList<Service>(jobs.size());
        int changed = 0;
        for (int i = 0; i < jobs.size(); i++) {
            Job job = jobs.get(i);
            Search first = found.get(i);
            traffic.remove(job.route, first.plan, job.train);
            List<List<Router.Choice>> options = new ArrayList<>();
            for (int k = 0; k < first.options.size(); k++)
                options.add(positions.keepPlatform(first.options.get(k), job.route, k, first.plan));
            Router.Plan plan;
            try {
                plan = search(job, options, first, traffic, router);
            } catch (IllegalStateException e) {
                throw new IllegalStateException("Cannot map " + job.route.getId() + " at its booked times", e);
            }
            if (!Arrays.equals(plan.links(), first.plan.links())) changed++;
            traffic.add(job.route, plan, job.train);
            result.add(new Service(job, plan));
        }
        System.out.printf("Other tracks for %d of %d routes at their booked times%n", changed, jobs.size());
        return result;
    }

    private Router.Plan search(Job job, List<List<Router.Choice>> options, Search first, BookedTraffic traffic, Router router) {
        prepare(job, router);
        var clock = timetable(job, first.plan, traffic);
        double length = job.train.length();
        List<List<Router.Choice>> own = null;
        for (int i = 0; i < options.size(); i++) {
            int link = first.plan.links()[first.plan.stops()[i]];
            if (!router.occupied(link, i, clock)) continue;
            var back = positions.backToPlatform(options.get(i), job.route, i, link);
            if (back == options.get(i)) continue;
            if (own == null) own = new ArrayList<>(options);
            own.set(i, back);
        }
        if (own != null) {
            // Search without the corridor of the first path: the way out of the published track
            // can leave it (Arth-Goldau track 6 to the Südostbahn).
            prepare(job, router);
            try {
                var plan = positions.position(router.solve(own, first.preferTime), job.route, length);
                var moved = timetable(job, plan, traffic);
                // Only a nearby way: without the corridor the search may find a long detour.
                if (runTime(plan, job) <= runTime(first.plan, job) + 120
                        && Arrays.stream(router.conflicts(plan, moved)).sum() < Arrays.stream(router.conflicts(first.plan, clock)).sum()) {
                    options = own;
                    first = new Search(first.options(), first.preferTime(), plan);
                    clock = moved;
                }
            } catch (IllegalStateException noPath) {
                // Keep the nearby track.
            }
        }
        List<List<Router.Choice>> wider = new ArrayList<>(options);
        // A stop also gets the tracks beside it when the way to it or from it meets another train:
        // a train that must cross over to a single published platform can stand on its own side.
        double[] met = router.conflicts(first.plan, clock);
        boolean occupiedStop = false, crossing = false;
        for (int i = 0; i < options.size(); i++) {
            boolean meets = i > 0 && met[i] > 0 || i + 1 < met.length && met[i + 1] > 0;
            boolean occupied = router.occupied(first.plan.links()[first.plan.stops()[i]], i, clock);
            if (!meets && !occupied) continue;
            var facility = job.route.getStops().get(i).getStopFacility();
            double penalty = Router.USUAL_SIDE / clock.departures().length;
            var beside = platforms.besideOnlyPlatform(facility, job.gauge, penalty);
            if (beside.isEmpty() && occupied && singleTrackApproach(first.plan, i, traffic)
                    && router.crossed(first.plan.links()[first.plan.stops()[i]], i, clock)) {
                beside = platforms.otherPlatforms(facility, job.gauge, penalty);
                crossing = !beside.isEmpty();
            }
            if (beside.isEmpty()) continue;
            var more = new ArrayList<>(options.get(i));
            more.addAll(beside);
            wider.set(i, more);
            occupiedStop |= occupied;
        }
        Router.Plan usual = null;
        if (!wider.equals(options)) {
            try {
                var beside = positions.position(router.solve(wider, first.preferTime, clock), job.route, length);
                // Offered only because the way meets another train: keep the published track
                // unless standing beside it actually meets fewer trains (Au SG keeps track 1).
                // Another platform for a crossing is also kept only if it meets fewer trains
                // (Sembrancher: yes; Cully: no, the RE33 overtakes on the other track).
                if (!occupiedStop || crossing) {
                    var kept = positions.position(router.solve(options, first.preferTime, clock), job.route, length);
                    double before = Arrays.stream(router.conflicts(kept, timetable(job, kept, traffic))).sum();
                    double after = Arrays.stream(router.conflicts(beside, timetable(job, beside, traffic))).sum();
                    if (after >= before) beside = kept;
                    else options = wider;
                    usual = beside;
                } else {
                    usual = beside;
                    options = wider;
                }
            } catch (IllegalStateException tooShort) {
                System.out.println(job.route.getId() + ": " + tooShort.getMessage() + ". Keeping the published platform.");
            }
        }
        if (usual == null) usual = positions.position(router.solve(options, first.preferTime, clock), job.route, length);
        double[] missed = router.conflicts(usual, timetable(job, usual, traffic));
        double conflicts = Arrays.stream(missed).sum();
        if (conflicts == 0) return usual;
        // Give up the usual side of a passing place where that lets another train by. At least one
        // departure must save as much as the unusual side costs. A few seconds of overlap on many
        // departures are within the error of the booked times and do not show a meeting.
        var meeting = positions.position(router.solveMeetings(options, first.preferTime, clock, missed), job.route, length);
        double left = Arrays.stream(router.conflicts(meeting, timetable(job, meeting, traffic))).sum();
        double[] before = router.conflictsByDeparture(usual, timetable(job, usual, traffic));
        double[] after = router.conflictsByDeparture(meeting, timetable(job, meeting, traffic));
        boolean meets = false;
        for (int i = 0; i < before.length; i++) meets |= before[i] - after[i] >= Router.USUAL_SIDE;
        if (meets && left < conflicts) {
            usual = meeting;
            conflicts = left;
        }
        if (conflicts == 0) return usual;
        // Another train is still in the way. The usual direction of a track is a habit. A train
        // can be sent the other way where the signals or its published platform say so.
        var other = positions.position(router.solveEitherSide(options, first.preferTime, clock, positions.published(job.route)),
                job.route, length);
        return Arrays.stream(router.conflicts(other, timetable(job, other, traffic))).sum() < conflicts ? other : usual;
    }

    /**
     * Trains in both directions use the track 500 m before this stop: a single-track line, where
     * trains can only cross in stations. On a double track (Cully) a train due on the same
     * platform track is overtaking, not crossing.
     */
    private boolean singleTrackApproach(Router.Plan plan, int stop, BookedTraffic traffic) {
        int at = plan.stops()[stop];
        double metres = 0;
        for (int k = at - 1; k >= 0 && metres < 500; k--) {
            int link = plan.links()[k];
            metres += net.lLen[link];
            if (metres >= 300) return net.rev[link] >= 0 && traffic.uses(net.rev[link], 0, 30 * 3600);
        }
        return false;
    }

    private double runTime(Router.Plan plan, Job job) {
        double seconds = 0;
        for (int link : plan.links()) seconds += net.time(link, job.train.kmh() / 3.6);
        return seconds;
    }

    private Router.Timetable timetable(Job job, Router.Plan plan, BookedTraffic others) {
        var calls = job.route.getStops();
        double[] arrive = new double[calls.size()], depart = new double[calls.size()], fastest = new double[calls.size()];
        for (int i = 0; i < calls.size(); i++) {
            var call = calls.get(i);
            // A train is on its first platform only at departure and on its last only at arrival.
            arrive[i] = (i == 0 ? call.getDepartureOffset() : call.getArrivalOffset()).seconds();
            depart[i] = (i == calls.size() - 1 ? call.getArrivalOffset() : call.getDepartureOffset()).seconds();
            for (int j = i == 0 ? 1 : plan.stops()[i - 1] + 1; j <= plan.stops()[i]; j++)
                fastest[i] += net.time(plan.links()[j], job.train.kmh() / 3.6);
        }
        double[] departures = job.route.getDepartures().values().stream().mapToDouble(Departure::getDepartureTime).toArray();
        return new Router.Timetable(plan.links(), others, departures, arrive, depart, fastest, job.train.length());
    }

    private void prepare(Job job, Router search) {
        search.train(job.gauge, job.train.kmh() / 3.6, directions.getOrDefault(job.route.getId().toString(), List.of()));
    }

    private Search route(Job job, Router search) {
        prepare(job, search);
        List<List<Router.Choice>> options = new ArrayList<>(job.options.stream().map(Stops.Options::normal).toList());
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
        return new Search(options, preferTime, positions.position(plan, job.route, job.train.length()));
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
            if (!net.standardGauge(net.lWay[link])) track.getAttributes().putAttribute("narrowGauge", true);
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
