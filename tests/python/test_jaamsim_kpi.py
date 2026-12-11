from pathlib import Path
import sys
import unittest

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPTS_DIR = REPO_ROOT / "scripts"
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

from jaamsim_kpi import _clean_num, format_kpi_report, parse_rep, summarize_kpis


class JaamSimKpiTest(unittest.TestCase):
    def test_parse_merges_repeated_sections_converts_units_and_filters_nonfinite(self):
        rep = "\n".join([
            "Simulation\tPresentSimulationTime\t1.0\th",
            "Simulation\tRunDuration\t0.5\th",
            "Simulation\tInitializationDuration\t5.0\tmin",
            "*** EntityGenerator ***",
            "Start\tNumberAdded\t10.0\t-",
            "Start\tNumberProcessed\t10.0\t-",
            "*** Server ***",
            "Work\tUtilisation\t0.4\t-",
            "Work\tAvailability\t0.95\t-",
            "Work\tNumberAdded\t10.0\t-",
            "Work\tNumberProcessed\t10.0\t-",
            "*** Queue ***",
            "Queue_Work\tNumberAdded\t10.0\t-",
            "Queue_Work\tNumberProcessed\t10.0\t-",
            "Queue_Work\tQueueLengthAverage\t0.5\t-",
            "Queue_Work\tQueueLengthMaximum\t2.0\t-",
            "Queue_Work\tAverageQueueTime\t120.0\ts",
            "Queue_Work\tNumberReneged\t0.0\t-",
            "*** Server ***",
            "Cell.InnerWork\tUtilisation\t0.25\t-",
            "Cell.InnerWork\tNumberAdded\t10.0\t-",
            "Cell.InnerWork\tNumberProcessed\t10.0\t-",
            "*** Queue ***",
            "Cell.Queue_InnerWork\tNumberAdded\t10.0\t-",
            "Cell.Queue_InnerWork\tNumberProcessed\t10.0\t-",
            "Cell.Queue_InnerWork\tQueueLengthAverage\t0.0\t-",
            "Cell.Queue_InnerWork\tQueueLengthMaximum\t0.0\t-",
            "Cell.Queue_InnerWork\tAverageQueueTime\tInfinity\ts",
            "Cell.Queue_InnerWork\tNumberReneged\tNaN\t-",
            "*** EntitySink ***",
            "End\tNumberAdded\t10.0\t-",
            "End\tNumberProcessed\t10.0\t-",
            "*** Resource ***",
            "Staff\tUnitsSeized\t10.0\t-",
            "Staff\tUnitsReleased\t10.0\t-",
            "Staff\tUnitsInUseAverage\t0.4\t-",
            "Staff\tUnitsInUseMaximum\t1.0\t-",
            "*** Statistics ***",
            "CycleStats\tNumberProcessed\t10.0\t-",
            "CycleStats\tSampleMinimum\t10.0\ts",
            "CycleStats\tSampleAverage\t250.0\tms",
            "CycleStats\tSampleMaximum\t1.0\tmin",
        ])
        parsed = parse_rep(rep)
        self.assertEqual(parsed["simulation"]["RunDuration"], 1800.0)
        self.assertEqual(parsed["simulation"]["InitializationDuration"], 300.0)
        self.assertIn("Work", parsed["classes"]["Server"])
        self.assertIn("Cell.InnerWork", parsed["classes"]["Server"])
        self.assertIsNone(_clean_num(float("nan")))
        self.assertIsNone(_clean_num(float("inf")))

        kpis = summarize_kpis(parsed)
        self.assertEqual(kpis["throughput"]["total_completed"], 10.0)
        self.assertAlmostEqual(kpis["throughput"]["rate_per_hour"], 20.0)
        self.assertAlmostEqual(kpis["activities"]["Work"]["utilisation_pct"], 40.0)
        self.assertAlmostEqual(kpis["activities"]["Cell.InnerWork"]["utilisation_pct"], 25.0)
        self.assertAlmostEqual(kpis["queues"]["Queue_Work"]["avg_wait_s"], 120.0)
        self.assertIsNone(kpis["queues"]["Cell.Queue_InnerWork"]["avg_wait_s"])
        self.assertEqual(kpis["queues"]["Cell.Queue_InnerWork"]["reneged"], 0.0)
        self.assertAlmostEqual(kpis["statistics"]["CycleStats"]["avg"], 0.25)

        report = format_kpi_report("unit-test.cfg", kpis)
        self.assertIn("unit-test.cfg (run=1800.0s, warmup=300.0s)", report)
        self.assertIn("Throughput : total=10 (20.0/h)", report)
        self.assertIn("Cell.InnerWork[Server] done=10 util=25.0%", report)


if __name__ == "__main__":
    unittest.main()
