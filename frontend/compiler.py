"""Deterministic compiler from validated JSON IR to BPMN 2.0 XMI and BPSim 2.0 XML."""
import json
import xml.etree.ElementTree as ET

from schema import MAX_INT32, TASK_KINDS, TIME_UNITS, require, to_seconds, validate, validate_time_spec

BPMN = "http://www.omg.org/spec/BPMN/20100524/MODEL-XMI"
XMI = "http://www.omg.org/XMI"
XSI = "http://www.w3.org/2001/XMLSchema-instance"
BPSIM = "http://www.bpsim.org/schemas/2.0"
JAAMSIM_TS_UNITS = {"ms": "ms", "s": "s", "min": "min", "hour": "h", "day": "d"}
EXEC_MODE_MAP = {"server": "SERVER", "seize_release": "SEIZE_RELEASE", "processor": "PROCESSOR"}
RES_MODE_MAP = {"resource": "RESOURCE", "unit": "UNIT", "pool": "POOL"}
METRIC_KIND_MAP = {
    "expression_statistics": "EXPRESSION_STATISTICS",
    "expression_logger": "EXPRESSION_LOGGER",
    "custom_output": "CUSTOM_OUTPUT",
}
DISPLAY_KIND_MAP = {
    "graph": "GRAPH",
    "bar_gauge": "BAR_GAUGE",
    "boolean_indicator": "BOOLEAN_INDICATOR",
    "text": "TEXT",
}

BPMN_TASK_TYPES = {
    "task": "Task",
    "user_task": "UserTask",
    "service_task": "ServiceTask",
    "manual_task": "ManualTask",
    "send_task": "SendTask",
    "receive_task": "ReceiveTask",
}
BPMN_SIMPLE_TYPES = {
    "start": "StartEvent",
    "end": "EndEvent",
    "xor": "ExclusiveGateway",
    "parallel": "ParallelGateway",
    "timer_delay": "IntermediateCatchEvent",
    "boundary_timer": "BoundaryEvent",
    "signal_throw": "IntermediateThrowEvent",
    "signal_catch": "IntermediateCatchEvent",
    "message_throw": "IntermediateThrowEvent",
    "message_catch": "IntermediateCatchEvent",
    "subprocess": "SubProcess",
}


def _emit_param_value(parent, time_spec):
    kind = time_spec["kind"]
    unit = time_spec.get("unit", "s")
    if kind == "constant":
        attrs = {"value": str(time_spec["value"])}
        if unit != "s":
            attrs["timeUnit"] = unit
        ET.SubElement(parent, "FloatingParameter", attrs)
        return
    if kind == "uniform":
        ET.SubElement(parent, "UniformDistribution", {
            "min": str(time_spec["min"]), "max": str(time_spec["max"]), "timeUnit": unit
        })
    elif kind == "triangular":
        ET.SubElement(parent, "TriangularDistribution", {
            "min": str(time_spec["min"]), "mode": str(time_spec["mode"]), "max": str(time_spec["max"]), "timeUnit": unit
        })
    elif kind == "normal":
        ET.SubElement(parent, "NormalDistribution", {
            "mean": str(time_spec["mean"]), "standardDeviation": str(time_spec["std"]), "timeUnit": unit
        })
    elif kind == "truncated_normal":
        ET.SubElement(parent, "TruncatedNormalDistribution", {
            "mean": str(time_spec["mean"]), "standardDeviation": str(time_spec["std"]),
            "min": str(time_spec["min"]), "max": str(time_spec["max"]), "timeUnit": unit
        })
    elif kind == "exponential":
        ET.SubElement(parent, "NegativeExponentialDistribution", {"mean": str(time_spec["mean"]), "timeUnit": unit})
    elif kind == "erlang":
        ET.SubElement(parent, "ErlangDistribution", {
            "mean": str(time_spec["mean"]), "k": str(time_spec["k"]), "timeUnit": unit
        })
    elif kind == "gamma":
        ET.SubElement(parent, "GammaDistribution", {
            "shape": str(time_spec["shape"]), "scale": str(time_spec["scale"]), "timeUnit": unit
        })
    elif kind == "beta":
        ET.SubElement(parent, "BetaDistribution", {
            "shape": str(time_spec["shape"]), "scale": str(time_spec["scale"]), "timeUnit": unit
        })
    elif kind == "weibull":
        ET.SubElement(parent, "WeibullDistribution", {
            "shape": str(time_spec["shape"]), "scale": str(time_spec["scale"]), "timeUnit": unit
        })
    elif kind == "lognormal":
        ET.SubElement(parent, "LogNormalDistribution", {
            "mean": str(time_spec["mean"]), "standardDeviation": str(time_spec["std"]), "timeUnit": unit
        })
    elif kind == "poisson":
        ET.SubElement(parent, "PoissonDistribution", {"mean": str(time_spec["mean"]), "timeUnit": unit})
    elif kind == "binomial":
        ET.SubElement(parent, "BinomialDistribution", {
            "probability": str(time_spec["probability"]), "trials": str(time_spec["trials"]), "timeUnit": unit
        })
    elif kind in ("discrete", "continuous"):
        ud = ET.SubElement(parent, "UserDistribution", {
            "discrete": "true" if kind == "discrete" else "false", "timeUnit": unit
        })
        for pt in time_spec["points"]:
            dp = ET.SubElement(ud, "UserDistributionDataPoint", {"probability": str(pt["probability"])})
            ET.SubElement(dp, "FloatingParameter", {"value": str(pt["value"])})
    else:
        raise ValueError(f"Unsupported TimeSpec kind: {kind}")


