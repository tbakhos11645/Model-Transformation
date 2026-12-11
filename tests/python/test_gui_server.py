import json
from pathlib import Path
import sys
import tempfile
import threading
import unittest
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import xml.etree.ElementTree as ET

REPO_ROOT = Path(__file__).resolve().parents[2]
FRONTEND_DIR = REPO_ROOT / "frontend"
EXAMPLES_DIR = FRONTEND_DIR / "examples"
if str(FRONTEND_DIR) not in sys.path:
    sys.path.insert(0, str(FRONTEND_DIR))

from gui_server import create_server  # noqa: E402


class GuiServerTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        root = Path(self.tmp.name)
        self.runs_dir = root / "runs"
        self.env_file = root / ".env"
        self.secret_key = "sk-or-v1-test-super-secret-value-123456"
        self.env_file.write_text(
            f"OPENROUTER_API_KEY={self.secret_key}\nOPENROUTER_MODEL=deepseek/deepseek-v4.1-flash\n",
            encoding="utf-8",
        )
        self.reviewed_json = (EXAMPLES_DIR / "manufacturing.reviewed.json").read_text(encoding="utf-8").strip()
        self.calls = []

        def mock_transport(payload):
            self.calls.append(payload)
            if len(self.calls) == 1:
                content = json.dumps({
                    "status": "needs_clarification",
                    "issues": ["How long does rework take?"],
                })
            else:
                content = self.reviewed_json
            return {
                "id": f"resp-{len(self.calls)}",
                "model": payload["model"],
                "choices": [{"message": {"content": content}}],
            }

        def mock_auth(url, api_key):
            return {
                "data": {
                    "label": "test-key",
                    "usage": 0.0,
                    "limit": None,
                    "is_free_tier": False,
                }
            }

        self.server = create_server(
            host="127.0.0.1",
            port=0,
            runs_dir=self.runs_dir,
            jaamsim_exe=root / "nonexistent-jaamsim.exe",
            transport=mock_transport,
            auth_transport=mock_auth,
            env_file=self.env_file,
        )
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.addCleanup(self._stop_server)
        port = self.server.server_address[1]
        self.base_url = f"http://127.0.0.1:{port}"

    def _stop_server(self):
        self.server.shutdown()
        self.server.server_close()

    def _get(self, path):
        with urlopen(f"{self.base_url}{path}", timeout=15) as resp:
            return resp.status, resp.headers.get("Content-Type", ""), resp.read().decode("utf-8")

    def _post(self, path, payload):
        req = Request(
            f"{self.base_url}{path}",
            data=json.dumps(payload).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        with urlopen(req, timeout=60) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))

    def test_static_assets_status_presets_and_key_redaction(self):
        for path, marker in (
            ("/", "step-filter-bar"),
            ("/", "btn-toggle-kpis"),
            ("/styles.css", ".step-filter-btn"),
            ("/app.js", "selectStepView"),
        ):
            code, _ct, text = self._get(path)
            self.assertEqual(code, 200)
            self.assertIn(marker, text)

        code, _ct, status_raw = self._get("/api/status")
        self.assertEqual(code, 200)
        self.assertNotIn(self.secret_key, status_raw)
        status = json.loads(status_raw)
        self.assertTrue(status["has_api_key"])
        self.assertEqual(status["default_model"], "deepseek/deepseek-v4.1-flash")

        code, key_info = self._post("/api/check-key", {})
        self.assertEqual(code, 200)
        self.assertTrue(key_info["valid"])
        self.assertEqual(key_info["label"], "test-key")
        self.assertNotIn(self.secret_key, json.dumps(key_info))

        code, _ct, presets_raw = self._get("/api/presets")
        self.assertEqual(code, 200)
        presets = json.loads(presets_raw)
        self.assertGreaterEqual(len(presets["presets"]), 3)
        self.assertTrue(presets["manufacturing_json"])

    def test_validate_propose_clarify_export_transform_and_inspect(self):
        # 1. Validation endpoint checks ready, blocked, and malformed inputs
        _c, val_ok = self._post("/api/validate", {"json_text": self.reviewed_json})
        self.assertTrue(val_ok["valid"])
        self.assertEqual(val_ok["status"], "ready")

        _c, val_blk = self._post(
            "/api/validate",
            {"json_text": json.dumps({"status": "needs_clarification", "issues": ["Missing time"]})},
        )
        self.assertTrue(val_blk["valid"])
        self.assertEqual(val_blk["status"], "needs_clarification")

        _c, val_bad = self._post("/api/validate", {"json_text": "{not valid json"})
        self.assertFalse(val_bad["valid"])

        # 2. Propose returns needs_clarification first, then clarify resolves to ready JSON
        _c, prop = self._post("/api/propose", {
            "prose": "Release 100 parts, inspect, pack, rework if failed.",
            "run_name": "mfg-gui",
        })
        run_id = prop["run_id"]
        self.assertEqual(prop["status"], "needs_clarification")
        self.assertEqual(prop["issues"], ["How long does rework take?"])

        _c, clar = self._post("/api/clarify", {
            "run_id": run_id,
            "answer": "Rework takes four minutes per visit.",
        })
        self.assertEqual(clar["status"], "ready")
        self.assertIsNone(clar["validation_error"])

        # 3. Export generates process.xmi + scenario.bpsim.xml + accepted.json
        _c, exp = self._post("/api/export", {
            "run_id": run_id,
            "json_text": clar["raw_json"],
            "seed": 1,
            "replications": 1,
        })
        exp_names = {f["name"] for f in exp["files"]}
        self.assertTrue({"prose.txt", "proposed.json", "accepted.json", "process.xmi", "scenario.bpsim.xml"}.issubset(exp_names))

        # Verify generated XML files are well-formed and inspectable
        _c, _ct, bpmn_json = self._get(f"/api/runs/{run_id}/files/process.xmi")
        bpmn_payload = json.loads(bpmn_json)
        ET.fromstring(bpmn_payload["content"])
        _c, _ct, bpsim_json = self._get(f"/api/runs/{run_id}/files/scenario.bpsim.xml")
        ET.fromstring(json.loads(bpsim_json)["content"])

        # 4. Transform executes real Java ATL + M2T to produce JaamSim XMI and CFG
        _c, xform = self._post("/api/transform", {"run_id": run_id, "duration": 60, "run_sim": False})
        self.assertIn("model.cfg", xform["cfg_files"])
        self.assertFalse(xform["sim_ran"])

        _c, _ct, detail_raw = self._get(f"/api/runs/{run_id}")
        detail = json.loads(detail_raw)
        detail_names = {f["name"] for f in detail["files"]}
        self.assertTrue({"model.jaamsim.xmi", "model.cfg", "model.runs.txt"}.issubset(detail_names))

        _c, _ct, cfg_raw = self._get(f"/api/runs/{run_id}/files/model.cfg")
        cfg_text = json.loads(cfg_raw)["content"]
        self.assertIn("Define Server { InspectionServer", cfg_text)
        self.assertIn("Simulation RunDuration { 72000.0 s }", cfg_text)

        # Download mode returns raw file text with attachment header
        with urlopen(f"{self.base_url}/api/runs/{run_id}/files/model.cfg?download=1", timeout=15) as dl:
            self.assertIn("attachment", dl.headers.get("Content-Disposition", ""))
            self.assertIn("Define SimEntity", dl.read().decode("utf-8"))

        # Runs listing shows our run
        _c, _ct, runs_raw = self._get("/api/runs")
        runs_ids = [r["run_id"] for r in json.loads(runs_raw)["runs"]]
        self.assertIn(run_id, runs_ids)

    def test_path_traversal_rejected(self):
        _c, exp = self._post("/api/export", {"json_text": self.reviewed_json})
        run_id = exp["run_id"]
        for bad_path in (
            "/api/runs/..%2F..",
            "/api/runs/../etc",
            f"/api/runs/{run_id}/files/../../.env",
            f"/api/runs/{run_id}/files/..%2F.env",
        ):
            with self.assertRaises(HTTPError) as ctx:
                urlopen(f"{self.base_url}{bad_path}", timeout=10)
            self.assertIn(ctx.exception.code, (400, 404))
            ctx.exception.close()


if __name__ == "__main__":
    unittest.main()
