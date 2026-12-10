"""JSON IR schema, strict duplicate-key parser, and semantic validator for Text-to-BPMN."""
import json
import math
import re

IDENT_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]{0,79}$")
BAD_CFG_CHARS_RE = re.compile(r"[\r\n'{}]")
MAX_INT32 = 2147483647
TIME_UNITS = {"ms": 0.001, "s": 1.0, "min": 60.0, "hour": 3600.0, "day": 86400.0}

BASELINE_KINDS = {"start", "task", "xor", "end"}
TASK_KINDS = {"task", "user_task", "service_task", "manual_task", "send_task", "receive_task"}
FULL_NODE_KINDS = (
    {"start", "end", "xor", "parallel", "timer_delay", "boundary_timer",
     "signal_throw", "signal_catch", "message_throw", "message_catch", "subprocess"}
    | TASK_KINDS
)
SENDER_KINDS = {"send_task", "message_throw"}
RECEIVER_KINDS = {"receive_task", "message_catch"}

DISTRIBUTIONS = {
    "uniform", "triangular", "normal", "truncated_normal", "exponential",
    "erlang", "gamma", "beta", "weibull", "lognormal", "poisson", "binomial",
    "discrete", "continuous",
}

BASELINE_JSON_SCHEMA = {
    "type": "object",
    "required": ["status"],
    "properties": {
        "status": {"type": "string", "enum": ["ready", "needs_clarification", "unsupported"]},
        "issues": {"type": "array", "items": {"type": "string"}},
        "nodes": {"type": "array", "items": {"type": "object"}},
        "flows": {"type": "array", "items": {"type": "object"}},
        "scenario": {"type": "object"},
    },
}

JSON_SCHEMA = {
    "type": "object",
    "required": ["status"],
    "properties": {
        "status": {"type": "string", "enum": ["ready", "needs_clarification", "unsupported"]},
        "issues": {"type": "array", "items": {"type": "string"}},
        "nodes": {"type": "array", "items": {"type": "object"}},
        "flows": {"type": "array", "items": {"type": "object"}},
        "lanes": {"type": "array", "items": {"type": "object"}},
        "pools": {"type": "array", "items": {"type": "object"}},
        "message_flows": {"type": "array", "items": {"type": "object"}},
        "resources": {"type": "array", "items": {"type": "object"}},
        "signals": {"type": "array", "items": {"type": "string"}},
        "properties": {"type": "array", "items": {"type": "object"}},
        "notes": {"type": "array", "items": {"type": "object"}},
        "groups": {"type": "array", "items": {"type": "object"}},
        "scenario": {"type": "object"},
    },
}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def parse(text):
    def fields(pairs):
        out = {}
        for k, v in pairs:
            require(k not in out, "Duplicate JSON field: " + k)
            out[k] = v
        return out
    return json.loads(text, object_pairs_hook=fields)


def keys(obj, required, optional=(), what="object"):
    require(isinstance(obj, dict), f"Expected JSON object in {what}")
    req = set(required.split()) if isinstance(required, str) else set(required)
    opt = set(optional.split()) if isinstance(optional, str) else set(optional)
    allowed = req | opt
    missing = req - set(obj)
    extra = set(obj) - allowed
    require(not missing and not extra, f"Invalid fields in {what}: {sorted(missing | extra)}")


def identifier(s):
    return isinstance(s, str) and bool(IDENT_RE.fullmatch(s))


def number(x):
    return type(x) in (int, float) and abs(x) <= 1e12 and math.isfinite(x)


def safe_text(s, what="text"):
    require(isinstance(s, str) and bool(s.strip()) and not BAD_CFG_CHARS_RE.search(s),
            f"Unsupported or blank characters in {what}")
    return s.strip()


def time_unit(u, default="s"):
    unit = default if u is None else u
    require(isinstance(unit, str) and unit in TIME_UNITS, f"Unsupported time unit: {unit}")
    return unit


