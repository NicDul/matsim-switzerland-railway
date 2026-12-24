/* *********************************************************************** *
 * project: org.matsim.*
 *                                                                         *
 * *********************************************************************** *
 *                                                                         *
 * copyright       : (C) 2023 by the members listed in the COPYING,        *
 *                   LICENSE and WARRANTY file.                            *
 * email           : info at matsim dot org                                *
 *                                                                         *
 * *********************************************************************** *
 *                                                                         *
 *   This program is free software; you can redistribute it and/or modify  *
 *   it under the terms of the GNU General Public License as published by  *
 *   the Free Software Foundation; either version 2 of the License, or     *
 *   (at your option) any later version.                                   *
 *   See also COPYING, LICENSE and WARRANTY file                           *
 *                                                                         *
 * *********************************************************************** */

package ch.sbb.run;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.Scenario;
import org.matsim.api.core.v01.network.Link;
import org.matsim.core.config.Config;
import org.matsim.core.config.ConfigUtils;
import org.matsim.core.config.groups.ControllerConfigGroup;
import org.matsim.core.controler.Controler;
import org.matsim.core.controler.AbstractModule;
import ch.sbb.matsim.contrib.railsim.RailsimControllerListener;
import org.matsim.core.controler.OutputDirectoryHierarchy;
import org.matsim.core.mobsim.qsim.AbstractQSimModule;
import org.matsim.core.scenario.ScenarioUtils;
import org.matsim.core.utils.misc.OptionalTime;
import org.matsim.core.utils.misc.Time;
import org.matsim.pt.transitSchedule.api.Departure;
import org.matsim.pt.transitSchedule.api.TransitLine;
import org.matsim.pt.transitSchedule.api.TransitRoute;
import org.matsim.vehicles.Vehicle;
import org.matsim.vehicles.VehicleType;

import ch.sbb.matsim.contrib.railsim.RailsimModule;
import ch.sbb.matsim.contrib.railsim.RailsimUtils;
import ch.sbb.matsim.contrib.railsim.config.RailsimConfigGroup;
import ch.sbb.matsim.contrib.railsim.config.RailsimConfigGroup.SpeedProfile;
import ch.sbb.matsim.contrib.railsim.qsimengine.PunctualProfileHook;
import ch.sbb.matsim.contrib.railsim.qsimengine.RailsimQSimModule;
import ch.sbb.matsim.contrib.railsim.qsimengine.deadlocks.DeadlockAvoidance;
import ch.sbb.matsim.contrib.railsim.qsimengine.deadlocks.NoDeadlockAvoidance;

/**
 * Runs a railway scenario with railsim. The first argument is the config file.
 * <p>
 * Without a {@code run.properties} file next to the config, this is railsim with its own defaults. That file selects
 * the exact-second speed profile, the dispatcher and the clearance check that the national scenario uses. One default
 * differs from railsim: every train may reverse ({@code reversibleSeconds=0}), because railsim stops with an exception
 * when a train that is not reversible has to turn round.
 * <pre>
 * vehicles            stock | realistic: speeds and lengths by train category          default stock
 * vehicles.file       CSV line_id,length_m,vmax_kmh,acceleration,deceleration, used before the category   default none
 * reversibleSeconds   seconds a train needs to reverse; &lt; 0 = not reversible            default 0
 * speedProfile        maxSpeed | adaptive | punctual                                   default maxSpeed
 * punctual.aim        arrive this many seconds before the published second; railsim rounds up   default 0.5
 * punctual.minFactor  never slower than this factor of the allowed speed               default 0
 * punctual.minSpeed   never slower than this speed [m/s]                               default 0
 * punctual.maxFactor  cruise at most at this factor of the allowed speed               default 1
 * punctual.legs       on | off: write one row per leg to punctual.legsFile             default off
 * punctual.legsFile   default punctual_legs.csv
 * punctual.trace      on | off: write every speed decision to punctual_trace.csv       default off
 * deadlockAvoidance   default (railsim's own) | sectionLock | none                     default default
 * clearance           track distance [m] at which trains beside a junction are clear of each other; 0 = not checked;
 *                     needs deadlockAvoidance=sectionLock                              default 0
 * clearance.narrow    the same on links with narrowGauge=true                          default clearance
 * freeRun             on | off: trains never wait for each other (diagnostic)          default off
 * pollInterval        railsim poll interval [s]                                        default: config value
 * updateInterval      railsim update interval [s]                                      default: config value
 * endTime             end of the simulation, e.g. 36:00:00                             default: config value
 * </pre>
 * System properties: {@code rail.audit} checks the run while it runs, {@code rail.compact} also leaves out the event
 * file, {@code rail.only=file} simulates only the departures listed in the file, {@code rail.waits=file} writes who
 * waited for whom.
 * <p>
 * Relative paths are resolved against the config directory and then against each of its ancestors.
 */