def _emit_typed_literal(parent, val):
    if type(val) is bool:
        ET.SubElement(parent, "BooleanParameter", {"value": "true" if val else "false"})
    elif type(val) is int:
        ET.SubElement(parent, "NumericParameter", {"value": str(val)})
    elif type(val) is float:
        ET.SubElement(parent, "FloatingParameter", {"value": str(val)})
    else:
        ET.SubElement(parent, "StringParameter", {"value": str(val)})


def _compile_baseline(spec, checked, out, seed, replications):
    for p, u in (("bpmn", BPMN), ("xmi", XMI), ("xsi", XSI)):
        ET.register_namespace(p, u)
    nodes, ins, outs, start = checked["nodes"], checked["incoming"], checked["outgoing"], checked["start"]
    root = ET.Element(f"{{{BPMN}}}Definitions", {
        f"{{{XMI}}}version": "2.0", "id": "Definitions", "targetNamespace": "urn:reviewed-process"
    })
    process = ET.SubElement(root, "rootElements", {f"{{{XSI}}}type": "bpmn:Process", "id": "Process"})
    kinds = {"start": "StartEvent", "task": "Task", "xor": "ExclusiveGateway", "end": "EndEvent"}
    for k, n in nodes.items():
        attrib = {f"{{{XSI}}}type": "bpmn:" + kinds[n["kind"]], "id": k, "name": k}
        if ins[k]:
            attrib["incoming"] = " ".join(f["id"] for f in ins[k])
        if outs[k]:
            attrib["outgoing"] = " ".join(f["id"] for f in outs[k])
        ET.SubElement(process, "flowElements", attrib)
    for f in spec["flows"]:
        ET.SubElement(process, "flowElements", {
            f"{{{XSI}}}type": "bpmn:SequenceFlow", "id": f["id"], "sourceRef": f["from"], "targetRef": f["to"]
        })
    doc = ET.Element("BPSimData", xmlns=BPSIM)
    scenario = ET.SubElement(doc, "Scenario", id="process")
    setup = ET.SubElement(scenario, "ScenarioParameters", baseTimeUnit="s", seed=str(seed), replication=str(replications))

    def param(group, tag, n, kind="FloatingParameter"):
        ET.SubElement(ET.SubElement(group, tag), kind, value=str(n))

    def group_for(k, name):
        return ET.SubElement(ET.SubElement(scenario, "ElementParameters", elementRef=k), name)

    s = spec["scenario"]
    param(setup, "Duration", s["duration_seconds"])
    g = group_for(start, "ControlParameters")
    param(g, "InterTriggerTimer", s["interval_seconds"])
    param(g, "TriggerCount", s["count"], "NumericParameter")
    for k, n in nodes.items():
        if n["kind"] == "task":
            param(group_for(k, "TimeParameters"), "ProcessingTime", n["seconds"])
    for f in spec["flows"]:
        if "probability" in f:
            param(group_for(f["id"], "ControlParameters"), "Probability", f["probability"])
    _write_bundle(out, root, doc, spec)


def _time_spec_uses_expr(ts):
    if ts["kind"] in ("expression", "nonstat_exponential"):
        return True
    return any(k.endswith("_expr") for k in ts)


def _format_assignment(entry):
    if "expression" in entry and "name" not in entry:
        return entry["expression"].strip()
    if "expression" in entry:
        return f"this.obj.{entry['name']} = {entry['expression'].strip()}"
    v = entry["value"]
    lit = "TRUE" if v is True else "FALSE" if v is False else (f"'{v}'" if isinstance(v, str) else str(v))
    return f"this.obj.{entry['name']} = {lit}"


