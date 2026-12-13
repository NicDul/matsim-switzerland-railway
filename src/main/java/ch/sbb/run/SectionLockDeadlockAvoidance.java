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

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ch.sbb.matsim.contrib.railsim.qsimengine.TrainPosition;
import ch.sbb.matsim.contrib.railsim.qsimengine.deadlocks.DeadlockAvoidance;
import ch.sbb.matsim.contrib.railsim.qsimengine.resources.RailLink;
import ch.sbb.matsim.contrib.railsim.qsimengine.resources.RailResource;
import ch.sbb.matsim.contrib.railsim.qsimengine.resources.RailResourceManager;
import com.google.inject.Inject;
import org.matsim.api.core.v01.Scenario;
import org.matsim.api.core.v01.network.Node;
import org.matsim.core.mobsim.framework.MobsimDriverAgent;

/**
 * A train may enter a shared section if the trains it could trap have a way out.
 * RailSim still grants and releases the physical reservations, including both directions
 * of a track during a reversal. This check only has the power to delay a grant.
 *
 * A depends on B when B holds track on A's remaining route. Adding a reservation for B
 * can only create cycles through B. Within such a cycle, set aside trains that can
 * finish or wait clear of the others, then repeat. A passing place must fit the entire
 * train. This also handles chains of following trains and more than two directions.
 */
public final class SectionLockDeadlockAvoidance implements DeadlockAvoidance {
    private final Map<MobsimDriverAgent, Train> trains = new IdentityHashMap<>();
    private final Map<RailResource, Track> tracks = new IdentityHashMap<>();
    private final Set<RailLink> continuous = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<Train> cycle = new ArrayList<>();
    private final Scenario scenario;
    private long search;

    @Inject
    public SectionLockDeadlockAvoidance(Scenario scenario) {
        this.scenario = scenario;
    }

    @Override
    public void initResources(RailResourceManager resources) {
        // No new train can enter in the middle of an uninterrupted stretch of track.
        var network = scenario.getNetwork().getLinks();
        Set<Node> ends = new HashSet<>();
        for (var line : scenario.getTransitSchedule().getTransitLines().values()) {
            for (var route : line.getRoutes().values()) {
                var path = route.getRoute();
                ends.add(network.get(path.getStartLinkId()).getFromNode());
                ends.add(network.get(path.getEndLinkId()).getToNode());
            }
        }
        for (var link : network.values()) {
            var node = link.getFromNode();
            if (node.getInLinks().size() == 2 && node.getOutLinks().size() == 2 && !ends.contains(node))
                continuous.add(resources.getLink(link.getId()));
        }
    }

    private static final class Track {
        final List<Train> users = new ArrayList<>(3); // one entry per remaining traversal
        Train owner;

        boolean sharedWith(Train train, long search) {
            for (int i = 0; i < users.size(); i++) {
                Train other = users.get(i);
                if (other != train && other.member == search) return true;
            }
            return false;
        }
    }

    private static final class Train {
        final TrainPosition position;
        final Track[] path;
        final Map<Train, Integer> dependencies = new IdentityHashMap<>();
        final Set<Train> dependents = Collections.newSetFromMap(new IdentityHashMap<>());
        int remaining;
        int reserved = -1;
        long seen, member;

        Train(TrainPosition position) {
            this.position = position;
            path = new Track[position.getRouteSize()];
        }

        void needs(Train owner) {
            if (owner != null && owner != this && dependencies.merge(owner, 1, Integer::sum) == 1)
                owner.dependents.add(this);
        }

        void released(Train owner) {
            if (owner != this && dependencies.compute(owner, (key, n) -> n == 1 ? null : n - 1) == null)
                owner.dependents.remove(this);
        }

        // The intersection of forward and backward reachability gives exactly the
        // trains on cycles involving this request. Search numbers avoid clearing all trains.
        void visit(long search) {
            if (seen == search) return;
            seen = search;
            for (Train next : dependencies.keySet()) next.visit(search);
        }

        void collect(long search, List<Train> cycle) {
            if (seen != search || member == search) return;
            member = search;
            cycle.add(this);
            for (Train next : dependents) next.collect(search, cycle);
        }

        int indexOf(Track track) {
            for (int i = Math.max(0, position.getRouteIndex() - 1); i < path.length; i++)
                if (path[i] == track) return i;
            throw new IllegalStateException("Reservation outside the route of " + position.getDriver().getId());
        }

