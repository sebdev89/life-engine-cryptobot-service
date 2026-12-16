import importlib.util, pathlib, tempfile, time, unittest
from unittest import mock

spec = importlib.util.spec_from_file_location("scanner", pathlib.Path(__file__).parent.parent / "scanner.py")
s = importlib.util.module_from_spec(spec)
spec.loader.exec_module(s)


class ScannerTest(unittest.TestCase):
    def store(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path = pathlib.Path(folder.name) / "scan.db"
        store = s.Store(self.path)
        self.addCleanup(store.db.close)
        return store

    def test_a_size_walks_the_book_and_a_short_book_gives_no_answer(self):
        asks = [(100, 1), (110, 10)]
        self.assertAlmostEqual(s.buy(asks, 210, 0), 2)
        self.assertAlmostEqual(s.buy(asks, 210, 1), 1.98)
        self.assertIsNone(s.buy(asks, 5000, 0))
        self.assertAlmostEqual(s.sell([(100, 1), (90, 1)], 2, 0), 190)
        self.assertIsNone(s.sell([(100, 1)], 2, 0))

    def test_crossing_pays_both_fees(self):
        book = lambda bid, ask: {"bids": [(bid, 100)], "asks": [(ask, 100)]}
        books, fees = {"a": book(99, 100), "b": book(101, 102)}, {"a": {"taker": 0.1}, "b": {"taker": 0.2}}
        net, gross = s.cross(books, fees, [50])["a", "b", 50]
        self.assertAlmostEqual(gross, 100)
        self.assertAlmostEqual(net, 1e4 * (1.01 * 0.999 * 0.998 - 1))
        self.assertLess(s.cross(books, fees, [50])["b", "a", 50][0], 0)

    def test_the_top_and_the_walk_of_a_triangle_agree_both_ways(self):
        best = {"BTCUSDT": (100, 9, 101, 9), "XUSDT": (10, 99, 10.1, 99), "XBTC": (0.11, 99, 0.111, 99)}
        books = {k: {"bids": [(v[0], v[1])], "asks": [(v[2], v[3])]} for k, v in best.items()}
        routes = s.triangles(best, 0.1)
        self.assertEqual(set(routes), {"USDT>X>BTC>USDT", "USDT>BTC>X>USDT"})
        for route, (net, _) in routes.items():
            self.assertAlmostEqual(net, s.walk_triangle(route, books, 0.1, 50))
        self.assertGreater(routes["USDT>X>BTC>USDT"][0], 0)

    def test_carry_pays_to_enter_and_to_leave(self):
        self.assertAlmostEqual(s.carry(0.0001, 8, 0.1, 0.05), 90 - 30)

    def test_an_opportunity_lasts_from_the_first_look_to_the_last_that_saw_it(self):
        store = self.store()
        for now, net in ((100, 5), (115, 8), (130, -1), (145, 3)):
            with mock.patch.object(s.time, "time", lambda now=now: now):
                store.follow("cross", "r", 50, net, confirmed=2 if net == 8 else None)
        rows = store.db.execute("SELECT started, seen, ended, looks, best, confirmed, bestConfirmed FROM opportunity").fetchall()
        self.assertEqual(rows, [(100, 115, 115, 2, 8, 1, 2), (145, 145, None, 1, 3, 0, None)])
        self.assertEqual(s.report(store.db, time.time() / 3600)["opportunities"][0]["confirmedUsd"], 0.01)
        store.db.commit()
        with self.assertRaises(OSError):
            s.Store(self.path)  # only one scanner writes
        store.lock.close()
        again = s.Store(self.path)  # the program died and came back
        self.addCleanup(again.db.close)
        self.assertEqual(again.db.execute("SELECT count(*) FROM opportunity WHERE ended IS NULL").fetchone(), (0,))

    def test_an_exchange_that_stops_answering_ends_the_opportunity(self):
        scanner = s.Scanner(self.store(), None)
        now = time.time()
        book = lambda bid, ask: {"bids": [(bid, 1e6)], "asks": [(ask, 1e6)], "started": now, "ended": now}
        for books in ({"binance": book(99, 100), "okx": book(105, 106)}, {"binance": book(99, 100)}):
            with mock.patch.object(scanner, "read", lambda *_: books):
                scanner.look_across("BTC")
        self.assertEqual(scanner.store.db.execute("SELECT count(*), sum(confirmed), sum(ended IS NULL) FROM opportunity").fetchone(), (3, 3, 0))

    def test_only_a_pair_that_is_not_listed_is_given_up(self):
        scanner = s.Scanner(self.store(), None)
        scanner.pool = mock.Mock(submit=lambda f, *a: mock.Mock(result=lambda: f(*a)))
        answers = {"okx": KeyError("result"), "kraken": s.NoMarket("x")}

        def book(exchange, coin):
            raise answers[exchange]

        with mock.patch.object(scanner, "book", book):
            scanner.read("LINK", ["okx", "kraken"])
        self.assertEqual(scanner.absent, {("kraken", "LINK")})

    def test_it_only_reads(self):
        text = (pathlib.Path(s.__file__)).read_text()
        self.assertNotIn('"POST"', text)
        self.assertNotIn("api_key", text.lower())

    def test_funding_seen_many_times_is_one_opportunity_for_each_coin(self):
        store = self.store()
        with mock.patch.object(s.time, "time") as clock:
            for hour in range(30):
                for look in range(6):
                    clock.return_value = 3600 * (1000 + hour) + look * 600
                    store.sample("carry", "BTC binance", 0, 70.0)
                    store.sample("carry", "BTC okx", 0, 20.0)
                    store.sample("carry", "ETH binance", 0, -5.0)
        (line,) = s.payers(store.db, 0, {"BTC": 1.0})
        self.assertEqual((line["coin"], line["route"], line["hours"], line["routes"], line["open"]), ("BTC", "BTC binance", 30, 2, True))
        # 0.70 % a month over twice the money, less 1 % a year of liquidations
        self.assertAlmostEqual(line["yearly"], 0.70 * 365 / 30 / 2 - 1.0)
        # one month at 1 % gross: 30 hours of it, less 0.30 % of costs, over twice the money
        self.assertAlmostEqual(line["real"], (1.0 * 30 / 720 - 0.30) / 2)
        self.assertEqual(s.coverage(store.db)["measured"], 30)

    def test_a_rate_that_stops_paying_for_hours_starts_another_episode(self):
        store, hours = self.store(), []
        with mock.patch.object(s.time, "time") as clock:
            for hour, net in enumerate([5, 5, -1, -1, 5, -1, -1, -1, 5]):
                clock.return_value = 3600 * (1000 + hour)
                store.sample("carry", "BTC binance", 0, net)
                hours.append(s.payers(store.db, 0)[0]["hours"])
        self.assertEqual(hours, [1, 2, 2, 2, 3, 3, 3, 3, 1])


if __name__ == "__main__":
    unittest.main()