def validate_time_spec(raw, what="duration", require_positive=False):
    if number(raw):
        require(raw >= 0 and (not require_positive or raw > 0), f"{what} must be {'> 0' if require_positive else '>= 0'}")
        return {"kind": "constant", "value": raw, "unit": "s"}
    require(isinstance(raw, dict), f"Invalid TimeSpec in {what}")
    if "value" in raw:
        keys(raw, ["value"], ["unit"], what)
        v = raw["value"]
        require(number(v) and v >= 0 and (not require_positive or v > 0), f"{what} value out of range")
        return {"kind": "constant", "value": v, "unit": time_unit(raw.get("unit"))}
    dist = raw.get("distribution")
    require(isinstance(dist, str) and dist in DISTRIBUTIONS, f"Unsupported distribution in {what}: {dist}")
    unit = time_unit(raw.get("unit"))
    if dist == "uniform":
        keys(raw, ["distribution", "min", "max"], ["unit"], what)
        lo, hi = raw["min"], raw["max"]
        require(number(lo) and number(hi) and 0 <= lo < hi, f"Uniform in {what} requires 0 <= min < max")
        return {"kind": "uniform", "min": float(lo), "max": float(hi), "unit": unit}
    if dist == "triangular":
        keys(raw, ["distribution", "min", "mode", "max"], ["unit"], what)
        lo, mode, hi = raw["min"], raw["mode"], raw["max"]
        require(number(lo) and number(mode) and number(hi) and 0 <= lo <= mode <= hi and lo < hi,
                f"Triangular in {what} requires 0 <= min <= mode <= max and min < max")
        return {"kind": "triangular", "min": float(lo), "mode": float(mode), "max": float(hi), "unit": unit}
    if dist == "normal":
        std_key = "standard_deviation" if "standard_deviation" in raw else "std"
        keys(raw, ["distribution", "mean", std_key], ["unit"], what)
        mean, std = raw["mean"], raw[std_key]
        require(number(mean) and number(std) and mean >= 0 and std > 0, f"Normal in {what} requires mean >= 0 and std > 0")
        return {"kind": "normal", "mean": float(mean), "std": float(std), "unit": unit}
    if dist == "truncated_normal":
        std_key = "standard_deviation" if "standard_deviation" in raw else "std"
        keys(raw, ["distribution", "mean", std_key, "min", "max"], ["unit"], what)
        mean, std, lo, hi = raw["mean"], raw[std_key], raw["min"], raw["max"]
        require(number(mean) and number(std) and number(lo) and number(hi) and std > 0 and 0 <= lo < hi,
                f"TruncatedNormal in {what} requires std > 0 and 0 <= min < max")
        return {"kind": "truncated_normal", "mean": float(mean), "std": float(std), "min": float(lo), "max": float(hi), "unit": unit}
    if dist == "exponential":
        keys(raw, ["distribution", "mean"], ["unit"], what)
        require(number(raw["mean"]) and raw["mean"] > 0, f"Exponential in {what} requires mean > 0")
        return {"kind": "exponential", "mean": float(raw["mean"]), "unit": unit}
    if dist == "erlang":
        keys(raw, ["distribution", "mean", "k"], ["unit"], what)
        k = raw["k"]
        require(number(raw["mean"]) and raw["mean"] > 0 and type(k) is int and k >= 1,
                f"Erlang in {what} requires mean > 0 and integer k >= 1")
        return {"kind": "erlang", "mean": float(raw["mean"]), "k": k, "unit": unit}
    if dist in ("gamma", "beta", "weibull"):
        keys(raw, ["distribution", "shape", "scale"], ["unit"], what)
        require(number(raw["shape"]) and raw["shape"] > 0 and number(raw["scale"]) and raw["scale"] > 0,
                f"{dist} in {what} requires shape > 0 and scale > 0")
        return {"kind": dist, "shape": float(raw["shape"]), "scale": float(raw["scale"]), "unit": unit}
    if dist == "lognormal":
        std_key = "standard_deviation" if "standard_deviation" in raw else "std"
        keys(raw, ["distribution", "mean", std_key], ["unit"], what)
        require(number(raw["mean"]) and number(raw[std_key]) and raw[std_key] > 0,
                f"LogNormal in {what} requires std > 0")
        return {"kind": "lognormal", "mean": float(raw["mean"]), "std": float(raw[std_key]), "unit": unit}
    if dist == "poisson":
        keys(raw, ["distribution", "mean"], ["unit"], what)
        require(number(raw["mean"]) and raw["mean"] > 0, f"Poisson in {what} requires mean > 0")
        return {"kind": "poisson", "mean": float(raw["mean"]), "unit": unit}
    if dist == "binomial":
        keys(raw, ["distribution", "probability", "trials"], ["unit"], what)
        p, trials = raw["probability"], raw["trials"]
        require(number(p) and 0 <= p <= 1 and type(trials) is int and 1 <= trials <= 1000,
                f"Binomial in {what} requires 0 <= probability <= 1 and integer trials in 1..1000")
        return {"kind": "binomial", "probability": float(p), "trials": trials, "unit": unit}
    if dist in ("discrete", "continuous"):
        keys(raw, ["distribution", "points"], ["unit"], what)
        pts = raw["points"]
        require(isinstance(pts, list) and len(pts) >= 2, f"{dist} in {what} requires >= 2 points")
        norm_pts = []
        for pt in pts:
            keys(pt, ["value", "probability"], [], f"{what} point")
            v, p = pt["value"], pt["probability"]
            require(number(v) and v >= 0 and number(p) and 0 <= p <= 1, f"Invalid point in {what}")
            norm_pts.append({"value": float(v), "probability": float(p)})
        if dist == "discrete":
            require(abs(math.fsum(pt["probability"] for pt in norm_pts) - 1.0) <= 1e-9,
                    f"Discrete probabilities must sum to 1 in {what}")
            require(not (require_positive and all(pt["value"] == 0.0 for pt in norm_pts)),
                    f"{what} cannot be identically zero")
        else:
            require(abs(norm_pts[0]["probability"]) <= 1e-9 and abs(norm_pts[-1]["probability"] - 1.0) <= 1e-9,
                    f"Continuous cumulative probabilities must start at 0.0 and end at 1.0 in {what}")
            for i in range(1, len(norm_pts)):
                require(norm_pts[i]["probability"] > norm_pts[i - 1]["probability"],
                        f"Continuous cumulative probabilities must strictly increase in {what}")
                require(norm_pts[i]["value"] > norm_pts[i - 1]["value"],
                        f"Continuous values must strictly increase in {what}")
        return {"kind": dist, "points": norm_pts, "unit": unit}
    raise ValueError(f"Unsupported distribution in {what}")


