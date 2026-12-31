import unittest

from planner_report import power, summarize, long_report


class PlannerReportTest(unittest.TestCase):
    def test_long_runs_need_same_actions_and_valid_lifecycle(self):
        rows = [dict(case=i, solved=1, matched=3, slots=3, events="A"*(4 + (i % 4)//2),
                     status="ok", elapsed=10, actual=str(i % 4)) for i in range(12)]
        rows += [dict(ms=10, first=5, load=4), dict(ms=8, first=2, load=None),
                 dict(total="complete", releases={})]
        self.assertTrue(long_report(rows)["strict_pass"])
        rows[4]["actual"] = "changed"
        self.assertFalse(long_report(rows)["strict_pass"])
        rows[4]["actual"] = "0"
        rows[-1]["releases"] = {"idle": 1}
        self.assertFalse(long_report(rows)["strict_pass"])

    def test_incomplete_suite(self):
        with self.assertRaises(ValueError):
            summarize([{"case": 0, "solved": 0}], 1)

    def test_power_requires_equal_correct_work(self):
        windows = [dict(window=i, cold=cold, n=n, correct=n, loads=n if cold else 1,
                        ms=45000, first=20000, cpu=120000, mwh=50, mw=4000, checkMw=4100)
                   for i, (cold, n) in enumerate([(True, 10), (False, 40), (False, 40), (True, 10)])]
        rows = windows + [{"state": "done"}]
        counters = [dict(r, releases={"isolated": r["n"]} if r["cold"] else {}) for r in windows] + [rows[-1]]
        self.assertTrue(power(counters, stem="planner18")["strict_pass"])
        counters[1]["releases"] = {"idle": 1}
        with self.assertRaises(ValueError):
            power(counters, stem="planner18")
        self.assertFalse(power(counters, stem="planner18", observed=True)["strict_pass"])
        self.assertAlmostEqual(power(rows)["reduction_pct"]["mwh"], 75)
        observed = power([rows[0], dict(rows[1], loads=2), *rows[2:]], observed=True)
        self.assertFalse(observed["strict_pass"])
        self.assertEqual(observed["extra_reload_windows"], [1])
        for update in (dict(loads=4), dict(correct=39), dict(checkMw=None), dict(checkMw=100)):
            with self.assertRaises(ValueError):
                power([rows[0], dict(rows[1], **update), *rows[2:]])
        with self.assertRaises(ValueError):
            power(rows[:-1])


if __name__ == "__main__":
    unittest.main()
