"""Independently audit a three-round 20, 30 or 45 s CSV. No raw records are uploaded."""
import argparse
import csv
import itertools
from pathlib import Path

ORDER = [0, 2, 1, 1, 0, 2, 2, 1, 0]


def inspect(rows, index, target):
    threads = ORDER[index]
    if any(int(p["threads"]) != threads or int(p["round"]) != index // 3 + 1 for p in rows):
        raise ValueError(f"Unexpected condition in window {index}")
    batches = {int(p["batches"]) for p in rows}
    if len(batches) != 1 or (threads == 0 and batches != {0}) or (threads and min(batches) <= 0):
        raise ValueError(f"Invalid batch count in window {index}")
    times = [int(p["ms"]) for p in rows]
    gaps = [b-a for a, b in zip(times, times[1:])]
    duration = times[-1] - times[0]
    valid = (target - 500 <= duration <= target + 2000 and len(rows) >= 1 + target * 9 // 2500 and
             min(gaps) >= 0 and max(gaps) <= 750 and
             all(p["plugged"] == "0" and p["discharging"] == "true" for p in rows))
    print(index + 1, threads, len(rows), duration, max(gaps, default=0), min(batches), end=" ")
    if not valid:
        print("excluded: supply or sampling")
        return False
    if any(p[k] == "null" for p in rows for k in ("currentUa", "chargeUah")):
        print("no paired current/charge data")
        return False
    current = [int(p["currentUa"]) for p in rows]
    charge = [int(p["chargeUah"]) for p in rows]
    voltage = [int(p["voltageMv"]) for p in rows]
    drop = charge[0] - charge[-1]
    if (drop <= 0 or any(b > a for a, b in zip(charge, charge[1:])) or len(set(current)) < 3 or
            min(current) <= 0 <= max(current) or min(voltage) < 2000 or max(voltage) > 10000):
        print("inconsistent channels")
        return False
    integrated = abs(sum((a+b)*dt/2 for a, b, dt in zip(current, current[1:], gaps))) / 3600000
    ratio = integrated / drop
    print(f"{drop} {integrated:.1f} {ratio:.3f} {len(set(charge))-1}")
    return 0.5 <= ratio <= 2.0


def aligned(rows, target=30000):
    edges = [i for i in range(1, len(rows)) if rows[i]["chargeUah"] != rows[i-1]["chargeUah"]]
    if len(edges) < (4 if target == 45000 else 3):
        return None
    segment = rows[edges[0]:edges[-1]+1]
    def elapsed(samples):
        return int(samples[-1]["ms"]) - int(samples[0]["ms"])
    span = elapsed(segment)
    if span < target / 2:
        return None
    def avg(value):
        return sum((value(a) + value(b)) * (int(b["ms"]) - int(a["ms"])) / 2
                   for a, b in zip(segment, segment[1:])) / span
    drop = int(segment[0]["chargeUah"]) - int(segment[-1]["chargeUah"])
    gauge = drop * avg(lambda p: int(p["voltageMv"])) * 3.6 / span
    current = abs(avg(lambda p: int(p["voltageMv"]) * int(p["currentUa"]) / 1e6))
    if target == 45000:
        counts = [int(r["completed"]) for r in rows]
        if counts[0] != 0 or counts[-1] != int(rows[0]["batches"]) or sorted(counts) != counts:
            raise ValueError("Invalid batch progress")
        completed = counts[edges[-1]] - counts[edges[0]]
        if counts[-1] and not completed:
            return None
        return gauge, current, span, completed
    return gauge, current, elapsed(rows), int(rows[0]["batches"])


def paired(groups, valid, target):
    from statistics import median
    errors = []
    directions = []
    for i in range(0, 9, 3):
        if not all(valid[i:i+3]):
            continue
        data = {ORDER[k]: aligned(rows, target) for k, rows in groups[i:i+3]}
        if any(v is None for v in data.values()):
            print(i//3+1, "insufficient gauge updates")
            continue
        deviation = [abs(current / gauge - 1) for gauge, current, _, _ in data.values()]
        errors.extend(deviation)
        def saving(k):
            def cost(t):
                return (data[t][k] - data[0][k]) * data[t][2] / data[t][3]
            a, b = cost(1), cost(2)
            return 100 * (1 - a/b) if min(a, b) > 0 else None
        a, b = saving(0), saving(1)
        print("round", i//3+1, "max relative error", round(max(deviation), 4), "savings %", a, b)
        if a is not None and b is not None:
            directions.append(max(deviation) <= .2 and a*b > 0)
    if errors:
        print("median relative error", round(median(errors), 4))
    print("aligned and same sign", sum(directions), "/ 3, comparable", len(directions))


def audit(path, target=20000):
    with path.open() as source:
        groups = [(int(k), list(g)) for k, g in itertools.groupby(csv.DictReader(source), lambda p: p["window"])]
    if [k for k, _ in groups] != list(range(9)):
        raise ValueError("Expected nine ordered windows")
    print("window threads samples ms maxGapMs batches dropUAh integratedUAh ratio counterUpdates")
    valid = [inspect(rows, i, target) for i, rows in groups]
    complete = sum(all(valid[i:i+3]) for i in (0, 3, 6))
    print(f"Complete current/charge comparisons: {complete}/3")
    if target >= 30000:
        paired(groups, valid, target)
    return complete


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv", type=Path)
    parser.add_argument("--seconds", type=int, choices=(20, 30, 45), default=20)
    args = parser.parse_args()
    if audit(args.csv, args.seconds * 1000) < 2:
        raise SystemExit(1)