public final class RunSwitzerlandRailway {

	private static final Logger log = LogManager.getLogger(RunSwitzerlandRailway.class);

	private static final String PROPERTIES_FILE = "run.properties";

	/** For freeRun: no two trains can block each other. */
	static final int FREE_RUN_CAPACITY = 256;

	public static void main(String[] args) {

		if (args.length != 1) throw new IllegalArgumentException("RunSwitzerlandRailway config.xml");
		String configFilename = args[0];

		Path configPath = Paths.get(configFilename).toAbsolutePath().normalize();
		Path configDir = configPath.getParent();

		Settings settings = Settings.read(configDir);
		settings.log();

		Config config = ConfigUtils.loadConfig(configFilename, new RailsimConfigGroup());
		config.controller().setOverwriteFileSetting(OutputDirectoryHierarchy.OverwriteFileSetting.deleteDirectoryIfExists);
		// The scripts read gzip. MATSim 2027 writes zstd by default.
		config.controller().setCompressionType(ControllerConfigGroup.CompressionType.gzip);

		RailsimConfigGroup railsim = ConfigUtils.addOrGetModule(config, RailsimConfigGroup.class);
		railsim.setSpeedProfile(settings.punctual() ? SpeedProfile.custom : SpeedProfile.valueOf(settings.speedProfile));
		if (settings.pollInterval.isDefined()) {
			railsim.setPollInterval(settings.pollInterval.seconds());
		}
		if (settings.updateInterval.isDefined()) {
			railsim.setUpdateInterval(settings.updateInterval.seconds());
		}
		if (settings.endTime.isDefined()) {
			config.qsim().setEndTime(settings.endTime.seconds());
		}

		log.info("effective railsim config: speedProfile={} pollInterval={} updateInterval={} networkModes={} accelerationDefault={} decelerationDefault={}",
				railsim.getSpeedProfile(), railsim.getPollInterval(), railsim.getUpdateInterval(), railsim.getNetworkModes(),
				railsim.getAccelerationDefault(), railsim.getDecelerationDefault());
		log.info("effective qsim config: startTime={} endTime={} simEndtimeInterpretation={}",
				config.qsim().getStartTime(), config.qsim().getEndTime(), config.qsim().getSimEndtimeInterpretation());

		Scenario scenario = ScenarioUtils.loadScenario(config);

		adjustVehicles(scenario, settings);
		if (settings.clearance > 0) FoulingPoints.apply(scenario, settings.clearance, settings.clearanceNarrow);
		keepOnly(scenario, System.getProperty("rail.only"));
		adjustNetwork(scenario, settings);

		// compact writes station calls only. The audit follows every event in memory in either mode.
		boolean compact = Boolean.getBoolean("rail.compact");
		boolean audited = compact || Boolean.getBoolean("rail.audit");
		if (compact) {
			config.controller().setWriteEventsInterval(0);
			config.controller().setWriteEventsUntilIteration(-1);
			config.controller().setDumpDataAtEnd(false);
			config.controller().setCreateGraphs(false);
		}
		Controler controler = new Controler(scenario);
		RunAudit audit = audited ? new RunAudit(scenario, compact) : null;
		controler.addOverridingModule(compact ? new AbstractModule() {
			@Override public void install() {
				installQSimModule(new RailsimQSimModule());
				addControllerListenerBinding().to(RailsimControllerListener.class);
			}
		} : new RailsimModule());
		if (audited) controler.addOverridingModule(new AbstractModule() {
			@Override public void install() {
				addEventHandlerBinding().toInstance(audit);
			}
		});

		final PunctualSpeedProfile punctual = settings.punctual() ? settings.punctualProfile() : null;
		PunctualProfileHook.reset(punctual != null);
		if (punctual != null && settings.clearance > 0) {
			var junctions = JunctionPlan.of(scenario);
			punctual.follow(junctions);
			scenario.addScenarioElement(JunctionPlan.ELEMENT, junctions);
		}
		if (punctual != null) {
			log.info("speedProfile=punctual: aim = published arrival - {} s, minFactor={} minSpeed={} m/s maxFactor={} legs={}",
					settings.punctualAim, settings.punctualMinFactor, settings.punctualMinSpeed, settings.punctualMaxFactor,
					settings.punctualLegs);
			controler.addOverridingQSimModule(new AbstractQSimModule() {
				@Override
				protected void configureQSim() {
					bind(ch.sbb.matsim.contrib.railsim.qsimengine.disposition.SpeedProfile.class).toInstance(punctual);
				}
			});
		}
		// railsim's own strategy claims the running direction of every single track on the whole remaining route.
		// SectionLockDeadlockAvoidance only locks the sections that the timetable uses in both directions.
		String deadlockAvoidance = settings.freeRun ? Settings.DEADLOCK_NONE : settings.deadlockAvoidance;
		if (settings.freeRun) {
			log.info("freeRun=on: every link capacity {} and no deadlock avoidance - diagnostic only", FREE_RUN_CAPACITY);
		}
		switch (deadlockAvoidance) {
			case Settings.DEADLOCK_SECTION_LOCK -> {
				log.info("deadlockAvoidance=sectionLock: binding {} to {}", DeadlockAvoidance.class.getSimpleName(),
						SectionLockDeadlockAvoidance.class.getSimpleName());
				controler.addOverridingQSimModule(new AbstractQSimModule() {
					@Override
					protected void configureQSim() {
						bind(DeadlockAvoidance.class)
								.to(SectionLockDeadlockAvoidance.class)
								.asEagerSingleton();
					}
				});
			}
			case Settings.DEADLOCK_NONE -> {
				log.info("deadlockAvoidance=none: binding {} to {}", DeadlockAvoidance.class.getSimpleName(),
						NoDeadlockAvoidance.class.getSimpleName());
				controler.addOverridingQSimModule(new AbstractQSimModule() {
					@Override
					protected void configureQSim() {
						bind(DeadlockAvoidance.class).to(NoDeadlockAvoidance.class).asEagerSingleton();
					}
				});
			}
			default -> log.info("deadlockAvoidance=default: railsim's own SimpleDeadlockAvoidance is used");
		}

		// if you have other extensions that provide QSim components, call their configure-method here
		controler.configureQSimComponents(components -> new RailsimQSimModule().configure(components));

		try (audit) {
			controler.run();
		}

		if (punctual != null) {
			punctual.close();
		}

		log.info("Done.");
	}

