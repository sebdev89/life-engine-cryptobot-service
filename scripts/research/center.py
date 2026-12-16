#!/usr/bin/env python3
"""One read-only picture of the station for the Research Center screen (CRYPTO-35). Prints JSON; changes nothing.

  center.py --data DIR

Every figure comes from the registries, the queue, the scanner database, systemd or the graphics card. What has not been measured is
null: the screen says so instead of showing a zero.
"""
import argparse, csv, datetime, importlib.util, json, math, pathlib, sqlite3, subprocess, time

HERE = pathlib.Path(__file__).parent
spec = importlib.util.spec_from_file_location("station", HERE / "station.py")
station = importlib.util.module_from_spec(spec)
spec.loader.exec_module(station)
arena, agents, campaign, scanner = station.arena, station.agents, station.campaign, station.scanner
HOUR, DAY = station.HOUR, station.DAY
WINDOWS = (24, 168, 336)
ODD_BPS = 200  # a book that was almost empty for a moment quotes spreads that nobody could trade
MIN_DAYS = 30  # before this a ratio of risk is noise


def iso(t):
    return None if t is None else station.utc(t).isoformat(timespec="seconds")


def unit():
    """(state, started at) as systemd tells it. The lock of the station is not touched: a look must not get in the way of a start."""
    try:
        text = subprocess.run(["systemctl", "--user", "show", "cryptobot-lab", "-p", "ActiveState,ActiveEnterTimestampMonotonic"], capture_output=True, text=True, timeout=10).stdout
        x = dict(line.split("=", 1) for line in text.splitlines() if "=" in line)
        if x.get("ActiveState") == "active":
            return "active", time.time() - (time.monotonic() - int(x["ActiveEnterTimestampMonotonic"]) / 1e6)
    except (OSError, ValueError, KeyError, subprocess.SubprocessError):
        return "unknown", None
    return "stopped", None


def card():
    fields = "name,memory.used,memory.total,utilization.gpu,temperature.gpu,power.draw"
    try:
        text = subprocess.run(["nvidia-smi", f"--query-gpu={fields}", "--format=csv,noheader,nounits"], capture_output=True, text=True, timeout=10).stdout
        name, used, total, load, heat, watts = [x.strip() for x in text.splitlines()[0].split(",")]
        return {"name": name, "usedMb": float(used), "totalMb": float(total), "load": float(load), "celsius": float(heat), "watts": float(watts)}
    except (OSError, ValueError, IndexError, subprocess.SubprocessError):
        return None


