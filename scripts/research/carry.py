#!/usr/bin/env python3
"""Coin held against a short of its perpetual future, hour by hour, with the collateral that the short needs (CRYPTO-26).

  carry.py fetch --data DIR      hourly candles of both markets and every funding payment, from Binance's public archive
  carry.py study --data DIR      what it would have left, on all the money committed

Nothing is fitted: two policies and three sizes of collateral, all reported. It stops where the reserved days begin.

Money: `1 / (1 + 1/L)` of the capital buys the coin and the rest is collateral of a short of the same size, so L is the leverage of
the short. Every hour the short is marked; if the highest mark price of the hour leaves less than the maintenance margin, the collateral is lost
whole and the coin is sold: an exchange may give back something, but nobody should count on it. Once a day, and not before, the two
sides are set back if the collateral is below half or above twice its target. Every trade pays the taker fee and slippage.
Out of the position the money earns nothing. The failure of the exchange is not in the returns: it is given as the yearly chance of
losing everything there that would eat what the position leaves over Treasury bills.
"""
import argparse, concurrent.futures, csv, gzip, hashlib, importlib.util, io, json, math, pathlib, subprocess, zipfile

spec = importlib.util.spec_from_file_location("funding", pathlib.Path(__file__).parent / "funding.py")
funding = importlib.util.module_from_spec(spec)
spec.loader.exec_module(funding)
history, COINS = funding.history, funding.COINS
HOUR, DAY = 3600, 86_400
SPOT, PERPETUAL, SLIPPAGE = 0.0010, 0.0005, 0.0002
COST = SPOT + PERPETUAL + 2 * SLIPPAGE  # of the size, each time both sides are traded
MAINTENANCE = 0.01  # an assumption, above what small positions usually need, so that it also covers the liquidation fee
BILLS = "https://fred.stlouisfed.org/graph/fredgraph.csv?id=TB3MS"


def seconds(x):
    return int(x) // (1_000_000 if int(x) > 10**14 else 1000)  # the archive changed from milliseconds to microseconds


def candles(prefix):
    """{hour: (high, close)}"""
    out, keys = {}, [k for k in history.listing(prefix) if k.endswith(".zip") and k[-11:-4] < history.HOLDOUT_FROM]
    with concurrent.futures.ThreadPoolExecutor(6) as pool:
        bodies = list(pool.map(lambda k: (history.get(history.FILES + k), history.get(history.FILES + k + ".CHECKSUM").decode().split()[0]), keys))
    for key, (body, sha) in zip(keys, bodies):
        if hashlib.sha256(body).hexdigest() != sha:
            raise SystemExit(f"{key}: checksum does not match")
        with zipfile.ZipFile(io.BytesIO(body)) as z:
            for f in csv.reader(io.StringIO(z.read(z.namelist()[0]).decode())):
                if f[0].isdigit():
                    out[seconds(f[0])] = float(f[2]), float(f[4])
    return out


