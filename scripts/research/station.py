#!/usr/bin/env python3
"""Keeps the research going day and night: one process, one queue on disk (CRYPTO-34). Start it with `cryptobot-lab start`: systemd
then ends its children with it, which a station killed by itself could not do.

  station.py run    --data DIR    until it is stopped; started again it goes on where it was
  station.py pause  --data DIR    nothing new starts and the scanner stops; what is running ends
  station.py resume --data DIR
  station.py status --data DIR
  station.py report --data DIR    writes and prints the report of the last day

It proposes and reviews hypotheses, adds each closed day to the arena, keeps the scanner alive and writes a daily report. It never
spends statistical budget, opens the reserved days or trades: it says when a campaign is worth running and a person runs it.
Limits are in station.json and are read again before every job.
"""
import argparse, datetime, importlib.util, json, os, pathlib, signal, sqlite3, subprocess, sys, threading, time, urllib.request

HERE = pathlib.Path(__file__).parent
spec = importlib.util.spec_from_file_location("arena", HERE / "arena.py")
arena = importlib.util.module_from_spec(spec)
spec.loader.exec_module(arena)
spec = importlib.util.spec_from_file_location("scanner", HERE / "scanner.py")
scanner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(scanner)
campaign, agents = arena.campaign, arena.agents
HOUR, DAY = 3600, 86_400
HOME = pathlib.Path.home()
LE_GPU = os.environ.get("CRYPTOBOT_LE_GPU", str(HOME / "life-engine/01-core/model-lab/life-engine-model-lab/gpu-arbiter/le-gpu"))
OLLAMA = pathlib.Path(os.environ.get("CRYPTOBOT_OLLAMA", str(HOME / ".local/opt/ollama-gpu")))
LATER = 75  # the graphics card is busy, or somebody is playing


def limits():
    return json.loads((HERE / "station.json").read_text())


def utc(t):
    return datetime.datetime.fromtimestamp(t, datetime.timezone.utc)


class Queue:
    def __init__(self, path):
        self.db = sqlite3.connect(path, timeout=30)
        self.db.row_factory = sqlite3.Row
        self.db.executescript("""PRAGMA journal_mode=WAL; CREATE TABLE IF NOT EXISTS job(id INTEGER PRIMARY KEY, key TEXT UNIQUE, name TEXT, status TEXT,
            attempts INTEGER DEFAULT 0, dueAt REAL, startedAt REAL, endedAt REAL, note TEXT);""")

    def recover(self):
        """What was running when the machine died goes back to the queue. That attempt counts: a job that kills the station must end."""
        with self.db:
            self.db.execute("UPDATE job SET status=CASE WHEN attempts<? THEN 'WAITING' ELSE 'FAILED' END, note='interrupted', endedAt=startedAt WHERE status='RUNNING'",
                            (limits()["attempts"],))

    def add(self, key, name, now):
        with self.db:
            self.db.execute("INSERT OR IGNORE INTO job(key, name, status, dueAt) VALUES(?,?,'WAITING',?)", (key, name, now))
            # an older one of the same kind that never ran is covered by this one
            self.db.execute("UPDATE job SET status='REPLACED', endedAt=? WHERE name=? AND status='WAITING' AND key<>?", (now, name, key))

    def next(self, now):
        return self.db.execute("SELECT * FROM job WHERE status='WAITING' AND dueAt<=? ORDER BY id LIMIT 1", (now,)).fetchone()

    def start(self, job, now):
        with self.db:
            self.db.execute("UPDATE job SET status='RUNNING', attempts=attempts+1, startedAt=?, endedAt=NULL WHERE id=?", (now, job["id"]))

    def end(self, job, code, note, now, rules):
        attempts = self.db.execute("SELECT attempts FROM job WHERE id=?", (job["id"],)).fetchone()[0]
        again = now + 60 * rules["retryMinutes"]
        if code == 0:
            row = "DONE", attempts, None
        elif code == LATER:
            row = "WAITING", attempts - 1, again  # nobody's fault: it does not use up an attempt
        elif note.startswith("refused:"):
            row = "REFUSED", attempts, None  # a control said no, and asking again is not the answer
        else:
            row = ("WAITING", attempts, again) if attempts < rules["attempts"] else ("FAILED", attempts, None)
        with self.db:
            self.db.execute("UPDATE job SET status=?, attempts=?, dueAt=coalesce(?,dueAt), endedAt=?, note=? WHERE id=?", (*row, now, note[-500:], job["id"]))


