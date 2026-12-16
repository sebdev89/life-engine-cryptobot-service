import importlib.util, json, pathlib, tempfile, unittest
from unittest import mock

PATH = pathlib.Path(__file__).parent.parent / "campaign.py"
spec = importlib.util.spec_from_file_location("campaign", PATH)
c = importlib.util.module_from_spec(spec)
spec.loader.exec_module(c)


class CampaignTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.data = pathlib.Path(tmp.name)
        (self.data / "holdout").mkdir()
        self.write("panel-1d.csv.gz", "p")
        self.write("holdout/holdout-1d.csv.gz", "h")
        self.registry = c.agents.Registry(self.data / "registry")
        self.sent, self.winner = [], False

    def write(self, name, text):
        (self.data / name).write_bytes(c.gzip.compress(text.encode()))

    def laboratory(self, classpath, command, plan, *paths):
        plan = json.loads(plan.read_text())
        self.sent.append((command, plan, self.registry.rows()[-1]["kind"]))
        if command == "confirm":
            out = {"from": "a", "to": "b", "findings": {h: {"outcome": "REJECTED"} for h in plan["hypotheses"]}}
        else:
            out = {"criteria": c.CRITERIA, "trials": 9, "from": "a", "to": "b", "findings": [
                {"id": h, "outcome": "HOLDOUT_CANDIDATE" if self.winner else "REJECTED", "adjustedP": 0.5, "edge": 7.77, "t": 1, "yearly": 1, "basketYearly": 1,
                 "checks": [{"name": "edge beats luck", "passed": self.winner}]} for h in plan["hypotheses"]]}
        paths[-1].write_text(json.dumps(out))

    def run_campaign(self, limit=20):
        with mock.patch.object(c, "laboratory", self.laboratory):
            c.run(self.registry, self.data, "cp", limit)

    def test_the_plan_is_written_before_and_later_campaigns_pay_for_earlier_ones(self):
        self.run_campaign(4)
        self.run_campaign(5)
        self.assertEqual([s[2] for s in self.sent], ["PLAN", "PLAN"])
        self.assertEqual([(s[1]["campaign"], len(s[1]["before"]), len(s[1]["hypotheses"])) for s in self.sent], [(1, 0, 4), (2, 4, 5)])
        self.run_campaign()
        with self.assertRaises(c.agents.Refused):
            self.run_campaign()

    def test_a_portfolio_of_rules_reaches_the_laboratory_whole(self):
        self.run_campaign()
        blends = [h for h in self.sent[0][1]["hypotheses"].values() if "parts" in h]
        self.assertEqual([[p["signal"]["kind"] for p in b["parts"]] for b in blends], [["average_cross", "channel_breakout", "volatility_squeeze"]])
        self.assertEqual(len(self.sent[0][1]["hypotheses"]), len(json.loads((c.HERE / "strategies.json").read_text())))

    def test_a_campaign_that_died_runs_again_as_planned_and_costs_nothing_new(self):
        with mock.patch.object(c, "laboratory", side_effect=RuntimeError), self.assertRaises(RuntimeError):
            c.run(self.registry, self.data, "cp", 4)
        self.run_campaign()
        self.assertEqual(sum(r["kind"] == "PLAN" for r in self.registry.rows()), 1)
        self.assertEqual(len(self.sent[0][1]["hypotheses"]), 4)

    def test_other_data_than_the_planned_is_refused(self):
        with mock.patch.object(c, "laboratory", side_effect=RuntimeError), self.assertRaises(RuntimeError):
            c.run(self.registry, self.data, "cp", 4)
        self.write("panel-1d.csv.gz", "other")
        with self.assertRaises(c.agents.Refused):
            self.run_campaign()

    def test_the_reserved_days_open_only_for_finalists_and_only_once(self):
        confirm = lambda: c.confirm(self.registry, self.data, "cp")
        self.run_campaign(4)
        with mock.patch.object(c, "laboratory", self.laboratory):
            with self.assertRaises(c.agents.Refused):
                confirm()
            self.winner = True
            self.run_campaign(2)
            confirm()
            self.assertEqual((self.sent[-1][0], len(self.sent[-1][1]["hypotheses"]), self.sent[-1][2]), ("confirm", 2, "HOLDOUT"))
            with self.assertRaises(c.agents.Refused):
                confirm()

    def test_results_cut_in_the_middle_are_completed_and_not_repeated(self):
        add, done = c.agents.Registry.add, []

        def dying(registry, **row):
            done.append(row["kind"])
            if done.count("RESULT") == 3:
                raise KeyboardInterrupt
            return add(registry, **row)

        with mock.patch.object(c.agents.Registry, "add", dying), self.assertRaises(KeyboardInterrupt):
            self.run_campaign(4)
        self.run_campaign(4)
        rows = self.registry.rows()
        self.assertEqual((sum(r["kind"] == "PLAN" for r in rows), sum(r["kind"] == "RESULT" for r in rows)), (1, 4))

    def test_the_reserved_days_must_be_the_ones_of_the_plan(self):
        self.winner = True
        self.run_campaign(2)
        self.write("holdout/holdout-1d.csv.gz", "other")
        with mock.patch.object(c, "laboratory", self.laboratory), self.assertRaises(c.agents.Refused):
            c.confirm(self.registry, self.data, "cp")

    def test_two_campaigns_at_once_are_refused(self):
        self.registry.file.parent.mkdir(exist_ok=True)
        with open(self.registry.file.parent / "campaign.lock", "w") as f:
            c.fcntl.flock(f, c.fcntl.LOCK_EX)
            with self.assertRaises(c.agents.Refused):
                self.run_campaign()

    def test_agents_remember_what_failed_and_never_see_a_figure(self):
        self.run_campaign()
        memory = c.agents.memory(self.registry, "rsi")
        self.assertIn("rejected by the laboratory: edge beats luck", memory)
        self.assertNotIn("7.77", memory)

    def test_the_report_counts_per_agent(self):
        self.run_campaign()
        self.assertEqual(set(c.report(self.registry)), {"local", "claude", "codex"})


if __name__ == "__main__":
    unittest.main()
