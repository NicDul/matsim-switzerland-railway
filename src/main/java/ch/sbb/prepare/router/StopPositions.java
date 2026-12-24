package ch.sbb.prepare.router;

import org.matsim.pt.transitSchedule.api.TransitRoute;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;

/** Move a stopping point along its own platform if the tail would otherwise stand on a switch. */
final class StopPositions {
    private final Net net;
    private final Stops platforms;

    StopPositions(Net net, Stops platforms) {
        this.net = net;
        this.platforms = platforms;
    }

    Router.Plan position(Router.Plan plan, TransitRoute route, double length) {
        int[] links = plan.links();
        int[] stops = plan.stops();
        for (int i = stops.length - 2; i > 0; i--) {
            int at = stops[i], head = links[at];
            double available = standingRoom(links, at);
            if (available >= length) continue;
            String id = route.getStops().get(i).getStopFacility().getId().toString();
            var platform = platforms.platform(id);
            double needed = length + 10 - available;
            if (links[at + 1] != net.rev[head]) {
                while (needed > 0 && stops[i] + 1 < stops[i + 1]) {
                    int next = links[stops[i] + 1];
                    if (net.nbrCount[net.lFrom[next]] >= 3 || (platform.matched() && !onPlatform(platform, next))) break;
                    needed -= net.lLen[next];
                    stops[i]++;
                }
            } else {
                List<Integer> added = extension(head, platform, needed);
                if (added.isEmpty()) continue;
                int count = added.size();
                int[] longer = Arrays.copyOf(links, links.length + 2 * count);
                System.arraycopy(links, at + 1, longer, at + 1 + 2 * count, links.length - at - 1);
                for (int j = 0; j < count; j++) {
                    longer[at + 1 + j] = added.get(j);
                    longer[at + 2 * count - j] = net.rev[added.get(j)];
                }
                links = longer;
                stops[i] += count;
                for (int j = i + 1; j < stops.length; j++) stops[j] += 2 * count;
            }
        }
        for (int i = 1; i < stops.length - 1; i++) {
            int at = stops[i];
            if (net.rev[links[at]] == links[at + 1] && retraced(links, at) + 0.01 < length) {
                throw new IllegalStateException("Short reversal at " + route.getStops().get(i).getStopFacility().getName()
                        + ": " + retraced(links, at) + " m for a " + length + " m train");
            }
        }
        return new Router.Plan(links, stops, plan.cost());
    }

    /** The tracks whose numbers appear in the published platforms of this service. */
    BitSet published(TransitRoute route) {
        var ways = new BitSet();
        for (var call : route.getStops()) {
            var platform = platforms.platform(call.getStopFacility().getId().toString());
            if (platform.matched() && platform.method().equals("track_ref")) platform.ways().forEach(ways::set);
        }
        return ways;
    }

    /**
     * A stop already on its published platform keeps that platform, whatever else is due there.
     * The plan may have moved the stop forward along its platform, from a choice on a track
     * without a number. That choice stays too: without it the platform may be out of reach
     * (Bubikon, Villeneuve VD).
     */
    List<Router.Choice> keepPlatform(List<Router.Choice> options, TransitRoute route, int stop, Router.Plan plan) {
        var platform = platforms.platform(route.getStops().get(stop).getStopFacility().getId().toString());
        int[] links = plan.links();
        int at = plan.stops()[stop];
        if (!platform.matched() || !onPlatform(platform, links[at])) return options;
        // The choice this stop came from is the last one on the way to where the train now stands.
        for (int i = at; i >= 0 && (stop == 0 || i > plan.stops()[stop - 1]); i--) {
            int link = links[i];
            if (options.stream().noneMatch(c -> c.link() == link)) continue;
            return options.stream().filter(c -> c.link() == link || onPlatform(platform, c.link())).toList();
        }
        return options;
    }

    /**
     * The choices on the published platform, when the plan stands elsewhere and that place is taken.
     * A leg that is short of time may have moved the train to a nearby track (Arth-Goldau: IR32 on
     * track 5, where IC21 and IR26 stand, instead of its published track 6).
     */
    List<Router.Choice> backToPlatform(List<Router.Choice> options, TransitRoute route, int stop, int link) {
        var platform = platforms.platform(route.getStops().get(stop).getStopFacility().getId().toString());
        if (!platform.matched() || onPlatform(platform, link)) return options;
        var same = options.stream().filter(c -> onPlatform(platform, c.link())).toList();
        return same.isEmpty() ? options : same;
    }

    private boolean onPlatform(Stops.Platform platform, int link) {
        int w = net.lWay[link];
        return platform.ways().contains(w)
                || !Collections.disjoint(Stops.codes(platform.code()), Stops.codes(net.wayTrackRef[w]));
    }

    private List<Integer> extension(int head, Stops.Platform platform, double needed) {
        List<Integer> extra = new ArrayList<>();
        int way = net.lWay[head];
        while (needed > 0) {
            int node = net.lTo[head], next = -1;
            if (net.nbrCount[node] != 2) return List.of();
            for (int k = net.outStart[node]; k < net.outStart[node + 1]; k++) {
                int link = net.outLinks[k];
                if (link == net.rev[head]) continue;
                if (next >= 0 || !net.inGraph[link] || !net.sharesGauge(head, link)) return List.of();
                next = link;
            }
            if (next < 0 || net.rev[next] < 0 || net.nbrCount[net.lTo[next]] >= 3 || extra.contains(next)) return List.of();
            if (platform.matched() ? !onPlatform(platform, next) : net.lWay[next] != way) return List.of();
            needed -= net.lLen[next];
            extra.add(next);
            head = next;
        }
        return extra;
    }

    private double standingRoom(int[] links, int end) {
        double length = 0;
        for (int i = end; i >= 0; i--) {
            int l = links[i];
            length += net.lLen[l];
            if (net.nbrCount[net.lFrom[l]] >= 3 || (i > 0 && links[i - 1] == net.rev[l])) break;
        }
        return length;
    }

    double retraced(int[] links, int at) {
        double length = 0;
        for (int i = at, j = at + 1; i >= 0 && j < links.length && net.rev[links[i]] == links[j]; i--, j++) {
            length += net.lLen[links[i]];
        }
        return length;
    }
}