def people(home, rules, rows, jobs, active, now):
    day, out = station.utc(now).date().isoformat(), []
    totals = campaign.report(home.registry())
    for name, most in rules["dailyCalls"].items():
        mine = [r for r in rows if r["agent"] == name]
        used = sum(r["status"] == "START" and r["at"].startswith(day) for r in mine)
        turns = [r["everyHours"] * HOUR for kind in ("propose", "review") for a, r in rules[kind].items() if a == name]
        own = [j for j in jobs if j["name"].endswith(" " + name)]
        state = ("stopped" if not active else "paused" if home.paused.exists() else "working" if any(j["status"] == "RUNNING" for j in own)
                 else "quota" if used >= most else "waiting")
        last = next((r for r in reversed(mine) if r["status"] != "START"), None)
        t = totals.get(name, {})
        out.append({"name": name, "state": state, "callsToday": used, "limit": most, "nextTurn": iso(min((now // p + 1) * p for p in turns)) if turns else None,
                    "lastAt": last and last["at"], "lastStatus": last and last["status"], "lastError": last and last.get("error"),
                    **{k: t.get(k, 0) for k in ("calls", "valid", "judged", "finalists", "seconds")}, "invalid": t.get("ideas", 0) - t.get("valid", 0)})
    return out


def activity(rows, jobs):
    """What happened, newest first. Titles are text written by agents: the screen must treat them as data."""
    titles, out = {r["hash"]: r["value"]["title"] for r in rows if r["kind"] == "IDEA" and r["status"] == "OK"}, []
    for r in rows:
        if r["status"] == "START" or r["agent"] == "base":
            continue
        if r["kind"] == "IDEA":
            out.append({"at": r["at"], "who": r["agent"], "kind": "idea", "title": (r.get("value") or {}).get("title"), "result": r["status"], "note": r.get("error")})
        elif r["kind"] == "REVIEW":
            v = r.get("value") or {}
            out.append({"at": r["at"], "who": r["agent"], "kind": "review", "title": titles.get(r["idea"]), "result": v.get("verdict") or r["status"], "note": v.get("mainObjection") or r.get("error")})
        elif r["kind"] == "PLAN":
            out.append({"at": r["at"], "who": r["agent"], "kind": "campaign", "title": f"Campaña {r['campaign']}", "result": "PLAN", "note": f"{len(r['ideas'])} hipótesis"})
        elif r["kind"] == "RESULT":
            out.append({"at": r["at"], "who": r["agent"], "kind": "result", "title": titles.get(r["idea"]), "result": r["outcome"], "note": None})
    out += [{"at": iso(j["endedAt"] or j["startedAt"]), "who": "station", "kind": "job", "title": j["name"], "result": j["status"], "note": (j["note"] or "")[:200] or None}
            for j in jobs if j["startedAt"] and j["name"].split()[0] in ("arena", "report") or j["status"] == "FAILED"]
    return sorted(out, key=lambda x: x["at"] or "", reverse=True)


def research(home, rows):
    registry = home.registry()
    ideas, done, out = agents.ideas(registry), agents.judged(registry), agents.discarded(registry)
    plans, results = [r for r in rows if r["kind"] == "PLAN"], [r for r in rows if r["kind"] == "RESULT"]
    n = len(plans) + 1
    return {"ideas": len(ideas), "judged": len(done), "discarded": len([r for r in ideas if r["hash"] in out - done]), "undecided": len(home.undecided()),
            "ready": len(campaign.waiting(registry)), "finalists": sum(r["outcome"] == "HOLDOUT_CANDIDATE" for r in results),
            "approved": 0,  # only the reserved days and then the arena can approve one, and a person signs it
            "campaigns": len(plans), "trials": max((r["trials"] for r in results), default=0), "nextChancePercent": round(5 / (n * (n + 1)), 2)}


def ratios(returns):
    if len(returns) < MIN_DAYS:
        return {"sharpe": None, "sortino": None}
    mean = sum(returns) / len(returns)
    both, down = math.sqrt(sum((r - mean) ** 2 for r in returns) / len(returns)), math.sqrt(sum(min(0, r) ** 2 for r in returns) / len(returns))
    return {"sharpe": round(mean / both * math.sqrt(365), 2) if both else None, "sortino": round(mean / down * math.sqrt(365), 2) if down else None}


def curve(returns, capital):
    out = [capital]
    for r in returns:
        out.append(out[-1] * (1 + r))
    return [round(x, 2) for x in out]


def portfolios(home):
    book, known = agents.Registry(home.data / "arena"), {r["hash"]: r for r in agents.ideas(home.registry())}
    rows, out = book.rows(), []
    try:
        detail = json.loads((home.data / "arena" / "fills.json").read_text())
    except (OSError, ValueError):
        detail = {}
    for entry in [r for r in rows if r["kind"] == "ENTRY"]:
        days, start, capital = [r for r in rows if r["kind"] == "DAY" and r["entry"] == entry["hash"]], datetime.date.fromisoformat(entry["start"]), entry["capital"]
        states, lines = [(d["date"], d["state"]) for d in days if d["state"]], []
        fills = detail.get(entry["hash"], {})
        for h in entry["ideas"]:
            returns, idea = [d["returns"][h] for d in days], known[h]["value"]
            state = states[-1][1].get(h, {}) if states else {}
            m = {**arena.measures(returns), **ratios(returns)} if returns else {"net": None, "drawdown": None, "sharpe": None, "sortino": None}
            fair = arena.equals(returns, [d["basket"] for d in days], [s[h]["exposure"] for _, s in states if h in s]) if returns else {"sameExposure": None, "sameRisk": None}
            mine = fills.get("entries", {}).get(h, {}) if fills.get("to") == (days[-1]["date"] if days else None) else {}
            lines.append({"id": h[:12], "title": entry["titles"][h], "family": idea["family"], "why": idea["why"], "counterparty": idea["counterparty"], "falsifier": idea["falsifier"],
                          "sources": idea["sources"], "rule": campaign.core(idea), **m, **fair, "disqualified": bool(returns) and m["drawdown"] > arena.DROP,
                          "exposure": state.get("exposure"), "costs": state.get("costs"), "exits": state.get("exits"), "turnover": state.get("turnover"),
                          "targets": state.get("wants"), "equity": curve(returns, capital), "positions": mine.get("positions"), "fills": mine.get("fills")})
        marks = [{"id": i, "title": t, "equity": curve(r, capital), **({**arena.measures(r), **ratios(r)} if r else {"net": None, "drawdown": None, "sharpe": None, "sortino": None})}
                 for i, t, r in (("basket", "Canasta de 20", [d["basket"] for d in days]), ("leader", "Más operada (BTC)", [d["leader"] for d in days]), ("dollars", "Dólares", [0.0] * len(days)))]
        out.append({"id": entry["hash"][:12], "code": entry["code"][:12], "start": entry["start"], "capital": capital, "dates": [entry["start"], *[d["date"] for d in days]],
                    "firstResult": (start + datetime.timedelta(days=1)).isoformat(), "dropLimit": arena.DROP,
                    "reviews": [{"day": n, "date": (start + datetime.timedelta(days=n)).isoformat()} for n in arena.REVIEWS], "portfolios": lines, "benchmarks": marks})
    return out


def costs_of(kind, route):
    """Percent of the size that every fee takes, from the same numbers the scanner used."""
    spot, perpetual, words = scanner.CONFIG["spot"], scanner.CONFIG["perpetual"], route.replace(",", "").split()
    if kind == "cross":
        a, b = words[1].split(">")
        return spot[a]["taker"] + spot[b]["taker"]
    if kind == "triangle":
        return 3 * spot["binance"]["taker"]
    if kind == "making":
        return 2 * spot[words[1]]["maker"]
    if kind == "basis":
        return 2 * spot["binance"]["taker"] + perpetual["binance"]["taker"]
    return 2 * (spot[words[1]]["taker"] + perpetual[words[1]]["taker"] if len(words) == 2 else perpetual[words[2]]["taker"] + perpetual[words[4]]["taker"])


def market(home, now):
    if not home.scan.exists():
        return None
    db = sqlite3.connect(f"file:{home.scan}?mode=ro", uri=True, timeout=10)
    last = max(p.stat().st_mtime for p in (home.scan, home.scan.with_name(home.scan.name + "-wal")) if p.exists())
    windows, first = {}, db.execute("SELECT min(hour) FROM hourly").fetchone()[0]
    for hours in WINDOWS:
        since, routes = int((now - hours * HOUR) // 3600), []
        for kind, route, size, n, average, best, positive, gross in db.execute(
                "SELECT kind, route, size, sum(n), sum(total)/sum(n), max(best), sum(positive), max(gross) FROM hourly WHERE hour>=? GROUP BY kind, route, size", (since,)):
            cost = costs_of(kind, route)
            half = 200 if kind == "basis" else 100  # a dated future ties up the coin and as much collateral
            if kind == "carry":
                gross = best + 100 * cost  # both are of the position, for 30 days
            routes.append({"kind": kind, "route": route, "size": size, "looks": n, "positive": positive, "averageNet": round(average / half, 4), "bestNet": round(best / half, 4),
                           "bestGross": None if gross is None else round(gross / half, 4), "cost": round(cost, 3),
                           "odd": kind in ("cross", "triangle", "making") and best > ODD_BPS})
        opportunities = [dict(zip(("kind", "route", "size", "started", "seen", "ended", "looks", "best", "available", "latencyMs", "skewMs", "confirmed", "bestConfirmed"), r)) for r in db.execute(
            "SELECT kind, route, size, started, seen, ended, looks, best, available, latencyMs, skewMs, confirmed, bestConfirmed FROM opportunity WHERE started>=? ORDER BY started DESC LIMIT 500",
            (now - hours * HOUR,))]
        for o in opportunities:
            o.update(seconds=round(o["seen"] - o["started"], 1), started=iso(o["started"]), ended=iso(o["ended"]), best=round(o["best"] / 100, 4),
                     bestConfirmed=None if o["bestConfirmed"] is None else round(o["bestConfirmed"] / 100, 4))
            del o["seen"]
        levels = []
        for kind in ("carry", "basis", "cross", "triangle", "making"):
            of = [r for r in routes if r["kind"] == kind and not r["odd"]]
            known = [r for r in of if r["bestGross"] is not None]
            levels.append({"kind": kind, "routes": len(of), "looks": sum(r["looks"] for r in of), "detected": sum(r["bestGross"] > 0 for r in known) if known else None,
                           "profitable": sum(r["bestNet"] > 0 for r in of),
                           # only these two are looked at twice with the whole size in the books; the others have never been tried
                           "confirmed": sum(o["kind"] == kind and o["confirmed"] > 0 for o in opportunities) if kind in ("cross", "triangle") else None,
                           "best": max(of, key=lambda r: r["bestNet"], default=None)})
        windows[hours] = {"levels": levels, "routes": routes, "opportunities": opportunities, "funding": scanner.payers(db, now - hours * HOUR, home.liquidation_costs())}
    history = {}
    for hour, kind, best in db.execute("SELECT hour, kind, max(best) FROM hourly WHERE hour>=? AND (kind IN ('carry', 'basis') OR best<=?) GROUP BY hour, kind ORDER BY hour", (int((now - WINDOWS[-1] * HOUR) // 3600), ODD_BPS)):
        history.setdefault(kind, []).append([iso(hour * 3600), round(best / (200 if kind == "basis" else 100), 4)])
    sources = [dict(zip(("name", "ok", "failed", "latencyMs", "lastHour"), r)) for r in db.execute(
        "SELECT source, sum(ok), sum(failed), CASE WHEN sum(latencyMs)>0 THEN round(sum(latencyMs)/max(1,sum(ok))) END, max(CASE WHEN ok>0 THEN hour END) FROM health WHERE hour>=? GROUP BY source ORDER BY source",
        (int((now - DAY) // 3600),))]
    for s in sources:
        s["lastHour"] = iso(s["lastHour"] and s["lastHour"] * 3600)
    covered = scanner.coverage(db)
    return {"lastLook": iso(last), "first": iso(first and first * 3600), "measured": covered["measured"], "elapsed": covered["elapsed"], "goal": station.CAMPAIGN_HOURS,
            "windows": windows, "history": history, "sources": sources, "fees": {"spot": scanner.CONFIG["spot"], "perpetual": scanner.CONFIG["perpetual"], "note": scanner.CONFIG["note"]}}


def bills(home):
    try:
        day, rate = [r for r in csv.reader((home.data / "funding" / "TB3MS.csv").read_text().splitlines()) if r[0][:1].isdigit() and r[1] != "."][-1]
        return {"month": day[:7], "percent": float(rate)}
    except (OSError, ValueError, IndexError):
        return None


def picture(data, now=None):
    now = now or time.time()
    home, rules = station.Station(data), station.limits()
    registry, problems = home.registry(), []
    for name, r in (("investigación", registry), ("Arena", agents.Registry(data / "arena"))):
        try:
            r.verify()
        except agents.Refused as e:
            problems.append(f"El registro de {name} fue alterado: {e}")
    rows, (state, since) = registry.rows(), unit()
    jobs = [dict(j) for j in home.queue.db.execute("SELECT * FROM job WHERE status<>'REPLACED' ORDER BY id DESC LIMIT 200")]
    problems += [f"Falló el trabajo «{j['name']}»: {j['note']}" for j in jobs if j["status"] == "FAILED" and (j["endedAt"] or 0) > now - DAY]
    use = home.resources() if state == "active" else None
    out = {"at": iso(now), "station": {"state": "paused" if state == "active" and home.paused.exists() else state, "since": iso(since), "resources": use, "memoryLimitMb": 8192, "gpu": card(),
                                       "quotaResets": iso((now // DAY + 1) * DAY)},
           "agents": people(home, rules, rows, jobs, state == "active", now), "research": research(home, rows), "activity": activity(rows, jobs)[:300],
           "jobs": [{"name": j["name"], "status": j["status"], "attempts": j["attempts"], "startedAt": iso(j["startedAt"]), "endedAt": iso(j["endedAt"]),
                     "seconds": round(j["endedAt"] - j["startedAt"]) if j["endedAt"] and j["startedAt"] else None, "note": j["note"]} for j in jobs],
           "arena": portfolios(home), "scanner": market(home, now), "bills": bills(home), "problems": problems,
           "money": {"realEnabled": False, "realGain": 0, "externalSpend": 0}}
    home.queue.db.close()
    return out


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--data", type=pathlib.Path, required=True)
    print(json.dumps(picture(p.parse_args().data), ensure_ascii=False, allow_nan=False))


if __name__ == "__main__":
    main()
