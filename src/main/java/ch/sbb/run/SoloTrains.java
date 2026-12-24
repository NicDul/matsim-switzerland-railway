package ch.sbb.run;

import java.io.BufferedWriter;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;

import ch.sbb.matsim.contrib.railsim.RailsimUtils;
import ch.sbb.matsim.contrib.railsim.config.RailsimConfigGroup;
import ch.sbb.matsim.contrib.railsim.config.RailsimConfigGroup.SpeedProfile;
import ch.sbb.matsim.contrib.railsim.qsimengine.PunctualProfileHook;
import ch.sbb.matsim.contrib.railsim.qsimengine.RailsimQSimModule;
import ch.sbb.matsim.contrib.railsim.qsimengine.deadlocks.DeadlockAvoidance;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.config.Configurator;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.Scenario;
import org.matsim.api.core.v01.events.Event;
import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.network.Network;
import org.matsim.api.core.v01.network.Node;
import org.matsim.core.config.Config;
import org.matsim.core.config.ConfigUtils;
import org.matsim.core.config.groups.ControllerConfigGroup;
import org.matsim.core.controler.AbstractModule;
import org.matsim.core.controler.MatsimServices;
import org.matsim.core.controler.OutputDirectoryHierarchy;
import org.matsim.core.events.EventsManagerImpl;
import org.matsim.core.events.algorithms.EventWriterXML;
import org.matsim.core.events.handler.BasicEventHandler;
import org.matsim.core.mobsim.qsim.AbstractQSimModule;
import org.matsim.core.mobsim.qsim.QSimBuilder;
import org.matsim.core.network.NetworkUtils;
import org.matsim.core.population.routes.NetworkRoute;
import org.matsim.core.scenario.MutableScenario;
import org.matsim.core.scenario.ScenarioUtils;
import org.matsim.pt.transitSchedule.api.Departure;
import org.matsim.pt.transitSchedule.api.TransitLine;
import org.matsim.pt.transitSchedule.api.TransitRoute;
import org.matsim.utils.objectattributes.attributable.AttributesUtils;

/**
 * Simulate every scheduled train alone, to find out what the timetable, the vehicles and the speed limits allow
 * without any other train. Each one gets its own QSim, engine, track reservations, speed profile and safety audit.
 * {@code legs.csv} holds the fastest running time of every leg, from which {@code prepare/reconstruct_seconds.py}
 * works out times with seconds.
 *
 * <pre>java -cp matsim-switzerland-railway-&lt;ver&gt;.jar ch.sbb.run.SoloTrains config.xml output workers [--trains ids.txt] [--full]</pre>
 */
public final class SoloTrains {
    private static final Set<String> CALLS = Set.of("TransitDriverStarts", "VehicleArrivesAtFacility",
            "VehicleDepartsAtFacility", "vehicle enters traffic", "vehicle leaves traffic", "stuckAndAbort");
    private static final List<String> VIOLATIONS = List.of("conflicting_owners", "unreserved", "released_under_train",
            "open_at_end", "off_route", "wrong_length", "jumps", "unfinished_trains");
    private static final List<String> COUNTS = List.of("scheduled_trains", "finished_trains", "physical_tracks",
            "train_states", "track_updates", "occupied_segments");

    private static final double MARGIN = 3600;

    private record Train(TransitLine line, TransitRoute route, Departure departure) {
        String key() {
            return line.getId() + "\t" + route.getId() + "\t" + departure.getId();
        }
    }

    private record Result(List<Event> events, List<String> legs, Map<String, Long> audit, int links, String error) {}

    private final String configFile;
    private final Scenario full;
    private final RunSwitzerlandRailway.Settings settings;
    private final Map<String, List<Link>> tracks = new HashMap<>();
    private final Path scratch;
    private final boolean keepAll;
    private final ThreadLocal<Config> configs;

