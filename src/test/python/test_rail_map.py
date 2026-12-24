import tempfile
import unittest
from pathlib import Path

import osmium as osm

from prepare.extend_map import main as extend
from scripts.rail_map import expand


class MapTest(unittest.TestCase):
    def test_extend_selected_lines_preserves_the_existing_junction(self):
        with tempfile.TemporaryDirectory() as directory:
            base, extra, target = [Path(directory) / (name + ".osm.pbf") for name in ("base", "extra", "out")]
            with osm.SimpleWriter(base) as writer:
                writer.add_node(osm.osm.mutable.Node(id=1, location=(7, 47), tags={"name": "original"}))
                writer.add_node(osm.osm.mutable.Node(id=2, location=(7, 48)))
                writer.add_way(osm.osm.mutable.Way(id=1, nodes=[1, 2], tags={"railway": "rail", "ref": "old"}))
            with osm.SimpleWriter(extra) as writer:
                for i in range(1, 6):
                    writer.add_node(osm.osm.mutable.Node(id=i, location=(6, 47)))
                for i, (kind, ref) in enumerate([("rail", "14"), ("rail", "14"), ("rail", "15"),
                                                 ("disused", "14")], 1):
                    writer.add_way(osm.osm.mutable.Way(id=i, nodes=[i, i + 1], tags={"railway": kind, "ref": ref}))
            extend(base, target, [extra], [{"14"}])
            self.assertEqual([(1, "original"), (2, None), (3, None)],
                             [(n.id, n.tags.get("name")) for n in osm.FileProcessor(target, osm.osm.NODE)])
            self.assertEqual([(1, "old"), (2, "14")],
                             [(w.id, w.tags["ref"]) for w in osm.FileProcessor(target, osm.osm.WAY)])
            with self.assertRaisesRegex(ValueError, "Missing lines"):
                extend(base, target, [extra], [{"16"}])

    def test_only_bridge_between_two_matching_tracks_gets_a_width(self):
        with tempfile.TemporaryDirectory() as folder:
            source = Path(folder) / "source.osm.pbf"
            target = Path(folder) / "map.osm"
            with osm.SimpleWriter(source) as out:
                for i, (a, b, gauge) in enumerate(
                    [
                        (1, 2, "1000"),
                        (2, 3, None),  # both switches meet metre gauge
                        (3, 4, "1000"),
                        (4, 5, None),  # unconnected at one end
                        (4, 6, None),  # incompatible gauge at one end
                        (6, 7, "800"),
                        (10, 11, "800"),  # explicit tag stays intact
                        (4, 8, None),  # ambiguous at a mixed station
                        (8, 9, "1000;1435"),
                    ], start=1
                ):
                    tags = {"railway": "narrow_gauge"}
                    if gauge:
                        tags["gauge"] = gauge
                    out.add_way(osm.osm.mutable.Way(id=i, nodes=[a, b], tags=tags))
            expand(source, target)
            actual = [w.tags.get("gauge") for w in osm.FileProcessor(target)]
            self.assertEqual(["1000", "1000", "1000", None, None, "800", "800", None, "1000;1435"], actual)

    def test_speed_correction_applies_once_and_only_to_the_reviewed_value(self):
        with tempfile.TemporaryDirectory() as folder:
            source = Path(folder) / "source.osm.pbf"
            with osm.SimpleWriter(source) as out:
                for i, speed in ((1, "25"), (2, None), (3, "25")):
                    tags = {"railway": "rail"} | ({"maxspeed": speed} if speed else {})
                    out.add_way(osm.osm.mutable.Way(id=i, nodes=[i, i + 1], tags=tags))
            expand(source, Path(folder) / "map.osm", {1: ("25", "35"), 2: (None, "35")})
            self.assertEqual(["35", "35", "25"], [w.tags.get("maxspeed") for w in osm.FileProcessor(Path(folder) / "map.osm")])
            for wrong in ({1: ("30", "35")}, {9: ("25", "35")}):
                with self.assertRaises(ValueError):
                    expand(source, Path(folder) / f"wrong{next(iter(wrong))}.osm", wrong)