	/**
	 * With -Drail.only=file: simulate only the departures listed there, one id per line. Clearance zones and stop
	 * positions are those of the full timetable, so a region can be tried out quickly. Confirm with a full run:
	 * trains missing from the list can be the ones that matter.
	 */
	static void keepOnly(Scenario scenario, String file) {
		if (file == null) return;
		Set<String> wanted;
		try {
			wanted = new HashSet<>(Files.readAllLines(Path.of(file)));
		} catch (IOException e) {
			throw new IllegalArgumentException("cannot read rail.only file " + file, e);
		}
		int kept = 0;
		for (var line : List.copyOf(scenario.getTransitSchedule().getTransitLines().values())) {
			for (var route : List.copyOf(line.getRoutes().values())) {
				for (var departure : List.copyOf(route.getDepartures().values())) {
					if (wanted.remove(departure.getId().toString())) {
						kept++;
						continue;
					}
					route.removeDeparture(departure);
					scenario.getTransitVehicles().removeVehicle(departure.getVehicleId());
				}
				if (route.getDepartures().isEmpty()) line.removeRoute(route);
			}
			if (line.getRoutes().isEmpty()) scenario.getTransitSchedule().removeTransitLine(line);
		}
		wanted.remove("");
		if (!wanted.isEmpty()) throw new IllegalArgumentException("unknown departures in " + file + ", such as " + wanted.iterator().next());
		log.warn("rail.only: PARTIAL RUN with {} departures", kept);
	}

