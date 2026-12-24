package ch.sbb.run;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.network.Link;
import org.matsim.core.utils.misc.OptionalTime;
import org.matsim.pt.transitSchedule.api.Departure;
import org.matsim.pt.transitSchedule.api.TransitRoute;
import org.matsim.pt.transitSchedule.api.TransitStopFacility;

import ch.sbb.matsim.contrib.railsim.qsimengine.PunctualProfileHook;
import ch.sbb.matsim.contrib.railsim.qsimengine.RailsimCalc;
import ch.sbb.matsim.contrib.railsim.qsimengine.TrainInfo;
import ch.sbb.matsim.contrib.railsim.qsimengine.TrainPosition;
import ch.sbb.matsim.contrib.railsim.qsimengine.disposition.PlannedArrival;
import ch.sbb.matsim.contrib.railsim.qsimengine.disposition.SpeedProfile;

/**
 * Target the published arrival second. Plan with the limits under the entire train.
 * Once the limit is chosen the engine still controls reservations, acceleration and braking.
 */
public final class PunctualSpeedProfile implements SpeedProfile {
	private static final Logger log = LogManager.getLogger(PunctualSpeedProfile.class);

	// Physical arrival in (A - 1, A] produces a MATSim event at second A.
	public static final double DEFAULT_AIM = 0.5;
	public static final double DEFAULT_MIN_FACTOR = 0;
	public static final double DEFAULT_MIN_SPEED = 0;
	public static final double DEFAULT_MAX_FACTOR = 1;
	private static final double ARRIVAL_TOLERANCE = 0.3;
	private static final double DEFAULT_PACING_DISTANCE = 50_000;
	/**
	 * A slow train in a clearance zone can keep another one waiting. It then clears the zone first and spends the
	 * margin of the leg behind it: at line speed, or slower if there is too little track left for the margin.
	 */
	private static final double[] CLEARING_SPEEDS = clearingSpeeds();
	/**
	 * The margin must fit behind the zone without going slower than this. A train that has cleared the zone just
	 * short of its stopping place all but stands there until the minute it is due.
	 */
	private static final double SLOWEST_CRUISE = 0.2;
	/** Be out of a zone this many seconds before the next train is due to need it. */
	private static final double GOAL_MARGIN = 3;
	/** The engine asks for a new speed up to this many metres after the end of the zone. */
	private static final double RESPONSE = 10;

	/** In small steps from walking pace, the slowest first. */
	private static double[] clearingSpeeds() {
		var speeds = new ArrayList<Double>();
		for (double speed = 1.5; speed < 45; speed *= 1.07) speeds.add(speed);
		speeds.add(Double.POSITIVE_INFINITY);
		return speeds.stream().mapToDouble(Double::doubleValue).toArray();
	}

	/**
	 * Distance to the next stop (metres) at which to start spending the leg's running-time
	 * margin. A departure can clear a shared junction before slowing for a booked arrival.
	 * Two departures on the same path can have different trains to meet. The index is the
	 * destination call, counting the origin as zero.
	 */
	static double pacingDistance(Departure departure, int stop) {
		if (departure == null) return DEFAULT_PACING_DISTANCE;
		Object value = departure.getAttributes().getAttribute("rail.paceFromMetres." + stop);
		if (value == null) return DEFAULT_PACING_DISTANCE;
		if (value instanceof Number number && Double.isFinite(number.doubleValue()) && number.doubleValue() > 0)
			return number.doubleValue();
		throw new IllegalArgumentException("Invalid pacing distance for " + departure.getId() + " at stop " + stop);
	}

