"""Local stdlib web server and REST API for prose -> JSON IR -> BPMN/BPSim -> JaamSim GUI."""
import argparse
from datetime import datetime, timezone
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import threading
from urllib.parse import parse_qs, urlsplit
import webbrowser

REPO_ROOT = Path(__file__).resolve().parent.parent
FRONTEND_DIR = Path(__file__).resolve().parent
GUI_DIR = FRONTEND_DIR / "gui"
SCRIPTS_DIR = REPO_ROOT / "scripts"
EXAMPLES_DIR = FRONTEND_DIR / "examples"

for d in (FRONTEND_DIR, SCRIPTS_DIR):
    if str(d) not in sys.path:
        sys.path.insert(0, str(d))

from build_local import (  # noqa: E402
    build_classpath,
    compile_project,
    discover_java,
    discover_plugins_dir,
    run_java,
)
from compiler import compile_models  # noqa: E402
from jaamsim_kpi import format_kpi_report, run_and_extract  # noqa: E402
from llm_client import (  # noqa: E402
    ExtractionSession,
    check_api_key,
    load_contract,
    resolve_openrouter_settings,
)
from schema import parse, require, validate  # noqa: E402

DEFAULT_JAAMSIM = Path(os.environ.get("JAAMSIM_EXE", r"C:\Users\antoi\Desktop\JaamSim2025-10.exe"))
DEFAULT_RUNS_DIR = REPO_ROOT / ".build" / "gui_runs"

RUN_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
FILENAME_RE = re.compile(r"^[A-Za-z0-9._-]{1,128}$")
SLUG_BAD_RE = re.compile(r"[^A-Za-z0-9_-]+")

_BUILD_LOCK = threading.Lock()

FILE_DESCRIPTORS = {
    "prose.txt": (0, "Scenario Prose", "input"),
    "proposed.json": (1, "Proposed JSON IR", "ir"),
    "accepted.json": (2, "Validated JSON IR", "ir"),
    "process.xmi": (3, "BPMN 2.0 (process.xmi)", "bpmn"),
    "scenario.bpsim.xml": (4, "BPSim 2.0 (scenario.bpsim.xml)", "bpsim"),
    "model.jaamsim.xmi": (5, "JaamSim XMI", "jaamsim"),
    "model.cfg": (6, "JaamSim CFG", "cfg"),
    "model.runs.txt": (8, "Replications Manifest", "cfg"),
    "kpi_report.txt": (9, "KPI Summary Report", "kpi"),
    "kpis.json": (10, "Extracted KPIs (JSON)", "kpi"),
    "metadata.json": (11, "LLM Metadata", "meta"),
    "session.json": (12, "LLM Session", "meta"),
}

STATIC_ASSETS = {
    "/": ("index.html", "text/html; charset=utf-8"),
    "/index.html": ("index.html", "text/html; charset=utf-8"),
    "/styles.css": ("styles.css", "text/css; charset=utf-8"),
    "/app.js": ("app.js", "application/javascript; charset=utf-8"),
}


class ServerConfig:
    """Shared server configuration and injectable transports for tests."""

    def __init__(
        self,
        runs_dir=DEFAULT_RUNS_DIR,
        jaamsim_exe=DEFAULT_JAAMSIM,
        plugins_dir=None,
        transport=None,
        auth_transport=None,
        env_file=None,
    ):
        self.runs_dir = Path(runs_dir).resolve()
        self.runs_dir.mkdir(parents=True, exist_ok=True)
        self.jaamsim_exe = Path(jaamsim_exe) if jaamsim_exe else DEFAULT_JAAMSIM
        self.plugins_dir = Path(plugins_dir) if plugins_dir else None
        self.transport = transport
        self.auth_transport = auth_transport
        self.env_file = Path(env_file) if env_file else None


def _sanitize_run_id(name=None, runs_dir=None):
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    if name:
        slug = SLUG_BAD_RE.sub("-", name.strip()).strip("-_")[:32]
        base = f"{stamp}-{slug}" if slug else stamp
    else:
        base = stamp
    candidate = base
    if runs_dir is not None:
        idx = 2
        while (runs_dir / candidate).exists():
            candidate = f"{base}-{idx}"
            idx += 1
    return candidate


