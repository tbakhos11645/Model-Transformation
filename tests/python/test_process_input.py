from copy import deepcopy
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

REPO_ROOT = Path(__file__).resolve().parents[2]
FRONTEND_DIR = REPO_ROOT / "frontend"
EXAMPLES_DIR = FRONTEND_DIR / "examples"
if str(FRONTEND_DIR) not in sys.path:
    sys.path.insert(0, str(FRONTEND_DIR))

from llm_client import check_api_key, parse_dotenv, propose as llm_propose, resolve_openrouter_settings
from process_input import BPSIM, compile_models, parse, validate

class ExportTest(unittest.TestCase):
    def setUp(self):
        self.spec=json.loads((EXAMPLES_DIR/"manufacturing.reviewed.json").read_text())
        self.tmp=tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.out=Path(self.tmp.name)/"out"

    def test_flow_association_and_schedule(self):
        # Permuting outgoing flow order does not permute destination probabilities.
        self.spec["flows"].reverse()
        compile_models(self.spec,self.out,3001,311)
        x=ET.parse(self.out/"process.xmi")
        flows={e.get("id"):e for e in x.findall(".//flowElements")}
        self.assertEqual(flows["InspectBranch"].get("outgoing"),"failed passed")
        self.assertEqual(flows["retry"].get("targetRef"),"InspectionServer")
        b=ET.parse(self.out/"scenario.bpsim.xml")
        ns={"b":BPSIM}
        cfg=b.find(".//b:ScenarioParameters",ns)
        self.assertEqual((cfg.get("seed"),cfg.get("replication")),("3001","311"))
        self.assertEqual(cfg.find(".//b:FloatingParameter",ns).get("value"),"72000")
        for k,v in [("passed","0.8"),("failed","0.2")]:
            elt=b.find(f".//b:ElementParameters[@elementRef='{k}']//b:Probability/b:FloatingParameter",ns)
            self.assertEqual(elt.get("value"),v)
        g=b.find(".//b:InterTriggerTimer/b:FloatingParameter",ns)
        self.assertEqual(g.get("value"),"600")

    def test_blocked_and_incomplete_inputs_do_not_export(self):
        partial=deepcopy(self.spec)
        del partial["flows"][2]["probability"]
        for candidate in (partial,
                          {"status":"needs_clarification","issues":["What is the rework time?"]},
                          {"status":"unsupported","issues":["Visit-dependent routing"]}):
            with self.assertRaises(ValueError):
                compile_models(candidate,self.out,1,1)
            self.assertFalse(self.out.exists())

    def test_duplicate_json_key(self):
        with self.assertRaisesRegex(ValueError,"Duplicate JSON field"):
            parse('{"status":"ready","status":"unsupported"}')


class ExpandedFrontendTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)

    def _run_java_main(self, xmi_path, out_prefix, xml_path, scenario_id="process"):
        repo_root = REPO_ROOT
        args_file = repo_root / ".build" / "test.args"
        if not args_file.exists():
            self.skipTest(".build/test.args not present")
        lines = args_file.read_text(encoding="utf-8").splitlines()
        run_args = self.root / f"{Path(out_prefix).name}.java.args"
        arg_lines = [
            lines[0],
            lines[1],
            '"com.yourorg.main.Main"',
            f'"{str(xmi_path).replace(chr(92), "/")}"',
            f'"{str(out_prefix).replace(chr(92), "/")}"',
            f'"{str(repo_root).replace(chr(92), "/")}"',
            '"60"',
            f'"{str(xml_path).replace(chr(92), "/")}"',
            f'"{scenario_id}"',
        ]
        run_args.write_text("\n".join(arg_lines) + "\n", encoding="utf-8")
        res = subprocess.run(["java", f"@{run_args}"], capture_output=True, text=True, check=False)
        if res.returncode != 0:
            self.fail(f"Java Main failed ({res.returncode}):\nSTDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}")
        cfg_path = Path(str(out_prefix) + ".cfg")
        cfg_text = cfg_path.read_text(encoding="utf-8")
        self._verify_jaamsim_cfg(cfg_path, cfg_text)
        return cfg_text

    def _verify_jaamsim_cfg(self, cfg_path, cfg_text):
        for marker in ("Simulation PrintReport { TRUE }", "Simulation ShowLabels { TRUE }", "Define EntityLabel {"):
            self.assertIn(marker, cfg_text)
        js_exe = Path(os.environ.get("JAAMSIM_EXE", r"C:\Users\antoi\Desktop\JaamSim2025-10.exe"))
        if not js_exe.is_file():
            return
        probe = self.root / f"{cfg_path.stem}_probe.cfg"
        txt = cfg_text if "PrintReport" in cfg_text else cfg_text + "\nSimulation PrintReport { TRUE }\n"
        probe.write_text(txt, encoding="utf-8")
        res = subprocess.run([str(js_exe), "-h", str(probe.resolve())], capture_output=True, text=True, timeout=20, check=False)
        log_file = probe.with_suffix(".log")
        rep_file = probe.with_suffix(".rep")
        log_txt = log_file.read_text(encoding="utf-8", errors="replace").strip() if log_file.exists() else ""
        rep_txt = rep_file.read_text(encoding="utf-8", errors="replace") if rep_file.exists() else ""
        if res.returncode != 0 or log_txt or "PresentSimulationTime" not in rep_txt:
            self.fail(f"JaamSim execution failed for {cfg_path.name} (rc={res.returncode}, rep={rep_file.exists()}):\n{log_txt}")

    def test_all_distributions_and_units(self):
        dists = [
            {"distribution": "uniform", "min": 1, "max": 3, "unit": "s"},
            {"distribution": "triangular", "min": 1, "mode": 2, "max": 4, "unit": "min"},
            {"distribution": "normal", "mean": 10, "std": 2, "unit": "s"},
            {"distribution": "truncated_normal", "mean": 10, "std": 2, "min": 5, "max": 15, "unit": "s"},
            {"distribution": "exponential", "mean": 5, "unit": "s"},
            {"distribution": "erlang", "mean": 12, "k": 3, "unit": "s"},
            {"distribution": "gamma", "shape": 2, "scale": 3, "unit": "s"},
            {"distribution": "beta", "shape": 2, "scale": 5, "unit": "s"},
            {"distribution": "weibull", "shape": 1.5, "scale": 10, "unit": "s"},
            {"distribution": "lognormal", "mean": 1.5, "std": 0.4, "unit": "s"},
            {"distribution": "poisson", "mean": 4, "unit": "s"},
            {"distribution": "binomial", "probability": 0.5, "trials": 4, "unit": "s"},
            {"distribution": "discrete", "points": [{"value": 1, "probability": 0.25}, {"value": 3, "probability": 0.75}], "unit": "s"},
            {"distribution": "continuous", "points": [{"value": 1, "probability": 0.0}, {"value": 5, "probability": 1.0}], "unit": "s"},
        ]
        nodes = [{"id": "S", "kind": "start"}]
        flows = []
        prev = "S"
        for i, d in enumerate(dists):
            tid = f"T{i}"
            nodes.append({"id": tid, "kind": "task", "duration": d})
            flows.append({"id": f"F{i}", "from": prev, "to": tid, "transfer_time": {"value": 500, "unit": "ms"}})
            prev = tid
        nodes.append({"id": "E", "kind": "end"})
        flows.append({"id": "FEnd", "from": prev, "to": "E"})
        spec = {
            "status": "ready",
            "nodes": nodes,
            "flows": flows,
            "scenario": {
                "duration": {"value": 1, "unit": "hour"},
                "warmup": {"value": 1, "unit": "min"},
                "inter_arrival": {"value": 0.5, "unit": "min"},
                "count": 10,
            },
        }
        out = self.root / "dists"
        compile_models(spec, out)
        xml_txt = (out / "scenario.bpsim.xml").read_text(encoding="utf-8")
        for tag in ("UniformDistribution", "TriangularDistribution", "NormalDistribution",
                    "TruncatedNormalDistribution", "NegativeExponentialDistribution",
                    "ErlangDistribution", "GammaDistribution", "BetaDistribution",
                    "WeibullDistribution", "LogNormalDistribution", "PoissonDistribution",
                    "BinomialDistribution", "UserDistribution"):
            self.assertIn(tag, xml_txt)
        cfg = self._run_java_main(out / "process.xmi", self.root / "dists-cfg", out / "scenario.bpsim.xml")
        self.assertIn("Define WeibullDistribution { ServiceDist_T8 }", cfg)

    def test_lanes_organizational_and_resource_backed(self):
        spec = {
            "status": "ready",
            "lanes": [
                {"id": "Sales", "name": "SalesTeam", "capacity": 2, "availability": 0.9},
                {"id": "Warehouse", "name": "WarehouseTeam"},
            ],
            "nodes": [
                {"id": "Start", "kind": "start", "lane": "Sales"},
                {"id": "Quote", "kind": "user_task", "lane": "Sales", "duration": {"value": 3, "unit": "min"}},
                {"id": "Pack", "kind": "manual_task", "lane": "Warehouse", "duration": {"value": 4, "unit": "min"}},
                {"id": "End", "kind": "end", "lane": "Warehouse"},
            ],
            "flows": [
                {"id": "f1", "from": "Start", "to": "Quote"},
                {"id": "f2", "from": "Quote", "to": "Pack"},
                {"id": "f3", "from": "Pack", "to": "End"},
            ],
            "scenario": {"duration": {"value": 2, "unit": "hour"}, "inter_arrival": {"value": 10, "unit": "min"}, "count": 5},
        }
        out = self.root / "lanes"
        compile_models(spec, out)
        x = ET.parse(out / "process.xmi")
        lane = x.find(".//lanes[@id='Sales']")
        self.assertIsNotNone(lane)
        self.assertEqual(lane.get("partitionElementRef"), "Sales_Resource")
        rr = x.find(".//flowElements[@id='Quote']/resources")
        self.assertEqual(rr.get("resourceRef"), "Sales_Resource")
        cfg = self._run_java_main(out / "process.xmi", self.root / "lanes-cfg", out / "scenario.bpsim.xml")
        self.assertIn("Define ResourcePool { Sales_Resource }", cfg)
        self.assertIn("Define Seize { Seize_Quote }", cfg)
        self.assertIn("Define Group { SalesTeam  WarehouseTeam }", cfg)

    def test_multi_pool_collaboration_and_request_reply(self):
        spec = {
            "status": "ready",
            "pools": [
                {
                    "id": "Customer",
                    "name": "CustomerPool",
                    "lanes": [{"id": "Buyer", "capacity": 2}],
                    "nodes": [
                        {"id": "CStart", "kind": "start", "lane": "Buyer"},
                        {"id": "PlaceOrder", "kind": "send_task", "lane": "Buyer", "duration": 2},
                        {"id": "RecvOrder", "kind": "receive_task", "lane": "Buyer", "duration": 3},
                        {"id": "CEnd", "kind": "end", "lane": "Buyer"},
                    ],
                    "flows": [
                        {"id": "cf1", "from": "CStart", "to": "PlaceOrder"},
                        {"id": "cf2", "from": "PlaceOrder", "to": "RecvOrder"},
                        {"id": "cf3", "from": "RecvOrder", "to": "CEnd"},
                    ],
                },
                {
                    "id": "Supplier",
                    "name": "SupplierPool",
                    "nodes": [
                        {"id": "SStart", "kind": "start", "trigger": "message"},
                        {"id": "Build", "kind": "service_task", "duration": 10},
                        {"id": "SEnd", "kind": "end", "trigger": "message"},
                    ],
                    "flows": [
                        {"id": "sf1", "from": "SStart", "to": "Build"},
                        {"id": "sf2", "from": "Build", "to": "SEnd"},
                    ],
                },
            ],
            "message_flows": [
                {"id": "ReqMsg", "from": "PlaceOrder", "to": "SStart", "transfer_time": {"value": 1, "unit": "s"}},
                {"id": "RepMsg", "from": "SEnd", "to": "RecvOrder", "transfer_time": {"distribution": "uniform", "min": 1, "max": 3, "unit": "s"}},
            ],
            "scenario": {
                "duration": {"value": 30, "unit": "min"},
                "inter_arrival": {"value": 5, "unit": "min"},
                "count": 4,
            },
        }
        out = self.root / "pools"
        compile_models(spec, out)
        x = ET.parse(out / "process.xmi")
        collab = x.find(".//rootElements[@id='Collab']")
        self.assertIsNotNone(collab)
        self.assertEqual(len(collab.findall("participants")), 2)
        self.assertEqual(len(collab.findall("messageFlows")), 2)
        cfg = self._run_java_main(out / "process.xmi", self.root / "pools-cfg", out / "scenario.bpsim.xml")
        self.assertIn("Entity1 AttributeDefinitionList { { CorrelationId  0 } }", cfg)
        self.assertIn("Define Duplicate { SendDup_PlaceOrder }", cfg)
        self.assertIn("Define Combine { RecvSync_RecvOrder }", cfg)
        self.assertIn("RecvSync_RecvOrder Match { 'this.obj.CorrelationId' }", cfg)
        self.assertIn("MsgFlow_ReqMsg TravelTime { 1.0 s }", cfg)
        self.assertIn("Define UniformDistribution { MsgTransferDist_RepMsg }", cfg)

    def test_parallel_signals_timers_boundary_subprocess_batch_observability_artifacts(self):
        spec = {
            "status": "ready",
            "resources": [{"id": "Bench", "capacity": 2}],
            "signals": ["Go"],
            "properties": [{"name": "Weight", "initial": 2.5}, {"name": "Checked", "initial": False}],
            "nodes": [
                {"id": "Start", "kind": "start"},
                {"id": "Fork", "kind": "parallel"},
                {
                    "id": "MainTask", "kind": "task", "duration": 5,
                    "resources": [{"id": "Bench", "quantity": 1}],
                    "queue": {"fifo": False, "max_length": 10, "priority": 1},
                    "set_properties": [{"name": "Checked", "value": True}],
                    "observe": ["processing_time", "queue_length"],
                },
                {"id": "Timeout", "kind": "boundary_timer", "attached_to": "MainTask", "duration": 15},
                {"id": "WaitSig", "kind": "signal_catch", "signal": "Go"},
                {"id": "SideDelay", "kind": "timer_delay", "duration": 3},
                {"id": "EmitSig", "kind": "signal_throw", "signal": "Go"},
                {"id": "Join", "kind": "parallel"},
                {
                    "id": "Cell", "kind": "subprocess",
                    "nodes": [
                        {"id": "SubStart", "kind": "start"},
                        {"id": "SubWork", "kind": "task", "duration": 2, "capacity": 2},
                        {"id": "SubEnd", "kind": "end"},
                    ],
                    "flows": [
                        {"id": "subf1", "from": "SubStart", "to": "SubWork"},
                        {"id": "subf2", "from": "SubWork", "to": "SubEnd"},
                    ],
                },
                {"id": "PackStep", "kind": "task", "duration": 1, "batch": {"mode": "pack", "size": 2}},
                {"id": "UnpackStep", "kind": "task", "duration": 1, "batch": {"mode": "unpack"}},
                {"id": "EndOk", "kind": "end"},
                {"id": "EndTimeout", "kind": "end"},
            ],
            "flows": [
                {"id": "f1", "from": "Start", "to": "Fork"},
                {"id": "f2a", "from": "Fork", "to": "MainTask"},
                {"id": "f2b", "from": "Fork", "to": "SideDelay"},
                {"id": "f3a", "from": "MainTask", "to": "WaitSig"},
                {"id": "f3b", "from": "SideDelay", "to": "EmitSig"},
                {"id": "f4a", "from": "WaitSig", "to": "Join"},
                {"id": "f4b", "from": "EmitSig", "to": "Join"},
                {"id": "f5", "from": "Join", "to": "Cell"},
                {"id": "f6", "from": "Cell", "to": "PackStep"},
                {"id": "f7", "from": "PackStep", "to": "UnpackStep"},
                {"id": "f8", "from": "UnpackStep", "to": "EndOk"},
                {"id": "fTimeout", "from": "Timeout", "to": "EndTimeout"},
            ],
            "notes": [{"id": "N1", "text": "Batch packing stage", "attached_to": "PackStep"}],
            "groups": [{"id": "BatchGroup", "members": ["PackStep", "UnpackStep"]}],
            "scenario": {
                "duration": {"value": 120, "unit": "s"},
                "inter_arrival": {"value": 4, "unit": "s"},
                "count": 6,
                "trace_output": True,
            },
        }
        out = self.root / "rich"
        compile_models(spec, out)
        cfg = self._run_java_main(out / "process.xmi", self.root / "rich-cfg", out / "scenario.bpsim.xml")
        for expected in (
            "Define Duplicate { Fork }",
            "Define Combine { Join }",
            "Define SignalThreshold { Go }",
            "Define EntityDelay { SideDelay  MainTask }",
            "Define SubModel { Cell }",
            "Define Pack { PackStep }",
            "Define Unpack { UnpackStep }",
            "Define Assign { Assign_MainTask }",
            "Define Statistics { Stats_MainTask }",
            "Define ExpressionStatistics { QueueStats_MainTask }",
            "Define ExpressionLogger { ScenarioTrace }",
            "Define Text { Note_N1 }",
            "Define Group { BatchGroup }",
        ):
            self.assertIn(expected, cfg)

    def test_end_to_end_manufacturing_baseline_java(self):
        spec = json.loads((EXAMPLES_DIR / "manufacturing.reviewed.json").read_text(encoding="utf-8"))
        out = self.root / "mfg"
        compile_models(spec, out)
        cfg = self._run_java_main(out / "process.xmi", self.root / "mfg-cfg", out / "scenario.bpsim.xml")
        self.assertIn("Define DiscreteDistribution { Probability_InspectBranch }", cfg)
        self.assertIn("InspectionServer ServiceTime { 120.0 s }", cfg)

    def test_openrouter_single_shot_session_and_retry(self):
        text_path = self.root / "input.txt"
        text_path.write_text("Start then Work for 10s then End. Arrive every 5s, 2 items, horizon 60s.", encoding="utf-8")

        # 1. Clean single-shot with json_schema format
        calls = []

        def ok_transport(payload):
            calls.append(payload)
            return {
                "id": "resp_1",
                "model": payload["model"],
                "choices": [{"message": {"content": json.dumps({
                    "status": "ready",
                    "nodes": [{"id": "S", "kind": "start"}, {"id": "W", "kind": "task", "duration": 10}, {"id": "E", "kind": "end"}],
                    "flows": [{"id": "f1", "from": "S", "to": "W"}, {"id": "f2", "from": "W", "to": "E"}],
                    "scenario": {"duration": 60, "inter_arrival": 5, "count": 2},
                })}}],
            }

        out1 = self.root / "prop1"
        llm_propose(text_path, "openai/gpt-4o-mini", out1, profile="full", response_format="json_schema", transport=ok_transport)
        self.assertEqual(len(calls), 1)
        self.assertEqual(calls[0]["response_format"]["type"], "json_schema")
        sess = json.loads((out1 / "session.json").read_text(encoding="utf-8"))
        self.assertEqual(len(sess["messages"]), 3)
        self.assertEqual(sess["profile"], "full")

        # 2. Validator-guided self-repair (--max-retries 1)
        bad_then_good = [
            json.dumps({
                "status": "ready",
                "nodes": [{"id": "S", "kind": "start"}, {"id": "W", "kind": "task", "duration": -5}, {"id": "E", "kind": "end"}],
                "flows": [{"id": "f1", "from": "S", "to": "W"}, {"id": "f2", "from": "W", "to": "E"}],
                "scenario": {"duration": 60, "inter_arrival": 5, "count": 2},
            }),
            json.dumps({
                "status": "ready",
                "nodes": [{"id": "S", "kind": "start"}, {"id": "W", "kind": "task", "duration": 10}, {"id": "E", "kind": "end"}],
                "flows": [{"id": "f1", "from": "S", "to": "W"}, {"id": "f2", "from": "W", "to": "E"}],
                "scenario": {"duration": 60, "inter_arrival": 5, "count": 2},
            }),
        ]
        idx = [0]

        def retry_transport(payload):
            content = bad_then_good[idx[0]]
            idx[0] += 1
            return {"id": f"resp_{idx[0]}", "model": payload["model"], "choices": [{"message": {"content": content}}]}

        out2 = self.root / "prop2"
        llm_propose(text_path, "openai/gpt-4o-mini", out2, max_retries=1, transport=retry_transport)
        self.assertEqual(idx[0], 2)
        meta = json.loads((out2 / "metadata.json").read_text(encoding="utf-8"))
        self.assertEqual(meta["attempts"], 2)

    def test_rejections_and_baseline_profile(self):
        # Baseline profile rejects parallel gateways
        par_spec = {
            "status": "ready",
            "nodes": [
                {"id": "S", "kind": "start"}, {"id": "F", "kind": "parallel"},
                {"id": "A", "kind": "task", "seconds": 1}, {"id": "B", "kind": "task", "seconds": 1},
                {"id": "J", "kind": "parallel"}, {"id": "E", "kind": "end"},
            ],
            "flows": [
                {"id": "f1", "from": "S", "to": "F"}, {"id": "f2", "from": "F", "to": "A"},
                {"id": "f3", "from": "F", "to": "B"}, {"id": "f4", "from": "A", "to": "J"},
                {"id": "f5", "from": "B", "to": "J"}, {"id": "f6", "from": "J", "to": "E"},
            ],
            "scenario": {"interval_seconds": 5, "count": 2, "duration_seconds": 20},
        }
        with self.assertRaisesRegex(ValueError, "Unsupported node"):
            validate(par_spec, profile="baseline")
        self.assertIsNotNone(validate(par_spec, profile="full"))

        # Same-pool message flow rejected
        bad_pool = {
            "status": "ready",
            "pools": [{
                "id": "P1",
                "nodes": [{"id": "S", "kind": "start"}, {"id": "ST", "kind": "send_task"}, {"id": "E", "kind": "end"}],
                "flows": [{"id": "f1", "from": "S", "to": "ST"}, {"id": "f2", "from": "ST", "to": "E"}],
            }],
            "message_flows": [{"id": "mf1", "from": "ST", "to": "ST"}],
            "scenario": {"duration": 10, "inter_arrival": 2},
        }
        with self.assertRaisesRegex(ValueError, "two different pools"):
            validate(bad_pool)

        # Batching task in resource-backed lane rejected
        bad_batch_lane = {
            "status": "ready",
            "lanes": [{"id": "L1", "capacity": 2}],
            "nodes": [
                {"id": "S", "kind": "start", "lane": "L1"},
                {"id": "P", "kind": "task", "lane": "L1", "batch": {"mode": "pack", "size": 2}},
                {"id": "E", "kind": "end", "lane": "L1"},
            ],
            "flows": [{"id": "f1", "from": "S", "to": "P"}, {"id": "f2", "from": "P", "to": "E"}],
            "scenario": {"duration": 10, "inter_arrival": 2},
        }
        with self.assertRaisesRegex(ValueError, "cannot belong to resource-backed lane"):
            validate(bad_batch_lane)

    def test_dotenv_settings_and_check_key(self):
        parsed = parse_dotenv(
            "# comment\n"
            "\n"
            "export OPENROUTER_API_KEY=\"sk-or-v1-test123\"\n"
            "OPENROUTER_MODEL = 'openai/gpt-4o-mini'\n"
            "EMPTY=\n"
        )
        self.assertEqual(parsed["OPENROUTER_API_KEY"], "sk-or-v1-test123")
        self.assertEqual(parsed["OPENROUTER_MODEL"], "openai/gpt-4o-mini")
        self.assertEqual(parsed["EMPTY"], "")

        env_path = self.root / ".env"
        env_path.write_text(
            "OPENROUTER_API_KEY=sk-or-from-file\n"
            "OPENROUTER_MODEL=anthropic/claude-3.5-sonnet\n",
            encoding="utf-8",
        )
        from_file = resolve_openrouter_settings(env_file=env_path, environ={})
        self.assertEqual(from_file["api_key"], "sk-or-from-file")
        self.assertEqual(from_file["model"], "anthropic/claude-3.5-sonnet")
        self.assertEqual(from_file["api_key_source"], str(env_path))
        self.assertEqual(from_file["model_source"], str(env_path))

        overridden = resolve_openrouter_settings(
            env_file=env_path,
            environ={"OPENROUTER_API_KEY": "sk-or-from-env", "OPENROUTER_MODEL": "openai/gpt-4o"},
        )
        self.assertEqual(overridden["api_key"], "sk-or-from-env")
        self.assertEqual(overridden["model"], "openai/gpt-4o")
        self.assertEqual(overridden["api_key_source"], "env")
        self.assertEqual(overridden["model_source"], "env")

        text_path = self.root / "input.txt"
        text_path.write_text("Start then Work for 10s then End.", encoding="utf-8")

        called_models = []

        def model_capture_transport(payload):
            called_models.append(payload["model"])
            return {
                "id": "resp_env",
                "model": payload["model"],
                "choices": [{"message": {"content": json.dumps({
                    "status": "ready",
                    "nodes": [{"id": "S", "kind": "start"}, {"id": "W", "kind": "task", "duration": 10}, {"id": "E", "kind": "end"}],
                    "flows": [{"id": "f1", "from": "S", "to": "W"}, {"id": "f2", "from": "W", "to": "E"}],
                    "scenario": {"duration": 60, "inter_arrival": 5, "count": 2},
                })}}],
            }

        out_dir = self.root / "prop_env"
        llm_propose(text_path, out=out_dir, env_file=env_path, environ={}, transport=model_capture_transport)
        self.assertEqual(called_models, ["anthropic/claude-3.5-sonnet"])
        meta = json.loads((out_dir / "metadata.json").read_text(encoding="utf-8"))
        self.assertEqual(meta["requested_model"], "anthropic/claude-3.5-sonnet")

        empty_env = self.root / ".env.empty"
        empty_env.write_text("OPENROUTER_API_KEY=\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "Pass --model or set OPENROUTER_MODEL"):
            llm_propose(text_path, out=self.root / "prop_nomodel", env_file=empty_env, environ={})
        with self.assertRaisesRegex(ValueError, "Set OPENROUTER_API_KEY"):
            llm_propose(text_path, model="openai/gpt-4o-mini", out=self.root / "prop_nokey", env_file=empty_env, environ={})
        with self.assertRaisesRegex(ValueError, "Set OPENROUTER_API_KEY"):
            check_api_key(env_file=empty_env, environ={})

        def mock_auth(url, key):
            self.assertTrue(url.endswith("/auth/key"))
            self.assertEqual(key, "sk-or-from-file")
            return {"data": {"label": "work-key", "usage": 1.25, "limit": 20.0, "is_free_tier": False}}

        status = check_api_key(env_file=env_path, environ={}, transport=mock_auth)
        self.assertTrue(status["valid"])
        self.assertEqual(status["source"], str(env_path))
        self.assertEqual(status["label"], "work-key")
        self.assertEqual(status["default_model"], "anthropic/claude-3.5-sonnet")
        self.assertNotIn("sk-or-from-file", json.dumps(status))

    def test_wood_workshop_features_and_java_e2e(self):
        ww_spec_path = REPO_ROOT / "experiments" / "wood_workshop" / "specs" / "s0_baseline.json"
        spec = parse(ww_spec_path.read_text(encoding="utf-8"))
        out = self.root / "ww_s0"
        compile_models(spec, out, seed=1, replications=1)
        self.assertTrue((out / "general_params.txt").is_file())
        self.assertTrue((out / "production_params.txt").is_file())
        x = ET.parse(out / "process.xmi")
        self.assertIsNotNone(x.find(".//timeSeries[@id='ArrivalTS']"))
        self.assertIsNotNone(x.find(".//dataFiles[@id='ParamsVec']"))
        self.assertIsNotNone(x.find(".//standaloneDistributions[@name='UColor']"))
        self.assertIsNotNone(x.find(".//displays[@id='PaintingQueueGraph']"))
        proc = x.find(".//rootElements[@id='Process']")
        self.assertIsNotNone(proc)
        self.assertEqual(proc.get("operatingTimeSeriesRef"), "OpenTS")
        xor = x.find(".//flowElements[@id='PaintRoute']")
        self.assertIsNotNone(xor)
        self.assertEqual(xor.get("UseConditionalRouting"), "true")
        # Copy external data files into self.root in case JAAMSIM_EXE is configured for probe verification.
        for ef_name in ("general_params.txt", "production_params.txt"):
            (self.root / ef_name).write_text((out / ef_name).read_text(encoding="utf-8"), encoding="utf-8")
        cfg = self._run_java_main(out / "process.xmi", self.root / "ww-s0-cfg", out / "scenario.bpsim.xml")
        for expected in (
            "Define FileToVector { ParamsVec }",
            "Define FileToMatrix { ParamsMat }",
            "Define TimeSeries { ArrivalTS  OpenTS }",
            "Define NonStatExponentialDist { ArrivalDist_PanelArrival }",
            "Define ResourceUnit { CuttingOperator }",
            "Define EntityProcessor { Cutting  RedBooth  GreenBooth }",
            "Define ExpressionThreshold { Thresh_Cutting }",
            "Define TimeSeriesThreshold { SchedThresh_Process }",
            "Define Graph { PaintingQueueGraph }",
        ):
            self.assertIn(expected, cfg)

        bad_nonstat = deepcopy(spec)
        bad_nonstat["scenario"]["inter_arrival"] = {"distribution": "nonstat_exponential", "time_series": "MissingTS"}
        with self.assertRaisesRegex(ValueError, "Unknown time_series"):
            validate(bad_nonstat)

        bad_default = deepcopy(spec)
        bad_default["flows"] = [f for f in bad_default["flows"] if f["id"] != "f_sort_green"]
        with self.assertRaisesRegex(ValueError, "Routing attributes outside exclusive split"):
            validate(bad_default)

        bad_global_counter = deepcopy(spec)
        for node in bad_global_counter["nodes"]:
            if node["id"] == "RecordConforming":
                node["set_properties"] = [{"name": "total_shipped", "expression": "[Entity1].total_shipped + 1"}]
        with self.assertRaisesRegex(ValueError, r"Global \[Entity1\]\.total_shipped counter update"):
            validate(bad_global_counter)

if __name__=="__main__":
    unittest.main()
