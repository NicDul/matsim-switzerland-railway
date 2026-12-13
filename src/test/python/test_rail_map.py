import tempfile
import unittest
from pathlib import Path

import osmium as osm

from scripts.rail_map import expand


class MapTest(unittest.TestCase):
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
