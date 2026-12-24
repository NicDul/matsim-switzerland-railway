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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ch.sbb.matsim.contrib.railsim.qsimengine.PunctualProfileHook;
import ch.sbb.matsim.contrib.railsim.qsimengine.TrainPosition;
import ch.sbb.matsim.contrib.railsim.qsimengine.deadlocks.DeadlockAvoidance;
import ch.sbb.matsim.contrib.railsim.qsimengine.resources.RailLink;
import ch.sbb.matsim.contrib.railsim.qsimengine.resources.RailResource;
import ch.sbb.matsim.contrib.railsim.qsimengine.resources.RailResourceManager;
import com.google.inject.Inject;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.Scenario;
import org.matsim.api.core.v01.network.Link;
import org.matsim.api.core.v01.network.Node;
import org.matsim.core.mobsim.framework.MobsimDriverAgent;
import org.matsim.pt.transitSchedule.api.Departure;

/**
 * A train may enter a shared section if the trains it could trap have a way out.
 * RailSim still grants and releases the physical reservations, including both directions
 * of a track during a reversal. This check only has the power to delay a grant.
 *
 * A depends on B when B holds track on A's remaining route. Adding a reservation for B
 * can only create cycles through B. Within such a cycle, set aside trains that can
 * finish or wait clear of the others, then repeat. A passing place must fit the entire
 * train. This also handles chains of following trains and more than two directions.
 *
 * If no train can wait clear of all the others, trains may first move on to a place where others only
 * follow them. The order of such moves matters, and a later search may not find the same way out again.
 * So every grant keeps the way out it was based on ({@link Plan}), and its next step is always allowed.
 *
 * A clearance zone ({@link FoulingPoints}) joins the pieces of track beside a junction. The first
 * train to hold one of them holds the zone until it has released the last. RailSim does not
 * know zones, so this class refuses a link whose zone belongs to another train. In the
 * dependency graph a zone is one more track on the route. A train held at a switch by its
 * timetable waits in front of the zone.
 */
public final class SectionLockDeadlockAvoidance implements DeadlockAvoidance {
    /** Seconds within which a waiting train has asked again. */
    private static final double RECENT = 5;

    private final Map<MobsimDriverAgent, Train> trains = new IdentityHashMap<>();
    private final Map<RailResource, Track> tracks = new IdentityHashMap<>();
    /** Zones of a resource, and the resources of a zone. Empty unless the run uses clearance zones. */
    private final Map<RailResource, List<Zone>> zones = new IdentityHashMap<>();
    private final Set<RailLink> continuous = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<Train> cycle = new ArrayList<>();
    private final Scenario scenario;
    private final Set<Id<Departure>> started = new HashSet<>();
    /** The trains of the junction plan that have asked for track and are not at their destination yet. */
    private final Map<Id<Departure>, Train> running = new HashMap<>();
    private long search;
    private int registered;
    /** With -Drail.waits=file.csv: every refusal by this class, one row per train, link and reason. */
    private final Path waitLog = System.getProperty("rail.waits") == null ? null : Path.of(System.getProperty("rail.waits"));
    private final Map<String, double[]> waits = new LinkedHashMap<>();

    private boolean refuse(double time, RailLink link, Train train, String reason, Train other) {
        if (waitLog == null) return false;
        String key = train.position.getDriver().getId() + "," + link.getLinkId() + "," + reason + ","
                + (other == null ? "" : other.position.getDriver().getId());
        if (waits.isEmpty()) Runtime.getRuntime().addShutdownHook(new Thread(this::writeWaits));
        waits.computeIfAbsent(key, k -> new double[]{time, time, 0})[1] = time;
        waits.get(key)[2]++;
        return false;
    }