	/**
	 * Seconds of running-time margin to spend in the first 40 % of a leg, before the train
	 * reaches the next crossing. An opposing train can then pass a single-track section
	 * first. The train paces from the start of the leg and makes up the time later.
	 * The fast trial runner encodes the same setting as a negative pacing distance.
	 */
	static double earlySlack(Departure departure, int stop) {
		if (departure == null) return 0;
		Object value = departure.getAttributes().getAttribute("rail.earlySlackSeconds." + stop);
		if (value == null) return 0;
		if (value instanceof Number number && Double.isFinite(number.doubleValue()) && number.doubleValue() > 0)
			return number.doubleValue();
		throw new IllegalArgumentException("Invalid early slack for " + departure.getId() + " at stop " + stop);
	}

	/**
	 * Timing points of a leg, from the departure attribute {@code rail.timingPoint.N}:
	 * {@code link@second[;link@second...]} with day seconds. Before that second the train may
	 * not reserve the link, so it waits in front of it as at a signal held for a crossing.
	 * Published stops and times do not change. N counts calls as for the pacing distance.
	 */
	public static boolean held(double time, TrainPosition position, Id<Link> link) {
		var pt = position.getPt();
		if (pt == null || pt.getDeparture() == null) return false;
		Object value = pt.getDeparture().getAttributes().getAttribute("rail.timingPoint." + pt.getCurrentStopIndex());
		if (value == null) return false;
		String id = link.toString();
		for (String point : value.toString().split(";")) {
			int at = point.indexOf('@');
			if (at < 1) throw new IllegalArgumentException("Invalid timing point " + point + " for " + pt.getDeparture().getId());
			if (point.substring(0, at).equals(id) && time < Double.parseDouble(point.substring(at + 1))) return true;
		}
		return false;
	}

	private final double aim, minFactor, minSpeed, maxFactor;
	private final boolean trace;
	private final Path legsFile;
	private BufferedWriter legsOut, traceOut;
	private final Map<String, Leg> legs = new HashMap<>();
	private JunctionPlan junctions = JunctionPlan.none();
	private long calls, solves, infeasible;

	private static final class Leg {
		final int stop, first, routeSize;
		final double[] start;
		final SpeedLimits plain;
		/** The zone that another train waits for, or null. */
		private Zone wanted;
		/** Zones this train should leave before the next one needs them, and ways to do so, the slowest first. */
		final List<JunctionPlan.Goal> goals;
		private final double[] goalEnds;
		private final Zone[] goalZones;
		/** Running time to the next stop after {@link #meetGoals}. */
		double arriveIn;
		private final int from;
		private final double[] ends, speeds;
		final double paceFrom, slack;
		double initial = -1;
		int lastHead;
		Id<Link> lastLink;
		double cruise;
		boolean logged;

		Leg(TrainPosition position, int head, int stop, int end, TrainInfo train, List<JunctionPlan.Goal> goals) {
			this.stop = stop;
			var pt = position.getPt();
			paceFrom = pacingDistance(pt == null ? null : pt.getDeparture(), stop);
			slack = earlySlack(pt == null ? null : pt.getDeparture(), stop);
			first = head;
			routeSize = position.getRouteSize();
			// Track before the current link matters until the tail leaves it.
			int from = head;
			double x = 0;
			while (from > 0 && -x < train.length()) x -= position.getRoute(--from).getLength();
			start = new double[end - head + 1];
			this.from = from;
			ends = new double[end - from + 1];
			speeds = new double[ends.length];
			for (int i = from; i <= end; i++) {
				var link = position.getRoute(i);
				if (i == head) x = 0;
				if (i >= head) start[i - head] = x;
				x += link.getLength();
				ends[i - from] = x;
				speeds[i - from] = link.getAllowedFreespeed(position.getDriver());
			}
			plain = new SpeedLimits(ends, speeds, train.length(), train.deceleration());
			this.goals = goals;
			goalEnds = new double[goals.size()];
			goalZones = new Zone[goalEnds.length];
			for (int i = 0; i < goalEnds.length; i++) {
				int link = goals.get(i).lastLink() - from;
				goalEnds[i] = link < 0 || link >= ends.length ? Double.NEGATIVE_INFINITY : ends[link] + train.length();
			}
		}