	// ------------------------------------------------------------------ network

	static void adjustNetwork(Scenario scenario, Settings settings) {

		Map<String, String> pairIds = new HashMap<>();
		for (Link link : scenario.getNetwork().getLinks().values()) {
			RailsimUtils.setTrainCapacity(link, settings.freeRun ? FREE_RUN_CAPACITY : 1);
			RailsimUtils.setResourceId(link, linkPairResourceId(pairIds, link));
		}
		log.info("network adjusted: {} links, {} resources", scenario.getNetwork().getLinks().size(), pairIds.size());
	}

	/**
	 * All links between the same two nodes, in both directions, share one resource of capacity 1.
	 */
	private static String linkPairResourceId(Map<String, String> pairIds, Link link) {
		String from = link.getFromNode().getId().toString();
		String to = link.getToNode().getId().toString();
		String key = from.compareTo(to) <= 0 ? from + "|" + to : to + "|" + from;
		return pairIds.computeIfAbsent(key, k -> "resource_" + pairIds.size());
	}

	// ----------------------------------------------------------------- vehicles

	static void adjustVehicles(Scenario scenario, Settings settings) {

		// remove the input vehicles and types; this run class defines its own fleet per line category
		for (Vehicle vehicle : new ArrayList<>(scenario.getTransitVehicles().getVehicles().values())) {
			scenario.getTransitVehicles().removeVehicle(vehicle.getId());
		}
		for (VehicleType vehicleType : new ArrayList<>(scenario.getTransitVehicles().getVehicleTypes().values())) {
			scenario.getTransitVehicles().removeVehicleType(vehicleType.getId());
		}

		List<VehicleSpec> table = settings.vehicles.equals(Settings.VEHICLES_REALISTIC)
				? VehicleSpec.realisticTable()
				: VehicleSpec.stockTable();
		List<VehicleSpec> fileSpecs = settings.vehiclesFile == null ? List.of() : readVehicleFile(settings.vehiclesFile);

		log.info("vehicles={}: {} category types, {} types from vehicles.file", settings.vehicles, table.size(), fileSpecs.size());
		for (VehicleSpec spec : table) {
			log.info("  category {}: length={} m vmax={} km/h acceleration={} deceleration={}",
					spec.prefix, spec.length, Math.round(spec.vmax * 3.6 * 100) / 100., spec.acceleration, spec.deceleration);
		}
		for (VehicleSpec spec : fileSpecs) {
			log.info("  file {}: length={} m vmax={} km/h acceleration={} deceleration={}",
					spec.prefix, spec.length, Math.round(spec.vmax * 3.6 * 100) / 100., spec.acceleration, spec.deceleration);
		}

		Map<String, VehicleType> types = new HashMap<>();

		for (TransitLine line : scenario.getTransitSchedule().getTransitLines().values()) {
			VehicleSpec spec = selectVehicleSpec(line.getId().toString(), line.getName(), fileSpecs, table);
			VehicleType vehicleType = types.computeIfAbsent(spec.prefix, p -> createVehicleType(scenario, spec, settings));

			for (TransitRoute route : line.getRoutes().values()) {
				for (Departure dep : route.getDepartures().values()) {

					Id<Vehicle> newVehId = Id.createVehicleId("line_" + line.getName() + "_" + dep.getId());
					dep.setVehicleId(newVehId);
					Vehicle newVehicle = scenario.getTransitVehicles().getFactory().createVehicle(newVehId, vehicleType);
					scenario.getTransitVehicles().addVehicle(newVehicle);
				}
			}
		}

		log.info("created {} train vehicles of {} types", scenario.getTransitVehicles().getVehicles().size(), types.size());
	}

