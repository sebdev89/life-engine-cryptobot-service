import contextlib, importlib.util, io, json, pathlib, tempfile, unittest
from unittest import mock

PATH = pathlib.Path(__file__).parent.parent / "center.py"
spec = importlib.util.spec_from_file_location("center", PATH)
c = importlib.util.module_from_spec(spec)
spec.loader.exec_module(c)


class CenterTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.home = c.station.Station(pathlib.Path(folder.name))
        self.addCleanup(self.home.queue.db.close)

    def test_activity_is_newest_first_and_hides_the_starts(self):
        rows = [{"agent": "local", "kind": "IDEA", "status": "START", "at": "1"}, {"agent": "local", "kind": "IDEA", "status": "OK", "at": "2", "hash": "a", "value": {"title": "X"}},
                {"agent": "codex", "kind": "REVIEW", "status": "OK", "at": "3", "idea": "a", "value": {"verdict": "DISCARD", "mainObjection": "why"}}]
        out = c.activity(rows, [])
        self.assertEqual([(x["kind"], x["title"], x["result"]) for x in out], [("review", "X", "DISCARD"), ("idea", "X", "OK")])

    def test_few_days_have_no_ratio_and_the_curve_starts_at_the_capital(self):
        self.assertEqual(c.ratios([0.01] * 29), {"sharpe": None, "sortino": None})
        self.assertIsNotNone(c.ratios([0.01, -0.01] * 20)["sortino"])
        self.assertEqual(c.curve([0.1, -0.5], 1000), [1000, 1100.0, 550.0])

    def test_an_arena_day_shows_what_the_portfolio_decided_to_hold(self):
        book, idea = c.agents.Registry(self.home.data / "arena"), {"title": "X", "family": "trend", "why": "w", "counterparty": "c", "falsifier": "f", "sources": []}
        book.add(agent="arena", kind="ENTRY", status="OBSERVATION", start="2026-12-16", capital=1000, code="abc", ideas=["h"], titles={"h": "X"}, strategies={"h": {}})
        entry = book.rows()[0]["hash"]
        book.add(agent="arena", kind="DAY", status="OK", entry=entry, date="2026-12-17", returns={"h": 0.01}, basket=0.02, leader=0.0,
                 state={"h": {"exposure": 0.5, "exits": 0, "turnover": 0.5, "costs": 1.0, "limited": 0, "wants": {"BTC": 0.5}}})
        with mock.patch.object(c.agents, "ideas", lambda _: [{"hash": "h", "value": idea}]), mock.patch.object(c.campaign, "core", lambda _: {}):
            got = c.portfolios(self.home)[0]
        one = got["portfolios"][0]
        self.assertEqual((one["targets"], one["equity"], one["net"], one["positions"]), ({"BTC": 0.5}, [1000, 1010.0], 1.0, None))
        self.assertEqual((got["dates"], got["firstResult"]), (["2026-12-16", "2026-12-17"], "2026-12-17"))

    def test_an_empty_station_is_a_picture_with_nothing_in_it(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out), mock.patch("sys.argv", ["center.py", "--data", str(self.home.data)]), mock.patch.object(c, "card", lambda: None), \
                mock.patch.object(c, "unit", lambda: ("stopped", None)):
            c.main()
        got = json.loads(out.getvalue())
        self.assertEqual((got["station"]["state"], got["scanner"], got["arena"], got["activity"]), ("stopped", None, [], []))
        self.assertEqual(got["money"], {"realEnabled": False, "realGain": 0, "externalSpend": 0})


if __name__ == "__main__":
    unittest.main()
