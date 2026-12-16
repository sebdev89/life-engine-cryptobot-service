#!/usr/bin/env python3
"""Spends statistical budget: sends hypotheses to the laboratory and keeps what it answers (CRYPTO-33).

  campaign.py run     --registry DIR --data DIR --classpath CP [--max 20]   one campaign with what waits in the queue
  campaign.py confirm --registry DIR --data DIR --classpath CP              finalists against the reserved days, once each
  campaign.py same    --registry DIR --data DIR --classpath CP              discards waiting ideas that hold what another one already holds
  campaign.py report  --registry DIR                                        how each research agent is doing

The plan (hypotheses, numbers, criteria, data) is written to the registry before anything runs. Every hypothesis that was ever
judged is sent again as `before`, so each new campaign pays for the whole search. Nothing here can change a criterion or trade.
"""
import argparse, fcntl, gzip, hashlib, importlib.util, json, pathlib, subprocess, sys, tempfile

HERE = pathlib.Path(__file__).parent
spec = importlib.util.spec_from_file_location("agents", HERE / "agents.py")
agents = importlib.util.module_from_spec(spec)
spec.loader.exec_module(agents)
MAIN = "io.lifeengine.cryptobot.trading.research.panel.PanelLab"
BUDGET = 20
CRITERIA = "criteria-3"
PRESERVE = {"volatility": 10, "filterDays": 200}  # around every idea of an agent since campaign 3; the base brings its own or none
SAME = 0.7  # half of what a rule shares with itself with its days moved a fifth is above 0.8, and 72 % above this; of 406 pairs of ideas, 3


def core(idea, preserve=None):
    """What the laboratory runs. `preserve` are the limits the plan puts around the ideas of the agents."""
    out = {k: idea[k] for k in ("preserve", "model", "parts") if k in idea}
    if not {"model", "parts"} & set(out):
        out.update({k: idea[k] for k in ("signal", "universeTop", "sizing", "rebalanceDays")})
    return {**out, "preserve": preserve} if preserve else out


def limits_of(registry, idea):
    """The limits the plan that judged this idea put around it, for whoever runs it later."""
    return next((r.get("preserve") for r in registry.rows() if r["kind"] == "PLAN" and idea["hash"] in r["ideas"]), None) if idea["agent"] != "base" else None


def planned(row, plan):
    """An idea as that campaign ran it: the limits did not exist in the first two."""
    return core(row["value"], plan.get("preserve") if row["agent"] != "base" else None)


def register_base(registry):
    """The rules Sebastián approved enter as any other idea, signed as `base`."""
    with registry.alone():
        done = agents.judged(registry)  # an idea of an agent that only waits, or was discarded, does not take the place of an approved one
        known = {agents.rule_key(r["value"]) for r in agents.ideas(registry) if r["agent"] == "base" or r["hash"] in done}
        for idea in json.loads((HERE / "strategies.json").read_text()):
            rules = idea.get("parts") or idea.get("model", {}).get("rules")
            for rule in [{**idea, **p} for p in rules] if rules else [] if "model" in idea else [idea]:
                rule = {k: v for k, v in rule.items() if k not in ("parts", "model", "preserve", "twin")}
                agents.validate(rule, agents.IDEA)
                agents.coherent(rule)
            if agents.rule_key(idea) not in known:
                registry.add(agent="base", kind="IDEA", status="OK", value=idea)


def waiting(registry):
    done = agents.judged(registry)
    return [r for r in agents.ideas(registry) if r["agent"] == "base" and r["hash"] not in done] + agents.queue(registry)


def laboratory(classpath, *args):
    p = subprocess.run(["java", "-cp", classpath, MAIN, *map(str, args)], capture_output=True, text=True)
    if p.returncode:
        raise RuntimeError(p.stderr[-600:])


def alone(work):
    """One campaign or confirmation at a time, from what it reads to decide until its last result."""
    def locked(registry, *args):
        with open(registry.file.parent / "campaign.lock", "w") as f:
            try:
                fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                raise agents.Refused("another campaign is running") from None
            return work(registry, *args)
    return locked


def sha(path):
    return hashlib.sha256(gzip.decompress(path.read_bytes())).hexdigest()


def pending(registry, plan):
    done = {r["idea"] for r in registry.rows() if r["kind"] == "RESULT" and r["plan"] == plan["hash"]}
    return [h for h in plan["ideas"] if h not in done]


def twins(by_hash, plan):
    """{model: the simple one it has to improve on}, both in the same plan."""
    titles = {by_hash[h]["value"]["title"]: h for h in plan["ideas"]}
    return {h: titles[by_hash[h]["value"]["twin"]] for h in plan["ideas"] if by_hash[h]["value"].get("twin") in titles}


