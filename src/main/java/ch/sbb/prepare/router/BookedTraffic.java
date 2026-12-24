package ch.sbb.prepare.router;

import org.matsim.pt.transitSchedule.api.TransitRoute;

import java.util.Arrays;

/** Which tracks are in use during each minute if every train runs to its published times. */
final class BookedTraffic {
    // Published times are whole minutes. Trains this many seconds either side can still meet.
    static final double MARGIN = 30;

    private final Net net;
    private final byte[][] trains;
    // The same for trains standing at a stop, on the track their length covers.
    private final byte[][] standing;

    BookedTraffic(Net net) {
        this.net = net;
        trains = new byte[net.nLinks][];
        standing = new byte[net.nLinks][];
    }

    void add(TransitRoute route, Router.Plan plan, Fleet.Train train) {
        change(route, plan, train, 1);
    }

    void remove(TransitRoute route, Router.Plan plan, Fleet.Train train) {
        change(route, plan, train, -1);
    }

    /** A train is due on this link, in its direction, at some time in the interval. */
    boolean uses(int link, double from, double to) {
        return due(trains, link, from, to);
    }

    /** A train stands on this link, in either direction, at some time in the interval. */
    boolean stands(int link, double from, double to) {
        return due(standing, link, from, to) || net.rev[link] >= 0 && due(standing, net.rev[link], from, to);
    }

    private static boolean due(byte[][] table, int link, double from, double to) {
        byte[] minutes = table[link];
        if (minutes == null) return false;
        int last = Math.min(minute(to + MARGIN), minutes.length - 1);
        for (int m = minute(from - MARGIN); m <= last; m++) if (minutes[m] > 0) return true;
        return false;
    }

    private static int minute(double seconds) {
        return (int) Math.max(0, Math.floor(seconds / 60));
    }

    private void change(TransitRoute route, Router.Plan plan, Fleet.Train train, int by) {
        int[] links = plan.links();
        double[] enter = new double[links.length], leave = new double[links.length];
        times(route, plan, train.length(), train.kmh() / 3.6, enter, leave);
        for (var departure : route.getDepartures().values()) {
            double start = departure.getDepartureTime();
            for (int i = 0; i < links.length; i++) {
                mark(trains, links[i], start + enter[i], start + leave[i], by);
            }
            // At each call the train stands from arrival to departure on its stopping link and
            // the links behind it that its length covers.
            var calls = route.getStops();
            int[] stops = plan.stops();
            for (int s = 0; s < stops.length; s++) {
                double arrive = (s == 0 ? calls.get(s).getDepartureOffset() : calls.get(s).getArrivalOffset()).seconds();
                double depart = (s == stops.length - 1 ? calls.get(s).getArrivalOffset() : calls.get(s).getDepartureOffset()).seconds();
                double left = train.length();
                for (int i = stops[s]; i >= 0 && left > 0; i--) {
                    mark(standing, links[i], start + arrive, start + depart, by);
                    left -= net.lLen[links[i]];
                    if (i > 0 && links[i - 1] == net.rev[links[i]]) break;
                }
            }
        }
    }

    private static void mark(byte[][] table, int link, double from, double to, int by) {
        int first = minute(from - MARGIN), last = minute(to + MARGIN);
        byte[] minutes = table[link];
        if (minutes == null) minutes = new byte[last + 1];
        else if (minutes.length <= last) minutes = Arrays.copyOf(minutes, last + 1);
        table[link] = minutes;
        for (int m = first; m <= last; m++) minutes[m] += (byte) by;
    }

    // Spread each published journey time over its track in proportion to the fastest
    // run. The front enters a link before the tail leaves it, including during a stop.
    // Count whole links: they are short, and it errs on the side of keeping trains apart.
    private void times(TransitRoute route, Router.Plan plan, double length, double maxSpeed, double[] enter, double[] leave) {
        int[] links = plan.links(), stops = plan.stops();
        double[] front = new double[links.length];
        var calls = route.getStops();
        enter[0] = front[0] = calls.getFirst().getDepartureOffset().seconds();
        for (int s = 1; s < stops.length; s++) {
            double start = calls.get(s - 1).getDepartureOffset().seconds(), end = calls.get(s).getArrivalOffset().seconds();
            double fastest = 0, elapsed = 0;
            for (int i = stops[s - 1] + 1; i <= stops[s]; i++) fastest += net.time(links[i], maxSpeed);
            for (int i = stops[s - 1] + 1; i <= stops[s]; i++) {
                enter[i] = start + (end - start) * elapsed / fastest;
                elapsed += net.time(links[i], maxSpeed);
                front[i] = start + (end - start) * elapsed / fastest;
            }
        }
        for (int i = 0; i < links.length; i++) {
            double left = length;
            int j = i + 1;
            while (j < links.length && left > 0 && links[j] != net.rev[links[j - 1]]) left -= net.lLen[links[j++]];
            boolean reverses = j < links.length && left > 0;
            leave[i] = reverses ? enter[j] : front[j - 1];
        }
    }
}
