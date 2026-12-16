#!/usr/bin/env python3
"""Looks for prices that do not agree with each other, net of every cost it can know (CRYPTO-26). Read-only.

  scanner.py run    --db FILE [--seconds N]   until it is stopped
  scanner.py report --db FILE [--hours 24]

Public market data, no account, no key and no code that can send an order. What it calls an opportunity is theoretical: somebody
with money already waiting on both sides, who arrives before the rest.

  cross     buy on one exchange and sell on another, both books walked for the whole size
  triangle  USDT -> coin -> bridge -> USDT inside Binance, both ways
  carry     hold the coin and short its perpetual future for 30 days at today's funding, entering and leaving once
  basis     hold the coin and short a dated future until it expires, per year
  making    quoted spread minus two maker fees. A ceiling: it ignores being filled just before the price moves against you
"""
import argparse, calendar, concurrent.futures, fcntl, gzip, http.client, json, pathlib, signal, sqlite3, sys, threading, time

CONFIG = json.loads((pathlib.Path(__file__).parent / "scanner.json").read_text())
BRIDGES = ("BTC", "ETH", "BNB")
CARRY_DAYS = 30


class NoMarket(Exception):
    """The exchange does not list that pair. Any other odd answer may be gone in a minute."""


class Feed:
    """One connection kept open: a new one each time would be most of the latency."""

    def __init__(self, host):
        self.host, self.connection, self.rest_until, self.failures = host, None, 0, 0

    def get(self, path):
        for attempt in (0, 1):
            if time.time() < self.rest_until:
                raise OSError(f"{self.host} is resting")
            try:
                self.connection = self.connection or http.client.HTTPSConnection(self.host, timeout=8)
                started = time.time()
                self.connection.request("GET", path, headers={"User-Agent": "read-only-research", "Accept-Encoding": "gzip"})
                r = self.connection.getresponse()
                body = r.read()
                if r.status in (403, 418, 429):
                    self.rest_until = time.time() + max(120, int(r.getheader("Retry-After") or 0))
                if r.status == 404:
                    raise NoMarket(path)
                if r.status != 200:
                    raise OSError(f"{self.host} {r.status}")
                self.failures = 0
                return json.loads(gzip.decompress(body) if r.getheader("Content-Encoding") == "gzip" else body), started, time.time()
            except (OSError, http.client.HTTPException, ValueError):
                self.connection = None
                if attempt:
                    self.failures += 1
                    if self.failures >= 5:
                        self.rest_until = time.time() + 300
                    raise


KRAKEN = {"BTC": "XBT", "DOGE": "XDG"}
BOOKS = {
    "binance": ("data-api.binance.vision", lambda c: f"/api/v3/depth?symbol={c}USDT&limit=50", lambda x: x),
    "okx": ("www.okx.com", lambda c: f"/api/v5/market/books?instId={c}-USDT&sz=50", lambda x: x["data"][0]),
    "bybit": ("api.bybit.com", lambda c: f"/v5/market/orderbook?category=spot&symbol={c}USDT&limit=50",
              lambda x: {"bids": x["result"]["b"], "asks": x["result"]["a"]}),
    "kraken": ("api.kraken.com", lambda c: f"/0/public/Depth?pair={KRAKEN.get(c, c)}USDT&count=50", lambda x: next(iter(x["result"].values()))),
    "bitstamp": ("www.bitstamp.net", lambda c: f"/api/v2/order_book/{c.lower()}usdt/", lambda x: x),
    "coinbase": ("api.exchange.coinbase.com", lambda c: f"/products/{c}-USDT/book?level=1", lambda x: x)}


def buy(asks, money, fee):
    """Coins that `money` buys going up the book, or None when the part that was read ends first."""
    coins = 0.0
    for price, size in asks:
        take = min(money, price * size)
        coins += take / price
        money -= take
        if money <= 1e-9:
            return coins * (1 - fee / 100)
    return None


