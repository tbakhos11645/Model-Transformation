"""Parse JaamSim .rep reports, summarize KPIs, and run quantitative behavioral checks."""
import argparse
import json
import math
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile


TIME_TO_SECONDS = {
    "d": 86400.0,
    "h": 3600.0,
    "min": 60.0,
    "s": 1.0,
    "ms": 0.001,
}


def _parse_val(raw_val, raw_unit):
    v = raw_val.strip()
    u = raw_unit.strip()
    if v.lower() == "nan":
        return float("nan")
    try:
        num = float(v)
    except ValueError:
        return v
    if u in TIME_TO_SECONDS:
        return num * TIME_TO_SECONDS[u]
    return num


def parse_rep(rep_text):
    """Parse tab-separated JaamSim .rep output into simulation header and per-class objects.

    Repeated '*** ClassName ***' sections (such as SubModel internals) are merged rather
    than overwritten. Time-unit values are normalized to seconds.
    """
    sim = {}
    classes = {}
    current_class = None

    for raw in rep_text.splitlines():
        line = raw.strip()
        if not line:
            continue
        if line.startswith("*** ") and line.endswith(" ***"):
            current_class = line[4:-4].strip()
            classes.setdefault(current_class, {})
            continue
        parts = raw.split("\t")
        if len(parts) < 3:
            continue
        obj_name = parts[0].strip()
        metric = parts[1].strip()
        raw_val = parts[2].strip()
        raw_unit = parts[3].strip() if len(parts) > 3 else "-"
        parsed_val = _parse_val(raw_val, raw_unit)
        if obj_name == "Simulation" and current_class is None:
            sim[metric] = parsed_val
        else:
            cls = current_class or "Other"
            classes.setdefault(cls, {}).setdefault(obj_name, {})[metric] = parsed_val
    return {"simulation": sim, "classes": classes}


def _clean_num(val):
    if isinstance(val, (int, float)) and math.isfinite(val):
        return float(val)
    return None


