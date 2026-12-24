"""Match each observed station call to one published trip and stop, in order."""

from __future__ import annotations

import gzip
import re
import math
import subprocess
import xml.etree.ElementTree as ET
from collections import Counter
from contextlib import contextmanager
from dataclasses import dataclass, field
from pathlib import Path
from typing import BinaryIO, Callable, Iterator
from xml.parsers import expat

Key = tuple[str, str, str]  # transit line, route, departure


@dataclass(frozen=True)
class Stop:
    facility: str
    station: str
    arrival: float
    departure: float

    @property
    def platform(self) -> str:
        return self.facility.partition(".link:")[0]


@dataclass(frozen=True)
class Trip:
    line: str
    start: float
    stops: tuple[Stop, ...]


@dataclass
class Trace:
    vehicle: str
    time: float
    entered: bool = False
    left: bool = False
    arrivals: list[float] = field(default_factory=list)
    departures: list[float] = field(default_factory=list)

    def completed(self, trip: Trip) -> bool:
        return self.left and len(self.departures) == len(trip.stops)


@dataclass
class Run:
    trips: dict[Key, Trip]
    traces: dict[Key, Trace]
    end: float


@contextmanager
def opened(path: Path) -> Iterator[BinaryIO]:
    if path.suffix == ".zst":
        with subprocess.Popen(["zstd", "-dc", "--", str(path)], stdout=subprocess.PIPE) as proc:
            assert proc.stdout is not None
            yield proc.stdout
            if proc.wait():
                raise OSError(f"Cannot decompress {path}")
    else:
        with (gzip.open if path.suffix == ".gz" else open)(path, "rb") as stream:
            yield stream


def parse(path: Path, start: Callable[[str, dict[str, str]], None]) -> None:
    # The full event file can be tens of gigabytes. Keep no XML tree.
    parser = expat.ParserCreate()
    parser.StartElementHandler = start
    with opened(path) as stream:
        while data := stream.read(1024 * 1024):
            parser.Parse(data, False)
        parser.Parse(b"", True)


def clock(value: str) -> float:
    h, m, s = value.split(":")
    if not (int(h) >= 0 and 0 <= int(m) < 60 and 0 <= float(s) < 60):
        raise ValueError(f"Invalid timetable time {value!r}")
    return 3600 * int(h) + 60 * int(m) + float(s)


SPLIT = re.compile(r"__c\d+$")


def read_schedule(path: Path) -> dict[Key, Trip]:
    trips: dict[Key, Trip] = {}
    facilities: dict[str, str] = {}
    line = name = route = ""
    stops: list[Stop] = []

    def start(tag: str, attrs: dict[str, str]) -> None:
        nonlocal line, name, route
        if tag == "stopFacility":
            fid = attrs["id"]
            if fid in facilities:
                raise ValueError(f"Duplicate facility {fid}")
            facilities[fid] = attrs.get("name") or fid
        elif tag == "transitLine":
            line = attrs["id"]
            name = attrs.get("name") or line
        elif tag == "transitRoute":
            route = attrs["id"]
            stops.clear()
        elif tag == "stop":
            fid = attrs["refId"]
            arrival = clock(attrs.get("arrivalOffset") or attrs["departureOffset"])
            departure = clock(attrs.get("departureOffset") or attrs["arrivalOffset"])
            if arrival > departure or (stops and arrival < stops[-1].departure):
                raise ValueError(f"Backwards time at {fid} on {route}")
            stops.append(Stop(fid, facilities[fid], arrival, departure))
        elif tag == "departure":
            # A prepared timetable may split a route per departure as <route>__c<k>.
            key = (line, SPLIT.sub("", route), attrs["id"])
            if key in trips or not all(key) or len(stops) < 2:
                raise ValueError(f"Duplicate or invalid trip {key}")
            trips[key] = Trip(name, clock(attrs["departureTime"]), tuple(stops))

    parse(path, start)
    if not trips:
        raise ValueError(f"No scheduled trains in {path}")
    return trips


def signature(trips: dict[Key, Trip]) -> Counter:
    # Routing may split a route into variants. Only the map-specific link suffix
    # may change on a call. Keep the platform, order and both published times.
    return Counter(
        (line, dep, trip.start, tuple((s.platform, s.arrival, s.departure) for s in trip.stops))
        for (line, _, dep), trip in trips.items()
    )


def verify(trips: dict[Key, Trip], reference: Path) -> None:
    expected, actual = signature(read_schedule(reference)), signature(trips)
    if expected != actual:
        missing, extra = expected - actual, actual - expected
        sample = next(iter(missing or extra))
        raise ValueError(f"Timetable changed for {sample[1]} ({sum(missing.values())} missing or changed, "
                         f"{sum(extra.values())} unexpected)")


