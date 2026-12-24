"""A two-sided island platform can serve trains in both directions."""
import tempfile
import unittest
import numpy as np

from prepare import paths

# The tables create their folder when they are imported.
paths.configure(*"abcd", tempfile.mkdtemp())
from prepare.tables import a03a_platform_tracks as platforms


class PlatformsTest(unittest.TestCase):
    def test_distinct_tracks_with_the_same_station_coordinate(self):
        grid = platforms.Grid()
        agents = dict(grid=grid, way_tags={}, way_nodes={}, segs={})
        for i, (code, y) in enumerate([("1", 0), ("2", 5), ("2", 35), ("B1", 1)]):
            agents["way_tags"][i] = {"railway:track_ref": code}
            agents["way_nodes"][i] = [i * 2, i * 2 + 1]
            segments = np.array([[0., y, 100., y]])
            agents["segs"][i] = segments
            grid.add(i, segments)
        for code, expected in [("1/2", [0, 1]), ("2", [1]), ("1", [0])]:
            result = platforms.match_stop((f"123:0:{code}", 50, 0, "Test"), agents)
            self.assertEqual(expected, result["way_ids"])


class JunctionTest(unittest.TestCase):
    def test_a_curved_switch_still_has_two_arms_and_no_uturn(self):
        from prepare.tables.a04_turns import legal_flags
        pairs = [{"defl": angle} for angle in [174.7, 33.75, 28.46]]
        self.assertEqual([0, 1, 1], legal_flags("switch", "default", pairs))
        self.assertEqual([0, 0, 1], legal_flags(None, None, pairs))
        self.assertEqual([0, 0, 0], legal_flags("switch", None, [{"defl": 179}] * 3))
