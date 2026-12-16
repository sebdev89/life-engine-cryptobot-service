#!/usr/bin/env python3
"""Daily spot candles of every Binance USDT market, the ones that no longer trade included (CRYPTO-31).

  binance_history.py fetch  --data DIR            downloads the monthly archives; each one must match its SHA-256
  binance_history.py build  --data DIR            writes panel-1d.csv.gz, universe.csv and manifest.json
  binance_history.py check  --data DIR            compares the panel with Coinbase

Public data, no key, standard library only. Nothing is filled in: an archive that does not match its checksum, two different
candles for one day, or a market of the universe with a month the archive lacks stops the run. Source: https://data.binance.vision
"""
import argparse, collections, concurrent.futures, csv, datetime, gzip, hashlib, io, json, math, os, pathlib, re, statistics, sys, time
import urllib.error, urllib.parse, urllib.request, zipfile

LIST = "https://s3-ap-northeast-1.amazonaws.com/data.binance.vision"
FILES = "https://data.binance.vision/"
PREFIX = "data/spot/monthly/klines/"
DAY = 86_400
# Not a bet on a crypto asset: dollars and other currencies, gold, and tokens that multiply another market.
PEGGED = set("USDC BUSD TUSD USDP PAX FDUSD DAI SUSD USDS USDSB USDSOLD UST USTC USD1 USDE XUSD BFUSD RLUSD AEUR EUR EURI GBP AUD BRL TRY RUB UAH NGN "
             "BIDR IDRT BVND ZAR PLN RON ARS JPY MXN COP CZK KGST U PAXG XAUT WBTC WBETH BETH BNSOL".split())
LEVERAGED = re.compile(r"(UP|DOWN|BULL|BEAR)$")
NOT_LEVERAGED = {"JUP", "SUPER", "SYRUP", "PUMP", "UP"}
UNIVERSE_SIZE = 20
HOLDOUT_FROM = "2025-06"  # from here on nothing is for research: it goes to another folder, opened once per finalist
MIN_HISTORY = 200   # candles a market needs before a month starts, the longest look-back of the strategies
VOLUME_DAYS = 30
MIN_VOLUME = 1_000_000  # USD a day, median: below it the simulated fills would be fiction
JUMP = 3                # an open this many times away from the previous close is another unit or another coin, not a price move


def get(url, tries=5):
    for attempt in range(tries):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "research"}), timeout=60) as r:
                return r.read()
        except urllib.error.HTTPError as e:
            if e.code == 404:
                raise
            error = e
        except Exception as e:  # noqa: BLE001  a network error is retried and then raised
            error = e
        time.sleep(2 ** attempt)
    raise RuntimeError(f"{url}: {error}")


def listing(prefix, delimiter=""):
    marker, out = "", []
    while True:
        page = get(f"{LIST}?" + urllib.parse.urlencode({"prefix": prefix, "delimiter": delimiter, "marker": marker})).decode()
        found = re.findall(r"<CommonPrefixes><Prefix>([^<]+)" if delimiter else r"<Key>([^<]+)</Key>", page)
        out += found
        if "<IsTruncated>true" not in page or not found:
            return out
        marker = found[-1]


def base_of(symbol):
    return symbol[:-4]


def is_asset(symbol):
    base = base_of(symbol)
    if not symbol.endswith("USDT") or not base or base in PEGGED:
        return False
    return base in NOT_LEVERAGED or not LEVERAGED.search(base)


def months_between(files):
    """Calendar months absent between the first and the last archive, as YYYY-MM."""
    have = sorted(f[-11:-4] for f in files)
    number = lambda m: int(m[:4]) * 12 + int(m[5:]) - 1
    return [f"{n // 12}-{n % 12 + 1:02}" for n in range(number(have[0]), number(have[-1])) if f"{n // 12}-{n % 12 + 1:02}" not in have]


def start_of(month):
    return int(datetime.datetime.strptime(month, "%Y-%m").replace(tzinfo=datetime.timezone.utc).timestamp())


def after(month):
    return f"{int(month[:4]) + 1}-01" if month[5:] == "12" else f"{month[:5]}{int(month[5:]) + 1:02}"