def _resolve_run_dir(runs_dir, run_id, must_exist=True):
    if not isinstance(run_id, str) or not RUN_ID_RE.fullmatch(run_id):
        raise ValueError("Invalid run_id")
    candidate = (runs_dir / run_id).resolve()
    try:
        candidate.relative_to(runs_dir.resolve())
    except ValueError as exc:
        raise ValueError("Run directory escapes runs root") from exc
    if must_exist and not candidate.is_dir():
        raise FileNotFoundError(f"Run not found: {run_id}")
    return candidate


def _resolve_run_file(run_dir, filename, must_exist=True):
    if not isinstance(filename, str) or not FILENAME_RE.fullmatch(filename) or filename in (".", "..") or ".." in filename:
        raise ValueError("Invalid filename")
    candidate = (run_dir / filename).resolve()
    try:
        candidate.relative_to(run_dir.resolve())
    except ValueError as exc:
        raise ValueError("File path escapes run directory") from exc
    if must_exist and not candidate.is_file():
        raise FileNotFoundError(f"File not found: {filename}")
    return candidate


def _describe_run_files(run_dir):
    entries = []
    for item in run_dir.iterdir():
        if not item.is_file() or item.name.startswith("."):
            continue
        name = item.name
        if name in FILE_DESCRIPTORS:
            order, label, category = FILE_DESCRIPTORS[name]
        elif name.startswith("model-replication-") and name.endswith(".cfg"):
            order, label, category = (7, name, "cfg")
        elif name.startswith("model-replication-") and name.endswith(".jaamsim.xmi"):
            order, label, category = (5, name, "jaamsim")
        else:
            order, label, category = (20, name, "other")
        text = item.read_text(encoding="utf-8", errors="replace")
        entries.append((order, name, {
            "name": name,
            "label": label,
            "category": category,
            "size_bytes": item.stat().st_size,
            "lines": len(text.splitlines()),
        }))
    entries.sort(key=lambda pair: (pair[0], pair[1]))
    return [pair[2] for pair in entries]


def _summarize_spec(spec, profile="full"):
    checked = validate(spec, profile=profile)
    if checked is None:
        return {
            "status": spec.get("status"),
            "issues": spec.get("issues", []),
        }
    if checked.get("mode") == "baseline":
        return {
            "status": "ready",
            "mode": "baseline",
            "nodes": len(spec.get("nodes", [])),
            "flows": len(spec.get("flows", [])),
            "pools": 0,
            "resources": 0,
            "signals": 0,
        }
    pools = spec.get("pools", [])
    if pools:
        nodes = sum(len(p.get("nodes", [])) for p in pools)
        flows = sum(len(p.get("flows", [])) for p in pools)
    else:
        nodes = len(spec.get("nodes", []))
        flows = len(spec.get("flows", []))
    return {
        "status": "ready",
        "mode": "full",
        "nodes": nodes,
        "flows": flows,
        "pools": len(pools),
        "resources": len(spec.get("resources", [])),
        "signals": len(spec.get("signals", [])),
    }


def _write_proposal_artifacts(run_dir, session, raw, packet):
    (run_dir / "proposed.json").write_text(raw.rstrip() + "\n", encoding="utf-8")
    meta = {
        "provider": "OpenRouter",
        "profile": session.profile,
        "response_format": session.response_format,
        "requested_model": session.model,
        "reported_model": packet.get("model"),
        "response_id": packet.get("id"),
        "temperature": 0,
        "attempts": len(session.turns),
        "prompt_sha256": session.prompt_sha256,
        "input_sha256": session.input_sha256,
    }
    (run_dir / "metadata.json").write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
    (run_dir / "session.json").write_text(json.dumps(session.to_dict(), indent=2) + "\n", encoding="utf-8")
    return meta


def _build_proposal_response(run_dir, run_id, session, raw, packet, spec, err):
    pretty_raw = json.dumps(spec, indent=2) if isinstance(spec, dict) else raw
    issues = spec.get("issues", []) if isinstance(spec, dict) and isinstance(spec.get("issues"), list) else []
    status = "error"
    if err is None and isinstance(spec, dict):
        status = spec.get("status", "ready")
    meta = json.loads((run_dir / "metadata.json").read_text(encoding="utf-8"))
    return {
        "run_id": run_id,
        "run_dir": str(run_dir),
        "status": status,
        "spec": spec,
        "raw_json": pretty_raw,
        "validation_error": str(err) if err is not None else None,
        "issues": issues,
        "metadata": meta,
        "files": _describe_run_files(run_dir),
    }