	private static VehicleType createVehicleType(Scenario scenario, VehicleSpec spec, Settings settings) {
		VehicleType type = scenario.getTransitVehicles().getFactory().createVehicleType(Id.create(spec.prefix.isEmpty() ? VehicleSpec.FALLBACK : spec.prefix, VehicleType.class));
		type.getCapacity().setStandingRoom(1000);
		type.setLength(spec.length);
		type.setMaximumVelocity(spec.vmax);
		type.setNetworkMode("rail");
		if (spec.acceleration > 0) {
			RailsimUtils.setTrainAcceleration(type, spec.acceleration);
		}
		if (spec.deceleration > 0) {
			RailsimUtils.setTrainDeceleration(type, spec.deceleration);
		}
		// railsim >= 2026.0-2025w42 throws if a train enters the opposite link of its head link and is not
		// marked reversible. A negative reversibleSeconds means "not reversible" and leaves the attribute unset.
		if (settings.reversibleSeconds >= 0) {
			RailsimUtils.setTrainReversible(type, settings.reversibleSeconds);
		}
		scenario.getTransitVehicles().addVehicleType(type);
		return type;
	}

	/** The row with this GTFS line id, else the longest matching line-name prefix. */
	private static VehicleSpec selectVehicleSpec(String lineId, String lineName, List<VehicleSpec> fileSpecs, List<VehicleSpec> table) {
		for (VehicleSpec row : fileSpecs) {
			if (row.prefix.equals(lineId)) return row;
		}
		VehicleSpec spec = longestPrefix(fileSpecs, lineName);
		if (spec != null) {
			return spec;
		}
		spec = longestPrefix(table, lineName);
		if (spec != null) {
			return spec;
		}
		return table.stream().filter(s -> s.prefix.equals(VehicleSpec.FALLBACK)).findFirst().orElseThrow();
	}

	private static VehicleSpec longestPrefix(List<VehicleSpec> specs, String lineName) {
		VehicleSpec best = null;
		if (lineName == null) {
			return null;
		}
		for (VehicleSpec spec : specs) {
			if (lineName.startsWith(spec.prefix) && (best == null || spec.prefix.length() > best.prefix.length())) {
				best = spec;
			}
		}
		return best;
	}

	/** CSV {@code line_id,length_m,vmax_kmh,acceleration,deceleration}. */
	private static List<VehicleSpec> readVehicleFile(Path file) {
		List<VehicleSpec> specs = new ArrayList<>();
		try (BufferedReader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
			String line;
			int lineNo = 0;
			while ((line = in.readLine()) != null) {
				lineNo++;
				line = line.trim();
				if (line.isEmpty() || line.startsWith("#")) {
					continue;
				}
				String[] p = line.split(",");
				if (p.length != 5) {
					throw new IllegalArgumentException("invalid row " + lineNo + " in " + file + ": " + line);
				}
				try {
					specs.add(new VehicleSpec(p[0].trim(), Double.parseDouble(p[1].trim()),
							Double.parseDouble(p[2].trim()) / 3.6, Double.parseDouble(p[3].trim()),
							Double.parseDouble(p[4].trim())));
				} catch (NumberFormatException e) {
					if (lineNo == 1) {
						continue; // header
					}
					throw new IllegalArgumentException("invalid number in row " + lineNo + " of " + file + ": " + line, e);
				}
			}
		} catch (IOException e) {
			throw new IllegalArgumentException("cannot read vehicles file " + file, e);
		}
		if (specs.isEmpty()) {
			throw new IllegalArgumentException("no vehicle rows in " + file);
		}
		return specs;
	}

	/** One rolling-stock parameter set; {@code prefix} is both the line-name prefix and the vehicle type id. */
	private record VehicleSpec(String prefix, double length, double vmax, double acceleration, double deceleration) {

		static final String FALLBACK = "other";

		/** Values of the stock run class: 100 m/s (360 km/h) for IC/EC/IR, 100 km/h for RE/S/other, no railsim accel/decel. */
		static List<VehicleSpec> stockTable() {
			return List.of(
					new VehicleSpec("IC", 250., 100., 0., 0.),
					new VehicleSpec("EC", 250., 100., 0., 0.),
					new VehicleSpec("IR", 250., 100., 0., 0.),
					new VehicleSpec("RE", 300., 27.777, 0., 0.),
					new VehicleSpec("S", 150., 27.777, 0., 0.),
					new VehicleSpec(FALLBACK, 150., 27.777, 0., 0.));
		}