		/**
		 * The slowest way to leave every zone in time, or the fastest one if none is fast enough. If the train can
		 * only be in time by arriving sooner, it does so, but not before {@code earliest}. {@link #arriveIn} is then
		 * the running time left.
		 */
		SpeedLimits meetGoals(double time, double x, double v0, double latest, double earliest, double vmax, TrainInfo train) {
			SpeedLimits best = plain;
			double remaining = latest;
			arriveIn = latest;
			double a = train.acceleration(), d = train.deceleration();
			for (int i = 0; i < goalEnds.length; i++) {
				if (goalEnds[i] <= x || goalEnds[i] > plain.distance() + 1e-6) continue;
				double[] at = {goalEnds[i]};
				double left = goals.get(i).deadline() - GOAL_MARGIN - time;
				if (leaves(best, x, v0, remaining, vmax, a, d, at) <= left) continue;
				if (goalZones[i] == null) goalZones[i] = new Zone(goals.get(i).lastLink() - from, train);
				Zone zone = goalZones[i];
				best = zone.leave(x, v0, remaining, left, vmax, a, d);
				if (earliest >= remaining || leaves(best, x, v0, remaining, vmax, a, d, at) <= left) continue;
				double soon = earliest, late = remaining;
				while (late - soon > 0.5) {
					double middle = (soon + late) / 2;
					if (leaves(zone.leave(x, v0, middle, left, vmax, a, d), x, v0, middle, vmax, a, d, at) <= left) soon = middle;
					else late = middle;
				}
				remaining = arriveIn = soon;
				best = zone.leave(x, v0, remaining, left, vmax, a, d);
			}
			return best;
		}

		/** Ways to clear the track up to one link and to spend the margin of the leg behind it. */
		private final class Zone {
			/** The front of the train is here when its tail leaves the zone. */
			final double end;
			/** At one speed until the tail has left, the slowest first. */
			final List<SpeedLimits> steady = new ArrayList<>();
			/**
			 * Faster, but braking before the end of the zone. If there is little track left behind it, only a train
			 * that is slow by then can spend its margin there.
			 */
			final List<SpeedLimits> braking = new ArrayList<>();
			/** Where the train starts to brake in each of these. */
			final List<Double> brakesAt = new ArrayList<>();

			Zone(int last, TrainInfo train) {
				end = ends[last] + train.length();
				double d = train.deceleration();
				for (int k = 0; k < CLEARING_SPEEDS.length; k++) {
					double speed = CLEARING_SPEEDS[k];
					double[] slowest = new double[ends.length];
					Arrays.fill(slowest, 0, last + 1, speed);
					steady.add(new SpeedLimits(ends, speeds, train.length(), d, slowest, RESPONSE));
					if (k % 3 != 0 || Double.isInfinite(speed)) continue;
					int until = 0;
					while (until < ends.length && ends[until] <= end - speed * speed / (2 * d) - RESPONSE) until++;
					if (until == 0) continue;
					slowest = new double[ends.length];
					Arrays.fill(slowest, 0, until, speed);
					braking.add(new SpeedLimits(ends, speeds, train.length(), d, slowest, RESPONSE - train.length()));
					brakesAt.add(ends[until - 1]);
				}
			}