def fetch(data):
    data.mkdir(parents=True, exist_ok=True)

    def one(coin):
        if (data / f"{coin}-1h.csv.gz").exists():
            return coin, "is already there"
        perpetual = candles(f"data/futures/um/monthly/klines/{coin}USDT/1h/")
        spot = candles(f"data/spot/monthly/klines/{coin}USDT/1h/")
        paid = {t // HOUR * HOUR: r for t, r in funding.payments(coin)[0].items()}
        text = "".join(f"{t},{spot[t][1]},{perpetual[t][0]},{perpetual[t][1]},{paid.get(t, '')}\n" for t in sorted(set(spot) & set(perpetual)))
        (data / f"{coin}-1h.csv.gz").write_bytes(gzip.compress(text.encode(), mtime=0))
        return coin, text.count("\n"), "hours,", len(paid), "payments,", sum(t not in spot or t not in perpetual for t in paid), "without a candle"

    def marks(coin):
        target = data / f"{coin}-mark-1h.csv.gz"
        if not target.exists():
            found = candles(f"data/futures/um/monthly/markPriceKlines/{coin}USDT/1h/")
            target.write_bytes(gzip.compress("".join(f"{t},{h}\n" for t, (h, _) in sorted(found.items())).encode(), mtime=0))
        return coin, "mark prices ready"

    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        for x in [*pool.map(one, COINS), *pool.map(marks, COINS)]:
            print(*x, flush=True)
    # this server does not answer to the client of the other downloads
    subprocess.run(["curl", "-sfm", "60", BILLS, "-o", str(data / "TB3MS.csv")], check=True)


def read(data, coin):
    """The exchange liquidates with the mark price, not with the last trade: ETH once printed 323 in an hour around 111. Where there is
    no mark the last price stays, which can only liquidate more."""
    text = lambda name: csv.reader(io.StringIO(gzip.decompress((data / name).read_bytes()).decode()))
    mark = {int(t): float(h) for t, h in text(f"{coin}-mark-1h.csv.gz")}
    return [(int(t), float(s), mark.get(int(t), float(h)), float(p), float(f) if f else None) for t, s, h, p, f in text(f"{coin}-1h.csv.gz")]


def simulate(rows, leverage, always, liquidates=True):
    """(equity at the end of each day, liquidations, days in, funding kept, costs), for a capital of 1."""
    cash, units, margin, last = 1.0, 0.0, 0.0, None
    daily, recent, liquidations, hours, kept, costs = {}, [], 0, 0, 0.0, 0.0
    for t, spot, high, close, paid in rows:
        if units:
            hours += 1
            if liquidates and margin - units * (high - last) <= MAINTENANCE * units * high:
                cash, units, margin = units * spot * (1 - SPOT - SLIPPAGE), 0.0, 0.0
                liquidations += 1
            else:
                margin += units * (last - close)
                if paid is not None:
                    margin += units * close * paid
                    kept += units * close * paid
        if paid is not None:
            recent.append((t, paid))
        last = close
        if t % DAY == 0:
            recent = [x for x in recent if x[0] >= t - 30 * DAY]
            month = sum(r for _, r in recent)
            # in when a month like the last one would pay the way in and out; out when the last month took money away
            wants = always or len(recent) >= 60 and (month > 0 if units else month > 2 * COST)
            if units and not wants:
                cost = units * spot * COST
                cash, units, margin, costs = units * spot + margin - cost, 0.0, 0.0, costs + cost
            elif units and not 0.5 / leverage < margin / (units * close) < 2 / leverage:
                total = units * spot + margin
                cost = abs(total / (1 + 1 / leverage) - units * spot) * COST
                size = (total - cost) / (1 + 1 / leverage)
                units, margin, costs = size / spot, size / leverage, costs + cost
            elif not units and wants:
                size = cash / (1 + 1 / leverage + COST)
                cash, units, margin, costs = 0.0, size / spot, size / leverage, costs + size * COST
        daily[t // DAY] = units * spot + margin if units else cash
    return daily, liquidations, hours / 24, kept, costs


def measures(daily, bills):
    days = sorted(daily)
    value, top, worst, by = [daily[d] for d in days], 0.0, 0.0, {}
    for v in value:
        top = max(top, v)
        worst = max(worst, 1 - v / top)
    returns = [b / a - 1 for a, b in zip(value, value[1:])]
    years = (days[-1] - days[0]) / 365
    yearly = (value[-1] / value[0]) ** (1 / years) - 1
    month = lambda d: history.month_of(d * DAY)
    safe = math.prod(1 + bills[month(d)] / 36_500 for d in days[1:]) ** (1 / years) - 1
    mean = sum(returns) / len(returns)
    for d, r in zip(days[1:], returns):
        by[month(d)[:4]] = by.get(month(d)[:4], 1) * (1 + r)
    return {"from": month(days[0]), "to": month(days[-1]), "yearly": round(100 * yearly, 2), "bills": round(100 * safe, 2), "overBills": round(100 * (yearly - safe), 2),
            "volatility": round(100 * math.sqrt(365 * sum((r - mean) ** 2 for r in returns) / len(returns)), 2), "drawdown": round(100 * worst, 2),
            "worst30Days": round(100 * min(b / a - 1 for a, b in zip(value, value[30:])), 2), "yearlyFailureThatEatsIt": round(max(0.0, 100 * (yearly - safe)), 2),
            "byYear": {y: round(100 * (v - 1), 1) for y, v in by.items()}}


def study(data):
    bills = {r[0][:7]: float(r[1]) for r in csv.reader(io.StringIO((data / "TB3MS.csv").read_text())) if r[0][:1] == "2"}
    rows, out = {c: read(data, c) for c in COINS}, {}
    for always in (True, False):
        for leverage in (1, 2, 3):
            name, runs = f"{'always in' if always else 'while it pays'}, {leverage}x", {}
            for c in COINS:
                daily, liquidations, held, kept, costs = runs[c] = simulate(rows[c], leverage, always)
                out[f"{c}, {name}"] = {**measures(daily, bills), "liquidations": liquidations, "daysIn": round(held), "collected": round(100 * kept, 1), "costs": round(100 * costs, 1)}
            days = sorted(set.intersection(*(set(r[0]) for r in runs.values())))
            # equal money in each coin, never moved between them
            mixed = {d: sum(r[0][d] / r[0][days[0]] for r in runs.values()) / len(runs) for d in days}
            out[f"eight coins, {name}"] = {**measures(mixed, bills), "liquidations": sum(r[1] for r in runs.values())}
    # what liquidations took with a collateral as large as the position: the same money with them and without them, never below zero
    lost = {c: round(max(0.0, measures(simulate(rows[c], 1, True, False)[0], bills)["yearly"] - out[f"{c}, always in, 1x"]["yearly"]), 2) for c in COINS}
    (data / "carry.json").write_text(json.dumps({"yearlyLostToLiquidation": lost, "study": out}, indent=1) + "\n")
    print("lost to liquidations, % a year:", lost)
    for k, v in out.items():
        print(f"{k:30} {v['yearly']:7.2f} % a year, bills {v['bills']:5.2f} %, falls {v['drawdown']:5.1f} %, liquidated {v['liquidations']:3}  {v['byYear']}")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("command", choices=["fetch", "study"])
    p.add_argument("--data", required=True, type=pathlib.Path)
    a = p.parse_args()
    (fetch if a.command == "fetch" else study)(a.data)


if __name__ == "__main__":
    main()