def _ensure_java_built(plugins_dir=None):
    build_dir = REPO_ROOT / ".build"
    with _BUILD_LOCK:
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
    if not manifest.is_file():
        cfg = Path(str(prefix_path) + ".cfg")
        return [cfg] if cfg.is_file() else []
    lines = [line.strip() for line in manifest.read_text(encoding="utf-8").splitlines() if line.strip()]
    cfgs = [Path(line.split("\t")[-1]) for line in lines if not line.startswith("#") and line.endswith(".cfg")]
    return [c for c in cfgs if c.is_file()]


def _load_presets():
    md_path = EXAMPLES_DIR / "evaluation_inputs.md"
    presets = []
    if md_path.is_file():
        text = md_path.read_text(encoding="utf-8")
        sections = re.split(r"^##\s+", text, flags=re.MULTILINE)
        wanted = {
            "A. Complete": ("complete", "Manufacturing A: Complete"),
            "B. Faithful paraphrase": ("paraphrase", "Manufacturing B: Paraphrase"),
            "C. Missing required information": ("missing", "Manufacturing C: Missing Info (Triggers Clarification)"),
        }
        for sec in sections:
            lines = sec.splitlines()
            if not lines:
                continue
            heading = lines[0].strip()
            if heading in wanted:
                pid, label = wanted[heading]
                paras = []
                for line in lines[1:]:
                    stripped = line.strip()
                    if stripped.startswith("Only after a targeted question"):
                        break
                    if stripped:
                        paras.append(stripped)
                    elif paras:
                        break
                presets.append({"id": pid, "label": label, "prose": " ".join(paras)})

    reviewed_path = EXAMPLES_DIR / "manufacturing.reviewed.json"
    reviewed_json = reviewed_path.read_text(encoding="utf-8").strip() if reviewed_path.is_file() else ""
    return {"presets": presets, "manufacturing_json": reviewed_json}


def _get_run_detail(runs_dir, run_id):
    run_dir = _resolve_run_dir(runs_dir, run_id, must_exist=True)
    def read_opt(name):
        p = run_dir / name
        return p.read_text(encoding="utf-8", errors="replace") if p.is_file() else None

    kpis = None
    kpis_raw = read_opt("kpis.json")
    if kpis_raw:
        try:
            kpis = json.loads(kpis_raw)
        except ValueError:
            kpis = None
    metadata = None
    meta_raw = read_opt("metadata.json")
    if meta_raw:
        try:
            metadata = json.loads(meta_raw)
        except ValueError:
            metadata = None
    return {
        "run_id": run_id,
        "run_dir": str(run_dir),
        "files": _describe_run_files(run_dir),
        "prose": read_opt("prose.txt"),
        "proposed_json": read_opt("proposed.json"),
        "accepted_json": read_opt("accepted.json"),
        "metadata": metadata,
        "kpis": kpis,
        "kpi_report": read_opt("kpi_report.txt"),
    }


def _list_runs(runs_dir):
    if not runs_dir.is_dir():
        return []
    dirs = [d for d in runs_dir.iterdir() if d.is_dir() and RUN_ID_RE.fullmatch(d.name)]
    dirs.sort(key=lambda d: d.stat().st_mtime, reverse=True)
    out = []
    for d in dirs:
        files = _describe_run_files(d)
        names = {f["name"] for f in files}
        out.append({
            "run_id": d.name,
            "updated_at": datetime.fromtimestamp(d.stat().st_mtime, tz=timezone.utc).isoformat(timespec="seconds"),
            "file_count": len(files),
            "has_bpmn": "process.xmi" in names,
            "has_bpsim": "scenario.bpsim.xml" in names,
            "has_jaamsim": "model.jaamsim.xmi" in names,
            "has_cfg": any(n.endswith(".cfg") for n in names),
            "has_kpis": "kpis.json" in names,
        })
    return out