        boolean canClear(long search) {
            double length = position.getTrain().length();
            double space = 0;
            // Count any free space already reserved, stopping at the tail or a reversal.
            for (int i = reserved; i >= 0; i--) {
                Track track = path[i];
                if (track != null && (track.owner != this || track.sharedWith(this, search))) break;
                space += position.getRoute(i).getLength();
                if (space >= length) return true;
                if (i > 0 && track != null && track == path[i - 1]) break;
            }
            for (int i = reserved + 1; i < path.length; i++) {
                Track track = path[i];
                if (track != null && track.owner != null && track.owner != this && track.owner.member == search)
                    return false;
                if (track != null && track.sharedWith(this, search)) {
                    space = 0;
                } else {
                    if (i > 0 && track != null && track == path[i - 1]) space = 0;
                    space += position.getRoute(i).getLength();
                    if (space >= length) return true;
                }
            }
            return true; // can leave traffic
        }
    }

    private Train register(TrainPosition position) {
        Train train = new Train(position);
        for (int i = 0; i < train.path.length; i++) {
            RailResource resource = position.getRoute(i).getResource();
            if (resource.getTotalCapacity() != 1) continue;
            Track track = tracks.computeIfAbsent(resource, key -> new Track());
            train.path[i] = track;
            track.users.add(train);
            train.needs(track.owner);
            train.remaining++;
        }
        return train;
    }

    @Override
    public boolean checkLink(double time, RailLink link, TrainPosition position) {
        if (link.getResource().getTotalCapacity() != 1) return true;
        Train train = trains.computeIfAbsent(position.getDriver(), key -> register(position));
        Track track = tracks.get(link.getResource());
        if (track.owner == train || train.dependencies.isEmpty() || track.users.size() == 1) return true;
        int index = train.indexOf(track);
        if (index > 0 && train.path[index - 1] != null && train.path[index - 1].owner == train
                && continuous.contains(link)) return true;

        train.visit(++search);
        cycle.clear();
        for (Train user : track.users) if (user != train) user.collect(search, cycle);
        if (cycle.isEmpty()) return true;
        train.collect(search, cycle);

        int previous = train.reserved;
        train.reserved = index;
        track.owner = train;
        try {
            return canResolve();
        } finally {
            track.owner = null;
            train.reserved = previous;
        }
    }

    private boolean canResolve() {
        int left = cycle.size();
        while (left > 1) {
            int previous = left;
            for (Train train : cycle) {
                if (train.member == search && train.canClear(search)) {
                    train.member = 0;
                    if (--left == 1) return true;
                }
            }
            if (left == previous) return false;
        }
        return true;
    }

    @Override
    public void onReserve(double time, RailResource resource, TrainPosition position) {
        if (resource.getTotalCapacity() != 1) return;
        Train train = trains.get(position.getDriver());
        Track track = tracks.get(resource);
        if (track.owner == train) return;
        if (track.owner != null) throw new IllegalStateException("Occupied track " + resource.getId());
        track.owner = train;
        train.reserved = Math.max(train.reserved, train.indexOf(track));
        for (Train user : track.users) user.needs(train);
    }

    @Override
    public void onReleaseLink(double time, RailLink link, MobsimDriverAgent driver) {
        if (link.getResource().getTotalCapacity() != 1) return;
        Train train = trains.get(driver);
        Track track = tracks.get(link.getResource());
        if (train == null || track == null || !track.users.remove(train))
            throw new IllegalStateException("Unexpected release of " + link.getLinkId() + " by " + driver.getId());
        if (--train.remaining == 0) trains.remove(driver);
    }

    @Override
    public void onRelease(double time, RailResource resource, MobsimDriverAgent driver) {
        if (resource.getTotalCapacity() != 1) return;
        Track track = tracks.get(resource);
        if (track.owner.position.getDriver() != driver)
            throw new IllegalStateException("Wrong train releasing " + resource.getId());
        for (Train user : track.users) user.released(track.owner);
        track.owner = null;
        if (track.users.isEmpty()) tracks.remove(resource);
    }

    @Override
    public boolean isReserved(RailResource resource) {
        Track track = tracks.get(resource);
        return track != null && track.owner != null;
    }

    @Override
    public boolean checkReroute(double time, RailLink start, RailLink end, List<RailLink> subRoute,
                                List<RailLink> detour, TrainPosition position) {
        return false; // the dependency graph assumes fixed routes
    }
}
