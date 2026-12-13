package ch.sbb.run;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.network.Link;
import org.matsim.core.utils.misc.OptionalTime;
import org.matsim.pt.transitSchedule.api.Departure;
import org.matsim.pt.transitSchedule.api.TransitRoute;
import org.matsim.pt.transitSchedule.api.TransitStopFacility;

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

	private final double aim, minFactor, minSpeed, maxFactor;
	private final boolean trace;
	private final Path legsFile;
	private BufferedWriter legsOut, traceOut;
	private final Map<String, Leg> legs = new HashMap<>();
	private long calls, solves, infeasible;

	private static final class Leg {
		final int stop, first, routeSize;
		final double[] start;
		final SpeedLimits limits;
		int lastHead;
		Id<Link> lastLink;
		double cruise;
		boolean logged;

		Leg(TrainPosition position, int head, int stop, int end, TrainInfo train) {
			this.stop = stop;
			first = head;
			routeSize = position.getRouteSize();
			// Track before the current link matters until the tail leaves it.
			int from = head;
			double x = 0;
			while (from > 0 && -x < train.length()) x -= position.getRoute(--from).getLength();
			start = new double[end - head + 1];
			double[] ends = new double[end - from + 1];
			double[] speeds = new double[ends.length];
			for (int i = from; i <= end; i++) {
				var link = position.getRoute(i);
				if (i == head) x = 0;
				if (i >= head) start[i - head] = x;
				x += link.getLength();
				ends[i - from] = x;
				speeds[i - from] = link.getAllowedFreespeed(position.getDriver());
			}
			limits = new SpeedLimits(ends, speeds, train.length(), train.deceleration());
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
			leg = new Leg(position, head, stop, end, train);
			legs.put(driver, leg);
		}
		leg.lastHead = head;
		leg.lastLink = position.getRoute(head).getLinkId();

		// A reservation can be requested in between the engine's position updates.
		var motion = RailsimCalc.project(time, position);
		double x = leg.start[head - leg.first] + position.getHeadPosition() + motion.distance();
		SpeedLimits track = leg.limits;
		double distance = track.distance() - x;
		if (distance < 1) return Double.POSITIVE_INFINITY;
		// Clear the departure corridor on long non-stop runs. Resume timetable
		// pacing in the last 50 km, or sooner on unusually long final links.
		// The engine still enforces train, track and braking limits.
		if (distance > 50_000 && head + 2 - leg.first < leg.start.length
				&& track.distance() - leg.start[leg.start.length - 1] < 25_000)
			return Double.POSITIVE_INFINITY;
		double v0 = motion.speed();
		double goal = nextArrival.time() - aim;
		double remaining = goal - time;
		if (!trace && leg.cruise > 0 && Math.abs(track.time(x, v0, leg.cruise, a, d) - remaining) <= ARRIVAL_TOLERANCE)
			return leg.cruise;

		double maxLimit = track.maximum(x);
		double vmax = Math.min(maxLimit * maxFactor, train.maxVelocity());
		double fastest = track.time(x, v0, vmax, a, d);
		boolean feasible = fastest <= remaining;
		if (feasible) {
			// A shorter travel time needs a higher cruise speed. Bisect to below 0.001 m/s.
			double lo = 0, hi = vmax;
			for (int i = 0; i < 18; i++) {
				double mid = (lo + hi) / 2;
				if (track.time(x, v0, mid, a, d) > remaining) lo = mid;
				else hi = mid;
			}
			double floor = Math.max(minSpeed, minFactor * track.limitAt(x));
			leg.cruise = Math.min(vmax, Math.max(floor, (lo + hi) / 2));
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
		return feasible ? leg.cruise : Double.POSITIVE_INFINITY;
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