    private SoloTrains(String configFile, Path scratch, boolean keepAll) throws Exception {
        this.configFile = configFile;
        this.scratch = scratch;
        this.keepAll = keepAll;
        settings = RunSwitzerlandRailway.Settings.read(Path.of(configFile).toAbsolutePath().getParent());
        if (!settings.punctual() || !"sectionLock".equals(settings.deadlockAvoidance) || settings.freeRun)
            throw new IllegalArgumentException("Solo runs need speedProfile=punctual and deadlockAvoidance=sectionLock");
        full = ScenarioUtils.loadScenario(config());
        RunSwitzerlandRailway.adjustVehicles(full, settings);
        // The stop positions of the joint run. A train alone needs no zones.
        if (settings.clearance > 0) FoulingPoints.apply(full, settings.clearance, settings.clearanceNarrow);
        RunSwitzerlandRailway.adjustNetwork(full, settings);
        for (var link : full.getNetwork().getLinks().values())
            tracks.computeIfAbsent(RailsimUtils.getResourceId(link), key -> new ArrayList<>(2)).add(link);
        PunctualProfileHook.reset(true);
        configs = ThreadLocal.withInitial(() -> {
            try {
                var config = config();
                config.controller().setOutputDirectory(Files.createTempDirectory(scratch, "worker").toString());
                return config;
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
    }

    private Config config() {
        var config = ConfigUtils.loadConfig(configFile, new RailsimConfigGroup());
        config.controller().setCompressionType(ControllerConfigGroup.CompressionType.gzip);
        var railsim = ConfigUtils.addOrGetModule(config, RailsimConfigGroup.class);
        railsim.setSpeedProfile(SpeedProfile.custom);
        if (settings.pollInterval.isDefined()) railsim.setPollInterval(settings.pollInterval.seconds());
        if (settings.updateInterval.isDefined()) railsim.setUpdateInterval(settings.updateInterval.seconds());
        if (settings.endTime.isDefined()) config.qsim().setEndTime(settings.endTime.seconds());
        return config;
    }

    /** Railsim's time-distance chart asks the controller for its output folder. Nothing else here needs one. */
    private static MatsimServices services(Config config) {
        var folders = new OutputDirectoryHierarchy(config.controller().getOutputDirectory(), null,
                OutputDirectoryHierarchy.OverwriteFileSetting.overwriteExistingFiles, true, config.controller().getCompressionType());
        folders.createIterationDirectory(0);
        return (MatsimServices) Proxy.newProxyInstance(SoloTrains.class.getClassLoader(), new Class<?>[]{MatsimServices.class},
                (self, method, args) -> switch (method.getName()) {
                    case "getConfig" -> config;
                    case "getControllerIO" -> folders;
                    case "getIterationNumber" -> 0;
                    case "toString" -> "services of an isolated train";
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    default -> throw new UnsupportedOperationException(method.toString());
                });
    }

    private static Node node(Network network, Node old) {
        var node = network.getNodes().get(old.getId());
        if (node != null) return node;
        node = network.getFactory().createNode(old.getId(), old.getCoord());
        AttributesUtils.copyAttributesFromTo(old, node);
        network.addNode(node);
        return node;
    }

    private void copyTracks(NetworkRoute route, Network network) {
        var ids = new ArrayList<Id<Link>>(route.getLinkIds());
        ids.add(route.getStartLinkId());
        ids.add(route.getEndLinkId());
        var wanted = new HashSet<String>();
        for (var id : ids) wanted.add(RailsimUtils.getResourceId(full.getNetwork().getLinks().get(id)));
        for (var track : wanted) {
            for (var old : tracks.get(track)) {
                var link = network.getFactory().createLink(old.getId(), node(network, old.getFromNode()), node(network, old.getToNode()));
                link.setLength(old.getLength());
                link.setFreespeed(old.getFreespeed());
                link.setCapacity(old.getCapacity());
                link.setNumberOfLanes(old.getNumberOfLanes());
                link.setAllowedModes(old.getAllowedModes());
                AttributesUtils.copyAttributesFromTo(old, link);
                if (link.getLength() != old.getLength() || link.getFreespeed() != old.getFreespeed())
                    throw new IllegalStateException("Copy changed link " + old.getId());
                network.addLink(link);
            }
        }
    }

    private MutableScenario alone(Train train, Config config) {
        var scenario = (MutableScenario) ScenarioUtils.createScenario(config);
        copyTracks(train.route.getRoute(), scenario.getNetwork());
        var schedule = scenario.getTransitSchedule();
        var factory = schedule.getFactory();
        for (var stop : train.route.getStops())
            if (!schedule.getFacilities().containsKey(stop.getStopFacility().getId())) schedule.addStopFacility(stop.getStopFacility());
        var line = factory.createTransitLine(train.line.getId());
        line.setName(train.line.getName());
        AttributesUtils.copyAttributesFromTo(train.line, line);
        var route = factory.createTransitRoute(train.route.getId(), (NetworkRoute) train.route.getRoute().clone(),
                train.route.getStops(), train.route.getTransportMode());
        AttributesUtils.copyAttributesFromTo(train.route, route);
        route.addDeparture(train.departure);
        line.addRoute(route);
        schedule.addTransitLine(line);
        var vehicle = full.getTransitVehicles().getVehicles().get(train.departure.getVehicleId());
        scenario.getTransitVehicles().addVehicleType(vehicle.getType());
        scenario.getTransitVehicles().addVehicle(vehicle);
        return scenario;
    }

    private Result run(Train train) {
        // An empty railway after the last booked arrival needs no simulating. A train that is
        // still out after the margin is repeated until the end of the simulation.
        double last = train.departure.getDepartureTime() + train.route.getStops().getLast().getDepartureOffset()
                .or(train.route.getStops().getLast().getArrivalOffset()).orElseThrow(() -> new IllegalStateException("No time at the last stop"));
        double limit = full.getConfig().qsim().getEndTime().seconds();
        var result = run(train, Math.min(limit, last + MARGIN));
        boolean unfinished = result.audit.getOrDefault("unfinished_trains", 0L) != 0;
        return unfinished && last + MARGIN < limit ? run(train, limit) : result;
    }

    private Result run(Train train, double end) {
        try {
            var config = configs.get();
            config.qsim().setEndTime(end);
            var folder = Path.of(config.controller().getOutputDirectory());
            var scenario = alone(train, config);
            var events = new ArrayList<Event>();
            var manager = new EventsManagerImpl();
            var audit = new RunAudit(scenario, false);
            manager.addHandler(audit);
            manager.addHandler((BasicEventHandler) event -> {
                if (keepAll || CALLS.contains(event.getEventType())) events.add(event);
            });
            // The leg log only records the first timing calculation of each leg.
            var legs = folder.resolve("legs.csv");
            var profile = new PunctualSpeedProfile(settings.punctualAim, settings.punctualMinFactor, settings.punctualMinSpeed,
                    settings.punctualMaxFactor, true, legs, false);
            var railsim = new RailsimQSimModule();
            var qsim = new QSimBuilder(config).useDefaults().addQSimModule(railsim)
                    .addOverridingModule(new AbstractModule() {
                        @Override
                        public void install() {
                            bind(MatsimServices.class).toInstance(services(config));
                        }
                    })
                    .addOverridingQSimModule(new AbstractQSimModule() {
                        @Override
                        protected void configureQSim() {
                            bind(ch.sbb.matsim.contrib.railsim.qsimengine.disposition.SpeedProfile.class).toInstance(profile);
                            bind(DeadlockAvoidance.class).to(SectionLockDeadlockAvoidance.class).asEagerSingleton();
                        }
                    })
                    .configureQSimComponents(railsim::configure)
                    .build(scenario, manager);
            manager.initProcessing();
            qsim.run();
            manager.finishProcessing();
            profile.close();
            String error = null;
            try {
                audit.close();
            } catch (IllegalStateException e) {
                error = "safety audit failed";
            }
            String json = Files.readString(folder.resolve("audit.json"));
            var counts = new LinkedHashMap<String, Long>();
            for (var names : List.of(COUNTS, VIOLATIONS)) for (String name : names) {
                var match = Pattern.compile('"' + name + "\": (-?\\d+)").matcher(json);
                if (!match.find()) throw new IllegalStateException("No " + name + " in audit");
                counts.put(name, Long.parseLong(match.group(1)));
            }
            if (counts.get("scheduled_trains") != 1) error = "more than one train";
            var rows = Files.readAllLines(legs);
            return new Result(events, rows.subList(1, rows.size()), counts, scenario.getNetwork().getLinks().size(), error);
        } catch (Throwable e) {
            return new Result(List.of(), List.of(), Map.of(), 0, e.toString());
        }
    }

    private void runAll(Path output, int workers, Set<String> selected) throws Exception {
        var trains = new ArrayList<Train>();
        for (var line : full.getTransitSchedule().getTransitLines().values())
            for (var route : line.getRoutes().values())
                for (var departure : route.getDepartures().values()) {
                    var train = new Train(line, route, departure);
                    if (selected == null || selected.remove(train.key())) trains.add(train);
                }
        if (selected != null && !selected.isEmpty()) throw new IllegalArgumentException("Unknown trains " + selected);
        trains.sort(Comparator.comparing(Train::key));
        System.out.printf("%d trains on %d workers%n", trains.size(), workers);
        long begin = System.nanoTime();
        var calls = new ArrayList<Event>();
        var total = new LinkedHashMap<String, Long>();
        int failures = 0;
        try (var pool = Executors.newFixedThreadPool(workers);
             var legs = Files.newBufferedWriter(output.resolve("legs.csv"));
             BufferedWriter audits = Files.newBufferedWriter(output.resolve("solo_trains.tsv"))) {
            legs.write("vehicle,line,route,departure,stop_index,n_stops,from_link,to_link,now,goal_time,remaining_s,"
                    + "fastest_s,booked_s,cruise_ms,max_limit_ms,distance_m,feasible,v0_ms,accel,decel\n");
            audits.write("line\troute\tdeparture\tvehicle\tlinks\t" + String.join("\t", COUNTS) + "\t" + String.join("\t", VIOLATIONS) + "\terror\n");
            var results = new ArrayList<Future<Result>>();
            for (var train : trains) results.add(pool.submit(() -> run(train)));
            for (int i = 0; i < trains.size(); i++) {
                var train = trains.get(i);
                var result = results.set(i, null).get();
                calls.addAll(result.events);
                for (String row : result.legs) legs.append(row).append('\n');
                audits.append(train.key()).append('\t').append(train.departure.getVehicleId().toString()).append('\t').append(String.valueOf(result.links));
                for (var names : List.of(COUNTS, VIOLATIONS)) for (String name : names) {
                    long n = result.audit.getOrDefault(name, -1L);
                    audits.append('\t').append(String.valueOf(n));
                    total.merge(name, Math.max(n, 0), Long::sum);
                }
                audits.append('\t').append(result.error == null ? "" : result.error.replaceAll("\\s+", " ")).append('\n');
                if (result.error != null) {
                    failures++;
                    System.out.println("FAILED " + train.key() + ": " + result.error);
                }
                if ((i + 1) % 1000 == 0) System.out.printf(Locale.ROOT, "%d/%d trains, %.0f s%n", i + 1, trains.size(), (System.nanoTime() - begin) / 1e9);
            }
        }
        // The stable sort keeps the engine's event order within each train.
        calls.sort(Comparator.comparingDouble(Event::getTime));
        var writer = new EventWriterXML(output.resolve(keepAll ? "full.events.xml.gz" : "calls.events.xml.gz").toString());
        calls.forEach(writer::handleEvent);
        writer.closeFile();
        var json = new StringBuilder("{\n  \"passed\": " + (failures == 0) + ",\n  \"isolated_simulations\": " + trains.size());
        total.forEach((name, n) -> json.append(",\n  \"").append(name).append("\": ").append(n));
        Files.writeString(output.resolve("audit.json"), json.append("\n}\n"));
        System.out.printf(Locale.ROOT, "%d isolated simulations, %d failures, %.0f s%n", trains.size(), failures, (System.nanoTime() - begin) / 1e9);
        if (failures > 0) throw new IllegalStateException(failures + " trains failed. See solo_trains.tsv");
    }

    public static void main(String[] args) throws Exception {
        Path output = Path.of(args[1]).toAbsolutePath();
        int workers = Integer.parseInt(args[2]);
        boolean all = false;
        Set<String> selected = null;
        for (int i = 3; i < args.length; i++) switch (args[i]) {
            case "--full" -> all = true;
            case "--trains" -> selected = new TreeSet<>(Files.readAllLines(Path.of(args[++i])));
            default -> throw new IllegalArgumentException(args[i]);
        }
        Files.createDirectories(output);
        Path scratch = Files.createDirectories(output.resolve("tmp"));
        var solo = new SoloTrains(args[0], scratch, all);
        Configurator.setAllLevels("", Level.WARN);
        solo.runAll(output, workers, selected);
    }
}
