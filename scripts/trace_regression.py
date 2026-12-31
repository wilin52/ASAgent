"""Build isolated test APKs, run the Trace regression suite and archive its report."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
from statistics import median as midpoint

ROOT = Path(__file__).resolve().parents[1]
BASELINE = ROOT / "app/src/androidTest/assets/trace-baseline.json"
OUTPUT = ROOT / "build/reports/trace"
if os.getenv("TRACE_SERIES") in ("initial", "repeat"):
    OUTPUT = OUTPUT / os.environ["TRACE_SERIES"]
PACKAGE = "com.wilin.asagent.bench"


HOSTED = BASELINE.with_name("trace-hosted.json")


def check_report(report, profile=BASELINE):
    baseline = json.loads(profile.read_text())
    if not baseline["metricsUs"] or set(report.get("metrics", {})) != set(baseline["metricsUs"]):
        raise RuntimeError("Missing or unexpected regression metrics")
    if report.get("scenario") != baseline["scenario"] or report.get("status") != "pass":
        raise RuntimeError("Trace regression or incomplete run: " + str(report.get("violations")))
    for name, reference in baseline["metricsUs"].items():
        metric = report["metrics"][name]
        values = metric["samplesUs"]
        if len(values) != baseline.get("rounds", 3) or any(type(v) is not int or v <= 0 for v in values):
            raise RuntimeError("Invalid samples for " + name)
        median = midpoint(values)
        limit = int(reference * (1 + baseline["tolerance"]))
        if metric["baselineUs"] != reference or median != metric["medianUs"] or median > limit or limit != metric["limitUs"]:
            raise RuntimeError(f"{name}: median {median} us, budget {limit} us")


def compare_hosted(reference, candidate, annotate=False):
    for report in (reference, candidate):
        check_report(report, HOSTED)
    if reference["device"] != candidate["device"] or reference["sdk"] != candidate["sdk"] or candidate["sdk"] != 36:
        raise RuntimeError("Mismatched emulator profiles")
    tolerance = json.loads(HOSTED.read_text())["relativeTolerance"]
    comparison = {}
    errors = []
    for name, row in reference["metrics"].items():
        before = row["medianUs"]
        after = candidate["metrics"][name]["medianUs"]
        limit = int(before * (1 + tolerance))
        def mad(metric):
            return midpoint(abs(v - metric["medianUs"]) for v in metric["samplesUs"])
        comparison[name] = dict(referenceUs=before, candidateUs=after, limitUs=limit,
                                referenceMadUs=mad(row), candidateMadUs=mad(candidate["metrics"][name]),
                                deltaPercent=round(100 * (after / before - 1), 2))
        message = f"Trace {name}: reference {before} us, candidate {after} us, relative limit {limit} us"
        if annotate:
            print(("::error::" if after > limit else "::notice::") + message)
        if annotate and (after * 2 < before or mad(row) * 4 > before or
                         mad(candidate["metrics"][name]) * 4 > after):
            print(f"::warning::Trace {name}: high dispersion or large speedup. Check run order and runner load before updating the baseline.")
        if after > limit:
            errors.append(name)
    return comparison, errors


def publish_comparison(reference, candidate):
    comparison, errors = compare_hosted(reference, candidate, annotate=True)
    (OUTPUT / "comparison.json").write_text(json.dumps(comparison, indent=2))
    if os.getenv("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary:
            print("| Metric | Change % | Reference MAD µs | Candidate MAD µs |", file=summary)
            print("|---|---:|---:|---:|", file=summary)
            for name, m in comparison.items():
                print(f"| {name} | {m['deltaPercent']} | {m['referenceMadUs']} | {m['candidateMadUs']} |", file=summary)
    if errors:
        raise RuntimeError("Paired regression: " + str(errors))


def balanced_comparison(reports):
    # Two matched runs, with the execution order reversed for the second pair.
    if len(reports) != 4:
        raise RuntimeError("Expected reference, candidate, candidate, reference")
    a, b, c, d = reports
    first, _ = compare_hosted(a, b)
    second, _ = compare_hosted(d, c)
    if a["device"] != d["device"]:
        raise RuntimeError("Device changed between pairs")
    result = {}
    tolerance = json.loads(HOSTED.read_text())["relativeTolerance"]
    for name, left in first.items():
        right = second[name]
        before = (left["referenceUs"] + right["referenceUs"]) / 2
        after = (left["candidateUs"] + right["candidateUs"]) / 2
        ratios = [x["candidateUs"] / x["referenceUs"] for x in (left, right)]
        noise = max(x[key+"MadUs"] / x[key+"Us"] for x in (left, right)
                    for key in ("reference", "candidate"))
        drift = max(left["referenceUs"], right["referenceUs"]) / min(left["referenceUs"], right["referenceUs"])
        unstable = noise > .25 or drift > 1.5 or max(ratios) / min(ratios) > 1.5 or after < before * .5
        result[name] = dict(referenceUs=before, candidateUs=after, limitUs=int(before * (1+tolerance)),
                            ratios=ratios, maxRelativeMad=noise, referenceDrift=drift,
                            unstable=unstable, regression=after > before * (1+tolerance),
                            pairs=[left, right])
    return result


def quality(rows):
    if any(row["regression"] for row in rows.values()):
        return "regression"
    return "unstable" if any(row["unstable"] for row in rows.values()) else "stable"


def publish_balanced():
    rows = balanced_comparison([json.loads((OUTPUT / (key + "-trace.json")).read_text())
                                for key in ("a1", "b1", "b2", "a2")])
    (OUTPUT / "comparison.json").write_text(json.dumps(rows, indent=2))
    state = quality(rows)
    (OUTPUT / "quality.txt").write_text(state)
    if os.getenv("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary:
            print(f"### ABBA {OUTPUT.name} · {state}", file=summary)
            print("| Metric | Reference ms | Candidate ms | Relative MAD | Drift |", file=summary)
            print("|---|---:|---:|---:|---:|", file=summary)
            for name, row in rows.items():
                print(f"| {name} | {row['referenceUs']/1000:.3f} | {row['candidateUs']/1000:.3f} | "
                      f"{row['maxRelativeMad']:.1%} | {row['referenceDrift']:.2f} |", file=summary)
    for key, row in rows.items():
        level = "error" if row["regression"] else "warning" if row["unstable"] else "notice"
        print(f"::{level}::{OUTPUT.name} Trace {key} reference {row['referenceUs']} us candidate {row['candidateUs']} us "
              f"relative MAD {row['maxRelativeMad']:.3f} reference drift {row['referenceDrift']:.2f} "
              f"ratios {row['ratios'][0]:.2f}/{row['ratios'][1]:.2f}")
    if state == "regression":
        raise RuntimeError("Order-balanced regression")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--trace-only", action="store_true", help="Build isolated Kotlin-only emulator APKs")
    parser.add_argument("--serial", default=os.getenv("ANDROID_SERIAL"))
    parser.add_argument("--check", type=Path, help="Validate a captured report without a device")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--reference-app", type=Path, help="Measure a prebuilt reference app with the current test APK")
    mode.add_argument("--compare-hosted", action="store_true", help="Require both the API 36 cap and a paired comparison")
    parser.add_argument("--slot", choices=("a1", "b1", "b2", "a2"))
    args = parser.parse_args()
    if args.slot and (args.slot.startswith("a") != bool(args.reference_app) or
                      args.slot.startswith("b") != args.compare_hosted):
        parser.error("A slots require the fixed reference and B slots the candidate")
    hosted = args.reference_app is not None or args.compare_hosted
    profile = HOSTED if hosted else BASELINE
    if args.check:
        if hosted:
            parser.error("--check validates the local profile only")
        check_report(json.loads(args.check.read_text()))
        return
    if not args.serial:
        parser.error("Provide --serial or ANDROID_SERIAL for a dedicated test device")
    sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
    adb = shutil.which("adb") or str(Path(sdk or Path.home() / "Library/Android/sdk") / "platform-tools/adb")
    device = [adb, "-s", args.serial]
    OUTPUT.mkdir(parents=True, exist_ok=True)
    prefix = "reference-" if args.reference_app else ""
    if args.slot:
        prefix = args.slot + "-"
    path = OUTPUT / (prefix + "trace.json")
    path.write_text('{"status":"running"}')
    flags = ["-PtraceOnly"] if args.trace_only else []
    subprocess.run(["./gradlew", "-PisolatedBench", *flags, ":app:assembleDebug", ":app:assembleDebugAndroidTest"],
                   cwd=ROOT, check=True)
    for folder, package in [("debug", PACKAGE), ("androidTest/debug", PACKAGE + ".test")]:
        source = args.reference_app if args.reference_app and folder == "debug" else ROOT
        directory = source / "app/build/outputs/apk" / folder
        info = json.loads((directory / "output-metadata.json").read_text())
        if info["applicationId"] != package:
            raise RuntimeError("Unexpected application ID")
        subprocess.run(device + ["install", "-r", "-t", str(directory / info["elements"][0]["outputFile"])],
                       check=True, timeout=120)
    if hosted:
        # Both versions use the same ART mode. Keep this outside the measured rounds.
        for package in (PACKAGE, PACKAGE + ".test"):
            result = subprocess.run(device + ["shell", "cmd", "package", "compile", "-f", "-m", "speed", package],
                                    capture_output=True, text=True, timeout=120)
            (OUTPUT / (prefix + package + ".compile.txt")).write_text(result.stdout + result.stderr)
            if result.returncode or "Success" not in result.stdout:
                raise RuntimeError(f"ART compilation failed for {package} in {prefix}")
    options = ["-e", "profile", "hosted"] if hosted else []
    run = subprocess.run(device + ["shell", "am", "instrument", "-w", *options, "-e", "class",
        "com.wilin.asagent.TraceDeviceTest", PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=210)
    (OUTPUT / (prefix + "instrumentation.txt")).write_text(run.stdout)
    print(run.stdout)
    raw = subprocess.check_output(device + ["exec-out", "run-as", PACKAGE, "cat", "files/trace.json"], timeout=15)
    report = json.loads(raw)
    path.write_bytes(raw)
    print(path)
    if os.getenv("GITHUB_STEP_SUMMARY") and "metrics" in report:
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary:
            print("### Android Trace", prefix, report.get("status"), file=summary)
            print(report.get("device"), "API", report.get("sdk"), file=summary)
            print("| Metric | Median ms | Budget ms | Result |", file=summary)
            print("|---|---:|---:|---|", file=summary)
            for name, m in report["metrics"].items():
                verdict = "FAIL" if m["medianUs"] > m["limitUs"] else "PASS"
                if verdict == "FAIL" and re.fullmatch(r"[a-zA-Z0-9]+", name):
                    print(f"::error::{OUTPUT.name} {prefix}Trace {name} median {int(m['medianUs'])} us exceeds {int(m['limitUs'])} us")
                print(f"| {name} | {m['medianUs']/1000:.3f} | {m['limitUs']/1000:.3f} | {verdict} |",
                      file=summary)
    if run.returncode or not re.search(r"(?m)^OK \(1 test\)", run.stdout):
        raise RuntimeError("Instrumentation failed")
    check_report(report, profile)
    if args.slot == "a2":
        publish_balanced()
    elif args.compare_hosted and not args.slot:
        publish_comparison(json.loads((OUTPUT / "reference-trace.json").read_text()), report)


if __name__ == "__main__":
    main()