def summarize_kpis(parsed):
    """Build a structured KPI summary dictionary from parsed .rep output."""
    sim = parsed.get("simulation", {})
    cls = parsed.get("classes", {})
    run_s = _clean_num(sim.get("RunDuration")) or _clean_num(sim.get("PresentSimulationTime")) or 0.0
    warmup_s = _clean_num(sim.get("InitializationDuration")) or 0.0
    sim_info = {
        "present_time_s": _clean_num(sim.get("PresentSimulationTime")),
        "run_duration_s": _clean_num(sim.get("RunDuration")),
        "warmup_s": warmup_s,
    }

    arrivals = {}
    for name, m in cls.get("EntityGenerator", {}).items():
        arrivals[name] = {
            "generated": _clean_num(m.get("NumberAdded")) or 0.0,
            "processed": _clean_num(m.get("NumberProcessed")) or 0.0,
        }

    sinks = {}
    total_completed = 0.0
    for name, m in cls.get("EntitySink", {}).items():
        done = _clean_num(m.get("NumberProcessed")) or _clean_num(m.get("NumberAdded")) or 0.0
        total_completed += done
        sinks[name] = {
            "completed": done,
            "rate_per_hour": (done / (run_s / 3600.0)) if run_s > 0 else 0.0,
        }
    throughput = {
        "total_completed": total_completed,
        "rate_per_hour": (total_completed / (run_s / 3600.0)) if run_s > 0 else 0.0,
        "sinks": sinks,
    }

    activities = {}
    for ctype in ("Server", "EntityProcessor", "EntityDelay", "Pack", "Unpack", "AddTo", "RemoveFrom", "Combine", "Assemble", "Duplicate", "Branch", "EntityGate", "SubModel"):
        for name, m in cls.get(ctype, {}).items():
            if ctype in ("Combine", "Duplicate", "Branch") and name.startswith(("Queue_", "Conveyor_")):
                continue
            entry = {
                "type": ctype,
                "added": _clean_num(m.get("NumberAdded")) or 0.0,
                "processed": _clean_num(m.get("NumberProcessed")) or 0.0,
            }
            if "Utilisation" in m:
                u = _clean_num(m.get("Utilisation"))
                entry["utilisation_pct"] = (u * 100.0) if u is not None else None
            if "Availability" in m:
                a = _clean_num(m.get("Availability"))
                entry["availability_pct"] = (a * 100.0) if a is not None else None
            if "UnitsInUseAverage" in m:
                entry["avg_in_use"] = _clean_num(m.get("UnitsInUseAverage"))
                entry["max_in_use"] = _clean_num(m.get("UnitsInUseMaximum"))
            if "StateTimes[Working]" in m:
                entry["working_s"] = _clean_num(m.get("StateTimes[Working]"))
            activities[name] = entry

    queues = {}
    for name, m in cls.get("Queue", {}).items():
        queues[name] = {
            "added": _clean_num(m.get("NumberAdded")) or 0.0,
            "processed": _clean_num(m.get("NumberProcessed")) or 0.0,
            "avg_length": _clean_num(m.get("QueueLengthAverage")) or 0.0,
            "max_length": _clean_num(m.get("QueueLengthMaximum")) or 0.0,
            "avg_wait_s": _clean_num(m.get("AverageQueueTime")),
            "reneged": _clean_num(m.get("NumberReneged")) or 0.0,
        }

    resources = {}
    for rtype in ("Resource", "ResourcePool", "ResourceUnit"):
        for name, m in cls.get(rtype, {}).items():
            entry = {
                "type": rtype,
                "seized": _clean_num(m.get("UnitsSeized")) or 0.0,
                "released": _clean_num(m.get("UnitsReleased")) or 0.0,
                "avg_in_use": _clean_num(m.get("UnitsInUseAverage")) or 0.0,
                "max_in_use": _clean_num(m.get("UnitsInUseMaximum")) or 0.0,
            }
            if "Availability" in m:
                a = _clean_num(m.get("Availability"))
                entry["availability_pct"] = (a * 100.0) if a is not None else None
            if "Utilisation" in m:
                u = _clean_num(m.get("Utilisation"))
                entry["utilisation_pct"] = (u * 100.0) if u is not None else None
            resources[name] = entry

    downtimes = {}
    for name, m in cls.get("DowntimeEntity", {}).items():
        downtimes[name] = {
            "downtime_s": _clean_num(m.get("StateTimes[Downtime]")) or 0.0,
            "working_s": _clean_num(m.get("StateTimes[Working]")) or 0.0,
        }

    statistics = {}
    for name, m in cls.get("Statistics", {}).items():
        statistics[name] = {
            "count": _clean_num(m.get("NumberProcessed")) or 0.0,
            "min": _clean_num(m.get("SampleMinimum")),
            "avg": _clean_num(m.get("SampleAverage")),
            "max": _clean_num(m.get("SampleMaximum")),
        }

    expression_statistics = {}
    for name, m in cls.get("ExpressionStatistics", {}).items():
        expression_statistics[name] = {
            "value": _clean_num(m.get("Value")),
            "min": _clean_num(m.get("Minimum")),
            "avg": _clean_num(m.get("TimeAverage")),
            "max": _clean_num(m.get("Maximum")),
        }

    return {
        "simulation": sim_info,
        "arrivals": arrivals,
        "throughput": throughput,
        "activities": activities,
        "queues": queues,
        "resources": resources,
        "downtimes": downtimes,
        "statistics": statistics,
        "expression_statistics": expression_statistics,
    }


