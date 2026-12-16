import hashlib, importlib.util, io, json, pathlib, tempfile, unittest, zipfile
from unittest import mock

PATH = pathlib.Path(__file__).parent.parent / "binance_history.py"
spec = importlib.util.spec_from_file_location("binance_history", PATH)
bh = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bh)
DAY, T0 = bh.DAY, 1_672_531_200  # 2023-01-01


def candle(day, price=100.0, volume=5e6, close=None):
    close = close or price
    return (T0 + day * DAY, str(price), str(max(price, close)), str(min(price, close)), str(close), str(volume))


class HistoryTest(unittest.TestCase):
    def folder(self, months):
        """A data folder as `fetch` leaves it: {symbol: {file: rows}}."""
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        data, index = pathlib.Path(tmp.name), {}
        for symbol, files in months.items():
            (data / "raw" / symbol).mkdir(parents=True)
            index[symbol] = {"files": {}, "monthsWithoutTrading": [], "monthsNotArchived": []}
            for name, rows in files.items():
                buffer = io.BytesIO()
                with zipfile.ZipFile(buffer, "w") as z:
                    z.writestr("x.csv", "".join(f"{c[0] * 1000},{c[1]},{c[2]},{c[3]},{c[4]},1,0,{c[5]},1,1,1,0\n" for c in rows))
                (data / "raw" / symbol / name).write_bytes(buffer.getvalue())
                index[symbol]["files"][name] = hashlib.sha256(buffer.getvalue()).hexdigest()
        (data / "index.json").write_text(json.dumps(index))
        return data

    def test_a_redenomination_and_a_reused_ticker_split_and_a_crash_does_not(self):
        redenominated = [candle(0), candle(1), candle(5, 0.1)]
        self.assertEqual(len(bh.segments(redenominated)), 2)
        self.assertEqual(len(bh.segments([candle(0), candle(20)])), 2)
        crash = [candle(0, 100, close=1), candle(1, 1, close=0.001), candle(2, 0.001)]
        self.assertEqual(len(bh.segments(crash)), 1)

    def test_the_universe_needs_every_day_trades_and_volume_and_never_looks_ahead(self):
        days = range(0, 250)
        panel = {"GOOD": [candle(d) for d in days], "HOLE": [candle(d) for d in days if d != 150], "DEAD": [candle(d, volume=0) for d in days],
                 "SMALL": [candle(d, volume=1000) for d in days], "LATER": [candle(d, volume=1 if d < 212 else 1e12) for d in days]}
        rows = bh.universe(panel)
        first = min(r[0] for r in rows)  # 2023-08-01 is day 212
        self.assertEqual(first, T0 + 212 * DAY)
        self.assertEqual([r[2] for r in rows if r[0] == first], ["GOOD"])

    def test_months_missing_in_the_middle_are_found(self):
        self.assertEqual(bh.months_between(["XUSDT-1d-2021-11.zip", "XUSDT-1d-2022-02.zip"]), ["2021-12", "2022-01"])

    def test_what_is_not_a_crypto_market_is_left_out(self):
        self.assertEqual([s for s in ("BTCUSDT", "USDCUSDT", "BTCUPUSDT", "ETHBEARUSDT", "JUPUSDT", "EURUSDT", "BTCBUSD", "币安人生USDT") if bh.is_asset(s)],
                         ["BTCUSDT", "JUPUSDT", "币安人生USDT"])

    def test_both_time_units_of_the_archive(self):
        for t in (T0 * 1000, T0 * 1_000_000):
            buffer = io.BytesIO()
            with zipfile.ZipFile(buffer, "w") as z:
                z.writestr("x.csv", f"open_time,open,high,low,close,volume,close_time,quote_volume\n{t},1,1,1,1,1,0,7,1,1,1,0\n")
            self.assertEqual(list(bh.parse(buffer.getvalue())), [(T0, "1", "1", "1", "1", "7")])

    def test_the_same_input_gives_the_same_bytes_and_a_changed_file_stops(self):
        data = self.folder({"AAAUSDT": {"AAAUSDT-1d-2023-01.zip": [candle(0), candle(1)]}})
        bh.build(data)
        first = (data / "panel-1d.csv.gz").read_bytes(), (data / "manifest.json").read_bytes()
        bh.build(data)
        self.assertEqual(first, ((data / "panel-1d.csv.gz").read_bytes(), (data / "manifest.json").read_bytes()))
        (data / "raw/AAAUSDT/AAAUSDT-1d-2023-01.zip").write_bytes(b"other")
        with self.assertRaises(SystemExit):
            bh.build(data)

    def test_two_candles_for_one_day_stop_the_build(self):
        with self.assertRaises(SystemExit):
            bh.build(self.folder({"AAAUSDT": {"AAAUSDT-1d-2023-01.zip": [candle(0, 100), candle(0, 101)]}}))

    def test_days_without_trades_do_not_join_two_coins(self):
        idle = [candle(d, volume=0) for d in range(2, 21)]
        data = self.folder({"AAAUSDT": {"AAAUSDT-1d-2023-01.zip": [candle(0), candle(1), *idle, candle(21)]}})
        bh.build(data)
        self.assertEqual(sorted(bh.load(data)), ["AAA", "AAA#2"])

    def test_numbers_that_are_not_numbers_are_rejected(self):
        self.assertTrue(bh.sane(candle(0)))
        for i in range(1, 6):
            for bad in ("nan", "inf"):
                self.assertFalse(bh.sane(tuple(bad if j == i else x for j, x in enumerate(candle(0)))))

    def test_an_archive_with_another_month_or_nothing_stops_the_build(self):
        for rows in ([candle(0)], []):
            with self.assertRaises(SystemExit):
                bh.build(self.folder({"AAAUSDT": {"AAAUSDT-1d-2023-02.zip": rows}}))

    def test_a_month_the_api_has_and_the_archive_does_not_is_found(self):
        page = [[(T0 + d * DAY) * 1000, 0, 0, 0, 0, 0, 0, "5"] for d in (0, 40, 70)]
        with mock.patch.object(bh, "get", return_value=json.dumps(page)):
            self.assertEqual(bh.unarchived("AAAUSDT", ["AAAUSDT-1d-2023-01.zip", "AAAUSDT-1d-2023-02.zip"], "2023-03"), ["2023-03"])

    def test_a_market_with_months_missing_cannot_reach_the_universe(self):
        data = self.folder({"AAAUSDT": {"AAAUSDT-1d-2023-01.zip": [candle(0)]}})
        index = json.loads((data / "index.json").read_text())
        index["AAAUSDT"]["monthsNotArchived"] = ["2023-02"]
        (data / "index.json").write_text(json.dumps(index))
        bh.build(data)  # outside the universe it is only written down
        self.assertEqual(json.loads((data / "manifest.json").read_text())["monthsNotArchived"], {"AAAUSDT": ["2023-02"]})
        with mock.patch.object(bh, "universe", return_value=[(T0, 1, "AAA")]), self.assertRaises(SystemExit):
            bh.build(data)

    def test_a_panel_that_is_not_the_one_of_the_manifest_is_refused(self):
        data = self.folder({"AAAUSDT": {"AAAUSDT-1d-2023-01.zip": [candle(0)]}})
        bh.build(data)
        (data / "panel-1d.csv.gz").write_bytes(bh.gzip.compress(b"AAA,1,1,1,1,1,1\n"))
        with self.assertRaises(SystemExit):
            bh.load(data)

    def test_the_holdout_never_reaches_the_research_panel(self):
        data = self.folder({"AAAUSDT": {"AAAUSDT-1d-2023-01.zip": [candle(0), candle(30)], "AAAUSDT-1d-2023-02.zip": [candle(31), candle(32)]}})
        with mock.patch.object(bh, "HOLDOUT_FROM", "2023-02"):
            bh.build(data)
        self.assertLess(max(t for c in bh.load(data).values() for t in c), bh.start_of("2023-02"))
        self.assertEqual(bh.gzip.decompress((data / "holdout/holdout-1d.csv.gz").read_bytes()).count(b"\n"), 2)

    def test_a_first_coin_keeps_its_name_when_the_ticker_is_reused(self):
        data = self.folder({"LUNAUSDT": {"LUNAUSDT-1d-2023-01.zip": [candle(0), candle(1), candle(20, 5)]}})
        bh.build(data)
        self.assertEqual(sorted(bh.load(data)), ["LUNA", "LUNA#2"])


if __name__ == "__main__":
    unittest.main()