class Station:
    def __init__(self, data):
        self.data, self.folder = data, data / "station"
        (self.folder / "reports").mkdir(parents=True, exist_ok=True)
        self.queue, self.paused = Queue(self.folder / "queue.db"), self.folder / "PAUSED"
        self.scan, self.scanner, self.scanner_rest = self.folder / "scanner.db", None, 0
        self.stop = threading.Event()
        lab = HERE.parent / "lab"
        self.classpath = os.environ.get("CRYPTOBOT_CLASSPATH", f"{lab}/classes:{lab}/lib/*")

    def registry(self):
        return agents.Registry(self.data / "agents")

    def undecided(self):
        registry = self.registry()
        rows, done = registry.rows(), agents.judged(registry)
        out = {r["idea"] for r in rows if r["kind"] == "REVIEW" and r["status"] == "OK" and not (r["value"]["verdict"] == "TEST" and r["value"]["ruleMatchesReason"])}
        return [r for r in agents.ideas(registry) if r["hash"] not in done | out]

    def resources(self):
        """What systemd counted for this run of the station, scanner and jobs included. None when it is not running under it."""
        names = "ActiveEnterTimestampMonotonic,MemoryCurrent,MemoryPeak,CPUUsageNSec,NRestarts"
        try:
            text = subprocess.run(["systemctl", "--user", "show", "cryptobot-lab", "-p", names], capture_output=True, text=True, timeout=10).stdout
            x = {k: int(v) for k, v in (line.split("=", 1) for line in text.splitlines()) if v.isdigit()}
            up = time.monotonic() - x["ActiveEnterTimestampMonotonic"] / 1e6
            return {"hours": up / HOUR, "memoryMb": x["MemoryCurrent"] / 2**20, "peakMb": x.get("MemoryPeak", 0) / 2**20, "cores": x["CPUUsageNSec"] / 1e9 / up, "restarts": x["NRestarts"]}
        except (OSError, KeyError, ZeroDivisionError, subprocess.SubprocessError):
            return None

    def liquidation_costs(self):
        """{coin: percent a year} that liquidations took in the past, from the hour by hour study, with a collateral as large as the position."""
        try:
            return json.loads((self.data / "funding" / "carry.json").read_text())["yearlyLostToLiquidation"]
        except (OSError, KeyError, ValueError):
            return {}

    def plan(self, now, rules):
        """One job for each period. After days off only the last period is asked for: the arena adds by itself every day it missed."""
        self.queue.add(f"arena {int(now - 600) // DAY}", "arena", now)
        for agent, r in rules["review"].items():
            self.queue.add(f"review {agent} {int(now // (r['everyHours'] * HOUR))}", f"review {agent}", now)
        if len(self.undecided()) < rules["maxWaitingIdeas"]:
            for agent, r in rules["propose"].items():
                self.queue.add(f"propose {agent} {int(now // (r['everyHours'] * HOUR))}", f"propose {agent}", now)
        self.queue.add(f"report {int(now - 600) // DAY}", "report", now)

    def command(self, name, rules):
        python, (kind, *agent) = [sys.executable, "-u"], name.split()
        registry = ["--registry", str(self.data / "agents")]
        if kind == "arena":
            return [*python, str(HERE / "arena.py"), "update", *registry, "--arena", str(self.data / "arena"), "--data", str(self.data / "binance-1d"),
                    "--classpath", self.classpath]
        if kind == "report":
            return [*python, str(HERE / "station.py"), "report", "--data", str(self.data)]
        if agent == ["local"]:
            return [LE_GPU, "run", "--no-wait", "--class", "P5", "--vram-mb", str(rules["vramMb"]), "--name", "cryptobot-research", "--",
                    "timeout", str(60 * rules["localMinutes"]), *python, str(HERE / "station.py"), "local", "--data", str(self.data)]
        count = ["--count", str(rules["propose"][agent[0]]["count"])] if kind == "propose" else []
        return [*python, str(HERE / "agents.py"), kind, "--agent", agent[0], *count, *registry]

    def work(self, job, rules):
        self.queue.start(job, time.time())
        env = {**os.environ, "CRYPTOBOT_DAILY_CALLS": json.dumps(rules["dailyCalls"])}
        with open(self.folder / "jobs.log", "a+") as log:
            log.write(f"\n== {utc(time.time()):%Y-%m-%d %H:%M} {job['key']}\n")
            log.flush()
            begin = log.tell()
            try:
                p = subprocess.Popen(self.command(job["name"], rules), stdin=subprocess.DEVNULL, stdout=log, stderr=log, env=env, start_new_session=True)
            except OSError as e:
                return self.queue.end(job, 1, f"could not start: {e}", time.time(), rules)
            end = time.time() + 60 * rules["jobMinutes"]
            while p.poll() is None and time.time() < end and not self.stop.wait(1):
                self.keep_scanner(rules)
            if p.poll() is None:
                os.killpg(p.pid, signal.SIGTERM)
                try:
                    p.wait(20)
                except subprocess.TimeoutExpired:
                    os.killpg(p.pid, signal.SIGKILL)
                    p.wait()
            if self.stop.is_set() and p.returncode:
                return  # stays as running, and the next start recovers it
            log.seek(begin)
            lines = [x for x in log.read().splitlines() if x.strip()]
        self.queue.end(job, p.returncode, lines[-1] if lines else "", time.time(), rules)

    def keep_scanner(self, rules):
        wanted = rules["scanner"] and not self.paused.exists() and not self.stop.is_set()
        alive = self.scanner and self.scanner.poll() is None
        if wanted and not alive and time.time() >= self.scanner_rest:
            self.scanner_rest = time.time() + 60
            with open(self.folder / "scanner.log", "a") as log:
                self.scanner = subprocess.Popen([sys.executable, str(HERE / "scanner.py"), "run", "--db", str(self.scan)], stdin=subprocess.DEVNULL, stdout=log, stderr=log)
        elif alive and not wanted:
            self.scanner.terminate()
            try:
                self.scanner.wait(20)
            except subprocess.TimeoutExpired:
                self.scanner.kill()

    def run(self):
        lock = open(self.folder / "station.lock", "w")
        try:
            agents.fcntl.flock(lock, agents.fcntl.LOCK_EX | agents.fcntl.LOCK_NB)
        except BlockingIOError:
            raise agents.Refused("the station is already running") from None
        for s in (signal.SIGTERM, signal.SIGINT):
            signal.signal(s, lambda *_: self.stop.set())
        self.queue.recover()
        while not self.stop.is_set():
            rules = limits()
            self.keep_scanner(rules)
            if not self.paused.exists():
                self.plan(time.time(), rules)
                job = self.queue.next(time.time())
                if job:
                    self.work(job, rules)
                    continue
            self.stop.wait(10)
        self.keep_scanner(limits())