			/** The slowest way to leave the zone within {@code left} seconds, or the one that leaves it first. */
			SpeedLimits leave(double x, double v0, double remaining, double left, double vmax, double a, double d) {
				double[] at = {end};
				// The fastest that still leaves enough track to spend the rest of the margin.
				int low = -1, high = steady.size() - 1;
				while (low < high) {
					int middle = (low + high + 1) / 2;
					if (steady.get(middle).time(x, v0, SLOWEST_CRUISE, a, d) < remaining) high = middle - 1;
					else low = middle;
				}
				SpeedLimits best = low < 0 ? plain : steady.get(low);
				double first = leaves(best, x, v0, remaining, vmax, a, d, at);
				if (first <= left) {
					for (high = low, low = 0; low < high; ) {
						int middle = (low + high) / 2;
						if (leaves(steady.get(middle), x, v0, remaining, vmax, a, d, at) <= left) high = middle;
						else low = middle + 1;
					}
					return steady.get(low);
				}
				for (int k = 0; k < braking.size() && first > left; k++) {
					// From here on it only has to be slow in time. The rest of the plan is that of any other train.
					SpeedLimits plan = brakesAt.get(k) <= x ? plain : braking.get(k);
					if (plan.time(x, v0, SLOWEST_CRUISE, a, d) < remaining) continue;
					double leaves = leaves(plan, x, v0, remaining, vmax, a, d, at);
					if (leaves >= first) continue;
					best = plan;
					first = leaves;
				}
				return best;
			}
		}

		private static double leaves(SpeedLimits plan, double x, double v0, double remaining, double vmax, double a,
									 double d, double[] at) {
			return plan.times(x, v0, solve(plan, x, v0, vmax, remaining, a, d), a, d, at)[0];
		}

		boolean hasGoal(double x) {
			for (double end : goalEnds) if (end > x) return true;
			return false;
		}

		/** Prepare to clear the zone on these links. The train is at {@code x}. Null: no train waits. */
		void clear(Set<Id<Link>> zone, TrainPosition position, double x, TrainInfo train) {
			int last = -1;
			if (zone != null)
				for (int i = 0; i < ends.length; i++) if (zone.contains(position.getRoute(from + i).getLinkId())) last = i;
			if (last < 0 || ends[last] + train.length() <= x) wanted = null;
			else if (wanted == null || wanted.end != ends[last] + train.length()) wanted = new Zone(last, train);
		}

		boolean matches(TrainPosition position, int head, int stop) {
			return this.stop == stop && position.getRouteSize() == routeSize && head >= first
				&& head < first + start.length && lastLink.equals(position.getRoute(lastHead).getLinkId());
		}
	}

	public PunctualSpeedProfile(double aim, double minFactor, double minSpeed,
								double maxFactor, boolean writeLegs, Path legsFile, boolean trace) {
		this.trace = trace;
		this.aim = aim;
		this.minFactor = minFactor;
		this.minSpeed = minSpeed;
		this.maxFactor = Math.max(1e-6, maxFactor);
		this.legsFile = legsFile;
		if (writeLegs) {
			try {
				if (legsFile.toAbsolutePath().getParent() != null) {
					Files.createDirectories(legsFile.toAbsolutePath().getParent());
				}
				legsOut = Files.newBufferedWriter(legsFile, StandardCharsets.UTF_8);
				legsOut.write("vehicle,line,route,departure,stop_index,n_stops,from_link,to_link,now,goal_time,"
						+ "remaining_s,fastest_s,booked_s,cruise_ms,max_limit_ms,distance_m,feasible,v0_ms,accel,decel\n");
			} catch (IOException e) {
				log.warn("punctual: cannot write {} - leg log disabled", legsFile, e);
				legsOut = null;
			}
		}
	}

	@Override
	public PlannedArrival getNextArrival(double time, TrainPosition position) {
		var pt = position.getPt();
		if (pt == null)
			return PlannedArrival.UNDEFINED;
		TransitStopFacility stop = position.getNextStop();
		if (stop == null)
			return PlannedArrival.UNDEFINED;
		TransitRoute tr = pt.getTransitRoute();
		Departure dep = pt.getDeparture();
		if (tr == null || dep == null)
			return PlannedArrival.UNDEFINED;
		int idx = pt.getCurrentStopIndex();
		if (idx < 0 || idx >= tr.getStops().size())
			return PlannedArrival.UNDEFINED;
		OptionalTime arrival = tr.getStops().get(idx).getArrivalOffset();
		if (arrival.isUndefined())
			return PlannedArrival.UNDEFINED;
		return new PlannedArrival(dep.getDepartureTime() + arrival.seconds(), List.of());
	}

