import json
import unittest
from trace_regression import quality, balanced_comparison, HOSTED, check_report, compare_hosted


def fixture(factor):
    profile = json.loads(HOSTED.read_text())
    metrics = {}
    for name, value in profile["metricsUs"].items():
        center = int(value * factor)
        metrics[name] = dict(medianUs=center, baselineUs=value, limitUs=int(value * 1.5),
                             samplesUs=[center, center - 3, center + 1, center * 8, center - 1])
    return dict(scenario=profile["scenario"], status="pass", device="fake", sdk=36, metrics=metrics)


class TraceTest(unittest.TestCase):
    def test_outlier_and_relative_limit(self):
        comparison, errors = compare_hosted(fixture(1), fixture(1))
        self.assertFalse(errors)
        self.assertEqual(1, comparison["elapsedP95"]["candidateMadUs"])
        self.assertEqual(6, len(compare_hosted(fixture(.5), fixture(.8))[1]))

    def test_invalid(self):
        for key, value in [("samplesUs", [1, 2, 3]), ("baselineUs", 1),
                           ("limitUs", 9999999), ("medianUs", 1)]:
            report = fixture(1)
            report["metrics"]["elapsedP95"][key] = value
            with self.assertRaises(RuntimeError):
                check_report(report, HOSTED)
        with self.assertRaises(RuntimeError):
            check_report(fixture(1.51), HOSTED)
        with self.assertRaises(RuntimeError):
            compare_hosted(fixture(1), dict(fixture(1), sdk=37))

    def test_balanced_order_and_noise(self):
        rows = balanced_comparison([fixture(1), fixture(.8), fixture(.6), fixture(.4)])
        self.assertTrue(all(r["unstable"] and not r["regression"] for r in rows.values()))
        rows = balanced_comparison([fixture(.5), fixture(.8), fixture(.9), fixture(.5)])
        self.assertTrue(all(r["regression"] for r in rows.values()))
        with self.assertRaises(RuntimeError):
            balanced_comparison([fixture(1)] * 3)

    def test_caps_use_only_historical_reference_runs(self):
        profile = json.loads(HOSTED.read_text())
        for key, ref in profile["metricsUs"].items():
            self.assertEqual(ref, max(r[key] for r in profile["referenceRuns"].values()))

    def test_noise_cannot_override_regression(self):
        self.assertEqual("stable", quality(balanced_comparison([fixture(1)] * 4)))
        rows = balanced_comparison([fixture(1), fixture(.8), fixture(.6), fixture(.4)])
        self.assertEqual("unstable", quality(rows))
        rows["processingP95"]["regression"] = True
        self.assertEqual("regression", quality(rows))
