from pathlib import Path
import sys
import tempfile
import unittest

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPTS_DIR = REPO_ROOT / "scripts"
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

from jaamsim_kpi import (
    _clean_num,
    aggregate_replications,
    format_kpi_report,
    parse_rep,
    stage_cfg_with_data_files,
    summarize_kpis,
    summarize_samples_ci,
    t_critical_95,
)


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

    def test_sim_entities_thresholds_ci_and_staging(self):
        rep = "\n".join([
            "Simulation\tPresentSimulationTime\t15.0\td",
            "Simulation\tRunDuration\t15.0\td",
            "Simulation\tInitializationDuration\t3.0\td",
            "*** SimEntity ***",
            "Entity1\ttotal_created\t100.0\t-",
            "Entity1\ttotal_shipped\t92.0\t-",
            "Entity1\ttotal_rejected\t3.0\t-",
            "*** TimeSeriesThreshold ***",
            "SchedThresh_Process\tOpenFraction\t0.3333333333\t-",
            "*** ExpressionThreshold ***",
            "OpenThresh_Cutting\tOpenFraction\t0.95\t-",
            "*** EntitySink ***",
            "FinishedSink\tNumberAdded\t92.0\t-",
            "FinishedSink\tNumberProcessed\t92.0\t-",
            "*** Server ***",
            "QualityInspection\tUtilisation\t0.4\t-",
            "QualityInspection\tNumberAdded\t95.0\t-",
            "QualityInspection\tNumberProcessed\t95.0\t-",
            "*** Statistics ***",
            "LeadTimeStats\tNumberProcessed\t92.0\t-",
            "LeadTimeStats\tSampleAverage\t120.0\tmin",
        ])
        kpis = summarize_kpis(parse_rep(rep))
        self.assertEqual(kpis["sim_entities"]["Entity1"]["total_created"], 100.0)
        self.assertEqual(kpis["sim_entities"]["Entity1"]["total_shipped"], 92.0)
        self.assertEqual(kpis["sim_entities"]["Entity1"]["total_rejected"], 3.0)
        self.assertAlmostEqual(kpis["thresholds"]["SchedThresh_Process"]["open_fraction"], 1.0 / 3.0, places=6)
        self.assertAlmostEqual(kpis["thresholds"]["OpenThresh_Cutting"]["open_fraction"], 0.95)

        t19 = t_critical_95(19)
        self.assertAlmostEqual(t19, 2.093, places=3)
        ci = summarize_samples_ci([10.0, 12.0, 14.0])
        self.assertEqual(ci["n"], 3)
        self.assertAlmostEqual(ci["mean"], 12.0)
        self.assertAlmostEqual(ci["std"], 2.0)
        self.assertAlmostEqual(ci["ci_high"] - ci["mean"], ci["ci_half"], places=9)

        agg = aggregate_replications([kpis, kpis])
        self.assertEqual(agg["replications"], 2)
        self.assertEqual(agg["total_completed"]["n"], 2)
        self.assertAlmostEqual(agg["sinks"]["FinishedSink"]["mean"], 92.0)

        with tempfile.TemporaryDirectory() as td:
            src_dir = Path(td) / "src"
            dst_dir = Path(td) / "dst"
            src_dir.mkdir()
            dst_dir.mkdir()
            (src_dir / "general_params.txt").write_text("5 0.55\n", encoding="utf-8")
            (src_dir / "production_params.txt").write_text("1 3\n", encoding="utf-8")
            cfg = src_dir / "model.cfg"
            cfg.write_text(
                "Define FileToVector { V1 }\n"
                "V1 DataFile { 'general_params.txt' }\n"
                "Define FileToMatrix { M1 }\n"
                "M1 DataFile { 'production_params.txt' }\n",
                encoding="utf-8",
            )
            staged = stage_cfg_with_data_files(cfg, dst_dir)
            self.assertTrue(staged.is_file())
            self.assertTrue((dst_dir / "general_params.txt").is_file())
            self.assertTrue((dst_dir / "production_params.txt").is_file())


if __name__ == "__main__":
    unittest.main()
