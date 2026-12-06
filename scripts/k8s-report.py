#!/usr/bin/env python3
"""Summary of a SIS #4 run: results/sis4/results.md from the CSVs of scripts/k8s-stage.sh and k8s-fault.sh.

    python3 scripts/k8s-report.py [results/sis4]

Per stage and ramp step: the second half of the step (the first half is the transition from the previous step),
client latency (median of the 5 s windows), errors (sums), and next to it what the cluster did in the same seconds
(means of the Prometheus series): CPU of the API pods and of Postgres, requests waiting for a pool connection, GC.
Per fault run: 10 s windows around the outage.
"""
import csv
import glob
import os
import re
import statistics
import sys

DIR = sys.argv[1] if len(sys.argv) > 1 else "results/sis4"
STAGES = ["K0", "K1", "K2", "K3", "K4"]
ERRORS = ["rate_limited", "unavailable", "server_error", "client_error", "timeout", "io_error"]


def rows(path):
    with open(path) as f:
        return list(csv.DictReader(f))


def metric(stage, name):
    """{epoch: {series: value}} of one Prometheus CSV, or {} when it has no data."""
    path = os.path.join(DIR, f"{stage}_metrics", f"{name}.csv")
    if not os.path.exists(path):
        return {}
    with open(path) as f:
        data = list(csv.reader(f))
    if not data or data[0][0] != "epoch_s":
        return {}
    header = data[0][1:]
    out = {}
    for r in data[1:]:
        out[int(r[0])] = {h: float(v) for h, v in zip(header, r[1:]) if v not in ("", "NaN")}
    return out


def mean_in(series, a, b, pick):
    """Mean over [a, b] of pick(values of one sample) (e.g. the sum over the API pods)."""
    xs = [pick(v) for t, v in series.items() if a <= t <= b and v]
    xs = [x for x in xs if x is not None]
    return statistics.mean(xs) if xs else None


def total(prefix):
    return lambda v: sum(x for k, x in v.items() if prefix in k) if any(prefix in k for k in v) else None


def maximum(prefix):
    return lambda v: max((x for k, x in v.items() if prefix in k), default=None)


def fmt(x, digits=0):
    return "–" if x is None else f"{x:.{digits}f}"