def sell(bids, coins, fee):
    money = 0.0
    for price, size in bids:
        take = min(coins, size)
        money += take * price
        coins -= take
        if coins <= 1e-12:
            return money * (1 - fee / 100)
    return None


def cross(books, fees, sizes):
    """{(buy on, sell on, size): (net bps, gross bps)} for every pair of books of one coin."""
    out = {}
    for a, x in books.items():
        for b, y in books.items():
            for size in sizes if a != b else ():
                coins = buy(x["asks"], size, fees[a]["taker"])
                back = sell(y["bids"], coins, fees[b]["taker"]) if coins else None
                if back is not None:
                    out[a, b, size] = 1e4 * (back / size - 1), 1e4 * (y["bids"][0][0] / x["asks"][0][0] - 1)
    return out


def triangles(best, fee):
    """{route: (net bps, USD at the top of the three books)}. `best` is symbol -> (bid, its size, ask, its size)."""
    keep, out = (1 - fee / 100) ** 3, {}
    for symbol, (bid, bid_size, ask, ask_size) in best.items():
        for bridge in BRIDGES:
            coin = symbol[:-len(bridge)]
            if not symbol.endswith(bridge) or coin + "USDT" not in best or bridge + "USDT" not in best:
                continue
            c, b = best[coin + "USDT"], best[bridge + "USDT"]
            if min(bid, ask, c[0], c[2], b[0], b[2]) > 0:
                out[f"USDT>{coin}>{bridge}>USDT"] = 1e4 * (bid / c[2] * b[0] * keep - 1), min(c[2] * c[3], bid_size * c[2], b[0] * b[1])
                out[f"USDT>{bridge}>{coin}>USDT"] = 1e4 * (c[0] / ask / b[2] * keep - 1), min(b[2] * b[3], ask_size * c[0], c[0] * c[1])
    return out


def walk_triangle(route, books, fee, money):
    _, first, second, _ = route.split(">")
    have = buy(books[first + "USDT"]["asks"], money, fee)
    if have is not None:
        have = sell(books[first + second]["bids"], have, fee) if first + second in books else buy(books[second + first]["asks"], have, fee)
    back = None if have is None else sell(books[second + "USDT"]["bids"], have, fee)
    return None if back is None else 1e4 * (back / money - 1)


def carry(rate, hours, *round_trip_fees):
    """Net bps of the position if today's rate lasted 30 days. Each fee is paid to enter and to leave."""
    return 1e4 * rate * 24 / hours * CARRY_DAYS - 200 * sum(round_trip_fees)