def playing():
    """Steam puts this in the command of whatever game it starts."""
    for p in pathlib.Path("/proc").glob("[0-9]*/cmdline"):
        try:
            if b"SteamLaunch\0AppId=" in p.read_bytes():
                return True
        except OSError:
            pass  # it ended meanwhile
    return False


def foreign_load():
    """Percent of the card that the busiest program outside this job is using."""
    text, most = subprocess.run(["nvidia-smi", "pmon", "-c", "1", "-s", "u"], capture_output=True, text=True, timeout=20).stdout, 0
    for x in (line.split() for line in text.splitlines() if not line.startswith("#")):
        try:
            if x[3] != "-" and os.getpgid(int(x[1])) != os.getpgrp():
                most = max(most, int(x[3]))
        except (IndexError, ValueError, OSError):
            pass
    return most


def somebody_needs_it(most):
    """le-gpu knows only Counter-Strike. This adds any game of Steam, and whatever loads the card two looks in a row."""
    return playing() or foreign_load() >= most and (time.sleep(2) or foreign_load() >= most)


def same(data):
    """Duplicates leave the queue before anyone spends a call on them. It needs the newer laboratory; the arena keeps its own."""
    lab = HERE.parent / "lab-3"
    if lab.exists():
        try:
            campaign.same(agents.Registry(data / "agents"), data / "binance-1d", f"{lab}/classes:{lab}/lib/*")
        except (RuntimeError, OSError) as e:
            print("duplicates were not looked for:", str(e)[-200:], flush=True)