def to_seconds(spec):
    if spec["kind"] != "constant":
        return None
    return spec["value"] * TIME_UNITS[spec["unit"]]


def validate_baseline(spec):
    keys(spec, "status nodes flows scenario", (), "specification")
    require(spec["status"] == "ready", "Unknown status")
    settings = spec["scenario"]
    keys(settings, "interval_seconds count duration_seconds", (), "scenario")
    interval, count, horizon = (settings[k] for k in ("interval_seconds", "count", "duration_seconds"))
    require(number(interval) and interval > 0 and number(horizon) and horizon >= interval,
            "Interval must be positive and horizon must include the first arrival")
    require(type(count) is int and 1 <= count <= MAX_INT32, "Count must be a positive JaamSim integer")
    require(isinstance(spec["nodes"], list) and 2 <= len(spec["nodes"]) <= 500, "Invalid node list")
    require(isinstance(spec["flows"], list) and 1 <= len(spec["flows"]) <= 2000, "Invalid flow list")
    nodes, ids, incoming, outgoing = {}, {"Definitions", "Process"}, {}, {}
    for n in spec["nodes"]:
        require(isinstance(n, dict) and isinstance(n.get("kind"), str) and n["kind"] in BASELINE_KINDS, "Unsupported node")
        keys(n, "id kind seconds" if n["kind"] == "task" else "id kind", (), "node")
        k = n["id"]
        require(identifier(k) and k not in ids, "Invalid or duplicate node id")
        if n["kind"] == "task":
            require(number(n["seconds"]) and n["seconds"] > 0, "Tasks require positive durations in seconds")
        ids.add(k)
        nodes[k] = n
        incoming[k] = []
        outgoing[k] = []
    for f in spec["flows"]:
        keys(f, "id from to probability" if "probability" in f else "id from to", (), "flow")
        k = f["id"]
        require(identifier(k) and k not in ids, "Invalid or duplicate flow id")
        require(all(identifier(f[x]) and f[x] in nodes for x in ("from", "to")), "Unknown flow endpoint")
        ids.add(k)
        outgoing[f["from"]].append(f)
        incoming[f["to"]].append(f)
    starts = [n for n in nodes if nodes[n]["kind"] == "start"]
    ends = [n for n in nodes if nodes[n]["kind"] == "end"]
    require(len(starts) == 1 and bool(ends), "Expected one start and at least one end")
    for k, n in nodes.items():
        ins, outs, kind = incoming[k], outgoing[k], n["kind"]
        require(bool(ins) == (kind != "start"), "Invalid incoming flows at " + k)
        require((len(outs) == 0 if kind == "end" else len(outs) >= 1 if kind == "xor" else len(outs) == 1),
                "Invalid outgoing flows at " + k)
        if kind == "xor" and len(outs) > 1:
            weights = [f.get("probability") for f in outs]
            require(all(number(v) and 0 <= v <= 1 for v in weights), "Missing or invalid probability at " + k)
            require(abs(math.fsum(weights) - 1) <= 1e-9, "Probabilities must sum to 1 at " + k)
        else:
            require(all("probability" not in f for f in outs), "Probability outside exclusive split at " + k)

    def closure(seed, edges, neighbor):
        seen = set(seed)
        pending = list(seed)
        while pending:
            for f in edges[pending.pop()]:
                dest = f[neighbor]
                if dest not in seen:
                    seen.add(dest)
                    pending.append(dest)
        return seen

    require(closure(starts, outgoing, "to") == set(nodes), "Unreachable nodes")
    require(closure(ends, incoming, "from") == set(nodes), "Nodes with no structural path to an end")
    return {"mode": "baseline", "nodes": nodes, "incoming": incoming, "outgoing": outgoing, "start": starts[0]}


