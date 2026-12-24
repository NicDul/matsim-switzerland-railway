# The 2027 scenario

Thursday 17 December 2026: every train that the timetable classifies as rail and that stops in Switzerland, also on its
way abroad. Freight trains, empty runs and rack railways of category CC are not included.

## Sources

| What | Source |
|---|---|
| Timetable | Swiss GTFS feed of 15 December 2026, `gtfs_fp2027_20261215.zip` |
| Request stops | Swiss NeTEx timetable 2027 of 11 December 2026, `prod_netex_tt_1.10_che_ski_2027_oev-schweiz__1_1_202612110712.zip` |
| Map | `original_data/osm/rail_2027.osm.pbf`, see below |
| Trains | `scenarios/2027/rolling_stock.csv`, with a source or "assumption" in each row |
| Corrections of the feed | `scenarios/2027/timetable.csv`, with a reason in each row |

The map joins Geofabrik extracts of Switzerland and its neighbours. Most of it dates from November 2026. The Bas-Rhin
extract of 9 December 2026 adds the line to Strasbourg, and the Franche-Comté and Bourgogne extracts of 18 December the
high-speed line from Dijon (`prepare/extend_map.py --rhin-rhone`). 115 Swiss ways that OSM marks as under construction were taken over from 2024.

## Results

| Case | Trains finished | Arrivals | Exact to the second | After their minute | Early |
|---|---:|---:|---:|---:|---:|
| Switzerland, prepared from the sources | 15,228 of 15,228 | 156,105 | 133,311 | 2,086 | 0 |
| Switzerland, reference plan | 15,228 of 15,228 | 153,145 | 131,597 | 24 | 0 |
| Olten, prepared from the sources | 1,529 of 1,529 | 16,967 | 15,340 | 90 | 0 |
| Olten, passing 77 request stops | 1,529 of 1,529 | 16,890 | 15,340 | 13 | 0 |

An arrival counts as **after its minute** from second 60 of the published minute. No train arrived or left early.

### The versions

* **Prepared from the sources** (`switzerland_2027`). Everything comes from the files above. No path was chosen by hand.
  Most late arrivals are on lines with request stops, such as R15, R22, R36 and S25, where the timetable assumes that the train often passes.
* **Passing request stops** (`olten_2027_pass_sec`). As above, plus the steps for request stops and seconds in
  [`scripts/README.md`](../scripts/README.md). Also without choices made by hand. This chain has been run for Olten only.
* **Reference** (`switzerland_2027_reference`). The best plan found for this day. Its routes and seconds include
  corrections made by hand for single trains, so preparation cannot reproduce it. Its input files are
  stored on the branch `scenario/2027-reference`.

## Assumptions

* **Seconds.** The feed gives whole minutes. The reference picks one second inside each minute. No published minute changes.
* **Request stops.** Trains pass 2,960 request stops of the reference without stopping. These calls are not scored.
* **Clearance.** Beside a junction, one train at a time may use the track up to the points where the tracks are
  3.5 m apart (3.0 m for narrow gauge). Both are working values, not Swiss rules.
* **Trains.** One train type per line, with constant acceleration and braking. Real formations change during the day.
  The lengths of the R66 (36 m) and R72 (38 m) are inferred from where they cross in the timetable.
* **Order at junctions.** It follows from the published times and the vehicle data. It is not the order that SBB plans.
* **Platforms and signals.** The published platform is kept. The simulation does not check that a train fits on it, and
  it knows no signal positions.

The reference also contains tracks and limits that are not on the map. They show what this timetable needs in the
model. They are no statement about the real railway.

| Assumed | Evidence |
|---|---|
| Crossing point Galleria in the Locarno tunnel | Exists (service-point register), missing in OSM |
| Crossing loop at Eggli | Exists since 2022, missing in OSM |
| Second track Sevelen–Buchs SG | Planned by the federal government. Without it the S4 and IR13 are booked against each other |
| Second track at Langwies ZH | None. Aerial images of 2025 show one track. Without it 17 trains arrive 105 s after their minute |
| Crossover at Bellach, 60 km/h | None. The published platforms of two S20 need it |
| 30 instead of 25 km/h beyond Finhaut, 40 instead of 35 Re–Malesco, 50 instead of 30 between Beinwil and Birrwil, 160 instead of 120 Offenburg–Appenweier (366 links) | None. Without them trains miss the minute even on an empty line |
| Platform 3 instead of 2 for two R72 at Monthey-Ville | None. Platform 2 is taken at that time |
| An S6 disappears at Bern track 12 when its route ends | Simplification of railsim. Two S3 use the platform afterwards |

## Late arrivals in the reference

| Calls | Where | Beyond the minute | Reason |
|---:|---|---|---|
| 5 | S2 Steinen, S6 Riehen Niederholz and Riehen, RE7 Kenzingen, R36 La Chaux-de-Fonds-Est | 2–22 s | Too little time even on an empty line, with these trains and speed limits |
| 2 | S10 Taverne-Torricella and Lamone-Cadempino | 202 s, 137 s | Both directions are booked on the same tracks at the same time. The map has no crossover that lets them pass |
| 4 | S21 Zweibrücken (2), S22 St. Gallen Riethüsli and Güterbahnhof | up to 59 s | Crossings on the single track to Appenzell |
| 1 | R34 Sendy-Sollard | 53 s | The only platform is on the single track |
| 1 | R11 Ringoldingen | 29 s | Single track |
| 1 | RE1 Brig | 28 s | The platform is occupied. Fits only if the two trains are coupled |
| 6 | R55 Trélex dépôt | 1 s | Waits for the R54 on the single track |
| 3 | IR26 Olten | 4–5 s | Lets an ICE overtake that could follow it. Open |
| 1 | S2 Bern | 5 s | Waits for the IR15 that leaves at 23:08. Open |

## Reproduce the reference

```bash
git switch scenario/2027-reference
sh ./mvnw clean package
scripts/run_case.sh switzerland_2027_reference --seconds
```

`punct.json` scores against the published minutes, `working.json` against the chosen seconds.
