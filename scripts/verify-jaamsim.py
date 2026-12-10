"""Headless JaamSim verification runner for generated CFG files."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

from jaamsim_kpi import parse_rep, summarize_kpis


def discover_cfgs(build_dir):
    cfgs = []
    for name in [
        "ex1.cfg", "ex2.cfg", "conditional.cfg", "merge.cfg", "timer.cfg", "duration.cfg",
        "collision.cfg", "manufacturing.cfg", "first-bpsim-test.cfg", "second-bpsim-test.cfg",
        "second-bpsim-warmup.cfg", "third-bpsim-test.cfg", "fourth-bpsim-test.cfg",
        "topology-consecutive.cfg", "topology-processes.cfg",
        "slice1-events.cfg", "slice1-renege.cfg", "slice2-seize.cfg", "slice2-processor.cfg", "slice2-server-dt.cfg",
        "slice3-parallel.cfg", "slice3-signals.cfg", "slice4-artifacts.cfg",
        "slice5-lanes.cfg", "slice5-req-reply.cfg", "slice5-msg-catch.cfg",
    ]:
        p = build_dir / name
        if p.exists():
            cfgs.append(p)
    for prefix in ["slice1-", "slice2-", "slice3-", "slice4-", "slice5-"]:
        dirs = sorted([d for d in build_dir.glob(prefix + "*") if d.is_dir()], key=lambda x: x.stat().st_mtime)
        if dirs:
            for f in sorted(dirs[-1].glob("*.cfg")):
                if not f.name.startswith("rt-"):
                    cfgs.append(f)
    return cfgs


def run_jaamsim_cfg(exe, src_cfg, work_dir, timeout_sec=20):
    dst = work_dir / src_cfg.name
    txt = src_cfg.read_text(encoding="utf-8")
    if "PrintReport" not in txt:
        txt += "\nSimulation PrintReport { TRUE }\n"
    dst.write_text(txt, encoding="utf-8")
    res = subprocess.run([str(exe), "-h", str(dst.resolve())], capture_output=True, text=True, timeout=timeout_sec)
    log_file = dst.with_suffix(".log")
    rep_file = dst.with_suffix(".rep")
    log_txt = log_file.read_text(encoding="utf-8", errors="replace").strip() if log_file.exists() else ""
    rep_txt = rep_file.read_text(encoding="utf-8", errors="replace") if rep_file.exists() else ""
    ok = res.returncode == 0 and not log_txt and "PresentSimulationTime" in rep_txt
    kpis = summarize_kpis(parse_rep(rep_txt)) if ok else None
    return ok, res.returncode, log_txt, bool(rep_txt), kpis


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("cfgs", nargs="*", type=Path)
    p.add_argument("--jaamsim", type=Path, default=Path(os.environ.get("JAAMSIM_EXE", r"C:\Users\antoi\Desktop\JaamSim2025-10.exe")))
    p.add_argument("--build-dir", type=Path)
    p.add_argument("--kpis", action="store_true")
    p.add_argument("--timeout", type=int, default=20)
    a = p.parse_args()

    if not a.jaamsim.is_file():
        sys.exit(f"JaamSim executable not found: {a.jaamsim}")
    targets = list(a.cfgs)
    if a.build_dir:
        targets.extend(discover_cfgs(a.build_dir))
    if not targets:
        sys.exit("No .cfg files specified or discovered")

    tmp = Path(tempfile.mkdtemp(prefix="jaamsim-verify-"))
    try:
        passed, failed, kpi_lines = [], [], []
        for idx, src in enumerate(targets):
            sub = tmp / f"run_{idx}"
            sub.mkdir()
            try:
                ok, rc, log_txt, has_rep, kpis = run_jaamsim_cfg(a.jaamsim, src, sub, a.timeout)
            except subprocess.TimeoutExpired:
                failed.append((str(src), f"TIMEOUT after {a.timeout}s"))
                continue
            if ok:
                passed.append(src.name)
                if a.kpis and kpis is not None:
                    tp = kpis["throughput"]
                    top_act = next(iter(kpis["activities"].items()), None)
                    act_str = f" | {top_act[0]}={top_act[1]['processed']:.0f}" if top_act else ""
                    kpi_lines.append(f"KPI {src.name}: done={tp['total_completed']:.0f} ({tp['rate_per_hour']:.1f}/h){act_str}")
            else:
                failed.append((str(src), f"rc={rc} rep={has_rep}\n{log_txt}"))
        print(f"PASS JaamSim ({len(passed)}/{len(targets)}): " + ", ".join(passed))
        for kl in kpi_lines:
            print(kl)
        if failed:
            for name, msg in failed:
                print(f"FAIL JaamSim: {name}\n{msg}")
            sys.exit(1)
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    main()