def run_and_extract(exe, src_cfg, timeout=20):
    """Execute JaamSim headlessly on src_cfg and return (ok, rc, log_txt, kpis)."""
    tmp = Path(tempfile.mkdtemp(prefix="jaamsim-kpi-"))
    try:
        dst = tmp / src_cfg.name
        txt = src_cfg.read_text(encoding="utf-8")
        if "PrintReport" not in txt:
            txt += "\nSimulation PrintReport { TRUE }\n"
        dst.write_text(txt, encoding="utf-8")
        res = subprocess.run([str(exe), "-h", str(dst.resolve())], capture_output=True, text=True, timeout=timeout)
        log_file = dst.with_suffix(".log")
        rep_file = dst.with_suffix(".rep")
        log_txt = log_file.read_text(encoding="utf-8", errors="replace").strip() if log_file.exists() else ""
        rep_txt = rep_file.read_text(encoding="utf-8", errors="replace") if rep_file.exists() else ""
        ok = res.returncode == 0 and not log_txt and "PresentSimulationTime" in rep_txt
        kpis = summarize_kpis(parse_rep(rep_txt)) if rep_txt else None
        return ok, res.returncode, log_txt, kpis
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def format_kpi_report(name, kpis):
    """Format a compact human-readable KPI block for one simulation run."""
    sim = kpis["simulation"]
    tp = kpis["throughput"]
    lines = [
        f"=== {name} (run={sim['run_duration_s']:.1f}s, warmup={sim['warmup_s']:.1f}s) ===",
        f"  Throughput : total={tp['total_completed']:.0f} ({tp['rate_per_hour']:.1f}/h) | sinks="
        + ", ".join(f"{k}:{v['completed']:.0f}" for k, v in tp["sinks"].items()),
    ]
    acts = [
        f"{k}[{v['type']}] done={v['processed']:.0f}"
        + (f" util={v['utilisation_pct']:.1f}%" if v.get("utilisation_pct") is not None else "")
        + (f" avail={v['availability_pct']:.1f}%" if v.get("availability_pct") is not None and v["availability_pct"] < 99.999 else "")
        for k, v in kpis["activities"].items()
    ]
    if acts:
        lines.append("  Activities : " + " | ".join(acts))
    qs = [
        f"{k}(avgLen={v['avg_length']:.2f}, max={v['max_length']:.0f}"
        + (f", avgWait={v['avg_wait_s']:.2f}s" if v["avg_wait_s"] is not None else "")
        + (f", reneged={v['reneged']:.0f}" if v["reneged"] > 0 else "")
        + ")"
        for k, v in kpis["queues"].items()
    ]
    if qs:
        lines.append("  Queues     : " + " | ".join(qs))
    if kpis["resources"]:
        rs = [
            f"{k}(seized={v['seized']:.0f}, rel={v['released']:.0f}, avgUse={v['avg_in_use']:.2f}"
            + (f", avail={v['availability_pct']:.1f}%" if v.get("availability_pct") is not None else "")
            + ")"
            for k, v in kpis["resources"].items()
        ]
        lines.append("  Resources  : " + " | ".join(rs))
    if kpis["statistics"] or kpis["expression_statistics"]:
        st = [f"{k}(n={v['count']:.0f}, avg={v['avg']:.3g})" for k, v in kpis["statistics"].items() if v["avg"] is not None]
        es = [f"{k}(avg={v['avg']:.3g}, max={v['max']:.3g})" for k, v in kpis["expression_statistics"].items() if v["max"] is not None]
        lines.append("  Metrics    : " + " | ".join(st + es))
    return "\n".join(lines)


def _latest_subdir_cfg(build_dir, prefix, filename):
    dirs = sorted([d for d in build_dir.glob(prefix + "*") if d.is_dir()], key=lambda x: x.stat().st_mtime)
    if not dirs:
        raise FileNotFoundError(f"No {prefix}* directory in {build_dir}")
    target = dirs[-1] / filename
    if not target.is_file():
        raise FileNotFoundError(f"Missing {target}")
    return target


