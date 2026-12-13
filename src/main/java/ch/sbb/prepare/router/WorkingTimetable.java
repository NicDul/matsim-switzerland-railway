package ch.sbb.prepare.router;

import ch.sbb.run.SpeedLimits;
import org.matsim.pt.transitSchedule.api.TransitRouteStop;
import org.matsim.pt.transitSchedule.api.TransitScheduleFactory;

import java.util.ArrayList;
import java.util.List;

/** Earliest whole-second clocks for trips that have zero time between different stations. */
final class WorkingTimetable {
    // An explicit modelling assumption for intermediate calls in this experiment.
    static final int DWELL_SECONDS = 15;

    private WorkingTimetable() {}

    static List<TransitRouteStop> reconstruct(List<TransitRouteStop> calls, TransitScheduleFactory factory,
                                               Net net, Router.Plan plan, Fleet.Train train) {
        boolean gap = false;
        for (int i = 1; i < calls.size(); i++) {
            var a = calls.get(i - 1);
            var b = calls.get(i);
            if (a.getDepartureOffset().seconds() == b.getArrivalOffset().seconds()
                    && !a.getStopFacility().getName().equals(b.getStopFacility().getName())) {
                gap = true;
                break;
            }
        }
        if (!gap) return calls;

        var adjusted = new ArrayList<TransitRouteStop>(calls.size());
        adjusted.add(calls.getFirst());
        for (int i = 1; i < calls.size(); i++) {
            var booked = calls.get(i);
            double earliest = adjusted.getLast().getDepartureOffset().seconds() + seconds(net, plan, train, i);
            double arrival = Math.max(booked.getArrivalOffset().seconds(), earliest);
            int dwell = i == calls.size() - 1 ? 0 : DWELL_SECONDS;
            double departure = Math.max(booked.getDepartureOffset().seconds(), arrival + dwell);
            var call = factory.createTransitRouteStop(booked.getStopFacility(), arrival, departure);
            call.setAwaitDepartureTime(booked.isAwaitDepartureTime());
            adjusted.add(call);
        }
        return adjusted;
    }

    static int seconds(Net net, Router.Plan plan, Fleet.Train train, int stop) {
        int[] links = plan.links();
        int from = plan.stops()[stop - 1], to = plan.stops()[stop];
        // At a reversal the new head is the old tail. Otherwise keep enough of
        // the approach to apply any lower speed still under the train.
        double x = net.rev[links[from]] == links[from + 1] ? -train.length() : 0;
        while (from > 0 && x + train.length() > net.lLen[links[from]]) x -= net.lLen[links[from--]];
        double[] end = new double[to - from + 1], speed = new double[end.length];
        for (int i = from; i <= to; i++) {
            end[i - from] = x;
            speed[i - from] = Math.min(net.lRouteSpeed[links[i]], train.kmh() / 3.6);
            if (i < to) x += net.lLen[links[i + 1]];
        }
        if (!(x > 0)) throw new IllegalArgumentException("No track to stop " + stop);
        double time = SpeedLimits.minimumTime(end, speed, train.length(), train.acceleration(), train.braking());
        return (int) Math.ceil(time);
    }
}