def local(data):
    """The local model is loaded only while it works. Runs inside le-gpu, which ends the whole group if a game starts."""
    rules, url = limits(), agents.LOCAL_URL
    most, over, taken = rules.get("foreignGpuPercent", 40), threading.Event(), threading.Event()
    if somebody_needs_it(most):
        print("the card is in use")
        return LATER
    server = subprocess.Popen([str(OLLAMA / "bin/ollama"), "serve"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                              env={**os.environ, "OLLAMA_HOST": url.split("//")[1], "OLLAMA_MODELS": str(OLLAMA / "models")})

    def watch():
        while not over.wait(3):
            if somebody_needs_it(most):
                taken.set()
                return server.kill()

    threading.Thread(target=watch, daemon=True).start()
    try:
        for _ in range(60):
            if server.poll() is not None:
                raise RuntimeError("the local model did not start")
            try:
                urllib.request.urlopen(url + "/api/version", timeout=2).close()
                break
            except OSError:
                time.sleep(1)
        agents.free_of_charge("local")
        registry = agents.Registry(data / "agents")
        registry.verify()
        for _ in range(rules["propose"]["local"]["count"]):
            if not taken.is_set():
                agents.propose(registry, "local", 1)
    except RuntimeError:
        if not taken.is_set():
            raise
    finally:
        over.set()
        server.terminate()
        server.wait()
    if taken.is_set():
        print("the card was needed by somebody else")
        return LATER
    same(data)


CAMPAIGN_HOURS = 14 * 24
OUTCOMES = {"HOLDOUT_CANDIDATE": "finalista", "REJECTED": "rechazada"}


def shown(x):
    return "" if x is None else x


def report(station, now=None):
    now = now or time.time()
    registry, book = station.registry(), agents.Registry(station.data / "arena")
    problems = []
    for name, r in (("investigación", registry), ("Arena", book)):
        try:
            r.verify()
        except agents.Refused as e:
            problems.append(f"El registro de {name} fue alterado: {e}")
    day = utc(now - DAY)
    out = [f"# CryptoBot · informe diario · {utc(now):%Y-%m-%d %H:%M} UTC", "", "Sólo investigación: sin dinero real y sin estrategias aprobadas.", "", "## Arena", ""]
    for t in arena.table(book):
        if not t["days"]:
            out.append(f"{len(t['rows'])} carteras congeladas el {t['start']}. Todavía sin días cerrados.")
            continue
        out += [f"Día {t['days']} desde el {t['start']}. Se evalúan el día {t['judgedAtDay']}; antes, el orden no dice nada.", "",
                "| Cartera | Neto % | Canasta con igual exposición % | Canasta con igual riesgo % | Caída máx. % | Invertido % | Costos USD |", "|---|---|---|---|---|---|---|"]
        for r in t["rows"]:
            out.append(f"| {r['strategy']}{' (descalificada)' if r.get('disqualified') else ''} | {r['net']} | {shown(r.get('sameExposure'))} | {shown(r.get('sameRisk'))} | {r['drawdown']} | {r.get('exposure', '')} | {r.get('costs', '')} |")
    out += ["", "## Escáner de precios (24 h)", ""]
    if station.scan.exists():
        db = sqlite3.connect(station.scan)
        s, seen, lines = scanner.report(db, 24), scanner.coverage(db), scanner.payers(db, now - DAY, station.liquidation_costs())
        names = {"cross": "Entre exchanges", "triangle": "Triangular", "basis": "Futuro con vencimiento, por año y sobre todo el capital", "making": "Market making (techo)"}
        out += ["| Tipo | Miradas | Miradas con ganancia teórica | Mejor neto | Dónde |", "|---|---|---|---|---|"]
        out += [f"| {names[k['kind']]} | {k['looks']} | {k['positive']} | {k['bestNetBps'] / (200 if k['kind'] == 'basis' else 100):.2f} % | {k['bestRoute']} |" for k in s["kinds"] if k["kind"] in names]
        out += ["", *[f"- {names[o['kind']]}, USD {o['sizeUsd']:.0f}: {o['count']} oportunidades, {o['confirmed']} confirmadas, duración media {o['averageSeconds']} s, "
                      f"suma teórica USD {o['confirmedUsd']}." for o in s["opportunities"]]]
        if not s["opportunities"]:
            out.append("Ninguna oportunidad entre exchanges ni triangular superó las comisiones.")
        out += ["", f"Horas medidas: {seen['measured']} de {seen['elapsed']} desde que empezó; la meta es {CAMPAIGN_HOURS} (14 días).", "", "### Funding sin dirección de precio", "",
                "Una línea por moneda: mirarla muchas veces, o en varios exchanges, no la convierte en varias oportunidades. Los porcentajes son sobre todo el capital "
                "(posición más garantía), después de comisiones y de lo que costaron las liquidaciones en el pasado. No descuentan la quiebra del exchange.", ""]
        if lines:
            out += ["| Moneda | Mejor camino | Horas pagando | Anual si la tasa siguiera igual | Cobrado hasta ahora, ya pagados los costos |", "|---|---|---|---|---|"]
            out += [f"| {x['coin']} | {x['route']} | {x['hours']}{'' if x['open'] else ' (terminó)'} | {x['yearly']:.1f} %{'' if x['liquidationKnown'] else ' (sin estimar liquidaciones)'} | {x['real']:.2f} % |" for x in lines]
        else:
            out.append("Ninguna moneda paga lo suficiente para cubrir los costos en un mes.")
        bad = [x["source"] for x in s["sources"] if x["failed"] > x["ok"]]
        if bad:
            problems.append("Fuentes que fallan más de la mitad de las veces: " + ", ".join(bad))
    else:
        out.append("Sin datos.")
    since = utc(now - DAY).isoformat()
    rows = registry.rows()
    recent = [r for r in rows if r["at"] >= since]
    waiting, undecided = campaign.waiting(registry), station.undecided()
    out += ["", "## Investigación", ""]
    news = [r for r in recent if r["kind"] == "RESULT" or r["kind"] == "IDEA" and r["status"] == "OK" and r["agent"] != "base"]
    if len(news) > 12:
        out.append(f"- {len(news)} novedades; las últimas 12:")
    for r in news[-12:]:
        if r["kind"] == "IDEA":
            out.append(f"- Idea nueva ({r['agent']}): {r['value']['title']}")
        else:
            title = next(x["value"]["title"] for x in rows if x["hash"] == r["idea"])
            out.append(f"- Resultado: {title}, {OUTCOMES.get(r['outcome'], r['outcome'])}")
    plans = [r for r in rows if r["kind"] == "PLAN"]
    out += [f"- Campañas hechas: {len(plans)}. Hipótesis juzgadas: {len(agents.judged(registry))}. Listas para la próxima: {len(waiting)}. Sin revisar: {len(undecided) - len([r for r in waiting if r['agent'] != 'base'])}.", "",
            "| Agente | Llamadas | Ideas válidas | Juzgadas | Finalistas | Inválidas o fallidas | Minutos |", "|---|---|---|---|---|---|---|"]
    for name, r in campaign.report(registry).items():
        out.append(f"| {name} | {r['calls']} | {r['valid']} | {r['judged']} | {r['finalists']} | {r['ideas'] - r['valid']} | {r['seconds'] / 60:.0f} |")
    jobs = station.queue.db.execute("SELECT name, status, note FROM job WHERE endedAt>=? AND status IN ('FAILED','REFUSED')", (now - DAY,)).fetchall()
    problems += [f"{j['name']}: {j['note']}" for j in jobs if "calls of today" not in j["note"]]
    if len(waiting) >= 15:
        problems.append(f"Hay {len(waiting)} hipótesis listas: conviene decidir si se corre una campaña.")
    out += ["", "## Estación", ""]
    use = station.resources()
    if use:
        out += [f"Andando hace {use['hours']:.1f} h, {use['restarts']} reinicios. Memoria {use['memoryMb']:.0f} MB (pico {use['peakMb']:.0f}). Procesador: {100 * use['cores']:.1f} % de un núcleo en promedio.", ""]
    work = station.queue.db.execute("""SELECT name, sum(status='DONE') done, sum(status='REFUSED') refused, sum(status='FAILED') failed, sum(status='WAITING') waiting,
        avg(CASE WHEN status='DONE' THEN endedAt-startedAt END) seconds FROM job WHERE coalesce(endedAt, dueAt)>=? AND status<>'REPLACED' GROUP BY name""", (now - DAY,)).fetchall()
    out += ["| Trabajo | Hechos | Sin cupo o rechazados | Fallidos | Esperando | Segundos |", "|---|---|---|---|---|---|"]
    out += [f"| {j['name']} | {j['done']} | {j['refused']} | {j['failed']} | {j['waiting']} | {shown(j['seconds'] and round(j['seconds']))} |" for j in work]
    out += ["", "## Para mirar", "", *([f"- {p}" for p in problems] or ["Nada."]), ""]
    text = "\n".join(out)
    (station.folder / "reports" / f"{day:%Y-%m-%d}.md").write_text(text)
    return text


def status(station):
    rules = limits()
    lock = open(station.folder / "station.lock", "a")
    try:
        agents.fcntl.flock(lock, agents.fcntl.LOCK_EX | agents.fcntl.LOCK_NB)
        state = "apagada"
    except BlockingIOError:
        state = "en pausa" if station.paused.exists() else "andando"
    print("Estación:", state)
    for j in station.queue.db.execute("SELECT * FROM job WHERE status<>'REPLACED' ORDER BY id DESC LIMIT 12"):
        print(f"  {j['status']:8} {j['name']:15} intentos {j['attempts']}  {(j['note'] or '')[:90]}")
    today, rows = utc(time.time()).date().isoformat(), station.registry().rows()
    for a, most in rules["dailyCalls"].items():
        print(f"  llamadas de hoy, {a}: {sum(r['agent'] == a and r['status'] == 'START' and r['at'].startswith(today) for r in rows)} de {most}")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("command", choices=["run", "pause", "resume", "status", "report", "local"])
    p.add_argument("--data", type=pathlib.Path, required=True)
    a = p.parse_args()
    if a.command == "local":
        sys.exit(local(a.data) or 0)
    station = Station(a.data)
    if a.command == "run":
        station.run()
    elif a.command == "pause":
        station.paused.touch()
    elif a.command == "resume":
        station.paused.unlink(missing_ok=True)
    elif a.command == "report":
        print(report(station))
    else:
        status(station)


if __name__ == "__main__":
    try:
        main()
    except agents.Refused as e:
        sys.exit(f"refused: {e}")