def verify_kpi_suite(exe, build_dir, timeout=20):
    """Execute and assert 14 quantitative behavioral KPI contracts against real JaamSim."""
    results = {}

    def run_cfg(rel_or_tuple):
        if isinstance(rel_or_tuple, tuple):
            path = _latest_subdir_cfg(build_dir, rel_or_tuple[0], rel_or_tuple[1])
        else:
            path = build_dir / rel_or_tuple
        if not path.is_file():
            raise FileNotFoundError(f"Missing CFG: {path}")
        ok, rc, log_txt, kpis = run_and_extract(exe, path, timeout=timeout)
        if not ok or kpis is None:
            raise AssertionError(f"JaamSim execution failed for {path.name} (rc={rc}):\n{log_txt}")
        results[path.name] = kpis
        return kpis

    def check(cond, msg):
        if not cond:
            raise AssertionError(msg)

    # 1. manufacturing.cfg
    k = run_cfg("manufacturing.cfg")
    check(k["arrivals"]["Source"]["generated"] == 100.0, "manufacturing: Source == 100")
    check(k["throughput"]["sinks"]["Sink"]["completed"] == 100.0, "manufacturing: Sink == 100")
    check(k["activities"]["InspectBranch"]["processed"] > 100.0, "manufacturing: rework loop increased InspectBranch count")
    check(0.0 < k["activities"]["InspectionServer"]["utilisation_pct"] < 100.0, "manufacturing: InspectionServer util in (0,100)")

    # 2. slice1-events.cfg
    k = run_cfg("slice1-events.cfg")
    check(k["activities"]["Delay"]["processed"] == 3.0, "slice1-events: Delay == 3")
    check(k["activities"]["Work"]["processed"] == 3.0, "slice1-events: Work == 3")
    check(k["throughput"]["sinks"]["EndOk"]["completed"] == 3.0, "slice1-events: EndOk == 3")
    check((k["queues"]["Queue_Work"]["avg_wait_s"] or 0.0) > 0.0, "slice1-events: Queue_Work avg_wait_s > 0")

    # 3. slice1-renege.cfg
    k = run_cfg("slice1-renege.cfg")
    q_ren = k["queues"]["Queue_Work"]["reneged"]
    end_ok = k["throughput"]["sinks"]["EndOk"]["completed"]
    end_ren = k["throughput"]["sinks"]["EndRenege"]["completed"]
    check(q_ren > 0.0, f"slice1-renege: Queue_Work reneged > 0 (got {q_ren})")
    check(end_ren > 0.0 and end_ok > 0.0, f"slice1-renege: both EndOk={end_ok} and EndRenege={end_ren} > 0")
    check(end_ok + end_ren == 5.0, f"slice1-renege: EndOk + EndRenege == 5 (got {end_ok + end_ren})")

    # 4. slice2-seize.cfg
    k = run_cfg("slice2-seize.cfg")
    check(k["resources"]["Tech"]["seized"] == 6.0 and k["resources"]["Tech"]["released"] == 6.0, "slice2-seize: Tech seized/released == 6")
    check(k["resources"]["Tool"]["seized"] == 3.0 and k["resources"]["Tool"]["released"] == 3.0, "slice2-seize: Tool seized/released == 3")
    check(k["throughput"]["sinks"]["End"]["completed"] == 3.0, "slice2-seize: End == 3")

    # 5. slice2-processor.cfg
    k = run_cfg("slice2-processor.cfg")
    check(k["activities"]["BatchWork"]["max_in_use"] == 3.0, "slice2-processor: BatchWork max_in_use == 3")
    check(k["resources"]["Bay"]["seized"] == 3.0, "slice2-processor: Bay seized == 3")
    check(k["throughput"]["sinks"]["End"]["completed"] == 3.0, "slice2-processor: End == 3")

    # 6. slice2-server-dt.cfg
    k = run_cfg("slice2-server-dt.cfg")
    check(k["activities"]["Work"]["availability_pct"] < 100.0, "slice2-server-dt: Work availability < 100%")
    check(k["downtimes"]["Failure"]["downtime_s"] > 0.0, "slice2-server-dt: Failure downtime > 0")
    check(k["throughput"]["sinks"]["End"]["completed"] == 3.0, "slice2-server-dt: End == 3")

    # 7. slice2-*/bpsim-res-out.cfg
    k = run_cfg(("slice2-", "bpsim-res-out.cfg"))
    check(abs(k["activities"]["Inspect"]["availability_pct"] - 95.0) <= 0.5, "bpsim-res-out: Inspect availability ~95%")
    check(abs(k["resources"]["Operator_Unit"]["availability_pct"] - 90.0) <= 0.5, "bpsim-res-out: Operator_Unit availability ~90%")
    check(k["resources"]["Operator"]["seized"] == 10.0, "bpsim-res-out: Operator seized == 10")
    check(k["throughput"]["sinks"]["End"]["completed"] == 10.0, "bpsim-res-out: End == 10")

    # 8. slice3-parallel.cfg
    k = run_cfg("slice3-parallel.cfg")
    for act in ("Split", "BranchA", "BranchB", "Join"):
        check(k["activities"][act]["processed"] == 3.0, f"slice3-parallel: {act} == 3")
    check(k["throughput"]["sinks"]["End"]["completed"] == 3.0, "slice3-parallel: End == 3")

    # 9. slice3-*/submodel-out.cfg
    k = run_cfg(("slice3-", "submodel-out.cfg"))
    check(k["activities"]["Cell"]["processed"] == 4.0, "submodel-out: Cell == 4")
    check(k["activities"]["Cell.InnerWork"]["processed"] == 4.0, "submodel-out: Cell.InnerWork == 4")
    check(k["throughput"]["sinks"]["End"]["completed"] == 4.0, "submodel-out: End == 4")

    # 10. slice4-*/data-out.cfg
    k = run_cfg(("slice4-", "data-out.cfg"))
    check(k["activities"]["Inspect"]["utilisation_pct"] > 90.0, "data-out: Inspect util > 90%")
    check(k["expression_statistics"]["QueueStats_Inspect"]["max"] == k["queues"]["Queue_Inspect"]["max_length"] == 10.0,
          "data-out: QueueStats_Inspect max == Queue_Inspect max == 10")
    check(k["statistics"]["Stats_Inspect"]["count"] == 19.0 and (k["statistics"]["Stats_Inspect"]["avg"] or 0.0) > 0.0,
          "data-out: Stats_Inspect count == 19 & avg > 0")
    check(k["throughput"]["sinks"]["End"]["completed"] == 19.0, "data-out: End == 19")

    # 11. slice4-*/batch-out.cfg
    k = run_cfg(("slice4-", "batch-out.cfg"))
    start_gen = k["arrivals"]["Start"]["generated"]
    unpack_in = k["queues"]["Queue_UnpackBox"]["added"]
    end_done = k["throughput"]["sinks"]["End"]["completed"]
    check(0.0 < unpack_in < start_gen, f"batch-out: packed batches entered UnpackBox (0 < {unpack_in} < {start_gen})")
    check(end_done > unpack_in, f"batch-out: unpacked items at End ({end_done}) > batches entering UnpackBox ({unpack_in})")

    # 12. slice5-lanes.cfg
    k = run_cfg("slice5-lanes.cfg")
    check(k["resources"]["SalesStaff"]["seized"] == 3.0 and k["resources"]["SalesStaff"]["released"] == 3.0, "slice5-lanes: SalesStaff == 3")
    check(k["activities"]["Quote"]["processed"] == 3.0 and k["activities"]["PackGoods"]["processed"] == 3.0, "slice5-lanes: Quote & PackGoods == 3")
    check(k["throughput"]["sinks"]["End"]["completed"] == 3.0, "slice5-lanes: End == 3")

    # 13. slice5-req-reply.cfg
    k = run_cfg("slice5-req-reply.cfg")
    check(k["arrivals"]["BuyerStart"]["generated"] == 3.0, "slice5-req-reply: BuyerStart == 3")
    for act in ("PlaceOrder", "Build", "RecvSync_ReceiveShipment", "ReceiveShipment"):
        check(k["activities"][act]["processed"] == 3.0, f"slice5-req-reply: {act} == 3")
    check(k["throughput"]["sinks"]["BuyerEnd"]["completed"] == 3.0, "slice5-req-reply: BuyerEnd == 3")
    check(k["throughput"]["sinks"]["VendorEnd"]["completed"] == 3.0, "slice5-req-reply: VendorEnd == 3")

    # 14. second-bpsim-warmup.cfg
    k = run_cfg("second-bpsim-warmup.cfg")
    check(k["simulation"]["warmup_s"] == 9.0, f"second-bpsim-warmup: warmup_s == 9.0 (got {k['simulation']['warmup_s']})")
    check(k["simulation"]["run_duration_s"] == 21.0, f"second-bpsim-warmup: run_duration_s == 21.0 (got {k['simulation']['run_duration_s']})")

    return results


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("cfgs", nargs="*", type=Path)
    p.add_argument("--jaamsim", type=Path, default=Path(os.environ.get("JAAMSIM_EXE", r"C:\Users\antoi\Desktop\JaamSim2025-10.exe")))
    p.add_argument("--build-dir", type=Path, default=Path(".build"))
    p.add_argument("--verify-suite", action="store_true")
    p.add_argument("--json", type=Path)
    p.add_argument("--timeout", type=int, default=20)
    a = p.parse_args()

    if not a.jaamsim.is_file():
        sys.exit(f"JaamSim executable not found: {a.jaamsim}")

    all_kpis = {}
    if a.verify_suite:
        all_kpis.update(verify_kpi_suite(a.jaamsim, a.build_dir, timeout=a.timeout))
        print(f"PASS KPI Suite ({len(all_kpis)}/14 scenarios verified)")

    for cfg in a.cfgs:
        ok, rc, log_txt, kpis = run_and_extract(a.jaamsim, cfg, timeout=a.timeout)
        if not ok or kpis is None:
            sys.exit(f"FAIL {cfg}: rc={rc}\n{log_txt}")
        all_kpis[cfg.name] = kpis

    if not a.verify_suite and not a.cfgs:
        sys.exit("Pass --verify-suite or one or more .cfg paths")

    for name, kpis in all_kpis.items():
        print(format_kpi_report(name, kpis))

    if a.json:
        a.json.parent.mkdir(parents=True, exist_ok=True)
        a.json.write_text(json.dumps(all_kpis, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
