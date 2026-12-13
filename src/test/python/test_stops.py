"""The head can advance only along the published platform, with a real way back."""

import unittest

from prepare import fix_stops, stoplib


class StandingRoomTest(unittest.TestCase):
    def setUp(self):
        self.links = {}
        for index, length in enumerate([50, 85, 90, 110, 60]):
            for forward in (True, False):
                a, b = (index, index + 1) if forward else (index + 1, index)
                self.links[f"{a}-{b}"] = dict(frm=a, to=b, length=length, way="platform", boundary=False)

    def extension(self, length, junctions=()):
        net = stoplib.Net(self.links)
        return fix_stops.extension(net, "0-1", length, dict.fromkeys(junctions, 3), {"platform"})

    def test_stop_once_the_tail_clears(self):
        self.assertEqual(["1-2", "2-3"], self.extension(160))
        self.assertEqual([], self.extension(0))
        self.assertEqual([], self.extension(160, [2]))

    def test_never_cross_a_switch_change_platform_or_invent_a_return_track(self):
        self.links["2-3"]["way"] = "other"
        self.assertEqual([], self.extension(160))
        self.links["2-3"]["way"] = "platform"
        del self.links["3-2"]
        self.assertEqual([], self.extension(160))
        self.links["1-6"] = dict(frm=1, to=6, length=200, way="platform", boundary=False)
        self.assertEqual([], self.extension(80))

    def test_do_not_stop_on_the_switch_even_if_it_would_fit(self):
        self.assertEqual([], self.extension(160, [3]))


if __name__ == "__main__":
    unittest.main()
