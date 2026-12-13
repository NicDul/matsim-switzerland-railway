"""Score the timetable even if a train never moves."""
import gzip
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
SCHEDULE = """<transitSchedule><transitStops>
<stopFacility id="a:0:1" name="A"/>
<stopFacility id="b:0:2" name="B"/>
</transitStops><transitLine id="s" name="S3"><transitRoute id="r">
<routeProfile>
<stop refId="a:0:1" departureOffset="00:00:00"/>
<stop refId="b:0:2" arrivalOffset="00:01:00" departureOffset="00:02:00"/>
<stop refId="a:0:1" arrivalOffset="00:03:00"/>
</routeProfile><departures>
<departure id="d" departureTime="24:00:00" vehicleRefId="v"/>
</departures></transitRoute></transitLine></transitSchedule>"""


def events():
    rows = ['<event time="86400" type="TransitDriverStarts" vehicleId="v" '
            'transitLineId="s" transitRouteId="r" departureId="d"/>',
            '<event time="86400" type="vehicle enters traffic" vehicle="v"/>']
    for name, arrival, departure in [("a:0:1", 0, 0), ("b:0:2", 60, 120), ("a:0:1", 180, 180)]:
        for action, time in [("Arrives", arrival), ("Departs", departure)]:
            rows.append(f'<event time="{86400+time}" type="Vehicle{action}AtFacility" '
                        f'vehicle="v" facility="{name}"/>')
    return [*rows, '<event time="86580" type="vehicle leaves traffic" vehicle="v"/>']


class PunctualityTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.case = Path(folder.name)
        (self.case / "output").mkdir()
        self.ref = self.case / "ref.xml"
        self.ref.write_text(SCHEDULE)

    def score(self, rows, schedule=SCHEDULE, *, invalid=False, working=False):
        (self.case / "transitSchedule.xml").write_text(schedule)
        with gzip.open(self.case / "output/test.output_events.xml.gz", "wt") as out:
            out.write('<events>\n' + '\n'.join(rows) + '\n</events>')
        args = [sys.executable, str(ROOT / "scripts/punct.py"), str(self.case), "--ref", str(self.ref)]
        if working:
            args += ["--working", str(self.case / "transitSchedule.xml")]
        result = subprocess.run(args, capture_output=True, text=True)
        if invalid:
            self.assertNotEqual(0, result.returncode, result.stdout)
            return None
        self.assertEqual(0, result.returncode, result.stderr)
        return json.loads((self.case / "punct.json").read_text())

    def test_retiming_does_not_move_the_published_score(self):
        self.ref.write_text(SCHEDULE.replace("00:01:00", "00:00:00"))
        self.score(events(), invalid=True)
        published = self.score(events(), working=True)
        working = json.loads((self.case / "working.json").read_text())
        self.assertEqual(60, published["abs_dev_seconds"])
        self.assertEqual(0, working["abs_dev_seconds"])
        for wrong in (SCHEDULE.replace("b:0:2", "b:0:3"), SCHEDULE.replace("24:00:00", "24:01:00"),
                      SCHEDULE.replace("00:02:00", "00:01:59"), self.ref.read_text()):
            self.score(events(), wrong, working=True, invalid=True)
        self.ref.write_text(SCHEDULE)
        self.score(events(), SCHEDULE.replace("00:01:00", "00:01:15"), working=True, invalid=True)

    def test_perfect_then_one_second_early_and_one_late(self):
        score = self.score(events())
        self.assertEqual((1, 2, 0), (score["completed"], score["arrivals"]["exact_0s"], score["abs_dev_seconds"]))
        rows = events()
        rows[4] = rows[4].replace("86460", "86459")
        rows[5] = rows[5].replace("86520", "86519")
        score = self.score([r.replace("86580", "86581") for r in rows])
        self.assertEqual(2, score["abs_dev_seconds"])
        self.assertEqual(0, score["arrivals"]["exact_0s"])
        self.assertEqual(1, score["departures_before_published"])

    def test_empty_partial_and_unreleased_runs(self):
        for rows, missing in [([], 2), (events()[:6], 1), (events()[:-1], 0)]:
            with self.subTest(n=len(rows)):
                result = self.score(rows)
                self.assertEqual(0, result["completed"])
                self.assertEqual(2, result["judged_arrivals"])
                self.assertEqual(missing * 3600, result["abs_dev_seconds"])
                self.assertEqual(missing, result["missing_arrivals"])

    def test_skipped_duplicate_or_unknown_call_cannot_finish(self):
        rows = events()
        for wrong in (rows[:4] + rows[6:], rows[:4] + rows[2:], [r.replace("b:0:2", "bogus") for r in rows]):
            self.score(wrong, invalid=True)

    def test_reference_checks_times_and_platforms_but_allows_real_links(self):
        mapped = SCHEDULE.replace("a:0:1", "a:0:1.link:77")
        self.score([r.replace("a:0:1", "a:0:1.link:77") for r in events()], mapped)
        for wrong in (SCHEDULE.replace("b:0:2", "b:0:3"), SCHEDULE.replace("00:01:00", "00:01:30"),
                      SCHEDULE.replace('id="d"', 'id="q"'), "<transitSchedule/>"):
            self.score(events(), wrong, invalid=True)