class Store:
    def __init__(self, path):
        self.lock = open(f"{path}.lock", "w")  # two scanners would close each other's opportunities
        fcntl.flock(self.lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        self.db = sqlite3.connect(path, timeout=30)
        self.db.executescript("""
            PRAGMA journal_mode=WAL;
            CREATE TABLE IF NOT EXISTS hourly(hour INTEGER, kind TEXT, route TEXT, size REAL, n INTEGER, total REAL, best REAL, positive INTEGER, gross REAL,
              PRIMARY KEY(hour, kind, route, size));
            CREATE TABLE IF NOT EXISTS opportunity(id INTEGER PRIMARY KEY, kind TEXT, route TEXT, size REAL, started REAL, seen REAL, ended REAL,
              looks INTEGER, first REAL, best REAL, available REAL, latencyMs REAL, skewMs REAL, confirmed INTEGER, bestConfirmed REAL);
            CREATE TABLE IF NOT EXISTS health(hour INTEGER, source TEXT, ok INTEGER, failed INTEGER, latencyMs REAL, PRIMARY KEY(hour, source));""")
        # open when the program died: nobody saw its end, so it lasted until the last look
        self.db.execute("UPDATE opportunity SET ended = seen WHERE ended IS NULL")
        self.db.commit()

    def sample(self, kind, route, size, net, gross=None):
        self.db.execute("""INSERT INTO hourly VALUES(?,?,?,?,1,?,?,?,?) ON CONFLICT DO UPDATE SET n=n+1, total=total+excluded.total,
            best=max(best,excluded.best), positive=positive+excluded.positive, gross=max(gross,excluded.gross)""",
                        (int(time.time() // 3600), kind, route, size, net, net, int(net > 0), gross))

    def health(self, source, ok, latency=0):
        self.db.execute("""INSERT INTO health VALUES(?,?,?,?,?) ON CONFLICT DO UPDATE SET ok=ok+excluded.ok, failed=failed+excluded.failed,
            latencyMs=latencyMs+excluded.latencyMs""", (int(time.time() // 3600), source, int(ok), int(not ok), latency))

    def follow(self, kind, route, size, net, available=None, latency=None, skew=None, confirmed=None):
        """Opens, stretches or closes the opportunity of this route. It lasted from the first look to the last one that saw it.
        `confirmed` is the net that a second look gave; what counts is the worse of the two."""
        sure = min(net, confirmed) if net is not None and confirmed is not None and min(net, confirmed) > 0 else None
        now = time.time()
        row = self.db.execute("SELECT id FROM opportunity WHERE kind=? AND route=? AND size=? AND ended IS NULL", (kind, route, size)).fetchone()
        if row and net is not None and net > 0:
            self.db.execute("UPDATE opportunity SET seen=?, looks=looks+1, best=max(best,?), confirmed=max(confirmed,?), bestConfirmed=max(coalesce(bestConfirmed,?),?) WHERE id=?",
                            (now, net, int(sure is not None), sure, sure or 0, row[0]))
        elif row:
            self.db.execute("UPDATE opportunity SET ended=seen WHERE id=?", row)
        elif net is not None and net > 0:
            self.db.execute("""INSERT INTO opportunity(kind,route,size,started,seen,looks,first,best,available,latencyMs,skewMs,confirmed,bestConfirmed)
                VALUES(?,?,?,?,?,1,?,?,?,?,?,?,?)""", (kind, route, size, now, now, net, net, available, latency, skew, int(sure is not None), sure))


class Scanner:
    def __init__(self, store, pool):
        self.store, self.pool, self.stop, self.absent = store, pool, threading.Event(), set()
        self.feeds = {name: Feed(host) for name, (host, _, _) in BOOKS.items()}
        self.futures = {"binance": Feed("fapi.binance.com"), "okx": Feed("www.okx.com"), "bybit": Feed("api.bybit.com")}

    def book(self, exchange, coin):
        _, path, unpack = BOOKS[exchange]
        data, started, ended = self.feeds[exchange].get(path(coin))
        x = unpack(data)
        book = {side: [(float(r[0]), float(r[1])) for r in x[side]] for side in ("bids", "asks")}
        if not book["bids"] or not book["asks"]:
            raise OSError("empty book")
        return {**book, "started": started, "ended": ended}

    def read(self, coin, exchanges):
        books = {}
        for e, f in [(e, self.pool.submit(self.book, e, coin)) for e in exchanges if (e, coin) not in self.absent]:
            try:
                books[e] = f.result()
                self.store.health(e, True, 1000 * (books[e]["ended"] - books[e]["started"]))
            except NoMarket:
                self.absent.add((e, coin))  # this exchange does not have that market
            except Exception:  # noqa: BLE001  one exchange that does not answer must not stop the others
                self.store.health(e, False)
        return books

    def close_unseen(self, kind, start, seen):
        """An exchange that stopped answering is not an opportunity that went on."""
        for route, size in self.store.db.execute("SELECT route, size FROM opportunity WHERE kind=? AND ended IS NULL", (kind,)).fetchall():
            if route.startswith(start) and (route, size) not in seen:
                self.store.follow(kind, route, size, None)

    @staticmethod
    def skew(*books):
        return 1000 * (max(b["ended"] for b in books) - min(b["started"] for b in books))

    def look_across(self, coin):
        fees, sizes = CONFIG["spot"], CONFIG["sizesUsd"]
        books = self.read(coin, BOOKS)
        for e, b in books.items():
            spread = 1e4 * (b["asks"][0][0] / b["bids"][0][0] - 1)
            self.store.sample("making", f"{coin} {e}", 0, spread - 200 * fees[e]["maker"], spread)
        found, again, second, seen = cross(books, fees, sizes), {}, {}, set()
        winners = {e for (a, b, _), (net, _) in found.items() if net > 0 for e in (a, b)}
        if winners:  # a second look at once: two books read at different moments invent differences
            second = self.read(coin, winners)
            again = cross(second, fees, sizes)
        for (a, b, size), (net, gross) in found.items():
            x, y, route = books[a], books[b], f"{coin} {a}>{b}"
            skew = self.skew(x, y)
            if skew <= CONFIG["maxSkewMs"]:
                sure = (a, b, size) in again and self.skew(second[a], second[b]) <= CONFIG["maxSkewMs"]
                seen.add((route, size))
                self.store.sample("cross", route, size, net, gross)
                self.store.follow("cross", route, size, net, min(sum(p * q for p, q in x["asks"]), sum(p * q for p, q in y["bids"])),
                                  1000 * max(x["ended"] - x["started"], y["ended"] - y["started"]), skew, again[a, b, size][0] if sure else None)
        self.close_unseen("cross", coin + " ", seen)

    def look_around(self):
        feed, fee, found = self.feeds["binance"], CONFIG["spot"]["binance"]["taker"], set()
        data, started, _ = feed.get("/api/v3/ticker/bookTicker")
        best = {x["symbol"]: tuple(float(x[k]) for k in ("bidPrice", "bidQty", "askPrice", "askQty")) for x in data}
        routes = triangles(best, fee)
        for bridge in BRIDGES:  # hundreds of routes every half minute: only the best through each bridge is kept, and whatever wins
            through = [net for r, (net, _) in routes.items() if f">{bridge}>" in r]
            if through:
                self.store.sample("triangle", f"best through {bridge}", 0, max(through))
        for route, (net, usd) in sorted(((r, x) for r, x in routes.items() if x[0] > 0), key=lambda kv: -kv[1][0])[:5]:
            _, first, second, _ = route.split(">")
            books = {}
            for s in (first + "USDT", second + "USDT", first + second if first + second in best else second + first):
                x, begun, done = feed.get(f"/api/v3/depth?symbol={s}&limit=50")
                books[s] = {**{side: [(float(r[0]), float(r[1])) for r in x[side]] for side in ("bids", "asks")}, "started": begun, "ended": done}
            skew = self.skew(*books.values())
            if skew > CONFIG["maxSkewMs"]:
                continue
            for size in CONFIG["sizesUsd"]:
                real = walk_triangle(route, books, fee, size)
                if real is not None:
                    self.store.sample("triangle", route, size, real, net)
                    self.store.follow("triangle", route, size, real, usd, 1000 * (time.time() - started), skew, real)
                    found.add((route, size))
        self.close_unseen("triangle", "", found)

    def rates(self):
        """{(exchange, coin): (funding rate, hours it covers)}, and the dated futures on the way."""
        rates, coins, taker = {}, CONFIG["coins"], CONFIG["spot"]["binance"]["taker"]

        def binance(feed):
            hours = {x["symbol"]: x["fundingIntervalHours"] for x in feed.get("/fapi/v1/fundingInfo")[0]}  # they change it
            for x in feed.get("/fapi/v1/premiumIndex")[0]:
                coin, _, expiry = x["symbol"].partition("USDT")
                if coin in coins and not expiry:
                    rates["binance", coin] = float(x["lastFundingRate"]), hours.get(x["symbol"], 8)
                elif coin in coins and expiry.startswith("_"):
                    days = (calendar.timegm(time.strptime("20" + expiry[1:] + "08", "%Y%m%d%H")) - time.time()) / 86_400
                    gross = 1e4 * (float(x["markPrice"]) / float(x["indexPrice"]) - 1)
                    if days > 2:  # the future settles by itself: one fee for it and two for the coin
                        net = gross - 100 * (2 * taker + CONFIG["perpetual"]["binance"]["taker"])
                        self.store.sample("basis", f"{coin} until {expiry[1:]}", 0, net * 365 / days, gross * 365 / days)

        def okx(feed):
            for coin in coins:
                x = feed.get(f"/api/v5/public/funding-rate?instId={coin}-USDT-SWAP")[0]["data"][0]
                rates["okx", coin] = float(x["fundingRate"]), (int(x["nextFundingTime"]) - int(x["fundingTime"])) / 3.6e6 or 8

        def bybit(feed):
            for x in feed.get("/v5/market/tickers?category=linear")[0]["result"]["list"]:
                if x["symbol"].endswith("USDT") and x["symbol"][:-4] in coins and x["fundingRate"]:
                    rates["bybit", x["symbol"][:-4]] = float(x["fundingRate"]), float(x.get("fundingIntervalHour") or 8)

        for name, source in (("binance", binance), ("okx", okx), ("bybit", bybit)):
            try:
                source(self.futures[name])
                self.store.health(name + " futures", True)
            except Exception:  # noqa: BLE001
                self.store.health(name + " futures", False)
        return rates

    def look_at_futures(self):
        spot, perpetual, rates = CONFIG["spot"], CONFIG["perpetual"], self.rates()
        for (e, coin), (rate, hours) in rates.items():
            self.store.sample("carry", f"{coin} {e}", 0, carry(rate, hours, spot[e]["taker"], perpetual[e]["taker"]), 1e4 * rate * 24 / hours * 365)
            for (other, same), (low, low_hours) in rates.items():  # short where they pay more and long where they charge less, no coin involved
                if same == coin and rate / hours > low / low_hours:
                    self.store.sample("carry", f"{coin} short {e}, long {other}", 0,
                                      carry(rate / hours - low / low_hours, 1, perpetual[e]["taker"], perpetual[other]["taker"]))

    def run(self, seconds=None):
        looks = {"futures": (CONFIG["fundingEverySeconds"], self.look_at_futures), "triangle": (CONFIG["triangleEverySeconds"], self.look_around),
                 **{f"cross {c}": (CONFIG["everySeconds"], lambda c=c: self.look_across(c)) for c in CONFIG["coins"]}}
        due, end = dict.fromkeys(looks, 0.0), time.time() + (seconds or 1e12)
        while not self.stop.is_set() and time.time() < end:
            for name, (every, look) in looks.items():
                if time.time() >= due[name] and not self.stop.is_set():
                    due[name] = time.time() + every
                    try:
                        look()
                    except Exception as e:  # noqa: BLE001
                        self.store.health(name, False)
                        print(name, str(e)[:200], file=sys.stderr, flush=True)
                    self.store.db.commit()
            self.stop.wait(max(0.2, min(due.values()) - time.time()))


def payers(db, since, liquidation=None):
    """Funding as a position somebody could have held, one line per coin. The rate barely moves between two looks, so a look is not an
    opportunity: an episode is a run of hours in which a month at that rate pays its costs (a gap of up to two hours does not end it).
    Percentages are of all the money tied up: the coin, or the other future, plus a collateral as large as the position.

      yearly  if the rate stayed like that: 30 days kept at a time, each paying its way in and out, less what liquidations cost in the past
      real    what it would have collected in those hours, less one way in and out. It is negative until the costs are paid back
    `liquidation` is {coin: percent a year}; a coin that is not there has no estimate and says so."""
    liquidation, best = liquidation or {}, {}
    spot, perpetual = CONFIG["spot"], CONFIG["perpetual"]
    routes = {}
    for hour, route, n, total in db.execute("SELECT hour, route, n, total FROM hourly WHERE kind='carry' AND hour>=? ORDER BY hour", (int(since // 3600),)):
        routes.setdefault(route, []).append((hour, total / n))
    for route, hours in routes.items():
        coin, *rest = route.replace(",", "").split()
        cost = 200 * (spot[rest[0]]["taker"] + perpetual[rest[0]]["taker"] if len(rest) == 1 else perpetual[rest[1]]["taker"] + perpetual[rest[3]]["taker"])
        episodes = []
        for hour, net in hours:
            if net > 0 and episodes and hour - episodes[-1][-1][0] <= 3:
                episodes[-1].append((hour, net))
            elif net > 0:
                episodes.append([(hour, net)])
        for e in episodes:
            average = sum(net for _, net in e) / len(e)
            line = {"coin": coin, "route": route, "hours": len(e), "open": e[-1][0] >= hours[-1][0], "yearly": average * 365 / CARRY_DAYS / 2 / 100 - liquidation.get(coin, 0),
                    "real": (sum(net + cost for _, net in e) / (24 * CARRY_DAYS) - cost) / 2 / 100, "liquidationKnown": coin in liquidation}
            best.setdefault(coin, []).append(line)
    # several exchanges paying for the same coin at the same time are one thing seen several times
    return [{**max(lines, key=lambda x: (x["open"], x["yearly"])), "routes": len({x["route"] for x in lines})} for _, lines in sorted(best.items())]


def coverage(db):
    """Hours with prices since the first one, and how many there should be."""
    first, n, last = db.execute("SELECT min(hour), count(DISTINCT hour), max(hour) FROM hourly").fetchone()
    return {"measured": n, "elapsed": last - first + 1 if n else 0, "first": first and first * 3600}


def report(db, hours):
    since = time.time() - hours * 3600
    rows = lambda names, sql, *values: [dict(zip(names, r)) for r in db.execute(sql, values)]
    hour = int(since // 3600)
    return {
        "hours": hours,
        "kinds": rows(("kind", "looks", "positive", "averageNetBps", "bestNetBps", "bestRoute"), """SELECT kind, sum(n), sum(positive), round(sum(total)/sum(n),1),
            round(max(best),1), (SELECT route FROM hourly h WHERE h.kind=o.kind AND h.hour>=? ORDER BY best DESC LIMIT 1) FROM hourly o WHERE hour>=? GROUP BY kind""", hour, hour),
        "opportunities": rows(("kind", "sizeUsd", "count", "confirmed", "averageBestBps", "averageSeconds", "longestSeconds", "confirmedUsd"),
                              """SELECT kind, size, count(*), sum(confirmed), round(avg(best),2), round(avg(seen-started),1), round(max(seen-started)),
            round(total(bestConfirmed*size)/1e4,2) FROM opportunity WHERE started>=? GROUP BY kind, size""", since),
        "carry": rows(("route", "averageNet30dBps", "looks"), """SELECT route, round(sum(total)/sum(n),1), sum(n) FROM hourly WHERE kind='carry' AND hour>=?
            GROUP BY route ORDER BY 2 DESC LIMIT 5""", hour),
        "sources": rows(("source", "ok", "failed", "averageMs"), """SELECT source, sum(ok), sum(failed), round(sum(latencyMs)/max(1,sum(ok))) FROM health
            WHERE hour>=? GROUP BY source""", hour)}


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("command", choices=["run", "report"])
    p.add_argument("--db", required=True)
    p.add_argument("--seconds", type=float)
    p.add_argument("--hours", type=float, default=24)
    a = p.parse_args()
    if a.command == "report":
        print(json.dumps(report(sqlite3.connect(a.db), a.hours), indent=1))
        return
    with concurrent.futures.ThreadPoolExecutor(8) as pool:
        scanner = Scanner(Store(a.db), pool)
        for s in (signal.SIGTERM, signal.SIGINT):
            signal.signal(s, lambda *_: scanner.stop.set())
        scanner.run(a.seconds)


if __name__ == "__main__":
    main()
