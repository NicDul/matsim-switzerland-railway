# Corrections for OpenStreetMap and the timetable feed

Found while simulating Thursday 17 December 2026. **Nothing here has been entered in OSM.** Check each point against
a source that OSM accepts, or on site, before you edit. The way numbers are from the map of this repository.

## Missing or wrong in OSM

| Place | What to change | Evidence |
|---|---|---|
| Eggli (Appenzeller Bahnen, Bühler–Gais) | Add the crossing loop, about 220 m, beside way 193327070. The level crossing at node 274622969 was removed | Station 8519658 in the service-point register, [in service since 23 September 2022](https://appenzellerbahnen.ch/files/appenzellerbahnen.ch/04_Unternehmen/05_Medien/medienmitteilungen/2022-09-14_Inbetriebnahme%20KS%20Eggli%201.pdf) |
| Locarno, tunnel of the FART | Add the crossing point Galleria at tunnel km 1.33. Way 238369582 has `tracks=1` | Station 8510228 (LOGA) in the service-point register |
| Offenburg–Appenweier | Add `maxspeed` on about 5.5 km of main line. The model assumes 120 km/h | Trains lose 75 seconds |
| Basel Bad Bf | Check 790 m of track with `service=siding` and no `maxspeed` that passenger trains use | Running times |
| Four short metre-gauge connections | Add `gauge`. The model infers 1000 mm because both ends join metre-gauge track | `scripts/rail_map.py` lists the ways when it runs |

## Speed limits to verify

With these limits a train cannot reach the next stop in the published minute, even on an empty line.

| Section | `maxspeed` | Calls affected |
|---|---:|---:|
| Finhaut – Le Châtelard VS | 25 | 20 |
| Bollement – Combe-Tabeillon (R36) | 70 | 12 |
| Re – Malesco | 35 | 9 |
| Beinwil am See – Birrwil, 2.15 km | 30 | 2 |
| La Chaux-de-Fonds-Est, way 331553475 | 40 | 1 |
| R37, way 195391010 | 35 | – |

A [2007 accident report](https://www.sust.admin.ch/inhalte/BS/07032302_SB.pdf) describes 30 km/h at Birrwil only
between km 29.9 and 29.4. The timetable may also be tighter than the real train can run, so a missed minute alone does
not prove a wrong limit.

## Platforms to verify

| Place | Problem |
|---|---|
| Cinuos-chel-Brail, platform 1 | The nearest track with number 1 is a siding (way 210582634) |
| Rheineck, platform 11 | The map has no track 11. Trains to Walzenhausen (1200 mm) got SBB track 1 |
| Basel Bad Bf, platforms 6 and 9 | Both match the track with `track_ref=9` |
| Bollement | Position of the stop |
| St. Gallen and Bern | Platform sectors and exit signals are not mapped |

## In the timetable feed

`scenarios/2027/timetable.csv` corrects these for the simulation and gives the source of each line.

* Le Sépey, platform 2: the point lies 52 m farther west than in the feed of 2024. There a train has too
  little track to turn round.
* Rack railways of category CC are now published as rail (type 116). They were type 1400.
* The feed gives whole minutes. Some legs have zero seconds of travel time, and many are a few seconds shorter than a train needs.
* Request stops are marked only in the NeTEx timetable. `prepare/request_stops.py` reads them.

## Do not enter

The [reference of the 2027 scenario](scenario-2027.md) assumes these tracks. Nothing shows that they exist today.

* A second track at Langwies ZH. Aerial images of 2025 show one track.
* A double track Sevelen–Buchs SG. A federal plan describes it for the future.
* A crossover at Bellach.

## Tracks kept from 2024

The map keeps 115 Swiss ways that the current OSM marks as under construction or abandoned. The 2027 trains use none
of them.
