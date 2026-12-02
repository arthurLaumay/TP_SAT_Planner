#!/usr/bin/env python3
"""Compare the SAT planner with HSP (PDDL4J A* planner) on several benchmark domains.

For every problem of every domain, both planners are run as external processes and two metrics
are collected:
  * total runtime (wall clock, JVM start-up included, same for both planners),
  * makespan (number of actions of the returned plan).

Results are saved in results/results.csv and 2 figures per domain (runtime, makespan) are
produced in results/ (4 domains x 2 metrics = 8 figures). On the x axis, problems are ordered from
the simplest to the most difficult for HSP (increasing HSP runtime; timeouts last).

Usage:
  python3 compare.py --jar target/sat-planner-1.0-all.jar --timeout 60 \
      --bench blocksworld=DIR depot=DIR gripper=DIR logistics=DIR

Each DIR contains the problems of one domain. A shared 'domain.pddl' is used if it exists,
otherwise the file pNN-domain.pddl (or pNN_domain.pddl) next to pNN.pddl.
"""
import argparse
import csv
import os
import re
import subprocess
import sys
import time

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

HSP_CLASS = "fr.uga.pddl4j.planners.statespace.HSP"
SAT_CLASS = "sat.SATPlanner"
STEP_RE = re.compile(r"^\s*\d+:\s*\(")   # PDDL4J plan line, e.g. "00: (pick-up a) [0]"


def find_pairs(directory):
    """Returns the list of (name, domain_file, problem_file) found in directory."""
    files = sorted(f for f in os.listdir(directory) if f.endswith(".pddl"))
    shared = os.path.join(directory, "domain.pddl")
    pairs = []
    for f in files:
        base = f[:-5]
        if base == "domain" or base.endswith("-domain") or base.endswith("_domain"):
            continue
        dom = shared
        if not os.path.exists(dom):
            for cand in (base + "-domain.pddl", base + "_domain.pddl"):
                if cand in files:
                    dom = os.path.join(directory, cand)
                    break
            else:
                print(f"[skip] no domain for {f}", file=sys.stderr)
                continue
        pairs.append((base, dom, os.path.join(directory, f)))
    return pairs


def run(jar, cls, domain, problem, timeout):
    """Runs one planner; returns (seconds, makespan or None if unsolved/timeout)."""
    cmd = ["java", "-Xmx4g", "-cp", jar, cls, domain, problem, "-t", str(timeout)]
    start = time.time()
    try:
        out = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout + 15).stdout
    except subprocess.TimeoutExpired:
        return float(timeout), None
    elapsed = time.time() - start
    length = sum(1 for line in out.splitlines() if STEP_RE.match(line))
    if length == 0 and "found plan" not in out:
        return min(elapsed, float(timeout)), None
    return elapsed, length


def plot(domain, rows, metric, timeout, outdir):
    """rows: list of dicts ordered by HSP difficulty."""
    names = [r["problem"] for r in rows]
    x = list(range(len(rows)))
    fig, ax = plt.subplots(figsize=(10, 4.5))
    for planner, style in (("HSP", "o-"), ("SAT", "s--")):
        ys = [r[f"{planner}_{metric}"] for r in rows]
        if metric == "time":
            ys = [timeout if y is None else y for y in ys]
        ax.plot(x, [float("nan") if y is None else y for y in ys], style, label=planner)
        if metric == "time":  # mark unsolved instances (timeout reached)
            ux = [i for i, r in enumerate(rows) if r[f"{planner}_makespan"] is None]
            ax.plot(ux, [timeout] * len(ux), "x", color="red", markersize=9)
    ax.set_xticks(x)
    ax.set_xticklabels(names, rotation=70, ha="right", fontsize=7)
    ax.set_xlabel("Problems (simplest -> most difficult for HSP)")
    ax.set_ylabel("Total runtime (s)" if metric == "time" else "Makespan (number of actions)")
    if metric == "time":
        ax.set_yscale("log")
    ax.set_title(f"{domain}: " + ("runtime" if metric == "time" else "plan length")
                 + (" (red x = timeout / no plan)" if metric == "time" else ""))
    ax.grid(True, alpha=0.3)
    ax.legend()
    fig.tight_layout()
    path = os.path.join(outdir, f"{domain}_{metric}.png")
    fig.savefig(path, dpi=150)
    plt.close(fig)
    return path


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--jar", required=True, help="fat jar with PDDL4J, SAT4J and the SAT planner")
    ap.add_argument("--timeout", type=int, default=60, help="timeout per run in seconds")
    ap.add_argument("--out", default="results")
    ap.add_argument("--bench", nargs="+", required=True, metavar="NAME=DIR")
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)

    all_rows = []
    for spec in args.bench:
        domain_name, directory = spec.split("=", 1)
        rows = []
        for name, dom, prob in find_pairs(directory):
            print(f"{domain_name}/{name}", flush=True)
            t_h, m_h = run(args.jar, HSP_CLASS, dom, prob, args.timeout)
            t_s, m_s = run(args.jar, SAT_CLASS, dom, prob, args.timeout)
            rows.append({"domain": domain_name, "problem": name,
                         "HSP_time": t_h if m_h is not None else None, "HSP_makespan": m_h,
                         "SAT_time": t_s if m_s is not None else None, "SAT_makespan": m_s})
        # simplest -> most difficult for HSP (unsolved last, then by name)
        rows.sort(key=lambda r: (r["HSP_time"] is None, r["HSP_time"] or 0.0, r["problem"]))
        all_rows += rows
        for metric in ("time", "makespan"):
            print("figure:", plot(domain_name, rows, metric, args.timeout, args.out))

    with open(os.path.join(args.out, "results.csv"), "w", newline="") as fh:
        w = csv.DictWriter(fh, fieldnames=["domain", "problem", "HSP_time", "HSP_makespan",
                                           "SAT_time", "SAT_makespan"])
        w.writeheader()
        w.writerows(all_rows)
    print("saved", os.path.join(args.out, "results.csv"))


if __name__ == "__main__":
    main()