def _closure(seed, edges, neighbor, boundary_map=None, reverse_boundary=None):
    seen = set(seed)
    pending = list(seed)
    while pending:
        cur = pending.pop()
        for f in edges[cur]:
            dest = f[neighbor]
            if dest not in seen:
                seen.add(dest)
                pending.append(dest)
        if boundary_map:
            for b in boundary_map.get(cur, ()):
                if b not in seen:
                    seen.add(b)
                    pending.append(b)
        if reverse_boundary and cur in reverse_boundary:
            host = reverse_boundary[cur]
            if host not in seen:
                seen.add(host)
                pending.append(host)
    return seen


def _validate_graph_container(
    container_id, raw_nodes, raw_flows, raw_lanes, is_subprocess,
    ids, top_resources, top_signals, top_props, container_label
):
    require(isinstance(raw_nodes, list) and 2 <= len(raw_nodes) <= 500, f"Invalid node list in {container_label}")
    require(isinstance(raw_flows, list) and 1 <= len(raw_flows) <= 2000, f"Invalid flow list in {container_label}")
    nodes, incoming, outgoing = {}, {}, {}
    lanes = {}
    lane_res_ids = {}
    if raw_lanes is not None:
        require(not is_subprocess, "SubProcess cannot define lanes")
        require(isinstance(raw_lanes, list), f"Invalid lanes in {container_label}")
        for ln in raw_lanes:
            keys(ln, ["id"], ["name", "capacity", "availability"], f"lane in {container_label}")
            lid = ln["id"]
            require(identifier(lid) and lid not in ids, f"Invalid or duplicate lane id: {lid}")
            ids.add(lid)
            if "name" in ln:
                safe_text(ln["name"], f"lane name {lid}")
            cap = ln.get("capacity")
            avail = ln.get("availability")
            if cap is not None:
                require(type(cap) is int and 1 <= cap <= 10000, f"Lane {lid} capacity must be in 1..10000")
            if avail is not None:
                require(number(avail) and 0 < avail <= 1.0, f"Lane {lid} availability must be in (0, 1]")
            if cap is not None or avail is not None:
                res_cap = 1 if cap is None else cap
                require(avail is None or res_cap <= 100, f"Lane {lid} with availability supports capacity <= 100")
                res_id = f"{lid}_Resource"
                require(res_id not in ids, f"Conflicting generated lane resource id: {res_id}")
                ids.add(res_id)
                lane_res_ids[lid] = {"id": res_id, "capacity": res_cap, "availability": avail}
            lanes[lid] = {"raw": ln, "members": []}

    for n in raw_nodes:
        require(isinstance(n, dict) and isinstance(n.get("kind"), str) and n["kind"] in FULL_NODE_KINDS,
                f"Unsupported node in {container_label}: {n.get('kind') if isinstance(n, dict) else n}")
        k, kind = n.get("id"), n["kind"]
        require(identifier(k) and k not in ids, f"Invalid or duplicate node id: {k}")
        ids.add(k)
        opt_common = ["name"] + ([] if is_subprocess or kind == "boundary_timer" else ["lane"])
        if kind == "start":
            opt = opt_common + ([] if is_subprocess else ["trigger"])
            keys(n, ["id", "kind"], opt, f"start {k}")
            if n.get("trigger") is not None:
                require(n["trigger"] == "message", f"Start trigger must be 'message' at {k}")
        elif kind == "end":
            opt = opt_common + ([] if is_subprocess else ["trigger"])
            keys(n, ["id", "kind"], opt, f"end {k}")
            if n.get("trigger") is not None:
                require(n["trigger"] == "message", f"End trigger must be 'message' at {k}")
        elif kind in TASK_KINDS:
            if is_subprocess:
                require(kind not in ("send_task", "receive_task"), f"{kind} inside subprocess is unsupported: {k}")
            keys(n, ["id", "kind"],
                 opt_common + ["seconds", "duration", "capacity", "availability", "resources", "queue", "batch", "set_properties", "observe"],
                 f"task {k}")
            require(not ("seconds" in n and "duration" in n), f"Specify either seconds or duration on {k}")
            if "seconds" in n:
                validate_time_spec(n["seconds"], f"task {k} seconds")
            elif "duration" in n:
                validate_time_spec(n["duration"], f"task {k} duration")
            cap = n.get("capacity", 1)
            require(type(cap) is int and 1 <= cap <= 10000, f"Task {k} capacity must be integer in 1..10000")
            if "availability" in n:
                require(number(n["availability"]) and 0 < n["availability"] <= 1.0, f"Task {k} availability must be in (0, 1]")
            if "resources" in n:
                req_res = n["resources"]
                require(isinstance(req_res, list), f"Task {k} resources must be a list")
                seen_r = set()
                for rr in req_res:
                    keys(rr, ["id"], ["quantity"], f"resource role on {k}")
                    rid = rr["id"]
                    require(rid in top_resources and rid not in seen_r, f"Unknown or duplicate resource {rid} on {k}")
                    seen_r.add(rid)
                    qty = rr.get("quantity", 1)
                    require(type(qty) is int and 1 <= qty <= top_resources[rid]["capacity"],
                            f"Invalid resource quantity on {k} for {rid}")
            if "queue" in n:
                q = n["queue"]
                keys(q, [], ["fifo", "max_length", "priority"], f"queue on {k}")
                if "fifo" in q:
                    require(type(q["fifo"]) is bool, f"queue.fifo must be boolean on {k}")
                if "max_length" in q:
                    require(type(q["max_length"]) is int and q["max_length"] >= 1, f"queue.max_length must be >= 1 on {k}")
                if "priority" in q:
                    require(number(q["priority"]), f"queue.priority must be numeric on {k}")
            if "batch" in n:
                require(kind != "receive_task", f"receive_task {k} cannot specify batch")
                b = n["batch"]
                keys(b, ["mode"], ["size"], f"batch on {k}")
                require(b["mode"] in ("pack", "unpack"), f"batch.mode must be pack or unpack on {k}")
                bs = b.get("size", 1)
                require(type(bs) is int and bs >= 1, f"batch.size must be >= 1 on {k}")
                require("resources" not in n and cap == 1 and "availability" not in n,
                        f"Batching task {k} cannot combine resources, capacity > 1, or availability")
            if "set_properties" in n:
                sp = n["set_properties"]
                require(isinstance(sp, list) and sp, f"set_properties on {k} must be non-empty")
                for entry in sp:
                    keys(entry, ["name", "value"], [], f"set_properties on {k}")
                    pname = entry["name"]
                    require(pname in top_props, f"Unknown property {pname} in set_properties on {k}")
                    val = entry["value"]
                    require(number(val) or type(val) is bool or isinstance(val, str), f"Invalid property value on {k}")
                    if isinstance(val, str):
                        safe_text(val, f"property value on {k}")
            if "observe" in n:
                obs = n["observe"]
                require(isinstance(obs, list) and all(o in ("processing_time", "queue_length") for o in obs),
                        f"observe on {k} supports processing_time and/or queue_length")
        elif kind in ("xor", "parallel"):
            keys(n, ["id", "kind"], opt_common, f"{kind} {k}")
        elif kind == "timer_delay":
            keys(n, ["id", "kind", "duration"], opt_common, f"timer_delay {k}")
            validate_time_spec(n["duration"], f"timer_delay {k} duration")
        elif kind == "boundary_timer":
            keys(n, ["id", "kind", "attached_to", "duration"], ["name"], f"boundary_timer {k}")
            validate_time_spec(n["duration"], f"boundary_timer {k} duration")
        elif kind in ("signal_throw", "signal_catch"):
            keys(n, ["id", "kind", "signal"], opt_common, f"{kind} {k}")
            require(n["signal"] in top_signals, f"Unknown signal {n['signal']} on {k}")
        elif kind in ("message_throw", "message_catch"):
            require(not is_subprocess, f"{kind} inside subprocess is unsupported: {k}")
            keys(n, ["id", "kind"], opt_common, f"{kind} {k}")
        elif kind == "subprocess":
            require(not is_subprocess, f"Nested subprocess inside subprocess is unsupported: {k}")
            keys(n, ["id", "kind", "nodes", "flows"], opt_common, f"subprocess {k}")
            n["_compiled"] = _validate_graph_container(
                k, n["nodes"], n["flows"], None, True, ids, top_resources, top_signals, top_props, f"subprocess {k}"
            )
        if "name" in n:
            safe_text(n["name"], f"node name {k}")
        if "lane" in n:
            lid = n["lane"]
            require(lid in lanes, f"Node {k} references unknown lane {lid}")
            require("batch" not in n or lid not in lane_res_ids,
                    f"Batching task {k} cannot belong to resource-backed lane {lid}")
            lanes[lid]["members"].append(k)
        nodes[k] = n
        incoming[k] = []
        outgoing[k] = []

    for lid, linfo in lanes.items():
        require(bool(linfo["members"]), f"Lane {lid} has no flow nodes")

    for f in raw_flows:
        keys(f, ["id", "from", "to"], ["probability", "transfer_time"], f"flow in {container_label}")
        k = f["id"]
        require(identifier(k) and k not in ids, f"Invalid or duplicate flow id: {k}")
        require(all(identifier(f[x]) and f[x] in nodes for x in ("from", "to")), f"Unknown flow endpoint in {k}")
        if "transfer_time" in f:
            validate_time_spec(f["transfer_time"], f"flow {k} transfer_time")
        ids.add(k)
        outgoing[f["from"]].append(f)
        incoming[f["to"]].append(f)

    starts = [nid for nid, n in nodes.items() if n["kind"] == "start"]
    ends = [nid for nid, n in nodes.items() if n["kind"] == "end"]
    require(bool(starts) and bool(ends), f"{container_label} requires at least one start and one end")
    if is_subprocess:
        require(len(starts) == 1, f"SubProcess {container_label} must have exactly one start")

    task_boundaries = {}
    reverse_boundary = {}
    for nid, n in nodes.items():
        ins, outs, kind = incoming[nid], outgoing[nid], n["kind"]
        if kind == "boundary_timer":
            target_id = n["attached_to"]
            require(target_id in nodes and nodes[target_id]["kind"] in TASK_KINDS,
                    f"boundary_timer {nid} must attach to a task in the same container")
            lst = task_boundaries.setdefault(target_id, [])
            lst.append(nid)
            require(len(lst) <= 1, f"At most one boundary_timer is supported per task ({target_id})")
            reverse_boundary[nid] = target_id
        no_in = kind in ("start", "boundary_timer")
        require(bool(ins) == (not no_in), f"Invalid incoming flows at {nid}")
        if kind == "end":
            require(len(outs) == 0, f"End {nid} must have no outgoing flows")
        elif kind in ("xor", "parallel"):
            require(len(outs) >= 1, f"Gateway {nid} requires at least one outgoing flow")
        else:
            require(len(outs) == 1, f"Node {nid} requires exactly one outgoing flow")
        if kind == "parallel":
            is_fork = len(ins) == 1 and len(outs) >= 2
            is_join = len(ins) >= 2 and len(outs) == 1
            require(is_fork or is_join, f"Parallel gateway {nid} must be fork (1 in, >=2 out) or join (>=2 in, 1 out)")
            require(all("probability" not in f for f in outs), f"Parallel gateway {nid} cannot take probabilities")
        elif kind == "xor" and len(outs) > 1:
            weights = [f.get("probability") for f in outs]
            require(all(number(v) and 0 <= v <= 1 for v in weights), f"Missing or invalid probability at xor {nid}")
            require(abs(math.fsum(weights) - 1.0) <= 1e-9, f"Probabilities must sum to 1 at xor {nid}")
        else:
            require(all("probability" not in f for f in outs), f"Probability outside exclusive split at {nid}")

    require(_closure(starts, outgoing, "to", task_boundaries, None) == set(nodes), f"Unreachable nodes in {container_label}")
    require(_closure(ends, incoming, "from", None, reverse_boundary) == set(nodes),
            f"Nodes with no structural path to an end in {container_label}")

    return {
        "id": container_id,
        "nodes": nodes,
        "raw_nodes": raw_nodes,
        "flows": raw_flows,
        "incoming": incoming,
        "outgoing": outgoing,
        "lanes": lanes,
        "lane_resources": lane_res_ids,
        "starts": starts,
        "ends": ends,
    }