class GuiRequestHandler(BaseHTTPRequestHandler):
    """HTTP request handler serving the offline UI and pipeline REST endpoints."""

    server_version = "BpmnJaamSimGui/1.0"

    def log_message(self, format, *args):
        return

    @property
    def cfg(self):
        return self.server.gui_config

    def _send_json(self, payload, status=HTTPStatus.OK):
        body = json.dumps(payload, indent=2).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _send_bytes(self, data, content_type, status=HTTPStatus.OK, attachment_name=None):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        if attachment_name:
            self.send_header("Content-Disposition", f'attachment; filename="{attachment_name}"')
        self.end_headers()
        self.wfile.write(data)

    def _read_json_body(self):
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError as exc:
            raise ValueError("Invalid Content-Length") from exc
        if length <= 0:
            return {}
        if length > 2 * 1024 * 1024:
            raise ValueError("Request body too large")
        raw = self.rfile.read(length).decode("utf-8")
        try:
            obj = json.loads(raw)
        except ValueError as exc:
            raise ValueError(f"Malformed JSON request body: {exc}") from exc
        if not isinstance(obj, dict):
            raise ValueError("Request body must be a JSON object")
        return obj

    def do_GET(self):
        parsed = urlsplit(self.path)
        path = parsed.path
        query = parse_qs(parsed.query)

        if ".." in path or "\\" in path:
            self._send_json({"error": "Invalid path"}, HTTPStatus.BAD_REQUEST)
            return

        try:
            if path in STATIC_ASSETS:
                asset_name, mime = STATIC_ASSETS[path]
                asset_path = (GUI_DIR / asset_name).resolve()
                asset_path.relative_to(GUI_DIR.resolve())
                self._send_bytes(asset_path.read_bytes(), mime)
                return

            if path == "/api/status":
                settings = resolve_openrouter_settings(env_file=self.cfg.env_file)
                main_cls = REPO_ROOT / ".build" / "com" / "yourorg" / "main" / "Main.class"
                self._send_json({
                    "has_api_key": bool(settings["api_key"]),
                    "api_key_source": settings["api_key_source"],
                    "default_model": settings["model"] or "",
                    "model_source": settings["model_source"],
                    "jaamsim_path": str(self.cfg.jaamsim_exe),
                    "jaamsim_available": self.cfg.jaamsim_exe.is_file(),
                    "java_compiled": main_cls.is_file(),
                    "runs_dir": str(self.cfg.runs_dir),
                })
                return

            if path == "/api/presets":
                self._send_json(_load_presets())
                return

            if path == "/api/runs":
                self._send_json({"runs": _list_runs(self.cfg.runs_dir)})
                return

            if path.startswith("/api/runs/"):
                parts = path[len("/api/runs/"):].split("/")
                if len(parts) == 1 and parts[0]:
                    self._send_json(_get_run_detail(self.cfg.runs_dir, parts[0]))
                    return
                if len(parts) == 3 and parts[1] == "files" and parts[0] and parts[2]:
                    run_dir = _resolve_run_dir(self.cfg.runs_dir, parts[0], must_exist=True)
                    file_path = _resolve_run_file(run_dir, parts[2], must_exist=True)
                    if query.get("download", ["0"])[0] == "1":
                        self._send_bytes(
                            file_path.read_bytes(),
                            "text/plain; charset=utf-8",
                            attachment_name=file_path.name,
                        )
                        return
                    text = file_path.read_text(encoding="utf-8", errors="replace")
                    self._send_json({
                        "name": file_path.name,
                        "path": str(file_path),
                        "content": text,
                        "size_bytes": file_path.stat().st_size,
                        "lines": len(text.splitlines()),
                    })
                    return

            self._send_json({"error": "Not found"}, HTTPStatus.NOT_FOUND)
        except ValueError as exc:
            self._send_json({"error": str(exc)}, HTTPStatus.BAD_REQUEST)
        except FileNotFoundError as exc:
            self._send_json({"error": str(exc)}, HTTPStatus.NOT_FOUND)
        except OSError as exc:
            self._send_json({"error": str(exc)}, HTTPStatus.INTERNAL_SERVER_ERROR)

    def do_POST(self):
        parsed = urlsplit(self.path)
        path = parsed.path
        if ".." in path or "\\" in path:
            self._send_json({"error": "Invalid path"}, HTTPStatus.BAD_REQUEST)
            return

        try:
            body = self._read_json_body()
            if path == "/api/check-key":
                try:
                    info = check_api_key(env_file=self.cfg.env_file, transport=self.cfg.auth_transport)
                    self._send_json(info)
                except ValueError as exc:
                    self._send_json({"valid": False, "error": str(exc)}, HTTPStatus.BAD_REQUEST)
                return

            if path == "/api/validate":
                json_text = body.get("json_text", "")
                profile = body.get("profile", "full")
                if not isinstance(json_text, str) or not json_text.strip():
                    self._send_json({"valid": False, "error": "JSON editor is empty"})
                    return
                try:
                    spec = parse(json_text)
                    summary = _summarize_spec(spec, profile=profile)
                    self._send_json({
                        "valid": True,
                        "status": summary["status"],
                        "issues": summary.get("issues", []),
                        "summary": summary,
                    })
                except ValueError as exc:
                    self._send_json({"valid": False, "error": str(exc)})
                return

            if path == "/api/propose":
                prose = (body.get("prose") or "").strip()
                require(bool(prose), "Please enter a process scenario in prose first.")
                profile = body.get("profile", "full")
                response_format = body.get("response_format", "json_object")
                max_retries = int(body.get("max_retries", 1))
                settings = resolve_openrouter_settings(env_file=self.cfg.env_file)
                model = (body.get("model") or "").strip() or settings["model"]
                require(bool(model), "Specify a model or configure OPENROUTER_MODEL in .env")
                prompt_bytes = load_contract(profile)

                run_id = _sanitize_run_id(body.get("run_name"), self.cfg.runs_dir)
                run_dir = self.cfg.runs_dir / run_id
                run_dir.mkdir(parents=True, exist_ok=False)
                (run_dir / "prose.txt").write_text(prose + "\n", encoding="utf-8")

                session = ExtractionSession(
                    model=model,
                    prompt_bytes=prompt_bytes,
                    user_text=prose,
                    profile=profile,
                    response_format=response_format,
                    transport=self.cfg.transport,
                    env_file=self.cfg.env_file,
                )
                raw, packet, spec, err = session.run_single_shot(max_retries=max_retries)
                _write_proposal_artifacts(run_dir, session, raw, packet)
                self._send_json(_build_proposal_response(run_dir, run_id, session, raw, packet, spec, err))
                return

            if path == "/api/clarify":
                run_id = body.get("run_id") or ""
                answer = (body.get("answer") or "").strip()
                require(bool(answer), "Please enter a clarification answer.")
                max_retries = int(body.get("max_retries", 1))
                run_dir = _resolve_run_dir(self.cfg.runs_dir, run_id, must_exist=True)
                session_file = run_dir / "session.json"
                require(session_file.is_file(), f"No LLM session found for run {run_id}")
                saved = json.loads(session_file.read_text(encoding="utf-8"))
                profile = saved.get("profile", "full")
                session = ExtractionSession(
                    model=saved["model"],
                    prompt_bytes=load_contract(profile),
                    user_text="",
                    profile=profile,
                    response_format=saved.get("response_format", "json_object"),
                    transport=self.cfg.transport,
                    env_file=self.cfg.env_file,
                )
                session.prompt_sha256 = saved.get("prompt_sha256", session.prompt_sha256)
                session.input_sha256 = saved.get("input_sha256", "")
                session.messages = list(saved["messages"])
                session.turns = list(saved.get("turns", []))
                session.messages.append({"role": "user", "content": answer})

                raw, packet, spec, err = session.run_single_shot(max_retries=max_retries)
                _write_proposal_artifacts(run_dir, session, raw, packet)
                self._send_json(_build_proposal_response(run_dir, run_id, session, raw, packet, spec, err))
                return

            if path == "/api/export":
                json_text = body.get("json_text", "")
                profile = body.get("profile", "full")
                seed = int(body.get("seed", 1))
                replications = int(body.get("replications", 1))
                require(isinstance(json_text, str) and bool(json_text.strip()), "JSON IR text is required")
                spec = parse(json_text)
                summary = _summarize_spec(spec, profile=profile)
                require(
                    summary.get("status") == "ready",
                    "Blocked specification (needs_clarification/unsupported) cannot be compiled to BPMN/BPSim.",
                )

                req_run_id = (body.get("run_id") or "").strip()
                if req_run_id:
                    run_dir = _resolve_run_dir(self.cfg.runs_dir, req_run_id, must_exist=True)
                    run_id = req_run_id
                else:
                    run_id = _sanitize_run_id(body.get("run_name") or "manual", self.cfg.runs_dir)
                    run_dir = self.cfg.runs_dir / run_id
                    run_dir.mkdir(parents=True, exist_ok=False)

                prose = body.get("prose")
                if isinstance(prose, str) and prose.strip() and not (run_dir / "prose.txt").exists():
                    (run_dir / "prose.txt").write_text(prose.strip() + "\n", encoding="utf-8")

                tmp_bundle = run_dir / ".bundle_tmp"
                if tmp_bundle.exists():
                    shutil.rmtree(tmp_bundle)
                try:
                    compile_models(spec, tmp_bundle, seed=seed, replications=replications, profile=profile)
                    for fname in ("process.xmi", "scenario.bpsim.xml", "accepted.json"):
                        shutil.move(str(tmp_bundle / fname), str(run_dir / fname))
                finally:
                    if tmp_bundle.exists():
                        shutil.rmtree(tmp_bundle)

                self._send_json({
                    "run_id": run_id,
                    "run_dir": str(run_dir),
                    "summary": summary,
                    "files": _describe_run_files(run_dir),
                })
                return

            if path == "/api/transform":
                run_id = body.get("run_id") or ""
                duration = int(body.get("duration", 3600))
                require(duration > 0, "Fallback duration must be positive")
                run_sim = bool(body.get("run_sim", True))
                exe_override = (body.get("jaamsim_path") or "").strip()
                jaamsim_exe = Path(exe_override) if exe_override else self.cfg.jaamsim_exe

                run_dir = _resolve_run_dir(self.cfg.runs_dir, run_id, must_exist=True)
                bpmn_xmi = run_dir / "process.xmi"
                bpsim_xml = run_dir / "scenario.bpsim.xml"
                require(bpmn_xmi.is_file() and bpsim_xml.is_file(), "Generate BPMN and BPSim files first.")

                # Remove previous transformation/KPI artifacts inside this run folder before re-running.
                for stale in list(run_dir.glob("model*.cfg")) + list(run_dir.glob("model*.jaamsim.xmi")):
                    stale.unlink()
                for stale_name in ("model.runs.txt", "kpis.json", "kpi_report.txt"):
                    sp = run_dir / stale_name
                    if sp.is_file():
                        sp.unlink()

                build_info = _ensure_java_built(plugins_dir=self.cfg.plugins_dir)
                out_prefix = run_dir / "model"
                args_file = REPO_ROOT / ".build" / f"gui-{run_id}.args"
                java_args = [
                    "-cp", build_info["test_cp"],
                    "com.yourorg.main.Main",
                    str(bpmn_xmi),
                    str(out_prefix),
                    str(REPO_ROOT),
                    str(duration),
                    str(bpsim_xml),
                    "process",
                ]
                run_java(build_info["java_exe"], args_file, java_args)

                cfg_paths = _read_runs_manifest(out_prefix)
                all_kpis = {}
                report_blocks = []
                primary_kpis = None
                sim_ran = False
                sim_skipped_reason = None

                if run_sim:
                    if jaamsim_exe.is_file():
                        for cfg_path in cfg_paths:
                            ok, rc, log_txt, kpis = run_and_extract(jaamsim_exe, cfg_path, timeout=30)
                            if not ok or kpis is None:
                                raise RuntimeError(f"JaamSim simulation failed for {cfg_path.name} (rc={rc}):\n{log_txt}")
                            all_kpis[cfg_path.name] = kpis
                            if primary_kpis is None:
                                primary_kpis = kpis
                            report_blocks.append(format_kpi_report(cfg_path.name, kpis))
                        report_text = "\n\n".join(report_blocks) + "\n"
                        kpi_payload = {"primary": primary_kpis, "runs": all_kpis}
                        (run_dir / "kpis.json").write_text(json.dumps(kpi_payload, indent=2) + "\n", encoding="utf-8")
                        (run_dir / "kpi_report.txt").write_text(report_text, encoding="utf-8")
                        sim_ran = True
                    else:
                        sim_skipped_reason = f"JaamSim executable not found at {jaamsim_exe}"
                else:
                    sim_skipped_reason = "Simulation skipped by user option"

                self._send_json({
                    "run_id": run_id,
                    "run_dir": str(run_dir),
                    "cfg_files": [p.name for p in cfg_paths],
                    "sim_ran": sim_ran,
                    "sim_skipped_reason": sim_skipped_reason,
                    "kpis": {"primary": primary_kpis, "runs": all_kpis} if sim_ran else None,
                    "kpi_report": "\n\n".join(report_blocks) if sim_ran else None,
                    "files": _describe_run_files(run_dir),
                })
                return

            if path == "/api/open-jaamsim":
                run_id = body.get("run_id") or ""
                cfg_name = body.get("cfg_file") or "model.cfg"
                exe_override = (body.get("jaamsim_path") or "").strip()
                jaamsim_exe = Path(exe_override) if exe_override else self.cfg.jaamsim_exe
                require(jaamsim_exe.is_file(), f"JaamSim executable not found at {jaamsim_exe}")
                run_dir = _resolve_run_dir(self.cfg.runs_dir, run_id, must_exist=True)
                cfg_path = _resolve_run_file(run_dir, cfg_name, must_exist=True)
                require(cfg_path.suffix.lower() == ".cfg", "Only .cfg files can be opened in JaamSim")
                subprocess.Popen([str(jaamsim_exe), str(cfg_path.resolve())], cwd=str(run_dir))
                self._send_json({"launched": True, "cfg": str(cfg_path)})
                return

            self._send_json({"error": "Not found"}, HTTPStatus.NOT_FOUND)
        except (ValueError, KeyError, TypeError) as exc:
            self._send_json({"error": str(exc)}, HTTPStatus.BAD_REQUEST)
        except FileNotFoundError as exc:
            self._send_json({"error": str(exc)}, HTTPStatus.NOT_FOUND)
        except (RuntimeError, subprocess.CalledProcessError, OSError) as exc:
            self._send_json({"error": str(exc)}, HTTPStatus.INTERNAL_SERVER_ERROR)


