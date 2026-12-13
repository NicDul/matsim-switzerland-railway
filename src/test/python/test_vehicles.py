import unittest

from prepare.vehicles import choose


class VehicleTest(unittest.TestCase):
    def test_shared_line_names_do_not_select_the_wrong_train(self):
        table = {"": 180, "S": 100, "R": 100, "RE": 150, "@96": 61, "@metre": 45, "91-1-A-j24-1": 75}
        self.assertEqual(61, choose(table, "91-14-A-j24-1", "S14", "96", 1000))
        self.assertEqual(100, choose(table, "91-14-C-j24-1", "S14", "11", 1435))
        self.assertEqual(75, choose(table, "91-1-A-j24-1", "S1", "11", 1435))
        self.assertEqual(45, choose(table, "t", "RE42", "other", 1000))
        self.assertEqual(150, choose(table, "u", "RE42", "other", 1435))
        self.assertEqual(180, choose(table, "v", "TGV", "other", 1435))
