"""Run and evaluate the Wood Workshop 4.0 experiment across S0-S4 (specs or OpenRouter LLM mode)."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import csv
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parent.parent
FRONTEND_DIR = REPO_ROOT / "frontend"
SCRIPTS_DIR = REPO_ROOT / "scripts"

for d in (FRONTEND_DIR, SCRIPTS_DIR):
    if str(d) not in sys.path:
        sys.path.insert(0, str(d))

from build_local import build_classpath, compile_project, discover_java, discover_plugins_dir, run_java  # noqa: E402
from compiler import compile_models  # noqa: E402
from jaamsim_kpi import discover_jaamsim_exe, parse_rep, stage_cfg_with_data_files, summarize_kpis, summarize_samples_ci  # noqa: E402
from llm_client import propose  # noqa: E402
from schema import parse, validate  # noqa: E402

SCENARIOS = [
    ("S0", "S0 - Baseline", HERE / "specs" / "s0_baseline.json", HERE / "prose" / "s0_baseline.txt", 0),
    ("S1", "S1 - Demand +25%", HERE / "specs" / "s1_demand_plus25.json", HERE / "prose" / "s1_demand_plus25.txt", 0),
    ("S2", "S2 - More labor", HERE / "specs" / "s2_more_labor.json", HERE / "prose" / "s2_more_labor.txt", 15),
    ("S3", "S3 - Extra red booth", HERE / "specs" / "s3_extra_red_booth.json", HERE / "prose" / "s3_extra_red_booth.txt", 65),
    ("S4", "S4 - Proposal", HERE / "specs" / "s4_improvement.json", HERE / "prose" / "s4_improvement.txt", 80),
]

OBS_DAYS = 12.0  # 15 simulated days minus 3-day warm-up


def _ensure_compiled(build_dir, plugins_dir=None):
    plugins = discover_plugins_dir(REPO_ROOT, plugins_dir)
    main_cls = build_dir / "com" / "yourorg" / "main" / "Main.class"
    if not main_cls.is_file():
        return compile_project(REPO_ROOT, plugins_dir=plugins, build_dir=build_dir, clean=True)
    cp_entries = build_classpath(REPO_ROOT, plugins)
    return {
        "java_exe": discover_java(REPO_ROOT, plugins),
        "plugins_dir": plugins,
        "build_dir": build_dir,
        "test_cp": os.pathsep.join([build_dir.as_posix(), *cp_entries]),
    }


def _read_runs_manifest(prefix_path):
    manifest = Path(str(prefix_path) + ".runs.txt")
    lines = [line.strip() for line in manifest.read_text(encoding="utf-8").splitlines() if line.strip()]
    return [Path(line.split("\t")[-1]) for line in lines if not line.startswith("#") and line.endswith(".cfg")]


def _run_cfg_raw(exe, cfg_path, timeout=30):
    import tempfile
    tmp = Path(tempfile.mkdtemp(prefix="ww-rep-"))
    try:
        dst = stage_cfg_with_data_files(cfg_path, tmp)
        res = subprocess.run([str(exe), "-h", str(dst.resolve())], capture_output=True, text=True, timeout=timeout)
        log_file = dst.with_suffix(".log")
        rep_file = dst.with_suffix(".rep")
        log_txt = log_file.read_text(encoding="utf-8", errors="replace").strip() if log_file.exists() else ""
        rep_txt = rep_file.read_text(encoding="utf-8", errors="replace") if rep_file.exists() else ""
        if res.returncode != 0 or log_txt or "PresentSimulationTime" not in rep_txt:
            raise RuntimeError(f"JaamSim failed on {cfg_path.name} (rc={res.returncode}):\n{log_txt}\n{res.stderr}")
        return summarize_kpis(parse_rep(rep_txt))
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def _extract_rep_metrics(scenario_id, rep_idx, kpis, spec):
    sinks = kpis["throughput"]["sinks"]
    finished = sinks.get("FinishedSink", {}).get("completed", 0.0)
    rejected = sinks.get("RejectedSink", {}).get("completed", 0.0)
    completed = finished + rejected
    rework_count = kpis["activities"].get("MarkRework", {}).get("processed", 0.0)

    open_frac = (
        kpis.get("thresholds", {})
        .get("SchedThresh_Process", {})
        .get("open_fraction")
        or (1.0 / 3.0)
    )

    painters_cap = 2
    for r in spec.get("resources", []):
        if r["id"] == "Painters":
            painters_cap = r.get("capacity", 2)
    for ef in spec.get("external_files", []):
        if ef["id"] == "ParamsMat" and len(ef["data"]) >= 2:
            painters_cap = ef["data"][1][1]

    painters_avg_use = kpis["resources"].get("Painters", {}).get("avg_in_use", 0.0)
    painter_util_cal_pct = 100.0 * painters_avg_use / painters_cap if painters_cap > 0 else 0.0
    painter_util_op_pct = painter_util_cal_pct / open_frac if open_frac > 0 else 0.0

    # Weighted average wait across RedBooth / RedBooth2
    red_queues = [q for q in ("Queue_RedBooth", "Queue_RedBooth2") if q in kpis["queues"]]
    red_proc_total = sum(kpis["queues"][q]["processed"] for q in red_queues)
    if red_proc_total > 0:
        red_wait_s = sum((kpis["queues"][q]["avg_wait_s"] or 0.0) * kpis["queues"][q]["processed"] for q in red_queues) / red_proc_total
    else:
        red_wait_s = 0.0
    green_wait_s = kpis["queues"].get("Queue_GreenBooth", {}).get("avg_wait_s") or 0.0

    red_booths = [a for a in ("RedBooth", "RedBooth2") if a in kpis["activities"]]
    red_avail_pct = (
        sum(kpis["activities"][a].get("availability_pct", 100.0) for a in red_booths) / len(red_booths)
        if red_booths else 100.0
    )
    red_unplanned_h = sum(
        kpis["downtimes"].get(dt, {}).get("downtime_s", 0.0)
        for dt in ("RedBreakdown", "RedBreakdown2")
    ) / (3600.0 * max(1, len(red_booths)))
    red_sched_h = sum(
        kpis["downtimes"].get(dt, {}).get("downtime_s", 0.0)
        for dt in ("RedScheduledMaint", "RedScheduledMaint2")
    ) / (3600.0 * max(1, len(red_booths)))

    lead_s = kpis["statistics"].get("LeadTimeStats", {}).get("avg") or 0.0
    wip_avg = kpis["expression_statistics"].get("WIPStats", {}).get("avg") or 0.0
    wip_final = kpis["expression_statistics"].get("WIPStats", {}).get("value") or 0.0

    se = kpis.get("sim_entities", {}).get("Entity1", {})
    total_created = se.get("total_created", 0.0)
    total_shipped = se.get("total_shipped", 0.0)
    total_rejected = se.get("total_rejected", 0.0)
    balance_diff = abs(total_created - (total_shipped + total_rejected + wip_final))

    cut_act = kpis["activities"].get("Cutting", {})
    cut_q = kpis["queues"].get("Queue_Cutting", {})
    fork_q = kpis["queues"].get("Queue_ForkliftTransport", {})
    fork_res = kpis["resources"].get("Forklift", {})
    green_act = kpis["activities"].get("GreenBooth", {})
    red_util_op_pct = (
        sum(kpis["activities"][a].get("utilisation_pct", 0.0) for a in red_booths) / max(1, len(red_booths))
    ) / open_frac

    return {
        "scenario": scenario_id,
        "replication": rep_idx,
        "conforming_per_day": finished / OBS_DAYS,
        "mean_lead_time_min": lead_s / 60.0,
        "mean_wip_panels": wip_avg,
        "red_paint_wait_min": red_wait_s / 60.0,
        "green_paint_wait_min": green_wait_s / 60.0,
        "painter_util_op_pct": painter_util_op_pct,
        "painter_util_cal_pct": painter_util_cal_pct,
        "red_booth_avail_pct": red_avail_pct,
        "red_unplanned_dt_h": red_unplanned_h,
        "red_sched_dt_h": red_sched_h,
        "rework_rate_pct": (100.0 * rework_count / completed) if completed > 0 else 0.0,
        "final_rejection_rate_pct": (100.0 * rejected / completed) if completed > 0 else 0.0,
        "cutting_util_op_pct": (cut_act.get("utilisation_pct", 0.0)) / open_frac,
        "red_booth_util_op_pct": red_util_op_pct,
        "green_booth_util_op_pct": (green_act.get("utilisation_pct", 0.0)) / open_frac,
        "cutting_q_avg": cut_q.get("avg_length", 0.0),
        "cutting_q_max": cut_q.get("max_length", 0.0),
        "forklift_pallets": fork_res.get("seized", 0.0),
        "forklift_wait_min": (fork_q.get("avg_wait_s") or 0.0) / 60.0,
        "forklift_util_op_pct": (100.0 * fork_res.get("avg_in_use", 0.0)) / open_frac,
        "total_created": total_created,
        "total_shipped": total_shipped,
        "total_rejected": total_rejected,
        "final_wip": wip_final,
        "material_balance_ok": balance_diff < 1e-6,
    }


def _fmt_ci(ci, decimals=2):
    if ci["mean"] is None:
        return "—"
    return f"{ci['mean']:.{decimals}f} ± {ci['ci_half']:.{decimals}f}"


def _fmt_mean(ci, decimals=2):
    if ci["mean"] is None:
        return "—"
    return f"{ci['mean']:.{decimals}f}"


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--mode", choices=("specs", "llm"), default="specs")
    p.add_argument("--scenarios", nargs="*", default=None, help="Subset of scenario IDs (e.g. S0 S1 S2 S3 S4)")
    p.add_argument("--replications", type=int, default=20)
    p.add_argument("--seed", type=int, default=1)
    p.add_argument("--workers", type=int, default=4)
    p.add_argument("--timeout", type=int, default=45)
    p.add_argument("--jaamsim", type=Path, default=discover_jaamsim_exe())
    p.add_argument("--model", default=None)
    p.add_argument("--out", type=Path, default=HERE / "results")
    a = p.parse_args()

    if not a.jaamsim.is_file():
        sys.exit(f"JaamSim executable not found at {a.jaamsim}")

    build_dir = REPO_ROOT / ".build"
    build_info = _ensure_compiled(build_dir)
    out_dir = a.out.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    chosen = [s for s in SCENARIOS if (a.scenarios is None or s[0] in a.scenarios) and (a.mode == "llm" or s[2].is_file())]
    if not chosen:
        sys.exit("No matching scenarios found.")

    all_rep_rows = []
    scenario_summaries = {}

    for sid, label, spec_path, prose_path, cost in chosen:
        scen_dir = out_dir / sid.lower()
        if scen_dir.exists():
            shutil.rmtree(scen_dir)
        scen_dir.mkdir(parents=True, exist_ok=True)

        if a.mode == "llm":
            if not prose_path.is_file():
                sys.exit(f"Missing prose file for {sid}: {prose_path}")
            prop_dir = scen_dir / "proposal"
            propose(prose_path, a.model, prop_dir, profile="full", response_format="json_object", max_retries=1)
            spec = parse((prop_dir / "proposed.json").read_text(encoding="utf-8"))
        else:
            spec = parse(spec_path.read_text(encoding="utf-8"))

        validate(spec, profile="full")
        bundle_dir = scen_dir / "bundle"
        compile_models(spec, bundle_dir, seed=a.seed, replications=a.replications, profile="full")

        model_dir = scen_dir / "model"
        model_dir.mkdir(parents=True, exist_ok=True)
        for item in bundle_dir.iterdir():
            if item.is_file() and item.name not in ("process.xmi", "scenario.bpsim.xml", "accepted.json"):
                shutil.copy2(item, model_dir / item.name)

        out_prefix = model_dir / sid.lower()
        java_args = [
            "-cp", build_info["test_cp"],
            "com.yourorg.main.Main",
            str(bundle_dir / "process.xmi"),
            str(out_prefix),
            str(REPO_ROOT),
            "1296000",
            str(bundle_dir / "scenario.bpsim.xml"),
            "process",
        ]
        run_java(build_info["java_exe"], build_dir / f"ww-{sid.lower()}.args", java_args)
        cfg_paths = _read_runs_manifest(out_prefix)

        print(f"Running {label} ({len(cfg_paths)} replications)...")
        with ThreadPoolExecutor(max_workers=max(1, a.workers)) as pool:
            rep_kpis = list(pool.map(lambda cfg: _run_cfg_raw(a.jaamsim, cfg, timeout=a.timeout), cfg_paths))

        scen_rows = [_extract_rep_metrics(sid, i + 1, k, spec) for i, k in enumerate(rep_kpis)]
        if not all(r["material_balance_ok"] for r in scen_rows):
            bad = [r for r in scen_rows if not r["material_balance_ok"]]
            raise AssertionError(f"Material balance failed in {sid}: {bad[0]}")
        all_rep_rows.extend(scen_rows)

        metric_keys = [
            "conforming_per_day", "mean_lead_time_min", "mean_wip_panels",
            "red_paint_wait_min", "green_paint_wait_min", "painter_util_op_pct",
            "painter_util_cal_pct", "red_booth_avail_pct", "red_unplanned_dt_h",
            "red_sched_dt_h", "rework_rate_pct", "final_rejection_rate_pct",
            "cutting_util_op_pct", "red_booth_util_op_pct", "green_booth_util_op_pct",
            "cutting_q_avg", "forklift_pallets", "forklift_wait_min", "forklift_util_op_pct",
        ]
        agg = {mk: summarize_samples_ci([r[mk] for r in scen_rows]) for mk in metric_keys}
        agg["cost"] = cost
        agg["label"] = label
        agg["replications"] = len(scen_rows)
        scenario_summaries[sid] = agg

    # Write CSV
    csv_path = out_dir / "replications.csv"
    with csv_path.open("w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, fieldnames=list(all_rep_rows[0].keys()))
        writer.writeheader()
        writer.writerows(all_rep_rows)

    # Write summary JSON
    (out_dir / "summary.json").write_text(json.dumps(scenario_summaries, indent=2), encoding="utf-8")

    # Build Appendix B.3 Markdown comparison table
    sids = [s[0] for s in chosen]
    lines = [
        "# Wood Workshop 4.0 — Scenario Comparison (Appendix B.3)",
        "",
        f"Replications per scenario: **{a.replications}** (15 days total = 360 h; 3-day warm-up = 72 h; 12-day observation = 288 h; 95% Student-t CIs).",
        "",
        "| KPI | " + " | ".join(sids) + " |",
        "|---|" + "|".join(["---"] * len(sids)) + "|",
        "| Conforming output / day (mean ± 95% CI) | " + " | ".join(_fmt_ci(scenario_summaries[s]["conforming_per_day"], 2) for s in sids) + " |",
        "| Mean lead time, min (mean ± 95% CI) | " + " | ".join(_fmt_ci(scenario_summaries[s]["mean_lead_time_min"], 2) for s in sids) + " |",
        "| Mean WIP, panels (mean ± 95% CI) | " + " | ".join(_fmt_ci(scenario_summaries[s]["mean_wip_panels"], 2) for s in sids) + " |",
        "| Red painting queue waiting, min | " + " | ".join(_fmt_mean(scenario_summaries[s]["red_paint_wait_min"], 2) for s in sids) + " |",
        "| Green painting queue waiting, min | " + " | ".join(_fmt_mean(scenario_summaries[s]["green_paint_wait_min"], 2) for s in sids) + " |",
        "| Painter utilization, % of operating hours | " + " | ".join(_fmt_mean(scenario_summaries[s]["painter_util_op_pct"], 1) for s in sids) + " |",
        "| Red booth availability, % | " + " | ".join(_fmt_mean(scenario_summaries[s]["red_booth_avail_pct"], 2) for s in sids) + " |",
        "| Red unplanned / scheduled downtime, h | " + " | ".join(f"{scenario_summaries[s]['red_unplanned_dt_h']['mean']:.2f} / {scenario_summaries[s]['red_sched_dt_h']['mean']:.2f}" for s in sids) + " |",
        "| First-rework rate, % | " + " | ".join(_fmt_mean(scenario_summaries[s]["rework_rate_pct"], 2) for s in sids) + " |",
        "| Final rejection rate, % | " + " | ".join(_fmt_mean(scenario_summaries[s]["final_rejection_rate_pct"], 2) for s in sids) + " |",
        "| Cutting / Red / Green operating util, % | " + " | ".join(f"{scenario_summaries[s]['cutting_util_op_pct']['mean']:.1f} / {scenario_summaries[s]['red_booth_util_op_pct']['mean']:.1f} / {scenario_summaries[s]['green_booth_util_op_pct']['mean']:.1f}" for s in sids) + " |",
        "| Forklift pallets & wait, min | " + " | ".join(f"{scenario_summaries[s]['forklift_pallets']['mean']:.0f} ({scenario_summaries[s]['forklift_wait_min']['mean']:.2f} min)" for s in sids) + " |",
        "| Investment cost | " + " | ".join(str(scenario_summaries[s]["cost"]) for s in sids) + " |",
    ]
    md_text = "\n".join(lines) + "\n"
    (out_dir / "comparison_table.md").write_text(md_text, encoding="utf-8")
    print()
    print(md_text)
    print(f"Wrote: {csv_path}, {out_dir / 'summary.json'}, {out_dir / 'comparison_table.md'}")


if __name__ == "__main__":
    main()
