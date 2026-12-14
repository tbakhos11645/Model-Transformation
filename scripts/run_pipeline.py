"""Single-command Text/JSON/XMI -> ATL -> M2T -> JaamSim headless KPI pipeline."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

REPO_ROOT = Path(__file__).resolve().parent.parent
FRONTEND_DIR = REPO_ROOT / "frontend"
SCRIPTS_DIR = Path(__file__).resolve().parent

for d in (FRONTEND_DIR, SCRIPTS_DIR):
    if str(d) not in sys.path:
        sys.path.insert(0, str(d))

from build_local import build_classpath, compile_project, discover_java, discover_plugins_dir, run_java  # noqa: E402
from compiler import compile_models  # noqa: E402
from jaamsim_kpi import discover_jaamsim_exe, format_kpi_report, run_and_extract  # noqa: E402
from llm_client import propose  # noqa: E402
from schema import parse, validate  # noqa: E402

DEFAULT_JAAMSIM = discover_jaamsim_exe()


def _ensure_compiled(build_dir, plugins_dir=None, rebuild=False):
    plugins = discover_plugins_dir(REPO_ROOT, plugins_dir)
    main_cls = build_dir / "com" / "yourorg" / "main" / "Main.class"
    if rebuild or not main_cls.is_file():
        return compile_project(REPO_ROOT, plugins_dir=plugins, build_dir=build_dir, clean=rebuild)
    cp_entries = build_classpath(REPO_ROOT, plugins)
    return {
        "java_exe": discover_java(REPO_ROOT, plugins),
        "plugins_dir": plugins,
        "build_dir": build_dir,
        "test_cp": os.pathsep.join([build_dir.as_posix(), *cp_entries]),
    }


def _read_runs_manifest(prefix_path):
    manifest = Path(str(prefix_path) + ".runs.txt")
    if not manifest.is_file():
        return [Path(str(prefix_path) + ".cfg")]
    lines = [line.strip() for line in manifest.read_text(encoding="utf-8").splitlines() if line.strip()]
    cfgs = [Path(line.split("\t")[-1]) for line in lines if not line.startswith("#") and line.endswith(".cfg")]
    return cfgs or [Path(str(prefix_path) + ".cfg")]


def _compile_spec_to_inputs(spec, out_prefix, args):
    validate(spec, profile=args.profile)
    bundle_dir = Path(str(out_prefix) + ".bundle")
    if bundle_dir.exists():
        shutil.rmtree(bundle_dir)
    compile_models(spec, bundle_dir, seed=args.seed, replications=args.replications, profile=args.profile)
    for item in bundle_dir.iterdir():
        if item.is_file() and item.name not in ("process.xmi", "scenario.bpsim.xml", "accepted.json"):
            shutil.copy2(item, out_prefix.parent / item.name)
    return bundle_dir / "process.xmi", bundle_dir / "scenario.bpsim.xml", args.scenario or "process"


def main():
    p = argparse.ArgumentParser(description=__doc__)
    src = p.add_mutually_exclusive_group(required=True)
    src.add_argument("--text", type=Path, help="Natural-language process description (.txt/.md)")
    src.add_argument("--json", type=Path, help="Reviewed JSON IR specification (.json)")
    src.add_argument("--xmi", type=Path, help="Existing BPMN XMI input (.xmi)")

    p.add_argument("--bpsim", type=Path, default=None, help="Optional BPSim 2.0 XML (used with --xmi)")
    p.add_argument("--scenario", default=None, help="Scenario ID in BPSim XML (defaults to JSON scenario.id or 'baseline')")
    p.add_argument("--out", type=Path, default=REPO_ROOT / ".build" / "pipeline-run", help="Output prefix path (without extension)")
    p.add_argument("--duration", type=int, default=3600, help="Fallback JaamSim RunDuration in seconds if BPSim Duration is absent")
    p.add_argument("--seed", type=int, default=1, help="GlobalSubstreamSeed for JSON -> BPSim export")
    p.add_argument("--replications", type=int, default=1, help="Replication count for JSON -> BPSim export")
    p.add_argument("--model", default=None, help="OpenRouter model slug (overrides OPENROUTER_MODEL)")
    p.add_argument("--profile", choices=("full", "baseline"), default="full")
    p.add_argument("--response-format", choices=("json_object", "json_schema"), default="json_object")
    p.add_argument("--max-retries", type=int, default=0)
    p.add_argument("--env-file", type=Path, default=None)
    p.add_argument("--plugins-dir", type=Path, default=None)
    p.add_argument("--jaamsim", type=Path, default=DEFAULT_JAAMSIM)
    p.add_argument("--timeout", type=int, default=30)
    p.add_argument("--rebuild", action="store_true", help="Force clean recompile of Xtend and Java before running")
    p.add_argument("--no-sim", action="store_true", help="Skip headless JaamSim execution and KPI extraction")
    p.add_argument("--kpi-json", type=Path, default=None, help="Write extracted KPI summary JSON to this path")
    a = p.parse_args()

    out_prefix = a.out.resolve()
    out_prefix.parent.mkdir(parents=True, exist_ok=True)
    build_dir = REPO_ROOT / ".build"

    if a.text is not None:
        proposal_dir = Path(str(out_prefix) + ".proposal")
        if proposal_dir.exists():
            shutil.rmtree(proposal_dir)
        propose(
            a.text,
            a.model,
            proposal_dir,
            profile=a.profile,
            response_format=a.response_format,
            max_retries=a.max_retries,
            env_file=a.env_file,
        )
        spec = parse((proposal_dir / "proposed.json").read_text(encoding="utf-8"))
        bpmn_xmi, bpsim_xml, scenario_id = _compile_spec_to_inputs(spec, out_prefix, a)
    elif a.json is not None:
        spec = parse(a.json.read_text(encoding="utf-8"))
        bpmn_xmi, bpsim_xml, scenario_id = _compile_spec_to_inputs(spec, out_prefix, a)
    else:
        bpmn_xmi = a.xmi.resolve()
        bpsim_xml = a.bpsim.resolve() if a.bpsim else None
        scenario_id = a.scenario

    if bpsim_xml is not None and not scenario_id:
        raise ValueError("--scenario is required when --bpsim is supplied with --xmi")

    build_info = _ensure_compiled(build_dir, plugins_dir=a.plugins_dir, rebuild=a.rebuild)
    java_args = [
        "-cp", build_info["test_cp"],
        "com.yourorg.main.Main",
        str(bpmn_xmi),
        str(out_prefix),
        str(REPO_ROOT),
        str(a.duration),
    ]
    if bpsim_xml is not None:
        java_args.extend([str(bpsim_xml), scenario_id])
    run_java(build_info["java_exe"], build_dir / "pipeline-main.args", java_args)

    cfg_paths = _read_runs_manifest(out_prefix)
    print(f"Generated: {out_prefix}.jaamsim.xmi ({len(cfg_paths)} CFG run(s): {cfg_paths[0].name})")
    if a.no_sim:
        return

    if not a.jaamsim.is_file():
        raise FileNotFoundError(f"JaamSim executable not found at {a.jaamsim}; pass --jaamsim or --no-sim")

    all_kpis = {}
    for cfg in cfg_paths:
        ok, rc, log_txt, kpis = run_and_extract(a.jaamsim, cfg, timeout=a.timeout)
        if not ok or kpis is None:
            raise RuntimeError(f"JaamSim run failed for {cfg} (rc={rc}):\n{log_txt}")
        print()
        print(format_kpi_report(cfg.stem, kpis))
        all_kpis[cfg.name] = kpis

    if a.kpi_json:
        a.kpi_json.parent.mkdir(parents=True, exist_ok=True)
        payload = all_kpis[cfg_paths[0].name] if len(cfg_paths) == 1 else all_kpis
        a.kpi_json.write_text(json.dumps(payload, indent=2), encoding="utf-8")
        print(f"\nWrote KPI JSON: {a.kpi_json}")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, FileNotFoundError, OSError, RuntimeError, subprocess.CalledProcessError) as exc:
        sys.exit(str(exc))