def _emit_xmi_dist(parent, tag, dist_name, ts, unit_override=None):
    kind = ts["kind"]
    unit = unit_override or "TIME"
    if kind == "nonstat_exponential":
        ET.SubElement(parent, tag, {
            "name": dist_name, "kind": "NONSTAT_EXPONENTIAL", "unit": "TIME", "timeSeriesRef": ts["time_series"]
        })
        return
    dist_el = ET.SubElement(parent, tag, {"name": dist_name, "kind": kind.upper(), "unit": unit})
    u_kw = "DIMENSIONLESS" if unit == "DIMENSIONLESS" else "TIME"
    ts_unit = ts.get("unit", "s")
    scale = 1.0 if unit == "DIMENSIONLESS" else TIME_UNITS[ts_unit]

    def add_p(pname, num_key=None, expr_key=None, dimless_param=False):
        attrs = {"name": pname, "unit": "DIMENSIONLESS" if dimless_param else u_kw}
        if expr_key and expr_key in ts:
            attrs["expression"] = ts[expr_key]
        else:
            attrs["value"] = str(float(ts[num_key]) * (1.0 if dimless_param else scale))
        ET.SubElement(dist_el, "params", attrs)

    if kind == "uniform":
        add_p("minValue", "min", "min_expr")
        add_p("maxValue", "max", "max_expr")
    elif kind == "triangular":
        add_p("minValue", "min")
        add_p("mode", "mode")
        add_p("maxValue", "max")
    elif kind == "normal":
        add_p("mean", "mean")
        add_p("standardDeviation", "std")
    elif kind == "truncated_normal":
        add_p("mean", "mean")
        add_p("standardDeviation", "std")
        add_p("minValue", "min")
        add_p("maxValue", "max")
    elif kind == "exponential":
        add_p("mean", "mean", "mean_expr")
    elif kind == "erlang":
        add_p("mean", "mean")
        add_p("shape", "k", dimless_param=True)
    elif kind == "gamma":
        add_p("shape", "shape", dimless_param=True)
        add_p("mean", "scale")
    elif kind == "beta":
        add_p("alpha", "shape", dimless_param=True)
        add_p("beta", "scale", dimless_param=True)
        add_p("scale", "scale")
    elif kind == "weibull":
        add_p("shape", "shape", "shape_expr", dimless_param=True)
        add_p("scale", "scale", "scale_expr")
    elif kind == "lognormal":
        add_p("normalMean", "mean", dimless_param=True)
        add_p("normalStandardDeviation", "std", dimless_param=True)
        add_p("scale", "scale" if "scale" in ts else "mean")
    elif kind == "poisson":
        add_p("mean", "mean", dimless_param=True)
        add_p("scale", "mean")
    elif kind == "binomial":
        add_p("probability", "probability", dimless_param=True)
        add_p("trials", "trials", dimless_param=True)
        add_p("scale", "trials")
    elif kind == "discrete":
        for i, pt in enumerate(ts["points"]):
            ET.SubElement(dist_el, "params", {"name": f"value_{i}", "value": str(pt["value"] * scale), "unit": u_kw})
            ET.SubElement(dist_el, "params", {"name": f"prob_{i}", "value": str(pt["probability"]), "unit": "DIMENSIONLESS"})
    elif kind == "continuous":
        for i, pt in enumerate(ts["points"]):
            ET.SubElement(dist_el, "params", {"name": f"value_{i}", "value": str(pt["value"] * scale), "unit": u_kw})
            ET.SubElement(dist_el, "params", {"name": f"cumprob_{i}", "value": str(pt["probability"]), "unit": "DIMENSIONLESS"})


def _emit_xmi_downtime(parent, dt, idx):
    attrs = {
        "name": dt.get("name", dt["id"]),
        "immediate": "true" if dt.get("mode", "forced") == "immediate" else "false",
        "workingTime": "true" if dt.get("working_time") else "false",
    }
    first_spec = validate_time_spec(dt["first"], allow_expr=True) if "first" in dt else {"kind": "constant", "value": 0.0, "unit": "s"}
    int_spec = validate_time_spec(dt["interval"], require_positive=True, allow_expr=True)
    dur_spec = validate_time_spec(dt["duration"], require_positive=True, allow_expr=True)
    if first_spec["kind"] == "constant":
        attrs["firstDowntime"] = str(to_seconds(first_spec))
    if int_spec["kind"] == "constant":
        attrs["interval"] = str(to_seconds(int_spec))
    if dur_spec["kind"] == "constant":
        attrs["duration"] = str(to_seconds(dur_spec))
    el = ET.SubElement(parent, "downtimes", attrs)
    if first_spec["kind"] != "constant":
        _emit_xmi_dist(el, "firstDowntimeDistribution", f"DtFirst_{dt['id']}_{idx}", first_spec)
    if int_spec["kind"] != "constant":
        _emit_xmi_dist(el, "intervalDistribution", f"DtInterval_{dt['id']}_{idx}", int_spec)
    if dur_spec["kind"] != "constant":
        _emit_xmi_dist(el, "durationDistribution", f"DtDur_{dt['id']}_{idx}", dur_spec)


