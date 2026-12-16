import importlib.util, json, os, pathlib, signal, sqlite3, subprocess, sys, tempfile, threading, time, unittest
from unittest import mock

PATH = pathlib.Path(__file__).parent.parent / "station.py"
spec = importlib.util.spec_from_file_location("station", PATH)
s = importlib.util.module_from_spec(spec)
spec.loader.exec_module(s)


class StationTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.station = s.Station(pathlib.Path(folder.name))
        self.addCleanup(self.station.queue.db.close)
        self.rules = {**s.limits(), "scanner": False}

    def jobs(self):
        return {j["name"]: (j["status"], j["attempts"]) for j in self.station.queue.db.execute("SELECT * FROM job WHERE status<>'REPLACED'")}

    def work(self, *command):
        with mock.patch.object(self.station, "command", lambda *_: list(command)):
            self.station.work(self.station.queue.next(1e12), self.rules)

    def test_each_period_asks_once_and_days_off_do_not_pile_up(self):
        for now in (1000 * s.DAY + 700, 1000 * s.DAY + 800):
            self.station.plan(now, self.rules)
        self.assertEqual(len(self.jobs()), 7)
        self.station.plan(1010 * s.DAY + 700, self.rules)
        rows = self.station.queue.db.execute("SELECT status, count(*) FROM job GROUP BY status").fetchall()
        self.assertEqual({r[0]: r[1] for r in rows}, {"WAITING": 7, "REPLACED": 7})

    def test_enough_ideas_waiting_stop_new_ones(self):
        self.station.plan(1e9, {**self.rules, "maxWaitingIdeas": 0})
        self.assertFalse([n for n in self.jobs() if n.startswith("propose")])

    def test_a_job_retries_until_its_limit_and_a_busy_card_does_not_count(self):
        self.station.queue.add("arena 1", "arena", 0)
        self.work("sh", "-c", "exit 75")
        self.assertEqual(self.jobs()["arena"], ("WAITING", 0))
        for status in ("WAITING", "WAITING", "FAILED"):
            self.work("sh", "-c", "exit 1")
            self.assertEqual(self.jobs()["arena"][0], status)

    def test_a_control_that_refuses_is_not_asked_again(self):
        self.station.queue.add("arena 1", "arena", 0)
        self.work("sh", "-c", "echo 'refused: the past changed'; exit 1")
        self.assertEqual(self.jobs()["arena"][0], "REFUSED")
        self.assertIn("the past changed", s.report(self.station))

    def test_what_was_running_when_it_died_runs_again(self):
        self.station.queue.add("arena 1", "arena", 0)
        self.station.queue.start(self.station.queue.next(1), 1)
        again = s.Station(self.station.data)
        self.addCleanup(again.queue.db.close)
        again.queue.recover()
        self.assertEqual(again.queue.next(1)["attempts"], 1)

    def test_a_program_that_is_missing_is_a_failed_job_and_the_station_goes_on(self):
        self.station.queue.add("arena 1", "arena", 0)
        for _ in range(3):
            self.work("/not/there")
        self.assertEqual(self.jobs()["arena"], ("FAILED", 3))

    def test_a_job_that_kills_the_station_ends_too(self):
        self.station.queue.add("arena 1", "arena", 0)
        for _ in range(3):
            self.station.queue.start(self.station.queue.next(1), 1)
            self.station.queue.recover()
        self.assertEqual(self.jobs()["arena"][0], "FAILED")

    def test_a_job_that_hangs_is_stopped(self):
        self.station.queue.add("arena 1", "arena", 0)
        self.rules["jobMinutes"] = 0
        self.work("sleep", "60")
        self.assertEqual(self.jobs()["arena"], ("WAITING", 1))

    def test_no_job_spends_statistical_budget_or_opens_the_reserved_days(self):
        self.station.plan(1e9, self.rules)
        for name in self.jobs():
            self.assertNotIn("campaign.py", " ".join(self.station.command(name, self.rules)))

    def test_paused_it_starts_nothing_and_it_stops_when_asked(self):
        self.station.paused.touch()
        p = subprocess.Popen([sys.executable, str(PATH), "run", "--data", str(self.station.data)])
        try:
            time.sleep(1.5)
            self.assertIsNone(p.poll())
            second = subprocess.run([sys.executable, str(PATH), "run", "--data", str(self.station.data)], capture_output=True, text=True)
            self.assertIn("already running", second.stderr)
            p.send_signal(signal.SIGTERM)
            self.assertEqual(p.wait(15), 0)
        finally:
            p.kill()
        self.assertEqual(self.jobs(), {})

    def agent(self, when, agent="claude", most=2):
        """One call of an agent at that moment, with a program that answers nothing of use."""
        registry = self.station.registry()
        with mock.patch.object(s.agents, "now", lambda: s.utc(when)), mock.patch.dict(s.agents.DAILY_CALLS, {agent: most}), \
                mock.patch.object(s.agents, "ask", side_effect=ValueError("no answer")):
            return s.agents.call(registry, agent, "IDEA", "x", {}, lambda v: None, assigned="rsi")

    def test_the_calls_of_a_day_start_again_at_midnight_utc(self):
        noon = 20_000 * s.DAY + s.DAY // 2
        for _ in range(2):
            self.agent(noon)
        with self.assertRaises(s.agents.Refused):
            self.agent(noon + 11 * s.HOUR)
        self.agent(noon + 12 * s.HOUR)

    def test_without_calls_left_an_agent_waits_for_the_next_day_and_the_local_one_goes_on(self):
        now, done = 20_000 * s.DAY + 700, []
        for hour in range(24):
            self.station.plan(now + hour * s.HOUR, self.rules)
            while job := self.station.queue.next(now + hour * s.HOUR):
                done.append(job["name"])
                refused = job["name"].endswith(("claude", "codex"))
                self.station.queue.start(job, now)
                self.station.queue.end(job, int(refused), "refused: claude reached its 6 calls of today" if refused else "", now + hour * s.HOUR, self.rules)
        self.assertEqual({n: done.count(n) for n in set(done)}, {"arena": 1, "report": 1, "propose local": 6, "propose claude": 1, "propose codex": 1, "review claude": 1, "review codex": 1})
        self.station.plan(now + s.DAY, self.rules)
        self.assertEqual(sum(status == "WAITING" for status, _ in self.jobs().values()), 7)

    def test_the_local_model_leaves_the_card_when_somebody_needs_it(self):
        with mock.patch.object(s, "somebody_needs_it", lambda most: True), mock.patch.object(s.subprocess, "Popen", side_effect=AssertionError):
            self.assertEqual(s.local(self.station.data), s.LATER)

    def test_a_program_that_loads_the_card_twice_in_a_row_counts_and_a_moment_does_not(self):
        for looks, needed in (([90, 90], True), ([90, 3], False), ([10], False)):
            with mock.patch.object(s, "playing", lambda: False), mock.patch.object(s, "foreign_load", side_effect=looks), mock.patch.object(s.time, "sleep", return_value=None):
                self.assertEqual(bool(s.somebody_needs_it(40)), needed)

    def test_a_game_of_steam_is_seen_by_its_command(self):
        self.assertFalse(s.playing())
        p = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)", "SteamLaunch", "AppId=1"])
        try:
            time.sleep(0.3)
            self.assertTrue(s.playing())
        finally:
            p.kill()
            p.wait()


if __name__ == "__main__":
    unittest.main()