    private void writeWaits() {
        var rows = new ArrayList<String>();
        rows.add("train,link,reason,other,first_s,last_s,polls");
        waits.forEach((key, w) -> rows.add(key + "," + Math.round(w[0]) + "," + Math.round(w[1]) + "," + Math.round(w[2])));
        try {
            Files.write(waitLog, rows);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Inject
    public SectionLockDeadlockAvoidance(Scenario scenario) {
        this.scenario = scenario;
    }

    @Override
    public void initResources(RailResourceManager resources) {
        // No new train can enter in the middle of an uninterrupted stretch of track.
        var network = scenario.getNetwork().getLinks();
        Map<String, Zone> byName = new HashMap<>();
        for (var link : network.values()) {
            for (String name : FoulingPoints.zones(link)) {
                var resource = resources.getLink(link.getId()).getResource();
                if (resource.getTotalCapacity() != 1) continue;
                var zone = byName.computeIfAbsent(name, Zone::new);
                zone.links.add(link.getId());
                if (zone.members.add(resource)) zones.computeIfAbsent(resource, key -> new ArrayList<>(2)).add(zone);
            }
        }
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

    private static final class Zone extends Track {
        final Set<RailResource> members = Collections.newSetFromMap(new IdentityHashMap<>());
        final Set<Id<Link>> links = new HashSet<>();
        final String name;

        Zone(String name) {
            this.name = name;
        }
    }

    private static class Track {
        final List<Train> users = new ArrayList<>(3); // one entry per remaining traversal
        final List<RailLink> ways = new ArrayList<>(3); // the link of each of these traversals
        Train owner;
        /** The train that stands here in the current search. */
        Train visitor;
        long visit;

        /** Who holds this track, if the trains had moved on as in the current search. */
        Train holder(long search) {
            if (visit == search && visitor != null && visitor.member == search) return visitor;
            return owner != null && owner.moved == search ? null : owner;
        }

        boolean heldByOther(Train train, long search) {
            Train holder = holder(search);
            return holder != null && holder != train && holder.member == search;
        }

        /** Any traversal of this link, or the first of this track. */
        int useOf(Train train, RailLink link) {
            int any = -1;
            for (int i = 0; i < users.size(); i++) {
                if (users.get(i) != train) continue;
                if (ways.get(i) == link) return i;
                if (any < 0) any = i;
            }
            return any;
        }

        /** Another train still has to come through against this direction. */
        boolean opposed(Train train, RailLink link, long search) {
            for (int i = 0; i < users.size(); i++) {
                Train other = users.get(i);
                if (other != train && other.member == search && ways.get(i) != link) return true;
            }
            return false;
        }

        boolean sharedWith(Train train, long search) {
            for (int i = 0; i < users.size(); i++) {
                Train other = users.get(i);
                if (other != train && other.member == search) return true;
            }
            return false;
        }
    }

    /** An order of moves by which all trains of a cycle reach the end of their routes. */
    private static final class Plan {
        final List<Train> trains = new ArrayList<>();
        final List<Integer> targets = new ArrayList<>(); // the last link of each move
        final int size; // number of trains

        Plan(int size) {
            this.size = size;
        }

        /** The same order for these trains only. */
        Plan among(List<Train> cycle, long search) {
            var plan = new Plan(cycle.size());
            for (int i = 0; i < trains.size(); i++)
                if (trains.get(i).member == search) plan.add(trains.get(i), targets.get(i));
            return plan;
        }

        void add(Train train, int target) {
            trains.add(train);
            targets.add(target);
        }

        /**
         * The next move is this one. Moves of trains outside the current cycle do not count: a plan stays
         * valid for the others if some of its trains are gone.
         */
        boolean isNext(Train train, int index, long search) {
            for (int i = 0; i < trains.size(); i++) {
                Train other = trains.get(i);
                if (other.member != search || other.hasReached(targets.get(i))) continue;
                return other == train && index <= targets.get(i);
            }
            return false;
        }
    }

    private static final class Train {
        final TrainPosition position;
        final int number;
        final Track[] path;
        final List<Zone>[] zones;
        final Map<Train, Integer> dependencies = new IdentityHashMap<>();
        final Set<Train> dependents = Collections.newSetFromMap(new IdentityHashMap<>());
        int remaining;
        /** Its place in the order in which the trains of the last search were set aside. */
        int rank;
        int reserved = -1;
        long seen, member;
        /** When this train was last refused a link to avoid a deadlock or because of a zone held by another train. */
        double stoppedAt = Double.NEGATIVE_INFINITY;
        /** The search in which this train has moved on, and the first and last link it then stands on. */
        long moved;
        int back, front;
        /** The way out on which the last grant in a cycle with this train was based. */
        Plan plan;

        @SuppressWarnings("unchecked")
        Train(TrainPosition position, int number) {
            this.position = position;
            this.number = number;
            path = new Track[position.getRouteSize()];
            zones = new List[path.length];
        }

        /** Another train on the cycle needs this track or its surroundings. */
        boolean shares(int i, long search) {
            if (path[i] != null && path[i].sharedWith(this, search)) return true;
            if (zones[i] != null) for (Zone zone : zones[i]) if (zone.sharedWith(this, search)) return true;
            return false;
        }

        boolean blocked(int i, long search) {
            if (path[i] != null && path[i].heldByOther(this, search)) return true;
            if (zones[i] != null) for (Zone zone : zones[i]) if (zone.heldByOther(this, search)) return true;
            return false;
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

        /** The end of the route this train needs until its tail has left this track, or this zone. */
        int clearOf(Track track, Zone zone) {
            int last = Math.max(0, position.getRouteIndex() - 1);
            for (int i = last; i <= reserved; i++)
                if (path[i] != null && path[i] == track || zones[i] != null && zones[i].contains(zone)) last = i;
            while (last + 1 < path.length && zones[last + 1] != null && zones[last + 1].contains(zone)) last++;
            double space = 0;
            while (++last < path.length && space < position.getTrain().length()) space += position.getRoute(last).getLength();
            return last;
        }

        /** This train holds its route up to this link. */
        boolean hasReached(int target) {
            for (int i = reserved + 1; i <= target; i++) {
                // After a reversal it does not ask again for a track it still holds.
                boolean turned = i > 0 && path[i] != null && path[i] == path[i - 1] && path[i].owner == this;
                if (!turned && position.getRouteIndex() <= i) return false;
            }
            return true;
        }

        /** Where this train stands in the current search. */
        int front(long search) {
            return moved == search ? front : reserved;
        }

        /**
         * Go on to the farthest place within reach where no other train has to come through from the other side.
         * Following trains can queue behind it. That is one step of a way out for all, so the search goes on from there.
         */
        boolean moveOn(long search) {
            double length = position.getTrain().length();
            int start = front(search), best = -1, bestBack = -1;
            double space = 0;
            int from = start + 1;
            // It may already stand partly on such a place.
            while (from > 0 && open(from - 1, search) && path[from - 1].holder(search) == this
                    && (from > start || path[from - 1] != path[from])) space += position.getRoute(--from).getLength();
            for (int i = start + 1; i < path.length; i++) {
                if (blocked(i, search)) break;
                if (!open(i, search) || i > 0 && path[i] == path[i - 1]) {
                    space = 0;
                    from = i + 1;
                    continue;
                }
                space += position.getRoute(i).getLength();
                while (from < i && space - position.getRoute(from).getLength() >= length) space -= position.getRoute(from++).getLength();
                if (space >= length) {
                    best = i;
                    bestBack = from;
                }
            }
            if (best < 0) return false;
            if (moved == search) leave(search);
            moved = search;
            front = best;
            back = bestBack;
            for (int i = back; i <= front; i++) {
                stand(path[i], search);
                if (zones[i] != null) for (Zone zone : zones[i]) stand(zone, search);
            }
            return true;
        }

        /** Others may follow over this link, but nobody comes the other way. */
        private boolean open(int i, long search) {
            if (path[i] == null || path[i].opposed(this, position.getRoute(i), search)) return false;
            if (zones[i] != null) for (Zone zone : zones[i]) if (zone.sharedWith(this, search)) return false;
            return true;
        }

        private void stand(Track track, long search) {
            track.visit = search;
            track.visitor = this;
        }

        private void leave(long search) {
            for (int i = back; i <= front; i++) {
                if (path[i].visitor == this) path[i].visitor = null;
                if (zones[i] != null) for (Zone zone : zones[i]) if (zone.visitor == this) zone.visitor = null;
            }
        }

        /** The link up to which this train has to go to be clear of the others, or -1 if it cannot. */
        int clearAt(long search) {
            double length = position.getTrain().length();
            double space = 0;
            // Count any free space already reserved, stopping at the tail or a reversal.
            int start = front(search);
            for (int i = start; i >= 0; i--) {
                Track track = path[i];
                if ((track != null && track.holder(search) != this) || shares(i, search)) break;
                space += position.getRoute(i).getLength();
                if (space >= length) return start;
                if (i > 0 && track != null && track == path[i - 1]) break;
            }
            for (int i = start + 1; i < path.length; i++) {
                Track track = path[i];
                if (blocked(i, search)) return -1;
                if (shares(i, search)) {
                    space = 0;
                } else {
                    if (i > 0 && track != null && track == path[i - 1]) space = 0;
                    space += position.getRoute(i).getLength();
                    if (space >= length) return i;
                }
            }
            return path.length - 1; // can leave traffic
        }
    }

    private Train register(TrainPosition position) {
        Train train = new Train(position, registered++);
        var pt = position.getPt();
        if (pt != null && pt.getDeparture() != null) {
            started.add(pt.getDeparture().getId());
            running.put(pt.getDeparture().getId(), train);
        }
        for (int i = 0; i < train.path.length; i++) {
            RailResource resource = position.getRoute(i).getResource();
            if (resource.getTotalCapacity() != 1) continue;
            Track track = tracks.computeIfAbsent(resource, key -> new Track());
            train.path[i] = track;
            track.users.add(train);
            track.ways.add(position.getRoute(i));
            train.needs(track.owner);
            train.remaining++;
            train.zones[i] = zones.get(resource);
            if (train.zones[i] != null) for (Zone zone : train.zones[i]) {
                zone.users.add(train);
                train.needs(zone.owner);
            }
        }
        return train;
    }

    @Override
    public boolean checkLink(double time, RailLink link, TrainPosition position) {
        // A timing point withholds its link until the given second (see PunctualSpeedProfile.held).
        if (PunctualSpeedProfile.held(time, position, link.getLinkId())) return false;
        if (link.getResource().getTotalCapacity() != 1) return true;
        Train train = trains.computeIfAbsent(position.getDriver(), key -> register(position));
        Track track = tracks.get(link.getResource());
        if (track.owner == train) return true;
        // Zones this grant would claim. A zone the train already holds needs no check.
        List<Zone> claimed = List.of();
        for (Zone zone : zones.getOrDefault(link.getResource(), List.of())) {
            if (zone.owner == train) continue;
            if (zone.owner != null) {
                PunctualProfileHook.want(zone.owner.position.getDriver().getId(), zone.links);
                train.stoppedAt = time;
                return refuse(time, link, train, "zone", zone.owner);
            }
            if (claimed.isEmpty()) claimed = new ArrayList<>(2);
            claimed.add(zone);
        }
        if (!claimed.isEmpty()) {
            int next = train.indexOf(track);
            if (heldAtZone(time, train, next, claimed)) return false;
            var before = dueFirst(time, train, next, claimed);
            if (before != null) return refuse(time, link, train, "turn", running.get(before));
        }
        if (train.dependencies.isEmpty()) {
            train.plan = null;
            return true;
        }
        int index = train.indexOf(track);
        if (claimed.isEmpty() && (track.users.size() == 1 || index > 0 && train.path[index - 1] != null
                && train.path[index - 1].owner == train && continuous.contains(link))) return true;

        train.visit(++search);
        cycle.clear();
        for (Train user : track.users) if (user != train) user.collect(search, cycle);
        for (Zone zone : claimed) for (Train user : zone.users) if (user != train) user.collect(search, cycle);
        boolean harmless = cycle.isEmpty();
        train.collect(search, cycle);
        if (harmless) {
            keepPlan(train);
            return true;
        }

        int previous = train.reserved;
        train.reserved = index;
        track.owner = train;
        for (Zone zone : claimed) zone.owner = train;
        try {
            Plan plan = wayOut(train, index);
            if (plan != null) {
                for (Train member : cycle) member.plan = plan;
                return true;
            }
            train.reserved = previous;
            for (Train member : cycle) member.member = search;
            if (follows(train, index)) {
                keepPlan(train);
                return true;
            }
            train.stoppedAt = time;
            return refuse(time, link, train, "deadlock", cycle.getFirst() == train ? cycle.getLast() : cycle.getFirst());
        } finally {
            track.owner = null;
            for (Zone zone : claimed) zone.owner = null;
            train.reserved = previous;
        }
    }

    /**
     * A timing point at a switch holds the train in front of the clearance zone. If the train waited at the switch
     * itself, it would stand in the way of the train it waits for.
     */
    private boolean heldAtZone(double time, Train train, int index, List<Zone> claimed) {
        for (int i = index; i < train.path.length; i++) {
            if (PunctualSpeedProfile.held(time, train.position, train.position.getRoute(i).getLinkId())) return true;
            if (train.zones[i] == null || Collections.disjoint(train.zones[i], claimed)) return false;
        }
        return false;
    }

    /**
     * Another train on its way is due first in one of these zones and would be delayed (see {@link JunctionPlan}).
     * It does not count if it cannot get there before this one has moved.
     */
    private Id<Departure> dueFirst(double time, Train train, int index, List<Zone> claimed) {
        var junctions = (JunctionPlan) scenario.getScenarioElement(JunctionPlan.ELEMENT);
        var pt = train.position.getPt();
        if (junctions == null || pt == null || pt.getDeparture() == null) return null;
        for (Zone zone : claimed) {
            for (var turn : junctions.waitsFor(pt.getDeparture().getId(), zone.name, index, time)) {
                Train other = running.get(turn.departure());
                if (other == null) {
                    if (!started.contains(turn.departure())) return turn.departure();
                    continue;
                }
                if (other.reserved >= turn.firstLink()) continue;
                // It cannot use its turn while it has to wait for others itself.
                if (time - other.stoppedAt > RECENT && !needsToReach(other, turn.firstLink(), train)) return turn.departure();
            }
        }
        return null;
    }

    /** The way of this train to that link is not free before the asking train has moved. */
    private boolean needsToReach(Train train, int link, Train asking) {
        search++;
        return blockedBy(asking, train, link);
    }

    /** Of the trains in the way only the part of their route counts that they need to get out of the way. */
    private boolean blockedBy(Train asking, Train train, int link) {
        if (train.seen == search) return false;
        train.seen = search;
        for (int i = train.reserved + 1; i < Math.min(link, train.path.length); i++) {
            Track track = train.path[i];
            if (track != null && inTheWay(asking, train, track.owner, track, null)) return true;
            if (train.zones[i] != null) for (Zone zone : train.zones[i])
                if (inTheWay(asking, train, zone.owner, null, zone)) return true;
        }
        return false;
    }

    private boolean inTheWay(Train asking, Train train, Train owner, Track track, Zone zone) {
        if (owner == null || owner == train) return false;
        return owner == asking || blockedBy(asking, owner, owner.clearOf(track, zone));
    }

    /**
     * This train moves on. Its plan stays valid among the trains of the current cycle. The others of the plan did
     * not reckon with this move, so from now on the two groups have plans of their own.
     */
    private void keepPlan(Train train) {
        if (train.plan == null || cycle.size() == train.plan.size) return;
        var plan = cycle.size() == 1 ? null : train.plan.among(cycle, search);
        for (Train member : cycle) member.plan = plan;
    }

    /** The way out found earlier for these trains allows this move next. */
    private boolean follows(Train train, int index) {
        if (train.plan == null) return false;
        for (Train member : cycle) if (member.plan != train.plan) return false;
        return train.plan.isNext(train, index, search);
    }

    /** An order in which all trains of the cycle can finish once this train has the link it asks for, or null. */
    private Plan wayOut(Train asking, int index) {
        // The order of the search decides who goes first, so it must be the same in every run. The order in which
        // the trains got out of each other's way last time saves most of the search.
        cycle.sort(Comparator.<Train>comparingInt(train -> train.rank).thenComparingInt(train -> train.number));
        var plan = new Plan(cycle.size());
        plan.add(asking, index);
        var aside = new ArrayList<Train>();
        while (aside.size() < cycle.size()) {
            int previous = aside.size();
            for (Train train : cycle) {
                if (train.member != search) continue;
                int place = train.clearAt(search);
                if (place < 0) continue;
                plan.add(train, place);
                train.member = 0;
                aside.add(train);
            }
            if (aside.size() == previous) {
                // Nobody can get out of the way of all the others. Let trains go on as far as is safe and look again.
                boolean moved = false;
                for (Train train : cycle) {
                    if (train.member != search || !train.moveOn(search)) continue;
                    plan.add(train, train.front);
                    moved = true;
                }
                if (!moved) return null;
            }
        }
        // The last one set aside has a free way, then the one before it.
        for (int i = 0; i < aside.size(); i++) aside.get(i).rank = i;
        for (Train train : aside.reversed()) plan.add(train, train.path.length - 1);
        return plan;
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
        for (Zone zone : zones.getOrDefault(resource, List.of())) {
            if (zone.owner == train) continue;
            if (zone.owner != null) throw new IllegalStateException("Occupied clearance zone at " + resource.getId());
            zone.owner = train;
            for (Train user : zone.users) user.needs(train);
        }
    }

    @Override
    public void onReleaseLink(double time, RailLink link, MobsimDriverAgent driver) {
        if (link.getResource().getTotalCapacity() != 1) return;
        Train train = trains.get(driver);
        Track track = tracks.get(link.getResource());
        int use = train == null || track == null ? -1 : track.useOf(train, link);
        if (use < 0)
            throw new IllegalStateException("Unexpected release of " + link.getLinkId() + " by " + driver.getId());
        track.users.remove(use);
        track.ways.remove(use);
        for (Zone zone : zones.getOrDefault(link.getResource(), List.of())) zone.users.remove(train);
        if (--train.remaining == 0) {
            trains.remove(driver);
            running.values().remove(train);
        }
    }

    @Override
    public void onRelease(double time, RailResource resource, MobsimDriverAgent driver) {
        if (resource.getTotalCapacity() != 1) return;
        Track track = tracks.get(resource);
        if (track.owner.position.getDriver() != driver)
            throw new IllegalStateException("Wrong train releasing " + resource.getId());
        Train train = track.owner;
        for (Train user : track.users) user.released(train);
        track.owner = null;
        for (Zone zone : zones.getOrDefault(resource, List.of())) {
            if (zone.owner != train || holdsPartOf(zone, train)) continue;
            for (Train user : zone.users) user.released(train);
            zone.owner = null;
            PunctualProfileHook.released(driver.getId(), zone.links);
        }
        if (track.users.isEmpty()) tracks.remove(resource);
    }

    private boolean holdsPartOf(Zone zone, Train train) {
        for (RailResource member : zone.members) {
            Track track = tracks.get(member);
            if (track != null && track.owner == train) return true;
        }
        return false;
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
