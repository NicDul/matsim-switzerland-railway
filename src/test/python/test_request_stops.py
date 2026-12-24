import tempfile
import unittest
import zipfile
from pathlib import Path

from prepare.request_stops import calls_to_drop, needed, requested
from scripts.timetable import Stop, Trip

JOURNEY = """<x xmlns="http://www.netex.org.uk/netex"><ServiceJourney><TransportMode>{mode}</TransportMode>
<trainNumbers><TrainNumberRef ref="ch:1:TrainNumber:42"/></trainNumbers><calls>
<Call order="1"><ScheduledStopPointRef ref="ch:1:ScheduledStopPoint:8500001:1"/>
<Departure><Time>07:00:00</Time></Departure></Call>
<Call order="2"><ScheduledStopPointRef ref="ch:1:ScheduledStopPoint:8500002"/><RequestStop>true</RequestStop>
<Arrival><Time>07:05:00</Time></Arrival></Call></calls></ServiceJourney></x>"""


def trip(start):
    stops = [Stop(f"850000{i}:0:1", f"Stop {i}", 300 * (i - 1), 300 * (i - 1)) for i in (1, 2, 3)]
    return Trip("R1", start, tuple(stops))


class RequestStopsTest(unittest.TestCase):
    def test_only_rail_calls_with_the_flag(self):
        with tempfile.TemporaryDirectory() as folder:
            for mode, expected in (("rail", {("42", "8500002", "07:05")}), ("bus", set())):
                path = Path(folder) / f"{mode}.zip"
                with zipfile.ZipFile(path, "w") as archive:
                    archive.writestr("t.xml", JOURNEY.format(mode=mode))
                self.assertEqual(expected, requested((path, "t.xml")))

    def test_a_route_call_goes_when_most_departures_have_the_flag(self):
        trips = {("l", "r", f"t{h}_0{h}:00:00"): trip(3600 * h) for h in (7, 8, 9)}
        numbers = {f"t{h}": str(h) for h in (7, 8, 9)}
        flags = {("7", "8500002", "07:05"), ("8", "8500002", "08:05"), ("7", "8500001", "07:00")}
        drop, removed = calls_to_drop(trips, numbers, flags)
        self.assertEqual({"r": {1}}, dict(drop))
        self.assertEqual(3, len(removed))
        self.assertEqual({}, dict(calls_to_drop(trips, numbers, set(list(flags)[:0]))[0]))

    def test_with_late_calls_only_the_nearest_request_stop_goes(self):
        request = {"r": {1, 2, 5}, "on time": {1}}
        late = {"r": {1: 0, 2: 0, 3: 12, 4: 12, 5: 3, 6: 0}, "on time": {1: 0, 2: 0}}
        self.assertEqual({"r": {2}}, dict(needed(request, late)))


if __name__ == "__main__":
    unittest.main()