def same(registry, data, classpath):
    """Discards a waiting idea of an agent that would hold the same coins on the same days as an earlier one. Only positions are compared: no
    return is read, so it neither spends statistical budget nor tells anyone what worked."""
    everything, done, out = agents.ideas(registry), agents.judged(registry), agents.discarded(registry)
    checked = {r["idea"] for r in registry.rows() if r["kind"] == "OVERLAP"}
    new = [r for r in everything if r["agent"] != "base" and r["hash"] not in done | out | checked and "signal" in r["value"]]
    if not new:
        return
    old = [r for r in everything if r["hash"] not in out or r["hash"] in done]
    bare = lambda r: {k: v for k, v in core(r["value"]).items() if k != "preserve"}  # the limits are the same for everybody
    with tempfile.TemporaryDirectory() as tmp:
        tmp = pathlib.Path(tmp)
        (tmp / "plan.json").write_text(json.dumps({"ideas": {r["hash"]: bare(r) for r in {r["hash"]: r for r in old + new}.values()}}))
        laboratory(classpath, "overlap", tmp / "plan.json", data / "panel-1d.csv.gz", tmp / "out.json")
        shared = json.loads((tmp / "out.json").read_text())
    gone = set()
    with registry.alone():
        for r in new:
            others = [x for x in old if x["hash"] != r["hash"] and x["hash"] not in gone and (x["seq"] < r["seq"] or x["hash"] in done)]
            most, twin = max(((shared[r["hash"]][x["hash"]], x["hash"]) for x in others), default=(0, None))
            registry.add(agent="laboratory", kind="OVERLAP", status="OK", idea=r["hash"], overlap=most, of=twin)
            if most >= SAME:
                gone.add(r["hash"])
                title = next(x["value"]["title"] for x in old if x["hash"] == twin)
                registry.add(agent="laboratory", kind="REVIEW", status="OK", idea=r["hash"], value={"verdict": "DISCARD", "ruleMatchesReason": True,
                             "mainObjection": f"Duplicate: {most:.0%} of what it holds is what «{title}» holds.", "knownResult": ""})
            print(f"{most:.2f}", "duplicate" if most >= SAME else "new", r["agent"], r["value"]["title"], flush=True)


@alone
def run(registry, data, classpath, limit):
    register_base(registry)
    panel, reserved = data / "panel-1d.csv.gz", data / "holdout" / "holdout-1d.csv.gz"
    plans = [r for r in registry.rows() if r["kind"] == "PLAN"]
    unfinished = [p for p in plans if pending(registry, p)]
    by_hash = {r["hash"]: r for r in agents.ideas(registry)}
    if unfinished:
        plan = unfinished[0]  # it was already paid for: it runs again as it was written
        if plan["panelSha256"] != sha(panel):
            raise agents.Refused("the data changed after the plan was written")
    else:
        chosen = waiting(registry)[:min(limit, BUDGET)]
        if not chosen:
            raise agents.Refused("nothing waits for the laboratory")
        number = len(plans) + 1
        with registry.alone():
            plan = registry.add(agent="laboratory", kind="PLAN", status="OK", campaign=number, criteria=CRITERIA, seed=number,
                                ideas=[r["hash"] for r in chosen], before=[h for p in plans for h in p["ideas"]],
                                panelSha256=sha(panel), holdoutSha256=sha(reserved), preserve=PRESERVE)
    with tempfile.TemporaryDirectory() as tmp:
        tmp = pathlib.Path(tmp)
        (tmp / "plan.json").write_text(json.dumps({"campaign": plan["campaign"], "seed": plan["seed"],
                                                   "before": [planned(by_hash[h], p) for p in plans if p["seq"] < plan["seq"] for h in p["ideas"]],
                                                   "hypotheses": {h: planned(by_hash[h], plan) for h in plan["ideas"]}, "twins": twins(by_hash, plan)}))
        laboratory(classpath, "study", tmp / "plan.json", panel, tmp / "out.json")
        result = json.loads((tmp / "out.json").read_text())
    if result["criteria"] != plan["criteria"]:
        raise agents.Refused("the laboratory does not use the criteria of the plan")
    with registry.alone():
        missing = pending(registry, plan)
        for f in result["findings"]:
            if f["id"] not in missing:
                continue  # kept before the last attempt died
            registry.add(agent="laboratory", kind="RESULT", status="OK", plan=plan["hash"], idea=f["id"], outcome=f["outcome"],
                         failed=[c["name"] for c in f["checks"] if not c["passed"]], trials=result["trials"], window=[result["from"], result["to"]],
                         finding={k: v for k, v in f.items() if k not in ("id", "rule")})
    for f in sorted(result["findings"], key=lambda f: f["adjustedP"]):
        print(f"{f['outcome']:18} p={f['adjustedP']:.3f} edge {f['edge']:7.2f} %  yearly {f['yearly']:7.2f} %  falls {f['drawdown']:5.1f} %  "
              f"{by_hash[f['id']]['agent']:7} {by_hash[f['id']]['value']['title']}")


