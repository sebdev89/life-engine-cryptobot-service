#!/usr/bin/env python3
"""What holding a coin and shorting its perpetual future would have collected, from every funding payment Binance published (CRYPTO-26).

  funding.py --data DIR

One rule, always in, no numbers to choose: nothing here was fitted. It stops where the reserved days begin. The position needs the
coin and as much again as collateral for the short, so the return on the money is half of the one on the position. Not included: the
future drifting away from the coin, a forced close of the short when the price jumps, and an exchange that fails.
"""
import argparse, concurrent.futures, hashlib, importlib.util, io, json, pathlib, zipfile

spec = importlib.util.spec_from_file_location("binance_history", pathlib.Path(__file__).parent / "binance_history.py")
history = importlib.util.module_from_spec(spec)
spec.loader.exec_module(history)
PREFIX = "data/futures/um/monthly/fundingRate/"
COINS = ("BTC", "ETH", "SOL", "XRP", "DOGE", "ADA", "LTC", "LINK")
ROUND_TRIP = 2 * (0.10 + 0.05) / 100  # spot and future, in and out
DAY = 86_400


def payments(coin):
    out, seal = {}, hashlib.sha256()
    for key in history.listing(f"{PREFIX}{coin}USDT/"):
        if not key.endswith(".zip") or key[-11:-4] >= history.HOLDOUT_FROM:
            continue
        body = history.get(history.FILES + key)
        sha = hashlib.sha256(body).hexdigest()
        if sha != history.get(history.FILES + key + ".CHECKSUM").decode().split()[0]:
            raise SystemExit(f"{key}: checksum does not match")
        seal.update(sha.encode())
        with zipfile.ZipFile(io.BytesIO(body)) as z:
            for line in z.read(z.namelist()[0]).decode().splitlines():
                f = line.split(",")
                if f[0].isdigit():
                    out[int(f[0]) // 1000] = float(f[2])
    return dict(sorted(out.items())), seal.hexdigest()


def study(paid):
    """Percent of the position. A year pays one entry and one exit."""
    years, daily = {}, {}
    for t, rate in paid.items():
        years.setdefault(history.month_of(t)[:4], []).append((t, rate))
        daily[t // DAY] = daily.get(t // DAY, 0) + rate
    out = {}
    for y, rows in years.items():
        days = (rows[-1][0] - rows[0][0]) / DAY + 1 / 3
        out[y] = {"days": round(days), "collected": round(100 * sum(r for _, r in rows), 2), "netOnMoney": round(50 * (sum(r for _, r in rows) - ROUND_TRIP), 2)}
    whole = [sum(daily[d + i] for i in range(30)) for d in daily if all(d + i in daily for i in range(30))]
    holes = max(daily) - min(daily) + 1 - len(daily)
    return {"years": out, "negativePayments": round(100 * sum(r < 0 for r in paid.values()) / len(paid), 1), "worst30Days": round(100 * min(whole), 2) if whole else None, "daysWithoutPayments": holes}


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--data", required=True, type=pathlib.Path)
    a = p.parse_args()
    a.data.mkdir(parents=True, exist_ok=True)
    with concurrent.futures.ThreadPoolExecutor(8) as pool:
        result = {c: {**study(paid), "archivesSha256": sha} for c, (paid, sha) in zip(COINS, pool.map(payments, COINS))}
    (a.data / "funding.json").write_text(json.dumps(result, indent=1) + "\n")
    for c, r in result.items():
        print(c, {y: v["netOnMoney"] for y, v in r["years"].items()}, "negative", r["negativePayments"], "% worst 30 days", r["worst30Days"], "days without", r["daysWithoutPayments"])


if __name__ == "__main__":
    main()
