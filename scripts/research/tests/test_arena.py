import importlib.util, json, pathlib, tempfile, unittest
from unittest import mock

spec = importlib.util.spec_from_file_location("arena", pathlib.Path(__file__).parent.parent / "arena.py")
a = importlib.util.module_from_spec(spec)
spec.loader.exec_module(a)


class ArenaTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.arena = a.agents.Registry(pathlib.Path(folder.name))
        with self.arena.alone():
            self.entry = self.arena.add(agent="arena", kind="ENTRY", status="OBSERVATION", start="2026-12-16", ideas=["x"], titles={"x": "X"}, strategies={})

    def out(self, returns):
        return {"from": "2026-12-17", "basket": [0.0] * len(returns), "leader": [0.01] * len(returns),
                "entries": {"x": {"returns": returns, "exposure": 0.5, "exits": 0, "costs": 1.0}}}

    def days(self):
        return [r for r in self.arena.rows() if r["kind"] == "DAY"]

    def test_days_are_added_once(self):
        a.write_days(self.arena, self.entry, self.out([0.01]))
        a.write_days(self.arena, self.entry, self.out([0.01, -0.02]))
        a.write_days(self.arena, self.entry, self.out([0.01, -0.02]))
        self.assertEqual([d["date"] for d in self.days()], ["2026-12-17", "2026-12-18"])

    def test_the_past_cannot_change(self):
        a.write_days(self.arena, self.entry, self.out([0.01]))
        with self.assertRaises(a.agents.Refused):
            a.write_days(self.arena, self.entry, self.out([0.02, 0.01]))
        self.assertEqual(len(self.days()), 1)

    def test_falling_too_much_disqualifies_and_nothing_is_approved(self):
        a.write_days(self.arena, self.entry, self.out([0.1, -0.3, 0.6]))
        [t] = a.table(self.arena)
        mine = next(r for r in t["rows"] if r["strategy"] == "X")
        self.assertTrue(mine["disqualified"])
        self.assertEqual((mine["net"], mine["drawdown"], t["judgedAtDay"]), (23.2, 30.0, 90))
        self.assertIn("approved by nobody", t["status"])

    def test_a_day_that_is_not_complete_writes_nothing(self):
        data, yesterday = self.arena.file.parent, 1001 * a.DAY
        for name in ("holdout", "live"):
            (data / name).mkdir()
        (data / "panel-1d.csv.gz").write_bytes(a.gzip.compress(f"ABC,{1000 * a.DAY},1,1,1,1,9\nXYZ,{1000 * a.DAY},1,1,1,1,9\n".encode()))
        info = {"symbols": [{"symbol": x, "quoteAsset": "USDT", "status": "TRADING"} for x in ("ABCUSDT", "XYZUSDT")]}
        candle = lambda: [[yesterday * 1000, "1", "1", "1", "1", "1", 0, "9"]]
        late = {"ABCUSDT": candle(), "XYZUSDT": []}
        get = lambda url: json.dumps(info if "exchangeInfo" in url else late[url.split("symbol=")[1][:7]])
        with mock.patch.object(a.history, "get", get):
            with self.assertRaises(OSError):
                a.fetch(data, yesterday + a.DAY)
            self.assertEqual(a.read(a.files(data)[2]), {})
            late["XYZUSDT"] = candle()
            self.assertEqual(a.fetch(data, yesterday + a.DAY), yesterday)
        self.assertEqual(sorted(a.read(a.files(data)[2])), ["ABC", "XYZ"])

    def test_an_update_that_died_does_not_break_the_table(self):
        with self.arena.alone():
            self.arena.add(agent="arena", kind="DAY", status="OK", entry=self.entry["hash"], date="2026-12-17", returns={"x": 0.1}, basket=0, leader=0, state=None)
        self.assertEqual(a.table(self.arena)[0]["rows"][0]["net"], 10)

    def test_a_ticker_used_again_is_another_coin(self):
        day = lambda d, p: (d * a.DAY, p, p, p, p, "1000")
        parts = a.extend("ABC#2", day(1000, "1"), [day(1001, "1"), day(1002, "1")])
        self.assertEqual([(n, len(p)) for n, p in parts], [("ABC#2", 2)])
        parts = a.extend("ABC", day(1000, "1"), [day(1001, "1"), day(1200, "50")])
        self.assertEqual([(n, len(p)) for n, p in parts], [("ABC", 1), ("ABC#2", 1)])


if __name__ == "__main__":
    unittest.main()