		/** Typical Swiss rolling stock with constant acceleration. The router writes a more exact vehicles.file. */
		static List<VehicleSpec> realisticTable() {
			return List.of(
					new VehicleSpec("IC", 205., 55.556, 0.45, 0.60),
					new VehicleSpec("EC", 195., 55.556, 0.45, 0.60),
					new VehicleSpec("IR", 150., 44.444, 0.60, 0.65),
					new VehicleSpec("RE", 120., 44.444, 0.70, 0.70),
					new VehicleSpec("S", 100., 38.889, 0.85, 0.85),
					new VehicleSpec(FALLBACK, 100., 38.889, 0.70, 0.70));
		}
	}

	// ---------------------------------------------------------------- settings

	/** All run.properties values, with defaults reproducing the stock logic. */
	static final class Settings {

		static final String VEHICLES_STOCK = "stock";
		static final String VEHICLES_REALISTIC = "realistic";
		static final String DEADLOCK_DEFAULT = "default";
		static final String DEADLOCK_SECTION_LOCK = "sectionLock";
		static final String DEADLOCK_NONE = "none";

		final Path configDir;
		final String vehicles;
		final Path vehiclesFile;
		final double reversibleSeconds;
		final String speedProfile;
		final double punctualAim;
		final double punctualMinFactor;
		final double punctualMinSpeed;
		final double punctualMaxFactor;
		final boolean punctualLegs;
		final Path punctualLegsFile;
		final boolean punctualTrace;
		final boolean freeRun;
		final OptionalTime pollInterval;
		final OptionalTime updateInterval;
		final OptionalTime endTime;
		final String deadlockAvoidance;
		final double clearance, clearanceNarrow;

		private Settings(Path configDir, Properties p) {
			this.configDir = configDir;
			this.vehicles = oneOf(p, "vehicles", VEHICLES_STOCK, VEHICLES_STOCK, VEHICLES_REALISTIC);
			this.vehiclesFile = optionalPath(p, "vehicles.file");
			this.reversibleSeconds = number(p, "reversibleSeconds", 0.);
			this.speedProfile = oneOf(p, "speedProfile", SpeedProfile.maxSpeed.name(),
					SpeedProfile.maxSpeed.name(), SpeedProfile.adaptive.name(), "punctual");
			this.punctualAim = number(p, "punctual.aim", PunctualSpeedProfile.DEFAULT_AIM);
			this.punctualMinFactor = number(p, "punctual.minFactor", PunctualSpeedProfile.DEFAULT_MIN_FACTOR);
			this.punctualMinSpeed = number(p, "punctual.minSpeed", PunctualSpeedProfile.DEFAULT_MIN_SPEED);
			this.punctualMaxFactor = number(p, "punctual.maxFactor", PunctualSpeedProfile.DEFAULT_MAX_FACTOR);
			this.punctualLegs = oneOf(p, "punctual.legs", "off", "off", "on").equals("on");
			this.punctualLegsFile = Paths.get(p.getProperty("punctual.legsFile", "punctual_legs.csv").trim());
			this.punctualTrace = oneOf(p, "punctual.trace", "off", "off", "on").equals("on");
			this.freeRun = oneOf(p, "freeRun", "off", "off", "on").equals("on");
			this.pollInterval = optionalTime(p, "pollInterval");
			this.updateInterval = optionalTime(p, "updateInterval");
			this.endTime = optionalTime(p, "endTime");
			this.deadlockAvoidance = oneOf(p, "deadlockAvoidance", DEADLOCK_DEFAULT,
					DEADLOCK_DEFAULT, DEADLOCK_SECTION_LOCK, DEADLOCK_NONE);
			this.clearance = number(p, "clearance", 0.);
			this.clearanceNarrow = number(p, "clearance.narrow", clearance);
			if (clearance > 0 && !deadlockAvoidance.equals(DEADLOCK_SECTION_LOCK))
				throw new IllegalArgumentException("clearance needs deadlockAvoidance=sectionLock");
		}