	@Override
	public double getTargetSpeed(double time, TrainPosition position, PlannedArrival nextArrival) {
		calls++;
		if (nextArrival == PlannedArrival.UNDEFINED || !Double.isFinite(nextArrival.time()))
			return Double.POSITIVE_INFINITY;

		TrainInfo train;
		try {
			train = position.getTrain();
		} catch (UnsupportedOperationException ignored) {
			// The offline time-distance plot supplies no train dynamics.
			return Double.POSITIVE_INFINITY;
		}
		double a = train.acceleration();
		double d = train.deceleration();
		int head = Math.max(0, position.getRouteIndex() - 1);
		if (head >= position.getRouteSize() || a <= 0 || d <= 0)
			return Double.POSITIVE_INFINITY;

		var pt = position.getPt();
		int stop = pt == null ? -1 : pt.getCurrentStopIndex();
		String driver = position.getDriver().getId().toString();
		Leg leg = legs.get(driver);
		if (leg == null || !leg.matches(position, head, stop)) {
			int end = head;
			while (end < position.getRouteSize() && !position.isStop(position.getRoute(end).getLinkId())) end++;
			if (end == position.getRouteSize()) return Double.POSITIVE_INFINITY;
			var departure = pt == null ? null : pt.getDeparture();
			leg = new Leg(position, head, stop, end, train, departure == null ? List.of() : junctions.goals(departure, stop));
			legs.put(driver, leg);
		}
		leg.lastHead = head;
		leg.lastLink = position.getRoute(head).getLinkId();

		// A reservation can be requested in between the engine's position updates.
		var motion = RailsimCalc.project(time, position);
		double x = leg.start[head - leg.first] + position.getHeadPosition() + motion.distance();
		leg.clear(PunctualProfileHook.wanted(position.getDriver().getId()), position, x, train);
		boolean hasGoal = leg.hasGoal(x);
		if (hasGoal) PunctualProfileHook.attend(position.getDriver().getId());
		SpeedLimits track = leg.plain;
		double distance = track.distance() - x;
		// Too close to plan anew. A train at a crawl would arrive early if it now went faster.
		if (distance < 1) return leg.cruise > 0 ? leg.cruise : Double.POSITIVE_INFINITY;
		// Clear the departure corridor on long non-stop runs. Resume timetable
		// pacing in the planned approach (default 50 km), or sooner on unusually long final links.
		// The engine still enforces train, track and braking limits.
		if (leg.initial < 0) leg.initial = distance;
		if (leg.slack == 0 && distance > leg.paceFrom && head + 2 - leg.first < leg.start.length
				&& track.distance() - leg.start[leg.start.length - 1] < 25_000)
			return Double.POSITIVE_INFINITY;
		double v0 = motion.speed();
		double goal = nextArrival.time() - aim;
		double remaining = goal - time;
		if (!trace && leg.slack == 0 && leg.cruise > 0 && !hasGoal && leg.wanted == null && Math.abs(track.time(x, v0, leg.cruise, a, d) - remaining) <= ARRIVAL_TOLERANCE)
			return leg.cruise;

		double maxLimit = track.maximum(x);
		double vmax = Math.min(maxLimit * maxFactor, train.maxVelocity());
		double fastest = track.time(x, v0, vmax, a, d);
		if (leg.slack > 0 && distance > leg.initial * 0.6 && remaining - fastest > 12) remaining += leg.slack;
		boolean feasible = fastest <= remaining;
		if (feasible) {
			track = leg.plain;
			if (hasGoal) {
				// Any second of the minute it is due is on time.
				double earliest = Math.floor(nextArrival.time() / 60) * 60 - aim - time;
				track = leg.meetGoals(time, x, v0, remaining, Math.max(earliest, fastest), vmax, train);
				remaining = leg.arriveIn;
			}
			if (leg.wanted != null) track = leg.wanted.leave(x, v0, remaining, 0, vmax, a, d);
			double floor = Math.max(minSpeed, minFactor * track.limitAt(x));
			leg.cruise = Math.min(vmax, Math.max(floor, solve(track, x, v0, vmax, remaining, a, d)));
			solves++;
		} else {
			leg.cruise = 0;
			infeasible++;
		}
		if (legsOut != null && !leg.logged && pt != null) {
			leg.logged = true;
			var route = pt.getTransitRoute();
			var prev = route.getStops().get(stop - 1).getDepartureOffset();
			double booked = prev.isDefined() ? nextArrival.time() - pt.getDeparture().getDepartureTime() - prev.seconds()
					: Double.NaN;
			try {
				legsOut.write(String.format(Locale.ROOT,
					"%s,%s,%s,%s,%d,%d,%s,%s,%.3f,%.3f,%.3f,%.3f,%.1f,%.3f,%.3f,%.1f,%s,%.3f,%.3f,%.3f%n",
					csv(driver), csv(pt.getTransitLine().getId().toString()), csv(route.getId().toString()),
					csv(pt.getDeparture().getId().toString()), stop, route.getStops().size(),
					position.getHeadLink(), position.getNextStop().getLinkId(), time, goal, remaining, fastest,
					booked, leg.cruise, maxLimit, distance, feasible ? "yes" : "NO", v0, a, d));
			} catch (IOException e) {
				throw new java.io.UncheckedIOException(e);
			}
		}
		if (trace) trace(position, time, v0, distance, remaining, fastest, leg.cruise,
						feasible ? track.time(x, v0, leg.cruise, a, d) : fastest, motion.distance());
		return feasible ? Math.max(leg.cruise, track.floorAt(x)) : Double.POSITIVE_INFINITY;
	}

