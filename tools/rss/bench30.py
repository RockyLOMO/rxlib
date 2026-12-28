"""Single-use RSS bench clock. The trusted lab adapter owns credentials and SSH."""
import argparse
import hashlib
import importlib.util
import json
import math
import re
import signal
import time
from pathlib import Path

# Elapsed offsets, including startup and shutdown. No catch-up after overruns.
WAN = (("OLD", "direct", 88), ("BASE", "direct", 176), ("FIX", "direct", 264),
       ("H", "direct", 321), ("H", "udp2raw", 378), ("FIX", "udp2raw", 466),
       ("FIX", "mixed", 585), ("drain", "none", 600))
COMPARE = (("BASE", "direct", 205), ("H", "direct", 380),
           ("FIX", "direct", 585), ("drain", "none", 600))
FOUR = (("OLD", "direct", 165), ("BASE", "direct", 330), ("FIX", "direct", 495),
        ("H", "direct", 585), ("drain", "none", 600))
GAME = (("BASE", "direct", 112), ("H", "direct", 180),
        ("FIX", "direct", 292), ("drain", "none", 300))


def percentile(values, p):
    return sorted(values)[math.ceil(p * len(values)) - 1] if values else None


def delta(before, after):
    return None if before is None or after is None or after < before else after - before


def udp_summary(rows):
    planned = sum(r["planned"] for r in rows)
    return dict(planned=planned, zero=sum(r["received"] == 0 for r in rows),
                success=sum(r["received"] for r in rows) / planned if planned else None)


def throughput(flows, seconds, cpu, wire):
    size = sum(flows)
    squares = sum(x*x for x in flows)
    return dict(kib_s=size / 1024 / seconds if seconds > 0 else None,
                jain=size*size / (len(flows)*squares) if squares else None,
                cpu_s_gib=cpu * 2**30 / size if size and cpu is not None else None,
                amplification=wire / size if size and wire is not None else None)


def validate(m, limit):
    schedule = {"wan": WAN, "compare": COMPARE, "four": FOUR, "game": GAME}.get(m.get("schedule", "wan"))
    if schedule is None:
        raise ValueError("unknown schedule")
    if type(limit) is not int or not 1 <= limit <= 1800 or limit > m["budget"]:
        raise ValueError("outside the run budget")
    if not re.fullmatch(r"[a-z0-9-]{4,64}", m["runId"]) or not m["isolated"]:
        raise ValueError("require isolated runId")
    for role in ("client", "server"):
        ports = m["ports"][role]
        if not ports or len(ports) != len(set(ports)) or any(
                type(p) is not int or not 1024 <= p <= 65535 or p in m["reserved"] for p in ports):
            raise ValueError("invalid or reserved port")
    for version, link, _ in schedule[:-1]:
        pair = m["artifacts"][version]
        for role in ("client", "server"):
            entry = pair[role]
            if not entry["path"] or not re.fullmatch("[0-9a-f]{64}", entry["sha256"]):
                raise ValueError("missing artifact")
        if version != "H" and pair["client"]["sha256"] != pair["server"]["sha256"]:
            raise ValueError("mismatched endpoints")
        if len(m["upstreams"][link]) != 1:
            raise ValueError("ambiguous upstream")
    if m["budget"] != schedule[-1][-1]:
        raise ValueError("schedule does not match budget")
    return schedule


def write(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False), encoding="utf-8")


def run(m, limit, driver, out, clock=time.monotonic, sleep=time.sleep):
    schedule = validate(m, limit)
    out.mkdir(parents=True, exist_ok=True)
    (out / "started").touch(exist_ok=False)
    write(out / "manifest.json", m)
    rows = []
    started = None
    with (out / "events.jsonl").open("x") as events, (out / "samples.jsonl").open("x") as samples:
        def record(f, value):
            item = dict(value, runId=m["runId"], ms=int((clock()-started)*1000) if started is not None else 0)
            print(json.dumps(item), file=f, flush=True)
            if f is samples:
                rows.append(item)
        try:
            driver.preflight(m)
            started = clock()
            for slot, (version, link, end) in enumerate(schedule):
                if clock() >= started + limit:
                    break
                deadline = started + min(end, limit)
                if clock() >= deadline:
                    record(events, dict(slot=slot, skipped="overrun"))
                    continue
                record(events, dict(slot=slot, version=version, link=link, event="start"))
                driver.slot(slot, version, link, deadline,
                            lambda **row: record(samples, dict(row, slot=slot, version=version, link=link)))
                record(events, dict(slot=slot, event="stop", truncated=limit < end))
                sleep(max(0, deadline - clock()))
        except BaseException as exc:
            record(events, dict(aborted=type(exc).__name__))
            raise
        finally:
            try:
                cleanup = driver.cleanup()
            except Exception as error:
                cleanup = {"failed": type(error).__name__}
            write(out / "cleanup.json", cleanup)
            summary = ["# RSS", "", "|Version|Link|Direction|KiB/s|Jain|CPU s/GiB|IP ×|",
                       "|---|---|---|---:|---:|---:|---:|"]
            for r in rows:
                if "flows" in r:
                    stats = throughput(r["flows"], r["seconds"], r["cpu"], r["wire"])
                    cells = ["—" if v is None else "%.3f" % v for v in stats.values()]
                    summary.append("|" + "|".join([r["version"], r["link"], r["direction"]] + cells) + "|")
            for size in (256, 8192):
                rounds = [r for r in rows if r.get("kind") == "udp" and r["size"] == size]
                if rounds:
                    s = udp_summary(rounds)
                    summary.append(f"\nUDP {size} B — {s['success']:.2%} of {s['planned']}, zero {s['zero']}/{len(rounds)}")
            (out / "summary.md").write_text("\n".join(summary)+"\n", encoding="utf-8")
            if "failed" in cleanup or any(isinstance(v, dict) and (v.get("busy") or v.get("error")
                                            or v.get("intact") is False) for v in cleanup.values()):
                raise RuntimeError("cleanup verification failed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--max-seconds", type=int, default=600)
    parser.add_argument("--driver", type=Path, help="explicit trusted adapter, never loaded on dry run")
    args = parser.parse_args()
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    schedule = validate(manifest, args.max_seconds)
    if args.driver and hashlib.sha256(args.driver.read_bytes()).hexdigest() != manifest["driverSha256"]:
        parser.error("adapter digest mismatch")
    if args.dry_run:
        print(schedule)
    elif args.driver:
        spec = importlib.util.spec_from_file_location("lab", args.driver)
        lab = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(lab)
        run(manifest, args.max_seconds, lab.Driver(), args.manifest.parent / manifest["runId"])
    else:
        parser.error("real runs require --driver")
