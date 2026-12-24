# What this project changes in railsim

`src/main/java/ch/sbb/matsim/contrib/railsim/qsimengine/` holds copies of three classes of railsim
2027.0-2026w52 (`RailsimEngine`, `RailsimCalc`, `TrainTimeDistanceHandler`) and one new class,
`PunctualProfileHook`. Java loads the copies instead of the originals. Every difference carries a comment that starts
with `Scenario:`.

To move to a newer railsim, copy the three classes from its source, put the marked changes back and run the tests.
Drop a change once railsim has it.

## Errors in railsim

Each of these has a branch for matsim-libs with a test that fails without the fix.

| Error | Effect | Branch |
|---|---|---|
| After braking to a lower speed, a train stands still until its next update | Trains lose distance on every reduction of speed | `fix/railsim-cruise-after-braking` |
| The look-ahead for the reservation distance starts at the beginning of the route instead of at the train | Trains reserve too much or too little track | `fix/railsim-lookahead-from-head` |
| The time-distance table is written when events are switched off | It takes longer than the simulation of a large network | `perf/railsim-time-distance-only-with-events` |

These are fixed here and have no branch yet:

* The dwell time counts from the exact arrival, but the driver counts from the next full second. A train can leave up to a
  second before its departure time. The same change in railsim alone breaks two of its tests, so it needs more work there.
* A position sample for the output triggers a full update of the train. The next event is then planned twice.
* The check of the train length finds the wrong visit when a route passes the same link twice.
* A train that turns round releases the old path before the whole new path under its body is reserved.
* A train that turns round on one link changes direction in two steps, so for a moment its length is wrong.
* An assertion compares two speeds for equality and fails by rounding in large runs.
* A train keeps the speed of a slow link under its tail until its next update, which can be long after the tail left it.

## Missing in railsim

* **Arriving at a given second.** railsim asks a speed profile for a speed only when it reserves track. The last question
  can come 2.5 km before the stop. A profile that aims for the published second has to be asked again on the final
  approach. `PunctualProfileHook` does that. An interface in railsim would replace the largest part of the copy.
* **Junctions.** railsim protects tracks. Two trains can meet where their paths cross without sharing a track, and a
  train is out of the way as soon as its tail leaves the switch. `FoulingPoints` and `SectionLockDeadlockAvoidance` in
  `ch.sbb.run` add clearance zones without a change of the engine.
* **Order of trains.** railsim gives track to the train that asks first. `JunctionPlan` takes the order from the timetable.

## pt2matsim

Version 26.12.1 needs no change. `GenerateRailsimInput` uses it to read the timetable and the map. `TrackRouter`
replaces its mapper, because the mapper finds the shortest path and knows neither other trains nor the usual direction of a track.
It also does not check that a train has enough track to turn round, which railsim requires.
