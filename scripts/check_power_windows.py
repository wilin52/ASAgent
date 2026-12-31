"""Independently audit a three-round 20 s CSV. No raw records are uploaded."""
import argparse
import csv
import itertools
from pathlib import Path

ORDER = [0, 2, 1, 1, 0, 2, 2, 1, 0]


def inspect(rows, index):
    threads = ORDER[index]
    if any(int(p["threads"]) != threads or int(p["round"]) != index // 3 + 1 for p in rows):
        raise ValueError(f"Unexpected condition in window {index}")
    batches = {int(p["batches"]) for p in rows}
    if len(batches) != 1 or (threads == 0 and batches != {0}) or (threads and min(batches) <= 0):
        raise ValueError(f"Invalid batch count in window {index}")
    times = [int(p["ms"]) for p in rows]
    gaps = [b-a for a, b in zip(times, times[1:])]
    duration = times[-1] - times[0]
    valid = (19500 <= duration <= 22000 and len(rows) >= 73 and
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


def audit(path):
    with path.open() as source:
        groups = [(int(k), list(g)) for k, g in itertools.groupby(csv.DictReader(source), lambda p: p["window"])]
    if [k for k, _ in groups] != list(range(9)):
        raise ValueError("Expected nine ordered windows")
    print("window threads samples ms maxGapMs batches dropUAh integratedUAh ratio counterUpdates")
    valid = [inspect(rows, i) for i, rows in groups]
    complete = sum(all(valid[i:i+3]) for i in (0, 3, 6))
    print(f"Complete current/charge comparisons: {complete}/3")
    return complete


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv", type=Path)
    if audit(parser.parse_args().csv) < 2:
        raise SystemExit(1)