def validate(spec, profile="full"):
    require(isinstance(spec, dict), "Expected a JSON object")
    if spec.get("status") in ("needs_clarification", "unsupported"):
        keys(spec, "status issues", (), "block")
        issues = spec["issues"]
        require(isinstance(issues, list) and bool(issues) and all(isinstance(q, str) and q.strip() for q in issues),
                "Expected a list of issues")
        return None
    if profile == "baseline":
        return validate_baseline(spec)
    require(profile == "full", f"Unknown validation profile: {profile}")

    has_pools = "pools" in spec
    require(has_pools or ("nodes" in spec and "flows" in spec), "Specification must define nodes/flows or pools")
    if has_pools:
        require("nodes" not in spec and "flows" not in spec and "lanes" not in spec,
                "Cannot mix top-level nodes/flows/lanes with pools")
        keys(spec, ["status", "pools", "scenario"],
             ["message_flows", "resources", "signals", "properties", "notes", "groups"], "specification")
    else:
        keys(spec, ["status", "nodes", "flows", "scenario"],
             ["lanes", "resources", "signals", "properties", "notes", "groups"], "specification")
    require(spec["status"] == "ready", "Unknown status")

    ids = {"Definitions", "Collab"}
    if not has_pools:
        ids.add("Process")

    # Top-level resources
    top_resources = {}
    for res in spec.get("resources", []):
        keys(res, ["id"], ["capacity", "availability"], "resource")
        rid = res["id"]
        require(identifier(rid) and rid not in ids, f"Invalid or duplicate resource id: {rid}")
        cap = res.get("capacity", 1)
        require(type(cap) is int and 1 <= cap <= 10000, f"Resource {rid} capacity must be in 1..10000")
        avail = res.get("availability")
        if avail is not None:
            require(number(avail) and 0 < avail <= 1.0, f"Resource {rid} availability must be in (0, 1]")
            require(cap <= 100, f"Resource {rid} with availability supports capacity <= 100")
        ids.add(rid)
        top_resources[rid] = {"id": rid, "capacity": cap, "availability": avail}

    # Top-level signals
    top_signals = set()
    for sid in spec.get("signals", []):
        require(identifier(sid) and sid not in ids, f"Invalid or duplicate signal id: {sid}")
        ids.add(sid)
        top_signals.add(sid)

    # Top-level entity properties
    top_props = {}
    for pr in spec.get("properties", []):
        keys(pr, ["name", "initial"], [], "property")
        pname = pr["name"]
        require(identifier(pname) and pname not in top_props and pname != "CorrelationId",
                f"Invalid or duplicate property name: {pname}")
        val = pr["initial"]
        require(number(val) or type(val) is bool or isinstance(val, str), f"Invalid initial property value for {pname}")
        if isinstance(val, str):
            safe_text(val, f"initial property {pname}")
        top_props[pname] = val

    # Containers (single process or pools)
    processes = []
    node_owner = {}
    all_nodes = {}
    if has_pools:
        require(isinstance(spec["pools"], list) and len(spec["pools"]) >= 1, "pools must be non-empty")
        for pl in spec["pools"]:
            keys(pl, ["id", "nodes", "flows"], ["name", "lanes"], "pool")
            pid = pl["id"]
            require(identifier(pid) and pid not in ids, f"Invalid or duplicate pool id: {pid}")
            ids.add(pid)
            if "name" in pl:
                safe_text(pl["name"], f"pool name {pid}")
            part_id = f"Participant_{pid}"
            require(part_id not in ids, f"Participant id collision: {part_id}")
            ids.add(part_id)
            compiled = _validate_graph_container(
                pid, pl["nodes"], pl["flows"], pl.get("lanes"), False,
                ids, top_resources, top_signals, top_props, f"pool {pid}"
            )
            compiled["name"] = pl.get("name", pid)
            processes.append(compiled)
    else:
        compiled = _validate_graph_container(
            "Process", spec["nodes"], spec["flows"], spec.get("lanes"), False,
            ids, top_resources, top_signals, top_props, "Process"
        )
        compiled["name"] = "Process"
        processes.append(compiled)

    for proc in processes:
        for nid, n in proc["nodes"].items():
            node_owner[nid] = proc["id"]
            all_nodes[nid] = n

    # Message flows across pools
    msg_flows = spec.get("message_flows", [])
    require(isinstance(msg_flows, list), "message_flows must be a list")
    out_msg, in_msg = {}, {}
    for mf in msg_flows:
        keys(mf, ["id", "from", "to"], ["transfer_time"], "message_flow")
        mid = mf["id"]
        require(identifier(mid) and mid not in ids, f"Invalid or duplicate message_flow id: {mid}")
        ids.add(mid)
        src, dst = mf["from"], mf["to"]
        require(src in all_nodes and dst in all_nodes, f"Unknown endpoint in message_flow {mid}")
        require(node_owner[src] != node_owner[dst], f"message_flow {mid} must cross between two different pools")
        src_n, dst_n = all_nodes[src], all_nodes[dst]
        valid_src = src_n["kind"] in SENDER_KINDS or (src_n["kind"] == "end" and src_n.get("trigger") == "message")
        valid_dst = dst_n["kind"] in RECEIVER_KINDS or (dst_n["kind"] == "start" and dst_n.get("trigger") == "message")
        require(valid_src, f"message_flow {mid} source must be send_task, message_throw, or message end")
        require(valid_dst, f"message_flow {mid} target must be receive_task, message_catch, or message start")
        if "transfer_time" in mf:
            validate_time_spec(mf["transfer_time"], f"message_flow {mid} transfer_time")
        out_msg[src] = out_msg.get(src, 0) + 1
        in_msg[dst] = in_msg.get(dst, 0) + 1

    non_msg_starts = []
    for proc in processes:
        for nid, n in proc["nodes"].items():
            is_sender = n["kind"] in SENDER_KINDS or (n["kind"] == "end" and n.get("trigger") == "message")
            is_receiver = n["kind"] in RECEIVER_KINDS or (n["kind"] == "start" and n.get("trigger") == "message")
            if is_sender:
                require(out_msg.get(nid, 0) == 1, f"Sending node {nid} requires exactly one outgoing message_flow")
            if is_receiver:
                require(in_msg.get(nid, 0) == 1, f"Receiving node {nid} requires exactly one incoming message_flow")
            if n["kind"] == "start" and n.get("trigger") != "message":
                non_msg_starts.append(nid)
    require(bool(non_msg_starts), "At least one non-message start event is required to drive arrivals")

    # Notes & Groups
    for i, nt in enumerate(spec.get("notes", [])):
        keys(nt, ["text"], ["id", "attached_to"], "note")
        nid = nt.get("id", f"Note_{i + 1}")
        require(identifier(nid) and nid not in ids, f"Invalid or duplicate note id: {nid}")
        ids.add(nid)
        safe_text(nt["text"], f"note {nid}")
        if "attached_to" in nt:
            require(nt["attached_to"] in all_nodes, f"Note {nid} references unknown node {nt['attached_to']}")
    for gr in spec.get("groups", []):
        keys(gr, ["id", "members"], ["name"], "group")
        gid = gr["id"]
        require(identifier(gid) and gid not in ids, f"Invalid or duplicate group id: {gid}")
        ids.add(gid)
        if "name" in gr:
            safe_text(gr["name"], f"group name {gid}")
        members = gr["members"]
        require(isinstance(members, list) and bool(members), f"Group {gid} requires non-empty members")
        for m in members:
            require(m in all_nodes and all_nodes[m]["kind"] != "boundary_timer",
                    f"Group {gid} member {m} must be a top-level non-boundary flow node")
        require(len({node_owner[m] for m in members}) == 1,
                f"Group {gid} members must belong to the same Process")

    # Scenario settings
    sc = spec["scenario"]
    require(isinstance(sc, dict), "scenario must be an object")
    if set(sc) == {"interval_seconds", "count", "duration_seconds"} and len(non_msg_starts) == 1:
        interval, count, horizon = sc["interval_seconds"], sc["count"], sc["duration_seconds"]
        require(number(interval) and interval > 0 and number(horizon) and horizon >= interval,
                "Interval must be positive and horizon must include the first arrival")
        require(type(count) is int and 1 <= count <= MAX_INT32, "Count must be a positive JaamSim integer")
    else:
        keys(sc, ["duration"], ["warmup", "inter_arrival", "arrivals", "count", "counts", "trace_output"], "scenario")
        dur_spec = validate_time_spec(sc["duration"], "scenario duration", require_positive=True)
        dur_sec = to_seconds(dur_spec)
        require(dur_sec is not None and dur_sec > 0, "scenario duration must be a positive constant")
        if "warmup" in sc:
            w_spec = validate_time_spec(sc["warmup"], "scenario warmup")
            w_sec = to_seconds(w_spec)
            require(w_sec is not None and 0 <= w_sec < dur_sec, "scenario warmup must be constant in [0, duration)")
        if "trace_output" in sc:
            require(type(sc["trace_output"]) is bool, "scenario.trace_output must be boolean")
        if "count" in sc:
            require(type(sc["count"]) is int and 1 <= sc["count"] <= MAX_INT32, "scenario.count must be in 1..2147483647")
        if "counts" in sc:
            require(isinstance(sc["counts"], dict), "scenario.counts must be an object")
            for sid, cnt in sc["counts"].items():
                require(sid in non_msg_starts and type(cnt) is int and 1 <= cnt <= MAX_INT32,
                        f"Invalid scenario.counts entry for {sid}")
        if len(non_msg_starts) == 1 and "inter_arrival" in sc:
            require("arrivals" not in sc, "Specify either inter_arrival or arrivals, not both")
            validate_time_spec(sc["inter_arrival"], "scenario inter_arrival", require_positive=True)
        else:
            require("arrivals" in sc and isinstance(sc["arrivals"], dict),
                    "scenario requires arrivals map for every non-message start")
            require(set(sc["arrivals"]) == set(non_msg_starts),
                    f"scenario.arrivals must match non-message starts {non_msg_starts}")
            for sid, ts in sc["arrivals"].items():
                validate_time_spec(ts, f"scenario arrivals[{sid}]", require_positive=True)

    return {
        "mode": "full",
        "has_pools": has_pools,
        "processes": processes,
        "node_owner": node_owner,
        "all_nodes": all_nodes,
        "non_msg_starts": non_msg_starts,
        "top_resources": top_resources,
        "top_signals": top_signals,
        "top_props": top_props,
    }
