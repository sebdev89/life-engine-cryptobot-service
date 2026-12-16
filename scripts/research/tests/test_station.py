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


if __name__ == "__main__":
    unittest.main()
