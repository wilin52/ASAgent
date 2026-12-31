"""Summarize isolated PlannerDeviceTest JSONL without publishing prompts or tool parameters."""
import argparse
import csv
import json
import math
from pathlib import Path


def require(ok, message):
    if not ok:
        raise ValueError(message)


def summarize(rows, count):
    tasks = [r for r in rows if "solved" in r]
    require(rows and "total" in rows[-1], "missing suite completion")
    require([r["case"] for r in tasks] == list(range(count)), "incomplete or duplicated cases")
    require(all(0 <= r["matched"] <= r["slots"] and r["solved"] in (0, 1)
                and (not r["solved"] or r["matched"] == r["slots"]) for r in tasks), "invalid score")
    calls = [r for r in rows if "ms" in r]
    warm = [r for r in calls if r["load"] is None]
    require(calls and warm, "no warm inference samples")

    def latency(samples, key):
        values = sorted(r[key] for r in samples if r[key] is not None)
        return [values[math.ceil(len(values) * p) - 1] for p in (.5, .95)] if values else []

    return dict(tasks=count, releases=rows[-1].get("releases"), solved=sum(r["solved"] for r in tasks),
                matched=sum(r["matched"] for r in tasks), slots=sum(r["slots"] for r in tasks),
                failed=[r["case"] for r in tasks if not r["solved"]], calls=len(calls),
                loads=len(calls) - len(warm), cold_ms=[r["ms"] for r in calls if r["load"] is not None],
                warm_ms=latency(warm, "ms"), first_ms=latency(warm, "first"),
                task_ms=latency(tasks, "elapsed"))


def long_report(rows):
    summary = summarize(rows, 12)
    tasks = [r for r in rows if "solved" in r]
    lengths = [4, 4, 5, 5]
    summary["rounds"] = [sum(r["solved"] for r in tasks[i:i + 4]) for i in range(0, 12, 4)]
    summary["complete_steps"] = sum(len(r["events"]) == lengths[i % 4] for i, r in enumerate(tasks))
    summary["consistent"] = sum(len({(r["actual"], r["events"], r["status"]) for r in tasks[i::4]}) == 1
                                for i in range(4))
    summary["strict_pass"] = (summary["solved"] == 12 and summary["complete_steps"] == 12 and
                              summary["consistent"] == 4 and summary["loads"] == 1 and
                              summary["releases"] == {})
    return summary