@alone
def confirm(registry, data, classpath):
    opened = {h for r in registry.rows() if r["kind"] == "HOLDOUT" for h in r["ideas"]}
    finalists = [r["idea"] for r in registry.rows() if r["kind"] == "RESULT" and r["outcome"] == "HOLDOUT_CANDIDATE" and r["idea"] not in opened]
    if not finalists:
        raise agents.Refused("no finalist has the right to see the reserved days")
    panel, reserved = data / "panel-1d.csv.gz", data / "holdout" / "holdout-1d.csv.gz"
    plans = [r for r in registry.rows() if r["kind"] == "PLAN" and set(r["ideas"]) & set(finalists)]
    if any((p["panelSha256"], p["holdoutSha256"]) != (sha(panel), sha(reserved)) for p in plans):
        raise agents.Refused("the data is not the one of the plan that chose them")
    by_hash = {r["hash"]: r for r in agents.ideas(registry)}
    with registry.alone():  # before looking: a run that dies has also used its only chance
        registry.add(agent="laboratory", kind="HOLDOUT", status="OPENED", ideas=finalists)
    with tempfile.TemporaryDirectory() as tmp:
        tmp = pathlib.Path(tmp)
        (tmp / "plan.json").write_text(json.dumps({"hypotheses": {h: planned(by_hash[h], p) for p in plans for h in p["ideas"] if h in finalists}}))
        laboratory(classpath, "confirm", tmp / "plan.json", panel, reserved, tmp / "out.json")
        result = json.loads((tmp / "out.json").read_text())
    with registry.alone():
        for h, f in result["findings"].items():
            registry.add(agent="laboratory", kind="CONFIRMATION", status="OK", idea=h, outcome=f["outcome"], finding=f, window=[result["from"], result["to"]])
            print(f["outcome"], by_hash[h]["value"]["title"])


def report(registry):
    rows = registry.rows()
    results = {r["idea"]: r for r in rows if r["kind"] == "RESULT"}
    discarded = {r["idea"] for r in rows if r["kind"] == "REVIEW" and r["status"] == "OK" and r["value"]["verdict"] == "DISCARD"}
    out = {}
    for agent in agents.AUTHORS:
        mine = [r for r in rows if r["agent"] == agent]
        tries = [r for r in mine if r["status"] != "START"]
        wrote = [r for r in tries if r["kind"] == "IDEA" and r["status"] == "OK"]
        judged = [results[r["hash"]] for r in wrote if r["hash"] in results]
        reviews = [r for r in tries if r["kind"] == "REVIEW" and r["status"] == "OK"]
        used = lambda k: sum((r.get("usage") or {}).get(k) or 0 for r in tries)
        out[agent] = {
            "calls": sum(r["status"] == "START" for r in mine), "killed": sum(r["status"] == "START" for r in mine) - len(tries),
            "failed": sum(r["status"] == "FAILED" for r in tries), "ideas": sum(r["kind"] == "IDEA" for r in tries), "valid": len(wrote),
            "discardedByReview": sum(r["hash"] in discarded for r in wrote), "judged": len(judged),
            "finalists": sum(r["outcome"] == "HOLDOUT_CANDIDATE" for r in judged),
            "withPositiveEdge": sum(r["finding"]["edge"] > 0 for r in judged),
            "medianT": sorted(r["finding"]["t"] for r in judged)[len(judged) // 2] if judged else None,
            "reviews": len(reviews), "discards": sum(r["value"]["verdict"] == "DISCARD" for r in reviews),
            "seconds": round(sum(r["seconds"] for r in tries)), "inputTokens": used("input"), "outputTokens": used("output")}
    return out


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("command", choices=["run", "confirm", "same", "report"])
    p.add_argument("--registry", required=True, type=pathlib.Path)
    p.add_argument("--data", type=pathlib.Path)
    p.add_argument("--classpath")
    p.add_argument("--max", type=int, default=BUDGET)
    a = p.parse_args()
    registry = agents.Registry(a.registry)
    registry.verify()
    if a.command == "report":
        print(json.dumps(report(registry), indent=2))
    elif not a.data or not a.classpath:
        p.error("--data and --classpath are required")
    elif a.command == "run":
        run(registry, a.data, a.classpath, a.max)
    elif a.command == "same":
        same(registry, a.data, a.classpath)
    else:
        confirm(registry, a.data, a.classpath)


if __name__ == "__main__":
    try:
        main()
    except agents.Refused as e:
        sys.exit(f"refused: {e}")