def month_of(t):
    return datetime.datetime.fromtimestamp(t, datetime.timezone.utc).strftime("%Y-%m")


def unarchived(symbol, files, last):
    """Months up to `last` in which Binance has trades and the archive has no file. The API is the second opinion."""
    have, found, t = {f[-11:-4] for f in files}, set(), 0
    while True:
        query = urllib.parse.urlencode({"symbol": symbol, "interval": "1d", "startTime": t * 1000, "endTime": start_of(after(last)) * 1000 - 1, "limit": 1000})
        page = json.loads(get("https://data-api.binance.vision/api/v3/klines?" + query))
        found |= {month_of(c[0] // 1000) for c in page if float(c[7]) > 0}
        if len(page) < 1000:
            return sorted(found - have)
        t = page[-1][0] // 1000 + DAY


def fetch(data):
    raw = data / "raw"
    symbols = sorted(s for s in (p[len(PREFIX):].rstrip("/") for p in listing(PREFIX, "/")) if is_asset(s))
    print(len(symbols), "markets", flush=True)

    def one(symbol):
        keys, sums = [k for k in listing(f"{PREFIX}{symbol}/1d/") if k.endswith(".zip")], {}
        for key in keys:
            name = key.rsplit("/", 1)[1]
            target, url = raw / symbol / name, FILES + urllib.parse.quote(key)
            sums[name] = get(url + ".CHECKSUM").decode().split()[0]
            if target.exists() and hashlib.sha256(target.read_bytes()).hexdigest() == sums[name]:
                continue
            body = get(url)
            if hashlib.sha256(body).hexdigest() != sums[name]:
                raise RuntimeError(f"{key}: checksum does not match")
            target.parent.mkdir(parents=True, exist_ok=True)
            part = target.with_suffix(".part")
            part.write_bytes(body)
            part.rename(target)
        return symbol, {"files": sums, "monthsWithoutTrading": months_between(sums) if sums else []}

    with concurrent.futures.ThreadPoolExecutor(48) as pool:
        index = dict(pool.map(one, symbols))
        last = max(name[-11:-4] for entry in index.values() for name in entry["files"])
        absent = dict(zip(index, pool.map(lambda s: unarchived(s, index[s]["files"], last), index)))
    for symbol, months in absent.items():
        index[symbol]["monthsNotArchived"] = months
        if months:
            print("the archive lacks months in which Binance traded:", symbol, months)
    (data / "index.json").write_text(json.dumps(index, indent=0, sort_keys=True))
    print(sum(len(v["files"]) for v in index.values()), "files")


def parse(body):
    """(day, open, high, low, close, quote volume) per candle. The archive moved from milliseconds to microseconds in 2025."""
    with zipfile.ZipFile(io.BytesIO(body)) as z:
        rows = csv.reader(io.TextIOWrapper(z.open(z.namelist()[0]), "utf-8"))
        for i, r in enumerate(rows):
            if i == 0 and r[0] == "open_time":
                continue
            t = int(r[0])
            t //= 1_000_000 if t > 10 ** 14 else 1_000
            yield (t, r[1], r[2], r[3], r[4], r[7])


def segments(candles, gap_days=7):
    """Splits a ticker where it stops being the same thing: a long silence (Binance gave LUNAUSDT to another coin after the first one
    collapsed) or an open far from the previous close (a redenomination). A crash is neither: it happens inside the candles."""
    out = []
    for c in candles:
        if not out or c[0] - out[-1][-1][0] > gap_days * DAY or not 1 / JUMP < float(c[1]) / float(out[-1][-1][4]) < JUMP:
            out.append([])
        out[-1].append(c)
    return out


def sane(c):
    o, h, l, close = map(float, c[1:5])
    return all(math.isfinite(float(x)) for x in c[1:]) and 0 < l <= min(o, close) and h >= max(o, close) and float(c[5]) >= 0 and c[0] % DAY == 0


def universe(panel, size=UNIVERSE_SIZE):
    """The most traded markets at the start of each month, chosen only with candles that had already closed."""
    by_asset = {a: {c[0]: float(c[5]) for c in cs} for a, cs in panel.items()}
    first, last = min(min(v) for v in by_asset.values()), max(max(v) for v in by_asset.values())
    day = datetime.datetime.fromtimestamp(first, datetime.timezone.utc).replace(day=1)
    rows = []
    while True:
        day = (day + datetime.timedelta(days=32)).replace(day=1)
        t = int(day.timestamp())
        if t > last:
            return rows
        ranked, window = [], range(1, MIN_HISTORY + 1)
        for asset, volume in by_asset.items():
            if all(volume.get(t - DAY * i) for i in window):  # every one of the last 200 days, with trades
                median = statistics.median(volume[t - DAY * i] for i in range(1, VOLUME_DAYS + 1))
                if median >= MIN_VOLUME:
                    ranked.append((-median, asset))
        rows += [(t, i + 1, asset, round(-v)) for i, (v, asset) in enumerate(sorted(ranked)[:size])]


def build(data):
    index = json.loads((data / "index.json").read_text())
    panel, rejected, gaps, sources, splits, silent, idle = {}, [], 0, hashlib.sha256(), [], {}, 0
    for symbol, entry in sorted(index.items()):
        candles = {}
        for name, expected in sorted(entry["files"].items()):
            body = (data / "raw" / symbol / name).read_bytes()
            if hashlib.sha256(body).hexdigest() != expected:
                raise SystemExit(f"{name}: not the file that was downloaded")
            sources.update(f"{name} {expected}\n".encode())
            rows = list(parse(body))
            if not rows or any(month_of(c[0]) != name[-11:-4] for c in rows):
                raise SystemExit(f"{name}: empty, or with candles of another month")
            for c in rows:
                if not sane(c):
                    rejected.append([symbol, c[0]])
                elif float(c[5]) == 0:
                    idle += 1  # nobody traded: a repeated price is not a price, and the silence has to be seen as one
                elif candles.setdefault(c[0], c) != c:
                    raise SystemExit(f"{name}: two different candles for {c[0]}")
        if entry["monthsWithoutTrading"]:
            silent[symbol] = entry["monthsWithoutTrading"]
        if not candles:
            continue
        parts = segments([candles[t] for t in sorted(candles)])
        for i, part in enumerate(parts):
            panel[base_of(symbol) + (f"#{i + 1}" if i else "")] = part  # the first keeps its name whatever comes later
            gaps += (part[-1][0] - part[0][0]) // DAY + 1 - len(part)
            if i:
                before = parts[i - 1][-1]
                splits.append([symbol, before[0], part[0][0], round(float(part[0][1]) / float(before[4]), 6)])
    cut, lines = start_of(HOLDOUT_FROM), lambda keep: "".join(f"{a},{','.join(map(str, c))}\n" for a in sorted(panel) for c in panel[a] if keep(c[0]))
    sealed = lines(lambda t: t >= cut)
    text = lines(lambda t: t < cut)
    for old in ("manifest.json", "panel-1d.csv.gz", "universe.csv"):  # the manifest goes first and comes back last
        (data / old).unlink(missing_ok=True)
    vault = data / "holdout"
    vault.mkdir(mode=0o700, exist_ok=True)
    (vault / "holdout-1d.csv.gz").unlink(missing_ok=True)
    for path, content in ((data / "panel-1d.csv.gz", text), (vault / "holdout-1d.csv.gz", sealed)):
        with open(path, "wb") as f, gzip.GzipFile(fileobj=f, mode="wb", mtime=0, filename="") as z:
            z.write(content.encode())
    (vault / "holdout-1d.csv.gz").chmod(0o400)
    rows = universe({a: before for a, c in panel.items() if (before := [x for x in c if x[0] < cut])})
    incomplete = {s: e["monthsNotArchived"] for s, e in sorted(index.items()) if e["monthsNotArchived"]}
    bad = sorted({r[2] for r in rows if r[2].split("#")[0] + "USDT" in incomplete})
    if bad:
        raise SystemExit(f"{bad} would be in the universe with months missing from the archive")
    (data / "universe.csv").write_text("".join(",".join(map(str, r)) + "\n" for r in rows))
    last = max(c[-1][0] for c in panel.values())
    iso = lambda t: datetime.datetime.fromtimestamp(t, datetime.timezone.utc).strftime("%Y-%m-%d")
    manifest = {
        "source": "data.binance.vision spot monthly klines 1d", "columns": "asset,epochSecond,open,high,low,close,quoteVolume",
        "panelSha256": hashlib.sha256(text.encode()).hexdigest(), "holdoutFrom": HOLDOUT_FROM,
        "holdoutSha256": hashlib.sha256(sealed.encode()).hexdigest(), "candlesForResearch": text.count("\n"), "archivesSha256": sources.hexdigest(),
        "universeSha256": hashlib.sha256((data / "universe.csv").read_bytes()).hexdigest(),
        "markets": len(index), "assets": len(panel), "candles": sum(map(len, panel.values())),
        "from": iso(min(c[0][0] for c in panel.values())), "to": iso(last),
        "assetsEndedEarly": sum(1 for c in panel.values() if c[-1][0] < last), "splitColumns": "market, last day before, first day after, open after / close before", "splits": splits,
        "monthsWithoutTrading": silent, "monthsNotArchived": incomplete,
        "missingCandlesInside": gaps, "daysWithoutTrades": idle, "rejectedCandles": rejected,
        "universe": {"size": UNIVERSE_SIZE, "months": len({r[0] for r in rows}), "assetsEver": len({r[2] for r in rows}),
                     "assetsEverEndedEarly": len({r[2] for r in rows if panel[r[2]][-1][0] < last})}}
    part = data / "manifest.part"
    part.write_text(json.dumps(manifest, indent=2) + "\n")
    os.replace(part, data / "manifest.json")
    print(json.dumps({k: v for k, v in manifest.items() if k not in ("rejectedCandles", "splits", "monthsWithoutTrading")}, indent=2), "\nsplits", len(splits), "rejected", len(rejected))


def load(data):
    text = gzip.decompress((data / "panel-1d.csv.gz").read_bytes())
    if hashlib.sha256(text).hexdigest() != json.loads((data / "manifest.json").read_text())["panelSha256"]:
        raise SystemExit("the panel is not the one the manifest describes")
    panel = collections.defaultdict(dict)
    for r in csv.reader(io.StringIO(text.decode())):
        panel[r[0]][int(r[1])] = r[2:]
    return panel


def check(data, assets):
    panel, bad = load(data), 0
    for asset in assets:
        if "#" in asset:
            raise SystemExit(f"{asset}: a second coin under a used ticker has no product of its own to compare with")
        ours, theirs = {t: float(r[3]) for t, r in panel[asset].items()}, {}
        t = min(ours)
        while t <= max(ours):
            end = min(t + DAY * 299, max(ours))
            iso = lambda x: datetime.datetime.fromtimestamp(x, datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
            page = json.loads(get(f"https://api.exchange.coinbase.com/products/{asset}-USD/candles?granularity={DAY}&start={iso(t)}&end={iso(end)}"))
            theirs.update({int(c[0]): float(c[4]) for c in page if float(c[5]) > 0})  # suspended markets repeat an old price
            t = end + DAY
            time.sleep(0.15)
        diffs = sorted((abs(ours[t] / theirs[t] - 1) * 100, t) for t in ours if t in theirs)
        median, worst = diffs[len(diffs) // 2][0], diffs[-1]
        over = sum(1 for d, _ in diffs if d > 2)
        bad += median > 0.5
        print(f"{asset:6} {len(diffs):5} days compared  median {median:.3f} %  worst {worst[0]:.2f} % on {iso(worst[1])[:10]}  over 2 %: {over}", flush=True)
    return bad


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("command", choices=["fetch", "build", "check"])
    p.add_argument("--data", required=True, type=pathlib.Path)
    p.add_argument("--assets", default="BTC,ETH,SOL,LTC,LINK,DOGE,ADA,AVAX,XRP,DOT")
    a = p.parse_args()
    a.data.mkdir(parents=True, exist_ok=True)
    sys.exit({"fetch": lambda: fetch(a.data), "build": lambda: build(a.data), "check": lambda: check(a.data, a.assets.split(","))}[a.command]())