def stage_table(stage):
    path = os.path.join(DIR, f"{stage}_ramp.csv")
    if not os.path.exists(path):
        return None
    ramp = rows(path)
    pods_path = os.path.join(DIR, f"{stage}_pods.csv")
    pods = rows(pods_path) if os.path.exists(pods_path) else []
    cpu = metric(stage, "cpu_cores")
    pending = metric(stage, "hikari_pending")
    gc = metric(stage, "gc_pause_ms_per_s")
    hit = metric(stage, "cache_hit_ratio")
    steps = {}
    for r in ramp:
        steps.setdefault(int(r["target_rps"]), []).append(r)
    out = ["| offered req/s | ok req/s | p50 ms | p95 ms | p99 ms | errors | not sent | API pods | API CPU | "
           "Postgres CPU | waiting for a connection | GC ms/s per pod | cache hit L1 / L2 |",
           "|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|"]
    for target, xs in steps.items():
        half = xs[len(xs) // 2:]
        a, b = int(half[0]["epoch_s"]), int(half[-1]["epoch_s"]) + 5
        med = lambda k: statistics.median(float(y[k]) for y in half)
        errors = sum(int(y[k]) for y in half for k in ERRORS)
        dropped = sum(int(y["dropped"]) for y in half)
        ready = [int(p["api_ready"]) for p in pods if a <= int(p["epoch_s"]) <= b]
        api_pods = f"{min(ready)}–{max(ready)}" if ready and min(ready) != max(ready) else (str(ready[0]) if ready else "–")
        api_cpu = mean_in(cpu, a, b, total("pod=blog-api"))
        pg_cpu = mean_in(cpu, a, b, total("postgres"))
        waiting = mean_in(pending, a, b, total("blog-api"))
        gc_ms = mean_in(gc, a, b, lambda v: statistics.mean(v.values()) if v else None)
        l1 = mean_in(hit, a, b, lambda v: v.get("level=local"))
        l2 = mean_in(hit, a, b, lambda v: v.get("level=redis"))
        cache = "–" if l1 is None and l2 is None else f"{fmt(l1, 2)} / {fmt(l2, 2)}"
        out.append(f"| {target} | {med('ok_rps'):.0f} | {med('p50_ms'):.0f} | {med('p95_ms'):.0f} | "
                   f"{med('p99_ms'):.0f} | {errors} | {dropped} | {api_pods} | {fmt(api_cpu, 2)} | {fmt(pg_cpu, 2)} | "
                   f"{fmt(waiting)} | {fmt(gc_ms)} | {cache} |")
    swapped = int(pods[-1]["node_swapped_pages"]) if pods and "node_swapped_pages" in pods[-1] else None
    note = "" if swapped is None else f"\nNode swap during the ramp: {swapped} pages ({swapped * 4 // 1024} MB) in + out.\n"
    return "\n".join(out) + "\n" + note


def fault_table(name):
    ramp = rows(os.path.join(DIR, f"{name}_ramp.csv"))
    events_path = os.path.join(DIR, f"{name}_events.txt")
    events = open(events_path).read().strip().splitlines() if os.path.exists(events_path) else []
    times = {}
    for line in events:
        parts = line.split()
        if len(parts) == 3 and parts[0].isdigit():
            times[parts[2]] = int(parts[0])
    start = int(ramp[0]["epoch_s"])
    circuit = metric(name, "circuit_state")
    out = ["| seconds | phase | ok req/s | p50 ms | p99 ms | errors | breaker open |", "|---|---|---:|---:|---:|---:|---|"]
    for i in range(0, len(ramp), 2):
        w = ramp[i:i + 2]
        t0, t1 = int(w[0]["epoch_s"]), int(w[-1]["epoch_s"]) + 5
        phase = "before"
        if "down" in times and t0 >= times["down"] - 2:
            phase = "down"
        if "up" in times and t0 >= times["up"] - 2:
            phase = "recovering"
        ok = statistics.mean(float(y["ok_rps"]) for y in w)
        p50 = max(float(y["p50_ms"]) for y in w)
        p99 = max(float(y["p99_ms"]) for y in w)
        errors = sum(int(y[k]) for y in w for k in ERRORS) + sum(int(y["dropped"]) for y in w)
        opened = sorted({k.split("name=")[1].split(";")[0] for t, v in circuit.items() if t0 <= t <= t1
                         for k, x in v.items() if "state=open" in k and x > 0})
        out.append(f"| {t0 - start}–{t1 - start} | {phase} | {ok:.0f} | {p50:.0f} | {p99:.0f} | {errors} | "
                   f"{', '.join(opened) or '–'} |")
    tail = [line for line in events if not line.split()[0].isdigit()]
    return "\n".join(out) + "\n" + ("\n" + "\n".join(tail) + "\n" if tail else "")


def main():
    parts = ["# SIS #4 results", "",
             "Generated by `scripts/k8s-report.py` from the files next to it. Ramp: open model, each step 60 s, the "
             "numbers are the second half of the step (latency: median of the 5 s windows, errors: sums; CPU, "
             "connection waits, GC: means of the Prometheus series in the same seconds). \"not sent\": requests the "
             "generator could not send because 1000 were already waiting.", ""]
    for stage in STAGES:
        table = stage_table(stage)
        if table:
            parts += [f"## {stage}", "", table]
    for path in sorted(glob.glob(os.path.join(DIR, "K?_fault_*_ramp.csv"))):
        name = os.path.basename(path)[:-len("_ramp.csv")]
        parts += [f"## {name}", "", fault_table(name)]
    with open(os.path.join(DIR, "results.md"), "w") as f:
        f.write("\n".join(parts))
    print(os.path.join(DIR, "results.md"))


if __name__ == "__main__":
    main()
