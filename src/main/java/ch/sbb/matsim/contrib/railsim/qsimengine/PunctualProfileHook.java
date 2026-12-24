package ch.sbb.matsim.contrib.railsim.qsimengine;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.network.Link;

/**
 * What {@link RailsimEngine}, the speed profile and the dispatcher have to tell each other so that trains arrive at a
 * given second. railsim has no interface for it.
 * <p>
 * A speed profile that controls the arrival time has to be asked again on the final approach, and it has to know that
 * another train waits for the junction its train stands on. {@code RunSwitzerlandRailway} switches this on for
 * {@code speedProfile=punctual}. There is one simulation per process, so the state is static.
 */
public final class PunctualProfileHook {

	/** The final approach starts this many metres before the stop. */
	static final double RESOLVE_WINDOW = 1000.;
	/** The speed profile is asked at least this often [m] on the final approach. */
	static final double RESOLVE_DISTANCE = 200.;

	private static volatile boolean active;

	/** Links of the clearance zone that another train is waiting for, by the driver that occupies it. */
	private static final Map<Id<?>, Set<Id<Link>>> wanted = new ConcurrentHashMap<>();
	/** Trains whose speed changes on the way to the next stop. The engine asks their profile more often. */
	private static final Set<Id<?>> attentive = ConcurrentHashMap.newKeySet();

	private PunctualProfileHook() {
	}

	/** Call once before each run. */
	public static void reset(boolean punctual) {
		active = punctual;
		wanted.clear();
		attentive.clear();
	}

	static boolean isActive() {
		return active;
	}

	/** Another train waits for these links. The speed profile of the occupying train then clears them first. */
	public static void want(Id<?> occupier, Set<Id<Link>> links) {
		wanted.put(occupier, links);
	}

	/** Null if no train waits. */
	public static Set<Id<Link>> wanted(Id<?> occupier) {
		return wanted.isEmpty() ? null : wanted.get(occupier);
	}

	public static void released(Id<?> occupier, Set<Id<Link>> links) {
		wanted.remove(occupier, links);
	}

	/** Ask the profile of this train more often until it arrives. */
	public static void attend(Id<?> driver) {
		attentive.add(driver);
	}

	static void arrived(Id<?> driver) {
		attentive.remove(driver);
	}

	static boolean attends(Id<?> driver) {
		return attentive.contains(driver) || wanted(driver) != null;
	}
}
