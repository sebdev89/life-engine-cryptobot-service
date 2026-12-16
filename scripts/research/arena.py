#!/usr/bin/env python3
"""Virtual portfolios that run with the days nobody had seen when they were frozen (CRYPTO-25).

  arena.py enter  --registry DIR --arena DIR --classpath CP HASH...     freezes strategies from tomorrow on
  arena.py update --registry DIR --arena DIR --classpath CP --data DIR  adds the closed days to every portfolio
  arena.py table  --registry DIR --arena DIR                            how they are doing

1000 virtual dollars each, the fills and costs of the laboratory, and no order anywhere. Being here is observation: it approves
nothing. A day that was written down is never changed: if running it again gives another result, the update stops. The reserved
days are read only as history for the signals; no result over them is computed or shown.
"""
import argparse, concurrent.futures, csv, datetime, gzip, hashlib, importlib.util, io, json, math, pathlib, sys, tempfile
import urllib.parse

HERE = pathlib.Path(__file__).parent


def load(name):
    spec = importlib.util.spec_from_file_location(name, HERE / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


campaign, history = load("campaign"), load("binance_history")
agents = campaign.agents
API = "https://data-api.binance.vision/api/v3/"
DAY = 86_400
REVIEWS = (90, 180, 365)  # looking every day and stopping at the best one turns luck into an approval
DROP = 25


def today():
    return int(datetime.datetime.now(datetime.timezone.utc).timestamp()) // DAY * DAY


def iso(t):
    return datetime.datetime.fromtimestamp(t, datetime.timezone.utc).strftime("%Y-%m-%d")


def read(path):
    out = {}
    if path.exists():
        for r in csv.reader(io.StringIO(gzip.decompress(path.read_bytes()).decode())):
            out.setdefault(r[0], []).append((int(r[1]), *r[2:]))
    return out


def files(data):
    return [data / "panel-1d.csv.gz", data / "holdout" / "holdout-1d.csv.gz", data / "live" / "recent-1d.csv.gz"]


def extend(asset, last, candles):
    """[(asset, candles)]: the same coin goes on, or the ticker now belongs to another one and gets another name."""
    if not all(map(history.sane, candles)):
        raise OSError(f"{asset}: the exchange sent a candle that cannot be")  # dropping it would leave a hole that nobody asks for again
    candles = [c for c in candles if float(c[5]) > 0]
    parts = history.segments(([last] if last else []) + candles)
    if last:
        parts[0] = parts[0][1:]
    base, _, number = asset.partition("#")
    return [(asset if i == 0 else f"{base}#{int(number or 1) + i}", part) for i, part in enumerate(parts) if part]


def fetch(data, until):
    """Closed days since the archive ends. One that is already there is not asked for again, so the past cannot move."""
    recent, tail = read(files(data)[2]), {}  # symbol -> (the coin that uses the ticker now, its last candle)
    for source in (read(files(data)[0]), read(files(data)[1]), recent):
        for asset, candles in source.items():
            symbol = asset.split("#")[0] + "USDT"
            if symbol not in tail or candles[-1][0] > tail[symbol][1][0]:
                tail[symbol] = asset, candles[-1]
    info = json.loads(history.get(API + "exchangeInfo?permissions=SPOT"))
    newest = max(c[0] for _, c in tail.values())
    # one that is halted today may have traded some hours before: its candle is asked for too, or it would appear later and change the past
    symbols = {s["symbol"]: s["status"] == "TRADING" for s in info["symbols"] if s["quoteAsset"] == "USDT" and history.is_asset(s["symbol"])
               and (s["status"] == "TRADING" or s["symbol"] in tail and tail[s["symbol"]][1][0] > newest - 30 * DAY)}

    def new(symbol):
        asset, last = tail.get(symbol, (history.base_of(symbol), None))
        out, t = [], last[0] + DAY if last else newest - 400 * DAY
        while t < until:
            query = urllib.parse.urlencode({"symbol": symbol, "interval": "1d", "startTime": t * 1000, "endTime": until * 1000 - 1, "limit": 1000})
            page = json.loads(history.get(API + "klines?" + query))
            out += [(c[0] // 1000, c[1], c[2], c[3], c[4], c[7]) for c in page]
            if len(page) < 1000:
                break
            t = out[-1][0] + DAY
        if symbols[symbol] and (last or out) and (out[-1] if out else last)[0] < until - DAY:
            raise OSError(f"{symbol} is trading and its last day is not there yet")  # nothing is written, the whole update is tried again later
        return extend(asset, last, out)

    with concurrent.futures.ThreadPoolExecutor(12) as pool:
        for found in pool.map(new, sorted(symbols)):
            for asset, part in found:
                recent.setdefault(asset, []).extend(part)
    target = files(data)[2]
    target.parent.mkdir(exist_ok=True)
    part = target.with_suffix(".part")
    part.write_bytes(gzip.compress("".join(f"{a},{','.join(map(str, c))}\n" for a in sorted(recent) for c in recent[a]).encode(), mtime=0))
    part.replace(target)
    return max([newest, *(c[-1][0] for c in recent.values())])


def code(classpath):
    """The laboratory the portfolios were frozen with: its classes and its libraries."""
    h, files = hashlib.sha256(), []
    for part in classpath.split(":"):
        path = pathlib.Path(part)
        files += sorted(path.parent.glob("*.jar")) if path.name == "*" else [path] if path.suffix == ".jar" else \
            sorted((path / "io/lifeengine/cryptobot/trading/research").rglob("*.class"))
    if not files:
        raise agents.Refused("there is no laboratory in that classpath")
    for f in files:
        h.update(f.name.encode() + hashlib.sha256(f.read_bytes()).digest())
    return h.hexdigest()


def enter(registry, arena, classpath, hashes):
    ideas = {r["hash"]: r for r in agents.ideas(registry)}
    known = {h: r["value"] for h, r in ideas.items()}
    with arena.alone():
        inside = {h for r in arena.rows() if r["kind"] == "ENTRY" for h in r["ideas"]}
        chosen = [h for h in (next(h for h in known if h.startswith(x)) for x in hashes) if h not in inside]
        if chosen:
            arena.add(agent="arena", kind="ENTRY", status="OBSERVATION", start=iso(today()), capital=1000, code=code(classpath), ideas=chosen,
                      strategies={h: campaign.core(known[h], campaign.limits_of(registry, ideas[h])) for h in chosen}, titles={h: known[h]["title"] for h in chosen})
    return chosen


def write_days(arena, entry, out):
    first, results = datetime.date.fromisoformat(out["from"]), out["entries"]
    with arena.alone():
        written = [r for r in arena.rows() if r["kind"] == "DAY" and r["entry"] == entry["hash"]]
        for i, basket in enumerate(out["basket"]):
            date, returns = (first + datetime.timedelta(days=i)).isoformat(), {h: x["returns"][i] for h, x in results.items()}
            if i < len(written):
                if written[i]["date"] != date or any(not math.isclose(written[i]["returns"][h], v, abs_tol=1e-9) for h, v in returns.items()):
                    raise agents.Refused(f"{date} gives another result than the one written down")
                continue
            state = {h: {k: v for k, v in x.items() if k != "returns"} for h, x in results.items()} if i == len(out["basket"]) - 1 else None
            arena.add(agent="arena", kind="DAY", status="OK", entry=entry["hash"], date=date, returns=returns, basket=basket, leader=out["leader"][i], state=state)


def update(data, arena, classpath):
    end = fetch(data, today())
    for entry in [r for r in arena.rows() if r["kind"] == "ENTRY"]:
        if iso(end) <= entry["start"]:
            print("candles until", iso(end), "· the first result needs the day after", entry["start"])
            continue
        if code(classpath) != entry["code"]:
            raise agents.Refused("this is not the laboratory these portfolios were frozen with")
        with tempfile.TemporaryDirectory() as tmp:
            plan, out = pathlib.Path(tmp) / "plan.json", pathlib.Path(tmp) / "out.json"
            plan.write_text(json.dumps({"hypotheses": entry["strategies"]}))
            campaign.laboratory(classpath, "arena", plan, out, entry["start"], *files(data))
            write_days(arena, entry, json.loads(out.read_text()))


def measures(returns):
    value, top, worst = 1.0, 1.0, 0.0
    for r in returns:
        value *= 1 + r
        top = max(top, value)
        worst = max(worst, 1 - value / top)
    mean = sum(returns) / len(returns)
    deviation = math.sqrt(sum((r - mean) ** 2 for r in returns) / len(returns))
    return {"net": round(100 * (value - 1), 2), "drawdown": round(100 * worst, 2),
            "sharpe": round(mean / deviation * math.sqrt(365), 2) if deviation and len(returns) >= 30 else None}


def equals(returns, basket, invested):
    """The 20 largest held only as much as the strategy was invested on average, and only as much as gives its same volatility. Both are
    known after the fact: they explain a result, nobody could have traded them. Nothing here reaches the laboratory or a portfolio."""
    spread = lambda x: math.sqrt(sum((r - sum(x) / len(x)) ** 2 for r in x) / len(x))
    less = lambda share: measures([share * r for r in basket])
    risk = min(1.0, spread(returns) / spread(basket)) if len(returns) >= 5 and spread(basket) else None
    return {"sameExposure": less(sum(invested) / len(invested))["net"] if invested else None, "sameRisk": None if risk is None else less(risk)["net"]}


def table(arena):
    out, rows = [], arena.rows()
    for entry in [r for r in rows if r["kind"] == "ENTRY"]:
        days, lines = [r for r in rows if r["kind"] == "DAY" and r["entry"] == entry["hash"]], []
        if days:
            states = next((d["state"] for d in reversed(days) if d["state"]), {})  # an update that died leaves days without it
            for h in entry["ideas"]:
                m, state = measures([d["returns"][h] for d in days]), states.get(h, {"exposure": 0, "costs": 0, "exits": 0})
                lines.append({"strategy": entry["titles"][h], **m, "exposure": round(100 * state["exposure"]), "costs": round(state["costs"], 2),
                              "closed": state["exits"], "disqualified": m["drawdown"] > DROP,
                              **equals([d["returns"][h] for d in days], [d["basket"] for d in days], [d["state"][h]["exposure"] for d in days if d["state"] and h in d["state"]])})
            lines.sort(key=lambda r: -r["net"])
            lines += [{"strategy": "· 20 largest, equal parts, free", **measures([d["basket"] for d in days])},
                      {"strategy": "· most traded (BTC, as a rule)", **measures([d["leader"] for d in days])}, {"strategy": "· dollars", "net": 0.0, "drawdown": 0.0}]
        out.append({"start": entry["start"], "days": len(days), "judgedAtDay": next((n for n in REVIEWS if n >= len(days)), None),
                    "status": "observation, approved by nobody", "rows": lines or [{"strategy": t} for t in entry["titles"].values()]})
    return out


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("command", choices=["enter", "update", "table"])
    p.add_argument("hashes", nargs="*")
    p.add_argument("--registry", type=pathlib.Path, required=True)
    p.add_argument("--arena", type=pathlib.Path, required=True)
    p.add_argument("--data", type=pathlib.Path)
    p.add_argument("--classpath")
    a = p.parse_args()
    registry, arena = agents.Registry(a.registry), agents.Registry(a.arena)
    registry.verify()
    arena.verify()
    if a.command == "enter":
        print(len(enter(registry, arena, a.classpath, a.hashes)), "frozen")
    elif a.command == "update":
        update(a.data, arena, a.classpath)
    print(json.dumps(table(arena), indent=1, ensure_ascii=False))


if __name__ == "__main__":
    try:
        main()
    except agents.Refused as e:
        sys.exit(f"refused: {e}")