	/** A shorter travel time needs a higher cruise speed. Bisect to below 0.001 m/s. */
	private static double solve(SpeedLimits track, double x, double v0, double vmax, double remaining, double a, double d) {
		double lo = 0, hi = vmax;
		for (int i = 0; i < 18; i++) {
			double mid = (lo + hi) / 2;
			if (track.time(x, v0, mid, a, d) > remaining) lo = mid;
			else hi = mid;
		}
		return (lo + hi) / 2;
	}

	/** Without this the profile knows only the timetable of the train itself. */
	void follow(JunctionPlan plan) {
		junctions = plan;
	}

	private void trace(TrainPosition position, double time, double v0, double distance, double remaining,
					   double fastest, double cruise, double predicted, double lag) {
		try {
			if (traceOut == null) {
				Path f = legsFile == null ? java.nio.file.Paths.get("punctual_trace.csv")
						: legsFile.resolveSibling("punctual_trace.csv");
				traceOut = Files.newBufferedWriter(f, StandardCharsets.UTF_8);
				traceOut.write("vehicle,time,head_link,head_pos,route_idx,v0_ms,distance_m,remaining_s,fastest_s,cruise_ms,pred_s,lag_m\n");
			}
			traceOut.write(String.format(Locale.ROOT, "%s,%.2f,%s,%.1f,%d,%.3f,%.1f,%.2f,%.2f,%.3f,%.2f,%.1f%n",
				position.getDriver().getId(), time, position.getHeadLink(), position.getHeadPosition(),
				position.getRouteIndex(), v0, distance, remaining, fastest, cruise, predicted, lag));
		} catch (IOException e) {
			log.warn("punctual: cannot write trace", e);
		}
	}

	private static String csv(String s) {
		return s.indexOf(',') < 0 && s.indexOf('"') < 0 ? s : "\"" + s.replace("\"", "\"\"") + "\"";
	}

	public void close() {
		try {
			if (legsOut != null) legsOut.close();
			if (traceOut != null) traceOut.close();
		} catch (IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
		log.info("Punctual profile: {} calls, {} solves, {} infeasible requests", calls, solves, infeasible);
	}
}