def _write_bundle(out, root, doc, spec):
    out.mkdir(parents=True, exist_ok=False)
    for tree, name in ((root, "process.xmi"), (doc, "scenario.bpsim.xml")):
        ET.indent(tree)
        ET.ElementTree(tree).write(out / name, encoding="utf-8", xml_declaration=True)
    for ef in spec.get("external_files", []):
        if ef["kind"] == "vector":
            txt = " ".join(str(x) for x in ef["data"]) + "\n"
        else:
            txt = "\n".join(" ".join(str(x) for x in row) for row in ef["data"]) + "\n"
        (out / ef["file"]).write_text(txt, encoding="utf-8")
    (out / "accepted.json").write_text(json.dumps(spec, indent=2) + "\n", encoding="utf-8")


def compile_models(spec, out, seed=1, replications=1, profile="full"):
    checked = validate(spec, profile=profile)
    require(checked is not None, "Blocked responses are not executable")
    require(1 <= replications <= 1000 and 0 <= seed <= MAX_INT32 - (replications - 1),
            "Invalid seed or replication range")
    if checked["mode"] == "baseline":
        _compile_baseline(spec, checked, out, seed, replications)
        return

    for p, u in (("bpmn", BPMN), ("xmi", XMI), ("xsi", XSI)):
        ET.register_namespace(p, u)

    root = ET.Element(f"{{{BPMN}}}Definitions", {
        f"{{{XMI}}}version": "2.0", "id": "Definitions", "targetNamespace": "urn:reviewed-process"
    })
    ed_seq = [0]

    def next_ed_id(prefix):
        ed_seq[0] += 1
        return f"_{prefix}_{ed_seq[0]}"

    sc = spec["scenario"]
    if set(sc) == {"interval_seconds", "count", "duration_seconds"} and len(checked["non_msg_starts"]) == 1:
        arrivals_map = {checked["non_msg_starts"][0]: validate_time_spec(sc["interval_seconds"], require_positive=True)}
    elif "inter_arrival" in sc:
        arrivals_map = {checked["non_msg_starts"][0]: validate_time_spec(sc["inter_arrival"], require_positive=True, known_ts=checked.get("top_ts"))}
    else:
        arrivals_map = {
            sid: validate_time_spec(ts, require_positive=True, known_ts=checked.get("top_ts"))
            for sid, ts in sc["arrivals"].items()
        }

    def emit_container_elements(parent_el, cinfo, lane_resources, emit_lane_set, is_subprocess=False):
        if emit_lane_set and cinfo["lanes"]:
            ls = ET.SubElement(parent_el, "laneSets", {"id": next_ed_id("LaneSet")})
            for lid, linfo in cinfo["lanes"].items():
                ln_raw = linfo["raw"]
                lattrs = {
                    "id": lid,
                    "name": ln_raw.get("name", lid),
                    "flowNodeRefs": " ".join(linfo["members"]),
                }
                if lid in lane_resources:
                    lattrs["partitionElementRef"] = lane_resources[lid]["id"]
                ET.SubElement(ls, "lanes", lattrs)

        nodes, ins, outs = cinfo["nodes"], cinfo["incoming"], cinfo["outgoing"]
        boundaries_by_task = {}
        for k, n in nodes.items():
            if n["kind"] == "boundary_timer":
                boundaries_by_task.setdefault(n["attached_to"], []).append(k)
        for k, n in nodes.items():
            kind = n["kind"]
            btype = BPMN_TASK_TYPES[kind] if kind in TASK_KINDS else BPMN_SIMPLE_TYPES[kind]
            attrib = {f"{{{XSI}}}type": f"bpmn:{btype}", "id": k, "name": n.get("name", k)}
            if ins[k]:
                attrib["incoming"] = " ".join(f["id"] for f in ins[k])
            if outs[k]:
                attrib["outgoing"] = " ".join(f["id"] for f in outs[k])
            if k in boundaries_by_task:
                attrib["boundaryEventRefs"] = " ".join(boundaries_by_task[k])
            if kind == "boundary_timer":
                attrib["cancelActivity"] = "true"
                attrib["attachedToRef"] = n["attached_to"]
            if kind == "xor" and len(outs[k]) > 1:
                default_flows = [f for f in outs[k] if f.get("default") is True]
                if default_flows:
                    attrib["UseConditionalRouting"] = "true"
                    attrib["default"] = default_flows[0]["id"]
            if kind in TASK_KINDS:
                if n.get("capacity", 1) > 1:
                    attrib["Capacity"] = str(n["capacity"])
                if "capacity_expr" in n:
                    attrib["CapacityExpr"] = n["capacity_expr"]
                if n.get("execution_mode", "auto") != "auto":
                    attrib["ExecutionMode"] = EXEC_MODE_MAP[n["execution_mode"]]
                if "open_condition" in n:
                    attrib["OpenCondition"] = n["open_condition"]
                if n.get("ignore_schedule"):
                    attrib["IgnoreOperatingSchedule"] = "true"
                if "seconds" in n or "duration" in n:
                    dur_ts = validate_time_spec(n["seconds"] if "seconds" in n else n["duration"], allow_expr=True)
                    if dur_ts["kind"] == "expression":
                        attrib["TimeExpr"] = dur_ts["expression"]
                if "batch" in n:
                    b = n["batch"]
                    attrib["BatchMode"] = b["mode"].upper()
                    if "size_expr" in b:
                        attrib["BatchSizeExpr"] = b["size_expr"]
                    elif "size" in b:
                        attrib["BatchSize"] = str(b["size"])
                if "queue" in n:
                    q = n["queue"]
                    if "fifo" in q:
                        attrib["QueueFifo"] = "true" if q["fifo"] else "false"
                    if "max_length" in q:
                        attrib["QueueMaxValidLength"] = str(q["max_length"])
            el = ET.SubElement(parent_el, "flowElements", attrib)

            if kind == "start" and not is_subprocess and n.get("trigger") != "message":
                arr_ts = arrivals_map[k]
                if arr_ts["kind"] == "nonstat_exponential":
                    _emit_xmi_dist(el, "interArrivalDistribution", f"ArrivalDist_{k}", arr_ts)
                for entry in n.get("set_properties", []):
                    ET.SubElement(el, "assignments", {"body": _format_assignment(entry)})
            elif kind in ("signal_throw", "signal_catch"):
                ET.SubElement(el, "eventDefinitions", {
                    f"{{{XSI}}}type": "bpmn:SignalEventDefinition", "id": next_ed_id("SigDef"), "signalRef": n["signal"]
                })
            elif (kind in ("message_throw", "message_catch")
                  or (kind in ("start", "end") and n.get("trigger") == "message")):
                ET.SubElement(el, "eventDefinitions", {
                    f"{{{XSI}}}type": "bpmn:MessageEventDefinition", "id": next_ed_id("MsgDef")
                })
            elif kind in TASK_KINDS:
                if "seconds" in n or "duration" in n:
                    dur_ts = validate_time_spec(n["seconds"] if "seconds" in n else n["duration"], allow_expr=True)
                    if dur_ts["kind"] != "expression" and _time_spec_uses_expr(dur_ts):
                        _emit_xmi_dist(el, "serviceTimeDistribution", f"ServiceDist_{k}", dur_ts)
                for idx_dt, dt in enumerate(n.get("downtimes", [])):
                    _emit_xmi_downtime(el, dt, idx_dt)
                for entry in n.get("set_properties", []):
                    if "expression" in entry:
                        ET.SubElement(el, "assignments", {"body": _format_assignment(entry)})
                if "statistics" in n:
                    st = n["statistics"]
                    ET.SubElement(el, "metrics", {
                        "name": st.get("id", f"Stats_{k}"),
                        "kind": "STATISTICS",
                        "expression": st["expression"],
                        "unit": st.get("unit", "DIMENSIONLESS"),
                    })
                if "logger" in n:
                    lg = n["logger"]
                    lg_el = ET.SubElement(el, "metrics", {
                        "name": lg.get("id", f"Logger_{k}"),
                        "kind": "ENTITY_LOGGER",
                        "includeInitialization": "true" if lg.get("include_initialization") else "false",
                    })
                    for ex in lg["expressions"]:
                        ET.SubElement(lg_el, "expressions", {"body": ex})
                role_specs = []
                for rr in n.get("resources", []):
                    role_specs.append((rr["id"], rr.get("quantity", 1)))
                lid = n.get("lane")
                if lid and lid in lane_resources and not any(rid == lane_resources[lid]["id"] for rid, _ in role_specs):
                    role_specs.append((lane_resources[lid]["id"], 1))
                for rid, qty in role_specs:
                    ET.SubElement(el, "resources", {
                        f"{{{XSI}}}type": "bpmn:ResourceRole",
                        "id": next_ed_id("RR"),
                        "name": rid,
                        "resourceRef": rid,
                        "Quantity": str(qty),
                    })
            elif kind == "subprocess":
                emit_container_elements(el, n["_compiled"], {}, False, is_subprocess=True)

        for f in cinfo["flows"]:
            f_attrs = {
                f"{{{XSI}}}type": "bpmn:SequenceFlow",
                "id": f["id"],
                "sourceRef": f["from"],
                "targetRef": f["to"],
            }
            tr_ts = validate_time_spec(f["transfer_time"], allow_expr=True) if "transfer_time" in f else None
            if tr_ts and tr_ts["kind"] == "expression":
                f_attrs["TravelTimeExpr"] = tr_ts["expression"]
            sf_el = ET.SubElement(parent_el, "flowElements", f_attrs)
            if "condition" in f:
                ET.SubElement(sf_el, "conditionExpression", {
                    f"{{{XSI}}}type": "bpmn:FormalExpression",
                    "id": next_ed_id("Cond"),
                    "language": "JaamSim",
                    "JaamSimExpression": f["condition"],
                })
            if tr_ts and tr_ts["kind"] != "expression" and _time_spec_uses_expr(tr_ts):
                _emit_xmi_dist(sf_el, "travelTimeDistribution", f"TransferDist_{f['id']}", tr_ts)

    all_lane_resources = {}
    notes_by_proc = {}
    for i, nt in enumerate(spec.get("notes", [])):
        target_id = nt.get("attached_to")
        owner = checked["node_owner"][target_id] if target_id else checked["processes"][0]["id"]
        notes_by_proc.setdefault(owner, []).append((i, nt))
    groups_by_proc = {}
    for gr in spec.get("groups", []):
        owner = checked["node_owner"][gr["members"][0]]
        groups_by_proc.setdefault(owner, []).append(gr)

    for p_idx, proc in enumerate(checked["processes"]):
        pid = proc["id"]
        proc_attrs = {f"{{{XSI}}}type": "bpmn:Process", "id": pid, "name": proc["name"]}
        if "operating_schedule" in sc:
            osched = sc["operating_schedule"]
            proc_attrs["operatingTimeSeriesRef"] = osched["time_series"]
            proc_attrs["operatingMinLimit"] = str(osched.get("min_open", 0.5))
        proc_el = ET.SubElement(root, "rootElements", proc_attrs)
        if p_idx == 0:
            for pr in spec.get("properties", []):
                v = pr["initial"]
                init_str = "TRUE" if v is True else "FALSE" if v is False else (f"'{v}'" if isinstance(v, str) else str(v))
                ET.SubElement(proc_el, "properties", {
                    "id": next_ed_id("Prop"), "name": pr["name"], "InitialValue": init_str
                })
            for mt in spec.get("metrics", []):
                m_attrs = {"name": mt["id"], "kind": METRIC_KIND_MAP[mt["kind"]]}
                if "unit" in mt:
                    m_attrs["unit"] = mt["unit"]
                if "expression" in mt:
                    m_attrs["expression"] = mt["expression"]
                if "interval" in mt:
                    m_attrs["interval"] = str(to_seconds(validate_time_spec(mt["interval"])))
                if mt.get("include_initialization"):
                    m_attrs["includeInitialization"] = "true"
                m_el = ET.SubElement(proc_el, "metrics", m_attrs)
                for ex in mt.get("expressions", []):
                    ET.SubElement(m_el, "expressions", {"body": ex})
        all_lane_resources.update(proc["lane_resources"])
        emit_container_elements(proc_el, proc, proc["lane_resources"], True)

        for idx, nt in notes_by_proc.get(pid, []):
            nid = nt.get("id", f"Note_{idx + 1}")
            ET.SubElement(proc_el, "artifacts", {
                f"{{{XSI}}}type": "bpmn:TextAnnotation", "id": nid, "text": nt["text"]
            })
            if "attached_to" in nt:
                ET.SubElement(proc_el, "artifacts", {
                    f"{{{XSI}}}type": "bpmn:Association",
                    "id": next_ed_id("Assoc"),
                    "sourceRef": nid,
                    "targetRef": nt["attached_to"],
                })
        for gr in groups_by_proc.get(pid, []):
            ET.SubElement(proc_el, "artifacts", {
                f"{{{XSI}}}type": "bpmn:Group",
                "id": gr["id"],
                "name": gr.get("name", gr["id"]),
                "groupedElements": " ".join(gr["members"]),
            })

    raw_res_map = {r["id"]: r for r in spec.get("resources", [])}
    for rid, res in checked["top_resources"].items():
        r_attrs = {f"{{{XSI}}}type": "bpmn:Resource", "id": rid, "name": rid, "Capacity": str(res["capacity"])}
        if res.get("mode", "resource") != "resource":
            r_attrs["ResourceMode"] = RES_MODE_MAP[res["mode"]]
        if res.get("capacity_expr") is not None:
            r_attrs["CapacityExpr"] = res["capacity_expr"]
        r_el = ET.SubElement(root, "rootElements", r_attrs)
        for idx_dt, dt in enumerate(raw_res_map.get(rid, {}).get("downtimes", [])):
            _emit_xmi_downtime(r_el, dt, idx_dt)
    for lrid, lres in all_lane_resources.items():
        ET.SubElement(root, "rootElements", {
            f"{{{XSI}}}type": "bpmn:Resource", "id": lres["id"], "name": lres["id"], "Capacity": str(lres["capacity"])
        })
    for sid in spec.get("signals", []):
        ET.SubElement(root, "rootElements", {
            f"{{{XSI}}}type": "bpmn:Signal", "id": sid, "name": sid
        })
    for ts in spec.get("time_series", []):
        pt_strs = []
        for pt in ts["points"]:
            pt_spec = validate_time_spec(pt["time"])
            pt_val = pt_spec["value"]
            pt_u = JAAMSIM_TS_UNITS[pt_spec["unit"]]
            pt_strs.append(f"{{ {pt_val} {pt_u} {pt['value']} }}")
        ts_attrs = {
            "id": ts["id"],
            "name": ts.get("name", ts["id"]),
            "unit": ts.get("unit", "DIMENSIONLESS"),
            "valueList": " ".join(pt_strs),
        }
        if "cycle" in ts:
            ts_attrs["cycleTime"] = str(to_seconds(validate_time_spec(ts["cycle"])))
        ET.SubElement(root, "timeSeries", ts_attrs)
    for ef in spec.get("external_files", []):
        ET.SubElement(root, "dataFiles", {
            "id": ef["id"],
            "name": ef["id"],
            "kind": ef["kind"].upper(),
            "fileName": ef["file"],
        })
    for sd in spec.get("sampling_distributions", []):
        sd_spec = validate_time_spec(sd["spec"], allow_expr=True)
        sd_unit = "DIMENSIONLESS" if sd.get("dimensionless", True) else "TIME"
        _emit_xmi_dist(root, "standaloneDistributions", sd["id"], sd_spec, unit_override=sd_unit)
    for disp in spec.get("displays", []):
        d_attrs = {"id": disp["id"], "name": disp["id"], "kind": DISPLAY_KIND_MAP[disp["kind"]]}
        for src_k, dst_k in (("title", "title"), ("expression", "expression"), ("format", "format"),
                             ("true_colour", "trueColour"), ("false_colour", "falseColour")):
            if src_k in disp:
                d_attrs[dst_k] = disp[src_k]
        d_el = ET.SubElement(root, "displays", d_attrs)
        for ex in disp.get("expressions", []):
            ET.SubElement(d_el, "expressions", {"body": ex})
    if checked["has_pools"]:
        collab = ET.SubElement(root, "rootElements", {
            f"{{{XSI}}}type": "bpmn:Collaboration", "id": "Collab", "name": "Collaboration"
        })
        for proc in checked["processes"]:
            ET.SubElement(collab, "participants", {
                "id": f"Participant_{proc['id']}", "name": proc["name"], "processRef": proc["id"]
            })
        for mf in spec.get("message_flows", []):
            ET.SubElement(collab, "messageFlows", {
                "id": mf["id"], "sourceRef": mf["from"], "targetRef": mf["to"]
            })

    # --- Build BPSim 2.0 XML ---
    doc = ET.Element("BPSimData", xmlns=BPSIM)
    scenario = ET.SubElement(doc, "Scenario", id="process")
    sc = spec["scenario"]
    sp_attrs = {"baseTimeUnit": "s", "seed": str(seed), "replication": str(replications)}
    if sc.get("trace_output"):
        sp_attrs["traceOutput"] = "true"
    setup = ET.SubElement(scenario, "ScenarioParameters", sp_attrs)

    if set(sc) == {"interval_seconds", "count", "duration_seconds"} and len(checked["non_msg_starts"]) == 1:
        _emit_param_value(ET.SubElement(setup, "Duration"), validate_time_spec(sc["duration_seconds"]))
        arrivals_map = {checked["non_msg_starts"][0]: validate_time_spec(sc["interval_seconds"], require_positive=True)}
        counts_map = {checked["non_msg_starts"][0]: sc["count"]}
    else:
        _emit_param_value(ET.SubElement(setup, "Duration"), validate_time_spec(sc["duration"], require_positive=True))
        if "warmup" in sc:
            _emit_param_value(ET.SubElement(setup, "Warmup"), validate_time_spec(sc["warmup"]))
        if "inter_arrival" in sc:
            arrivals_map = {checked["non_msg_starts"][0]: validate_time_spec(sc["inter_arrival"], require_positive=True, known_ts=checked.get("top_ts"))}
        else:
            arrivals_map = {
                sid: validate_time_spec(ts, require_positive=True, known_ts=checked.get("top_ts")) for sid, ts in sc["arrivals"].items()
            }
        counts_map = dict(sc.get("counts", {}))
        if "count" in sc:
            for sid in checked["non_msg_starts"]:
                counts_map.setdefault(sid, sc["count"])

    if spec.get("properties"):
        pp = ET.SubElement(setup, "PropertyParameters")
        for pr in spec["properties"]:
            _emit_typed_literal(ET.SubElement(pp, "Property", {"name": pr["name"]}), pr["initial"])

    # Resource availabilities
    for rid, res in {**checked["top_resources"], **{r["id"]: r for r in all_lane_resources.values()}}.items():
        if res["availability"] is not None:
            ep = ET.SubElement(scenario, "ElementParameters", elementRef=rid)
            rp = ET.SubElement(ep, "ResourceParameters")
            ET.SubElement(ET.SubElement(rp, "Availability"), "FloatingParameter", value=str(res["availability"]))

    def emit_container_bpsim(cinfo, is_subprocess=False):
        for nid, n in cinfo["nodes"].items():
            kind = n["kind"]
            if kind == "start" and not is_subprocess and n.get("trigger") != "message":
                arr_ts = arrivals_map[nid]
                has_nonstat = arr_ts["kind"] == "nonstat_exponential"
                if not has_nonstat or nid in counts_map:
                    ep = ET.SubElement(scenario, "ElementParameters", elementRef=nid)
                    cp = ET.SubElement(ep, "ControlParameters")
                    if not has_nonstat:
                        _emit_param_value(ET.SubElement(cp, "InterTriggerTimer"), arr_ts)
                    if nid in counts_map:
                        ET.SubElement(ET.SubElement(cp, "TriggerCount"), "NumericParameter", value=str(counts_map[nid]))
            elif kind in TASK_KINDS:
                obs = set(n.get("observe", []))
                dur_ts = validate_time_spec(n["seconds"] if "seconds" in n else n["duration"], allow_expr=True) if ("seconds" in n or "duration" in n) else None
                has_bpsim_dur = dur_ts is not None and not _time_spec_uses_expr(dur_ts)
                has_avail = "availability" in n
                has_prio = "queue" in n and "priority" in n["queue"]
                lit_props = [entry for entry in n.get("set_properties", []) if "expression" not in entry]
                has_props = bool(lit_props) or ("queue_length" in obs)
                if has_bpsim_dur or "processing_time" in obs or has_avail or has_prio or has_props:
                    ep = ET.SubElement(scenario, "ElementParameters", elementRef=nid)
                    if has_bpsim_dur or "processing_time" in obs:
                        tp = ET.SubElement(ep, "TimeParameters")
                        pt = ET.SubElement(tp, "ProcessingTime")
                        if "processing_time" in obs:
                            ET.SubElement(pt, "ResultRequest").text = "mean"
                        if has_bpsim_dur:
                            _emit_param_value(pt, dur_ts)
                    if has_avail:
                        rp = ET.SubElement(ep, "ResourceParameters")
                        ET.SubElement(ET.SubElement(rp, "Availability"), "FloatingParameter", value=str(n["availability"]))
                    if has_prio:
                        prp = ET.SubElement(ep, "PriorityParameters")
                        prio = n["queue"]["priority"]
                        tag = "NumericParameter" if type(prio) is int else "FloatingParameter"
                        ET.SubElement(ET.SubElement(prp, "Priority"), tag, value=str(prio))
                    if has_props:
                        pp = ET.SubElement(ep, "PropertyParameters")
                        for entry in lit_props:
                            _emit_typed_literal(ET.SubElement(pp, "Property", {"name": entry["name"]}), entry["value"])
                        if "queue_length" in obs:
                            ET.SubElement(ET.SubElement(pp, "QueueLength"), "ResultRequest").text = "max"
            elif kind == "timer_delay":
                ep = ET.SubElement(scenario, "ElementParameters", elementRef=nid)
                _emit_param_value(ET.SubElement(ET.SubElement(ep, "TimeParameters"), "Duration"),
                                  validate_time_spec(n["duration"]))
            elif kind == "boundary_timer":
                ep = ET.SubElement(scenario, "ElementParameters", elementRef=nid)
                _emit_param_value(ET.SubElement(ET.SubElement(ep, "TimeParameters"), "Duration"),
                                  validate_time_spec(n["duration"]))
            elif kind == "subprocess":
                emit_container_bpsim(n["_compiled"], is_subprocess=True)

        for f in cinfo["flows"]:
            tr_ts = validate_time_spec(f["transfer_time"], allow_expr=True) if "transfer_time" in f else None
            has_bpsim_tr = tr_ts is not None and not _time_spec_uses_expr(tr_ts)
            if has_bpsim_tr or "probability" in f:
                ep = ET.SubElement(scenario, "ElementParameters", elementRef=f["id"])
                if has_bpsim_tr:
                    _emit_param_value(ET.SubElement(ET.SubElement(ep, "TimeParameters"), "TransferTime"), tr_ts)
                if "probability" in f:
                    ET.SubElement(ET.SubElement(ET.SubElement(ep, "ControlParameters"), "Probability"),
                                  "FloatingParameter", value=str(f["probability"]))

    for proc in checked["processes"]:
        emit_container_bpsim(proc)
    for mf in spec.get("message_flows", []):
        if "transfer_time" in mf:
            ep = ET.SubElement(scenario, "ElementParameters", elementRef=mf["id"])
            _emit_param_value(ET.SubElement(ET.SubElement(ep, "TimeParameters"), "TransferTime"),
                              validate_time_spec(mf["transfer_time"]))

    _write_bundle(out, root, doc, spec)