def against_published(run: Run, reference: Path, any_trip: bool = False) -> Run:
    """Score one set of observations twice. Only trips with a missing running time may move,
    or with any_trip every trip, but never earlier than published (second-precise reconstruction)."""
    published = read_schedule(reference)
    if published.keys() != run.trips.keys():
        raise ValueError("Reconstruction changed the set of trains")
    for key, trip in published.items():
        actual = run.trips[key]
        stops = trip.stops
        if (trip.start != actual.start or len(stops) != len(actual.stops)
                or stops[0].departure != actual.stops[0].departure):
            raise ValueError(f"Changed start or stop count for {key}")
        gap = any_trip or any(a.station != b.station and a.departure == b.arrival for a, b in zip(stops, stops[1:]))
        for i, (old, new) in enumerate(zip(stops, actual.stops)):
            if ((old.platform, old.station) != (new.platform, new.station)
                    or old.arrival > new.arrival or old.departure > new.departure
                    or (not gap and (old.arrival, old.departure) != (new.arrival, new.departure))):
                raise ValueError(f"Unexpected change at {old.station} on {key}")
            if i and stops[i-1].station != old.station and actual.stops[i-1].departure >= new.arrival:
                raise ValueError(f"No time to reach {old.station} on {key}")
    return Run(published, run.traces, run.end)


def replay(schedule: Path, events: Path, reference: Path | None = None) -> Run:
    trips = read_schedule(schedule)
    if reference is not None:
        verify(trips, reference)
    active: dict[str, Key] = {}
    traces: dict[Key, Trace] = {}
    end = 0.0
    traffic = {"vehicle enters traffic", "vehicle leaves traffic"}
    calls = {"VehicleArrivesAtFacility", "VehicleDepartsAtFacility"}

    def start(tag: str, a: dict[str, str]) -> None:
        nonlocal end
        if tag != "event":
            return
        kind = a["type"]
        if kind != "TransitDriverStarts" and kind not in traffic and kind not in calls:
            return
        t = float(a["time"])
        if not math.isfinite(t) or t < 0:
            raise ValueError(f"Invalid event time {t}")
        end = max(end, t)
        if kind == "TransitDriverStarts":
            key = a["transitLineId"], SPLIT.sub("", a["transitRouteId"]), a["departureId"]
            vehicle = a["vehicleId"]
            if key not in trips or key in traces or vehicle in active:
                raise ValueError(f"Unknown or duplicate driver start for {key}, {vehicle}")
            active[vehicle] = key
            traces[key] = Trace(vehicle, t)
            return
        vehicle = a["vehicle"]
        if vehicle not in active:
            if kind in traffic and a.get("networkMode") not in ("rail", "train"):
                return
            raise ValueError(f"{kind} without an active train for {vehicle}")
        key = active[vehicle]
        trace = traces[key]
        if t < trace.time:
            raise ValueError(f"Time went backwards on {vehicle}")
        trace.time = t
        if kind == "vehicle enters traffic":
            if trace.entered:
                raise ValueError(f"Duplicate entry for {vehicle}")
            trace.entered = True
        elif not trace.entered:
            raise ValueError(f"{kind} before entry for {vehicle}")
        elif kind == "vehicle leaves traffic":
            trace.left = True
            del active[vehicle]
        else:
            arriving = kind == "VehicleArrivesAtFacility"
            index = len(trace.departures)
            stops = trips[key].stops
            if (arriving != (len(trace.arrivals) == index) or index >= len(stops)
                    or stops[index].facility != a["facility"]):
                raise ValueError(f"Unexpected {kind} for {vehicle} at {a['facility']}, stop {index + 1}")
            (trace.arrivals if arriving else trace.departures).append(t)

    parse(events, start)
    return Run(trips, traces, end)


def files(folder: Path) -> tuple[Path, Path]:
    config = folder / "config.xml"
    scheduled = None
    if config.exists():
        param = ET.parse(config).find("./module[@name='transit']/param[@name='transitScheduleFile']")
        if param is not None:
            scheduled = folder / param.attrib["value"]
    if scheduled is None:
        scheduled = next((p for p in (folder / "transitSchedule.xml.gz", folder / "transitSchedule.xml")
                          if p.exists()), None)
    if scheduled is None or not scheduled.exists():
        raise FileNotFoundError(f"No transit schedule in {folder}")
    output = folder / "output"
    for pattern in ("*output_events.xml.gz", "ITERS/it.*/*.events.xml.gz", "*.events.xml.gz"):
        hits = sorted(output.glob(pattern))
        if len(hits) > 1:
            raise ValueError(f"Ambiguous events under {output} matching {pattern}")
        if hits:
            return scheduled, hits[0]
    raise FileNotFoundError(f"No MATSim events under {output}")
