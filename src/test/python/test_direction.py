"""Check both running sides without assuming a border determines the side."""

import unittest

from prepare.tables.h12_direction_fusion import direction, running_side


class DirectionTest(unittest.TestCase):
    def test_strong_line_evidence_overrules_operator_default(self):
        ways, geometry, routes = [], {}, {}
        for ref, count, side in [
            ("main", 20, "forward"),
            ("border", 6, "backward"),
            ("spur", 2, "backward"),
        ]:
            for _ in range(count):
                key = str(len(ways))
                ways.append(
                    dict(way_id=key, ref=ref, operator="Rail", preferred_direction="")
                )
                geometry[key] = dict(direction="forward", confidence="0.99")
                routes[key] = (side, 1)
        right = running_side(ways, geometry, routes)
        self.assertFalse(right["Rail"])
        self.assertTrue(right["Rail", "border"])
        self.assertNotIn(("Rail", "spur"), right)
        for row in geometry.values():
            row["confidence"] = "0.4"
        self.assertEqual({}, running_side(ways, geometry, routes))

    def test_geometry_does_not_turn_a_single_track_into_a_one_way_track(self):
        way = dict(preferred_direction="", oneway="", bidirectional="")
        geom = dict(direction="forward", share_no_partner="0", confidence=".92")
        self.assertEqual("backward", direction(way, geom, (None, 0), True)[0])
        self.assertEqual("forward", direction(way, geom, (None, 0), False)[0])
        self.assertEqual(
            "both",
            direction(way, {**geom, "share_no_partner": "1"}, ("both", 6), True)[0],
        )
        self.assertEqual("unknown", direction(way, {}, (None, 0), False)[0])
