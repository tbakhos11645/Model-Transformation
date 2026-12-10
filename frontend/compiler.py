"""Deterministic compiler from validated JSON IR to BPMN 2.0 XMI and BPSim 2.0 XML."""
import json
import xml.etree.ElementTree as ET

from schema import MAX_INT32, TASK_KINDS, TIME_UNITS, require, validate, validate_time_spec

BPMN = "http://www.omg.org/spec/BPMN/20100524/MODEL-XMI"
XMI = "http://www.omg.org/XMI"
XSI = "http://www.w3.org/2001/XMLSchema-instance"
BPSIM = "http://www.bpsim.org/schemas/2.0"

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


def _write_bundle(out, root, doc, spec):
    out.mkdir(parents=True, exist_ok=False)
    for tree, name in ((root, "process.xmi"), (doc, "scenario.bpsim.xml")):
        ET.indent(tree)
        ET.ElementTree(tree).write(out / name, encoding="utf-8", xml_declaration=True)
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

    def emit_container_elements(parent_el, cinfo, lane_resources, emit_lane_set):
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
            if kind in TASK_KINDS:
                if n.get("capacity", 1) > 1:
                    attrib["Capacity"] = str(n["capacity"])
                if "batch" in n:
                    b = n["batch"]
                    attrib["BatchMode"] = b["mode"].upper()
                    if "size" in b:
                        attrib["BatchSize"] = str(b["size"])
                if "queue" in n:
                    q = n["queue"]
                    if "fifo" in q:
                        attrib["QueueFifo"] = "true" if q["fifo"] else "false"
                    if "max_length" in q:
                        attrib["QueueMaxValidLength"] = str(q["max_length"])
            el = ET.SubElement(parent_el, "flowElements", attrib)

            if kind in ("signal_throw", "signal_catch"):
                ET.SubElement(el, "eventDefinitions", {
                    f"{{{XSI}}}type": "bpmn:SignalEventDefinition", "id": next_ed_id("SigDef"), "signalRef": n["signal"]
                })
            elif (kind in ("message_throw", "message_catch")
                  or (kind in ("start", "end") and n.get("trigger") == "message")):
                ET.SubElement(el, "eventDefinitions", {
                    f"{{{XSI}}}type": "bpmn:MessageEventDefinition", "id": next_ed_id("MsgDef")
                })
            elif kind in TASK_KINDS:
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
                emit_container_elements(el, n["_compiled"], {}, False)

        for f in cinfo["flows"]:
            ET.SubElement(parent_el, "flowElements", {
                f"{{{XSI}}}type": "bpmn:SequenceFlow",
                "id": f["id"],
                "sourceRef": f["from"],
                "targetRef": f["to"],
            })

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
        proc_el = ET.SubElement(root, "rootElements", {
            f"{{{XSI}}}type": "bpmn:Process", "id": pid, "name": proc["name"]
        })
        if p_idx == 0:
            for pr in spec.get("properties", []):
                # Wait: BPSim ScenarioParameters handles typed initial values via PropertyParameters below,
                # OR we also declare Property directly with formatted InitialValue string.
                v = pr["initial"]
                init_str = "TRUE" if v is True else "FALSE" if v is False else (f"'{v}'" if isinstance(v, str) else str(v))
                ET.SubElement(proc_el, "properties", {
                    "id": next_ed_id("Prop"), "name": pr["name"], "InitialValue": init_str
                })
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

    for rid, res in checked["top_resources"].items():
        ET.SubElement(root, "rootElements", {
            f"{{{XSI}}}type": "bpmn:Resource", "id": rid, "name": rid, "Capacity": str(res["capacity"])
        })
    for lrid, lres in all_lane_resources.items():
        ET.SubElement(root, "rootElements", {
            f"{{{XSI}}}type": "bpmn:Resource", "id": lres["id"], "name": lres["id"], "Capacity": str(lres["capacity"])
        })
    for sid in spec.get("signals", []):
        ET.SubElement(root, "rootElements", {
            f"{{{XSI}}}type": "bpmn:Signal", "id": sid, "name": sid
        })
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
            arrivals_map = {checked["non_msg_starts"][0]: validate_time_spec(sc["inter_arrival"], require_positive=True)}
        else:
            arrivals_map = {
                sid: validate_time_spec(ts, require_positive=True) for sid, ts in sc["arrivals"].items()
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
                ep = ET.SubElement(scenario, "ElementParameters", elementRef=nid)
                cp = ET.SubElement(ep, "ControlParameters")
                _emit_param_value(ET.SubElement(cp, "InterTriggerTimer"), arrivals_map[nid])
                if nid in counts_map:
                    ET.SubElement(ET.SubElement(cp, "TriggerCount"), "NumericParameter", value=str(counts_map[nid]))
            elif kind in TASK_KINDS:
                obs = set(n.get("observe", []))
                has_dur = "seconds" in n or "duration" in n
                has_avail = "availability" in n
                has_prio = "queue" in n and "priority" in n["queue"]
                has_props = bool(n.get("set_properties")) or ("queue_length" in obs)
                if has_dur or "processing_time" in obs or has_avail or has_prio or has_props:
                    ep = ET.SubElement(scenario, "ElementParameters", elementRef=nid)
                    if has_dur or "processing_time" in obs:
                        tp = ET.SubElement(ep, "TimeParameters")
                        pt = ET.SubElement(tp, "ProcessingTime")
                        if "processing_time" in obs:
                            ET.SubElement(pt, "ResultRequest").text = "mean"
                        if has_dur:
                            ts = validate_time_spec(n["seconds"] if "seconds" in n else n["duration"])
                            _emit_param_value(pt, ts)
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
                        for entry in n.get("set_properties", []):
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
            if "transfer_time" in f or "probability" in f:
                ep = ET.SubElement(scenario, "ElementParameters", elementRef=f["id"])
                if "transfer_time" in f:
                    _emit_param_value(ET.SubElement(ET.SubElement(ep, "TimeParameters"), "TransferTime"),
                                      validate_time_spec(f["transfer_time"]))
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
