"""A run may only report success if this simulation was audited and scored in full."""
import gzip
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

if __package__:
    from .test_punctuality import SCHEDULE, events
else:
    from test_punctuality import SCHEDULE, events

ROOT = Path(__file__).resolve().parents[3]
CONFIG = '<config><module name="transit"><param name="transitScheduleFile" value="routed/transitSchedule.xml.gz"/>' \
         '</module></config>'
AUDIT = dict(passed=True, scheduled_trains=1, finished_trains=1, physical_tracks=3, train_states=9, track_updates=9,
             occupied_segments=9, conflicting_owners=0, unreserved=0, released_under_train=0, open_at_end=0,
             off_route=0, wrong_length=0, jumps=0, unfinished_trains=0)


class RunCaseTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name).resolve() / "a fresh tree"
        shutil.copytree(ROOT / "scripts", self.root / "scripts", ignore=shutil.ignore_patterns("__pycache__"))
        self.case = self.root / "matsim_input/olten"
        (self.case / "routed").mkdir(parents=True)
        (self.case / "config.xml").write_text(CONFIG)
        (self.case / "run.properties").write_text("")
        (self.case / "vehicles_fs1.csv").write_text("")
        for name in ("unmapped_schedule", "routed/transitSchedule", "routed/transitNetwork", "routed/transitVehicles"):
            with gzip.open(self.case / f"{name}.xml.gz", "wt") as out:
                out.write(SCHEDULE)
        (self.root / "matsim-switzerland-railway-1.jar").write_text("jar")
        self.made = self.root / "made"
        self.made.mkdir()
        tools = self.root / "bin"
        tools.mkdir()
        java = tools / "java"
        java.write_text('#!/bin/sh\nmkdir output\ncp "$MADE"/* output/\n[ $JAVA_EXIT = killed ] && kill -9 $$\nexit $JAVA_EXIT\n')
        java.chmod(0o755)
        (tools / "python3").symlink_to(sys.executable)
        self.env = dict(os.environ, PATH=f"{tools}{os.pathsep}{os.environ['PATH']}", MADE=str(self.made))

    def simulate(self, audit=AUDIT, rows=None, code=0):
        for old in self.made.iterdir():
            old.unlink()
        if audit is not None:
            (self.made / "audit.json").write_text(json.dumps(audit))
        if rows is not None:
            with gzip.open(self.made / "calls.events.xml.gz", "wt") as out:
                out.write("<events>\n" + "\n".join(rows) + "\n</events>")
        return subprocess.run(["bash", str(self.root / "scripts/run_case.sh"), "olten"], capture_output=True, text=True,
                              env=dict(self.env, JAVA_EXIT=str(code)))

    def test_an_audited_run_records_what_was_checked(self):
        result = self.simulate(rows=events())
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("AUDIT PASSED for all 1 trains", result.stdout)
        record = json.loads((self.case / "run.json").read_text())
        self.assertEqual((1, 2, 2, 0), (record["trains"], record["judged_arrivals"],
                                        record["exact_arrivals"], record["absolute_error_s"]))
        self.assertEqual(12, len(record["sha256"]))
        verify = [sys.executable, str(self.root / "scripts/check_run.py"), str(self.case), "--verify"]
        self.assertEqual(0, subprocess.run(verify, capture_output=True).returncode)
        (self.case / "punct.csv").write_text("")
        changed = subprocess.run(verify, capture_output=True, text=True)
        self.assertNotEqual(0, changed.returncode)
        self.assertIn("punct.csv", changed.stderr)

    def test_failed_empty_or_partial_runs_leave_no_old_success(self):
        one_key_missing = {k: v for k, v in AUDIT.items() if k != "jumps"}
        bad = dict(crash=dict(rows=events(), code=1), nothing=dict(audit=None), no_audit=dict(audit=None, rows=events()),
                   no_calls=dict(), no_trains=dict(rows=[]), not_finished=dict(rows=events()[:-1]),
                   failed=dict(rows=events(), audit=dict(AUDIT, passed=False)),
                   violation=dict(rows=events(), audit=dict(AUDIT, unreserved=1)),
                   empty=dict(rows=events(), audit=dict(AUDIT, train_states=0)),
                   other_scope=dict(rows=events(), audit=dict(AUDIT, scheduled_trains=2, finished_trains=2)),
                   old_audit=dict(rows=events(), audit=one_key_missing))
        for name, arguments in bad.items():
            with self.subTest(name):
                self.assertEqual(0, self.simulate(rows=events()).returncode)
                self.assertTrue((self.case / "run.json").exists())
                self.assertNotEqual(0, self.simulate(**arguments).returncode)
                self.assertFalse((self.case / "run.json").exists())


    def test_a_killed_run_is_not_reported_as_a_failed_audit(self):
        result = self.simulate(rows=events(), code="killed")
        self.assertEqual(4, result.returncode)
        self.assertIn("stopped from outside by signal 9", result.stderr)
        self.assertFalse((self.case / "run.json").exists())


if __name__ == "__main__":
    unittest.main()