def audit_samples(window, folder, stem="planner17"):
    path = folder / f"{stem}-{window['window']}.csv"
    with path.open() as source:
        rows = list(csv.reader(source))
    times = [int(r[0]) for r in rows]
    require(len(rows) >= 1 + window["ms"] * 9 // 2500, "sparse battery sampling")
    require(all(r[1:3] == ["0", "true"] for r in rows), "power connected")
    require(times[-1] - times[0] == window["ms"], "duration mismatch")
    gaps = [b - a for a, b in zip(times, times[1:])]
    require(min(gaps) >= 0 and max(gaps) <= 750, "sampling gap")
    progress = [int(r[8]) for r in rows]
    require(progress[0] == 0 and progress[-1] == window["n"] and
            progress == sorted(progress), "bad progress")
    watts = [int(r[4]) * int(r[5]) / 1e6 for r in rows]
    mw = abs(sum((a + b) * dt / 2 for a, b, dt in zip(watts, watts[1:], gaps)) / window["ms"])
    require(math.isclose(mw, window["checkMw"], rel_tol=1e-5), "current mismatch")
    if window["quality"] == "剩余电荷差":
        uah = [int(r[6]) for r in rows]
        require(uah == sorted(uah, reverse=True) and len(set(uah)) >= 3, "bad charge data")
        mwh = (uah[0] - uah[-1]) * sum(int(r[4]) for r in rows) / len(rows) / 1e6
        require(math.isclose(mwh, window["mwh"], rel_tol=1e-5), "charge mismatch")
    return dict(samples=len(rows), max_gap_ms=max(gaps))


def timing(rows):
    require(rows and rows[-1].get("state") == "done", "incomplete timing test")
    samples = rows[:-1]
    require([(r["window"], r["index"]) for r in samples] ==
            [(i, j) for i in range(4) for j in range(4)], "invalid timing sequence")
    for r in samples:
        require(r["correct"] and r["cold"] == (r["window"] in (0, 3)), "unexpected action or mode")
        require((r["load"] is not None) == (r["cold"] or not r["index"]), "unexpected reload")
    def means(data):
        return {k: round(sum(r[k] for r in data)/len(data), 2) for k in ("ms", "first", "cpu")}
    return {label: means([r for r in samples if r["cold"] == cold])
            for label, cold in (("reload", True), ("reuse", False))}


def power(rows, folder=None, observed=False, stem="planner17"):
    require(rows and rows[-1].get("state") == "done", "unfinished power test")
    windows = [r for r in rows if "window" in r]
    require([r["window"] for r in windows] == list(range(4)) and
            [r["cold"] for r in windows] == [True, False, False, True], "expected ABBA")
    for r in windows:
        if stem == "planner18":
            require("releases" in r, "missing lifecycle counters")
            if r["cold"]:
                require(r["releases"] == {"isolated": r["n"]}, "unexpected cold release")
            elif not observed:
                require(not r["releases"], "unexpected release during reuse")
        require(45000 <= r["ms"] <= 60000 and r["correct"] == r["n"] > 0, "invalid workload")
        if observed and not r["cold"]:
            require(1 <= r["loads"] < r["n"], "no reuse")
        else:
            require(r["loads"] == (r["n"] if r["cold"] else 1), "unexpected reload")
        require(r.get("mwh") and r["mwh"] > 0 and r.get("checkMw"), "missing second channel")
        require(.5 <= r["checkMw"] / r["mw"] <= 2, "channel disagreement")

    def group(data):
        n = sum(r["n"] for r in data)
        return dict(n=n, ms=sum(r["ms"] for r in data)/n, first_ms=sum(r["first"] for r in data)/n,
                    cpu_ms=sum(r["cpu"] for r in data)/n, mwh=sum(r["mwh"] for r in data)/n,
                    current_mwh=sum(r["checkMw"] * r["ms"] / 3600000 for r in data)/n)

    cold, warm = [group([r for r in windows if r["cold"] == value]) for value in (True, False)]
    audit = [audit_samples(r, folder, stem) for r in windows] if folder else []
    unexpected = [r["window"] for r in windows if not r["cold"] and r["loads"] != 1]
    releases = [r.get("releases") for r in windows]
    passed = not unexpected and not any(r.get("releases") for r in windows if not r["cold"])
    return dict(strict_pass=passed, extra_reload_windows=unexpected, releases=releases,
                cold=cold, warm=warm, audit=audit, reduction_pct={
        k: round((1 - warm[k]/cold[k])*100, 2) for k in cold if k != "n" and cold[k]})


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("file", type=Path)
    parser.add_argument("--suite", choices=["dev", "holdout", "independent", "blind", "long", "power", "timing"], default="dev")
    parser.add_argument("--stem", choices=["planner17", "planner18"], default="planner17")
    parser.add_argument("--sample-dir", type=Path)
    parser.add_argument("--observed", action="store_true",
                        help="Include reloads in descriptive results, flag strict gate violations")
    args = parser.parse_args()
    rows = [json.loads(line) for line in args.file.read_text().splitlines()]
    if args.suite == "power":
        report = power(rows, args.sample_dir, args.observed, args.stem)
    elif args.suite == "long":
        report = long_report(rows)
    elif args.suite == "timing":
        report = timing(rows)
    else:
        report = summarize(rows, {"holdout": 6, "independent": 20}.get(args.suite, 12))
    print(json.dumps(report, indent=2))
