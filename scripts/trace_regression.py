"""Build isolated test APKs, run the Trace regression suite and archive its report."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess

ROOT = Path(__file__).resolve().parents[1]
BASELINE = ROOT / "app/src/androidTest/assets/trace-baseline.json"
OUTPUT = ROOT / "build/reports/trace"
PACKAGE = "com.wilin.asagent.bench"


def check_report(report):
    baseline = json.loads(BASELINE.read_text())
    if not baseline["metricsUs"] or set(report.get("metrics", {})) != set(baseline["metricsUs"]):
        raise RuntimeError("Missing or unexpected regression metrics")
    if report.get("scenario") != baseline["scenario"] or report.get("status") != "pass":
        raise RuntimeError("Trace regression or incomplete run: " + str(report.get("violations")))
    for name, reference in baseline["metricsUs"].items():
        metric = report["metrics"][name]
        values = metric["samplesUs"]
        if len(values) != 3 or any(type(v) is not int or v <= 0 for v in values):
            raise RuntimeError("Invalid samples for " + name)
        median = sorted(values)[1]
        limit = int(reference * (1 + baseline["tolerance"]))
        if median != metric["medianUs"] or median > limit or limit != metric["limitUs"]:
            raise RuntimeError(f"{name}: median {median} us, budget {limit} us")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--trace-only", action="store_true", help="Build isolated Kotlin-only emulator APKs")
    parser.add_argument("--serial", default=os.getenv("ANDROID_SERIAL"))
    parser.add_argument("--check", type=Path, help="Validate a captured report without a device")
    args = parser.parse_args()
    if args.check:
        check_report(json.loads(args.check.read_text()))
        return
    if not args.serial:
        parser.error("Provide --serial or ANDROID_SERIAL for a dedicated test device")
    sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
    adb = shutil.which("adb") or str(Path(sdk or Path.home() / "Library/Android/sdk") / "platform-tools/adb")
    device = [adb, "-s", args.serial]
    OUTPUT.mkdir(parents=True, exist_ok=True)
    path = OUTPUT / "trace.json"
    path.write_text('{"status":"running"}')
    flags = ["-PtraceOnly"] if args.trace_only else []
    subprocess.run(["./gradlew", "-PisolatedBench", *flags, ":app:assembleDebug", ":app:assembleDebugAndroidTest"],
                   cwd=ROOT, check=True)
    for folder, package in [("debug", PACKAGE), ("androidTest/debug", PACKAGE + ".test")]:
        directory = ROOT / "app/build/outputs/apk" / folder
        info = json.loads((directory / "output-metadata.json").read_text())
        if info["applicationId"] != package:
            raise RuntimeError("Unexpected application ID")
        subprocess.run(device + ["install", "-r", "-t", str(directory / info["elements"][0]["outputFile"])],
                       check=True, timeout=120)
    run = subprocess.run(device + ["shell", "am", "instrument", "-w", "-e", "class",
        "com.wilin.asagent.TraceDeviceTest", PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=150)
    (OUTPUT / "instrumentation.txt").write_text(run.stdout)
    print(run.stdout)
    raw = subprocess.check_output(device + ["exec-out", "run-as", PACKAGE, "cat", "files/trace.json"], timeout=15)
    report = json.loads(raw)
    path.write_bytes(raw)
    print(path)
    if os.getenv("GITHUB_STEP_SUMMARY") and "metrics" in report:
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary:
            print("### Android Trace", report.get("status"), file=summary)
            print(report.get("device"), "API", report.get("sdk"), file=summary)
            print("| Metric | Median ms | Budget ms | Result |", file=summary)
            print("|---|---:|---:|---|", file=summary)
            for name, m in report["metrics"].items():
                verdict = "FAIL" if m["medianUs"] > m["limitUs"] else "PASS"
                if verdict == "FAIL" and re.fullmatch(r"[a-zA-Z0-9]+", name):
                    print(f"::error::Trace {name} median {int(m['medianUs'])} us exceeds {int(m['limitUs'])} us")
                print(f"| {name} | {m['medianUs']/1000:.3f} | {m['limitUs']/1000:.3f} | {verdict} |",
                      file=summary)
    if run.returncode or not re.search(r"(?m)^OK \(1 test\)", run.stdout):
        raise RuntimeError("Instrumentation failed")
    check_report(report)


if __name__ == "__main__":
    main()