		static Settings read(Path configDir) {
			Path file = configDir == null ? Paths.get(PROPERTIES_FILE) : configDir.resolve(PROPERTIES_FILE);
			Properties p = new Properties();
			if (Files.isRegularFile(file)) {
				try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
					p.load(reader);
				} catch (IOException e) {
					throw new IllegalArgumentException("cannot read " + file, e);
				}
				log.info("loaded settings from {}", file);
				Set<String> known = new LinkedHashSet<>(List.of("vehicles", "vehicles.file", "reversibleSeconds",
						"speedProfile", "punctual.aim", "punctual.minFactor", "punctual.minSpeed", "punctual.maxFactor",
						"punctual.legs", "punctual.legsFile", "punctual.trace", "freeRun", "pollInterval", "updateInterval",
						"endTime", "deadlockAvoidance", "clearance", "clearance.narrow"));
				for (String key : p.stringPropertyNames()) {
					if (!known.contains(key)) {
						log.warn("unknown property '{}' in {} - ignored", key, file);
					}
				}
			} else {
				log.info("no {} next to the config file ({}) - using the defaults", PROPERTIES_FILE, file);
			}
			return new Settings(configDir, p);
		}

		boolean punctual() {
			return speedProfile.equals("punctual");
		}

		PunctualSpeedProfile punctualProfile() {
			return new PunctualSpeedProfile(punctualAim, punctualMinFactor, punctualMinSpeed, punctualMaxFactor,
					punctualLegs, punctualLegsFileResolved(), punctualTrace);
		}

		private Path punctualLegsFileResolved() {
			return punctualLegsFile.isAbsolute() ? punctualLegsFile
					: (configDir == null ? punctualLegsFile : configDir.resolve(punctualLegsFile)).normalize();
		}

		void log() {
			log.info("vehicles={} vehicles.file={} reversibleSeconds={} speedProfile={} pollInterval={} updateInterval={} "
							+ "endTime={} deadlockAvoidance={} clearance={} clearance.narrow={} freeRun={}",
					vehicles, vehiclesFile == null ? "-" : vehiclesFile, reversibleSeconds, speedProfile,
					pollInterval.isDefined() ? pollInterval.seconds() : "config", updateInterval.isDefined() ? updateInterval.seconds() : "config",
					endTime.isDefined() ? Time.writeTime(endTime.seconds()) : "config", deadlockAvoidance,
					clearance, clearanceNarrow, freeRun);
		}

		/**
		 * Resolve a relative input path against the config directory and then its ancestors.
		 */
		Path resolveInput(String path, String property) {
			Path p = Paths.get(path);
			if (p.isAbsolute()) {
				if (!Files.isRegularFile(p)) {
					throw new IllegalArgumentException(property + "=" + path + " does not exist");
				}
				return p;
			}
			for (Path dir = configDir; dir != null; dir = dir.getParent()) {
				Path candidate = dir.resolve(path);
				if (Files.isRegularFile(candidate)) {
					return candidate;
				}
			}
			throw new IllegalArgumentException(property + "=" + path + " not found in " + configDir + " or any parent directory");
		}

		private Path optionalPath(Properties p, String key) {
			String value = p.getProperty(key, "").trim();
			return value.isEmpty() ? null : resolveInput(value, key);
		}

		private static String oneOf(Properties p, String key, String defaultValue, String... allowed) {
			String value = p.getProperty(key, defaultValue).trim();
			for (String a : allowed) {
				if (a.equals(value)) {
					return value;
				}
			}
			throw new IllegalArgumentException("property " + key + "=" + value + " is not one of " + List.of(allowed));
		}

		private static double number(Properties p, String key, double defaultValue) {
			String value = p.getProperty(key, "").trim();
			if (value.isEmpty()) {
				return defaultValue;
			}
			try {
				return Double.parseDouble(value);
			} catch (NumberFormatException e) {
				throw new IllegalArgumentException("property " + key + "=" + value + " is not a number", e);
			}
		}

		/** Optional seconds value; accepts plain seconds or MATSim time format (hh:mm:ss). */
		private static OptionalTime optionalTime(Properties p, String key) {
			String value = p.getProperty(key, "").trim();
			if (value.isEmpty()) {
				return OptionalTime.undefined();
			}
			try {
				return OptionalTime.defined(Double.parseDouble(value));
			} catch (NumberFormatException e) {
				return OptionalTime.defined(Time.parseTime(value));
			}
		}
	}
}