def create_server(
    host="127.0.0.1",
    port=0,
    runs_dir=DEFAULT_RUNS_DIR,
    jaamsim_exe=DEFAULT_JAAMSIM,
    plugins_dir=None,
    transport=None,
    auth_transport=None,
    env_file=None,
):
    """Create a configured ThreadingHTTPServer ready for interactive or test use."""
    httpd = ThreadingHTTPServer((host, port), GuiRequestHandler)
    httpd.gui_config = ServerConfig(
        runs_dir=runs_dir,
        jaamsim_exe=jaamsim_exe,
        plugins_dir=plugins_dir,
        transport=transport,
        auth_transport=auth_transport,
        env_file=env_file,
    )
    return httpd


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--host", default="127.0.0.1", help="Bind address (default: 127.0.0.1)")
    p.add_argument("--port", type=int, default=8765, help="HTTP port (default: 8765, or 0 for auto)")
    p.add_argument("--runs-dir", type=Path, default=DEFAULT_RUNS_DIR, help="Directory storing GUI run artifacts")
    p.add_argument("--jaamsim", type=Path, default=DEFAULT_JAAMSIM, help="Path to JaamSim executable")
    p.add_argument("--plugins-dir", type=Path, default=None, help="Optional Eclipse plugins directory")
    p.add_argument("--no-browser", action="store_true", help="Do not open the web browser automatically")
    a = p.parse_args()

    httpd = create_server(
        host=a.host,
        port=a.port,
        runs_dir=a.runs_dir,
        jaamsim_exe=a.jaamsim,
        plugins_dir=a.plugins_dir,
    )
    actual_host, actual_port = httpd.server_address[:2]
    url = f"http://{actual_host}:{actual_port}/"
    print(f"BPMN/BPSim -> JaamSim Studio running at {url}")
    print(f"Runs directory: {httpd.gui_config.runs_dir}")
    print("Press Ctrl+C to stop.")
    if not a.no_browser:
        threading.Timer(0.4, lambda: webbrowser.open(url)).start()
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("\nShutting down GUI server.")
    finally:
        httpd.server_close()


if __name__ == "__main__":
    main()
