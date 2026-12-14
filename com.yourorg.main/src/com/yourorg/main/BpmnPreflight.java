package com.yourorg.main;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.util.EcoreUtil;

/** Validates the supported execution subset before ATL creates any output. */
public final class BpmnPreflight {
    private BpmnPreflight() {}

    public static Object get(EObject e, String feature) {
        if (e == null) return null;
        EStructuralFeature f = e.eClass().getEStructuralFeature(feature);
        return f == null ? null : e.eGet(f);
    }
    public static boolean kind(EObject e, String name) {
        return e != null && (e.eClass().getName().equals(name)
            || e.eClass().getEAllSuperTypes().stream().anyMatch(c -> c.getName().equals(name)));
    }
    @SuppressWarnings("unchecked")
    static List<EObject> list(EObject e, String feature) {
        Object v = get(e, feature);
        return v instanceof List<?> ? (List<EObject>) v : List.of();
    }
    private static String text(EObject e, String feature) {
        Object v = get(e, feature);
        return v instanceof String ? ((String) v).trim() : "";
    }
    private static String label(EObject e) {
        return e.eClass().getName() + " " + EcoreUtil.getURI(e);
    }
    private static void require(boolean ok, EObject e, String message, List<String> errors) {
        if (!ok) errors.add(label(e) + ": " + message);
    }
    private static boolean hasEventDef(EObject e, String defKind) {
        return list(e, "eventDefinitions").stream().anyMatch(d -> kind(d, defKind));
    }
    private static boolean present(EObject e, String f) {
        Object v = get(e, f);
        return v instanceof List<?> ? !((List<?>) v).isEmpty() : v != null;
    }
    private static void nonnegative(EObject e, String f, List<String> errors) {
        Object v = get(e, f);
        require(v instanceof Number && Double.isFinite(((Number) v).doubleValue())
            && ((Number) v).doubleValue() >= 0, e, f + " must be finite and nonnegative", errors);
    }
    private static void expression(String s, EObject e, List<String> errors) {
        require(!s.isBlank() && !s.matches("(?s).*[\\r\\n'{}].*"), e,
            "Use an unquoted JaamSim expression without CFG delimiters", errors);
    }
    private static boolean validIdent(String s) {
        return s.matches("[A-Za-z_][A-Za-z0-9_]*");
    }
    private static void initLiteral(String s, EObject e, List<String> errors) {
        require(!s.matches("(?s).*[\\r\\n{}].*"), e,
            "InitialValue contains unsupported CFG delimiters", errors);
    }
    private static void validateUnit(String unit, EObject e, List<String> errors) {
        require(unit.isEmpty() || unit.equals("TIME") || unit.equals("DIMENSIONLESS"), e,
            "Unsupported metric unit: " + unit + "; use TIME or DIMENSIONLESS", errors);
    }
    private static String condition(EObject expression, List<String> errors) {
        if (expression == null) return "";
        String s = text(expression, "JaamSimExpression");
        // Never stringify an EObject-valued FormalExpression.body.
        if (s.isEmpty() && get(expression, "body") instanceof String) s = text(expression, "body");
        require(text(expression, "language").equalsIgnoreCase("JaamSim"), expression,
            "Condition language must be JaamSim; arbitrary BPMN expression languages are not translated", errors);
        expression(s, expression, errors);
        return s;
    }
    private static double seconds(EObject expression) {
        String s = text(expression, "JaamSimExpression");
        if (s.isEmpty() && get(expression, "body") instanceof String) s = text(expression, "body");
        if (s.startsWith("R/")) s = s.substring(2);
        if (s.startsWith("P")) return Duration.parse(s).toNanos() / 1.0e9;
        if (s.matches("[0-9]+(\\.[0-9]+)?([eE][+-]?[0-9]+)?(\\s+s)?"))
            return Double.parseDouble(s.replaceFirst("\\s+s$", ""));
        throw new IllegalArgumentException("Timer needs a nonnegative constant in seconds or ISO duration PT...; use JaamSimExpression");
    }
    private static void validateDowntime(EObject dt, EObject owner, List<String> errors) {
        if (get(dt, "intervalDistribution") == null) {
            Object iv = get(dt, "interval");
            require(iv instanceof Number && Double.isFinite(((Number) iv).doubleValue()) && ((Number) iv).doubleValue() > 0,
                owner, "Downtime interval must be finite and positive", errors);
        }
        if (get(dt, "durationDistribution") == null) {
            Object dv = get(dt, "duration");
            require(dv instanceof Number && Double.isFinite(((Number) dv).doubleValue()) && ((Number) dv).doubleValue() > 0,
                owner, "Downtime duration must be finite and positive", errors);
        }
        if (get(dt, "firstDowntimeDistribution") == null) {
            nonnegative(dt, "firstDowntime", errors);
        }
    }

    public static void validateAndNormalize(Resource input) {
        EcoreUtil.resolveAll(input);
        List<String> errors = new ArrayList<>();
        List<EObject> all = new ArrayList<>();
        input.getAllContents().forEachRemaining(all::add);
        Map<EObject, Map<String, Object>> updates = new LinkedHashMap<>();
        require(input.getContents().size() == 1 && kind(input.getContents().get(0), "Definitions"),
            all.isEmpty() ? org.eclipse.emf.ecore.EcoreFactory.eINSTANCE.createEObject() : all.get(0),
            "Expected one Definitions root", errors);
        List<EObject> processes = all.stream().filter(e -> kind(e, "Process")).toList();
        if (processes.isEmpty()) errors.add("No BPMN Process found");
        EObject defsRoot = input.getContents().isEmpty() ? null : input.getContents().get(0);
        Set<String> ids = new HashSet<>();
        Set<String> propNames = new HashSet<>();
        for (EObject e : all) {
            String id = text(e, "id");
            require(id.isEmpty() || ids.add(id), e, "Duplicate id " + id, errors);
            require(!e.eIsProxy(), e, "Unresolved proxy", errors);
            if (kind(e, "Definitions")) {
                int collabCount = 0;
                for (EObject root : list(e, "rootElements")) {
                    boolean validRoot = kind(root, "Process") || kind(root, "Resource") || kind(root, "Signal")
                        || kind(root, "Message") || (kind(root, "Collaboration") && !kind(root, "Choreography"));
                    require(validRoot, root, "Only Process, Resource, Signal, Collaboration, and Message root elements are supported", errors);
                    if (kind(root, "Collaboration") && !kind(root, "Choreography")) collabCount++;
                }
                require(collabCount <= 1, e, "At most one Collaboration is supported per Definitions", errors);
                for (EObject df : list(e, "dataFiles")) {
                    String dfKind = text(df, "kind");
                    require(dfKind.equals("VECTOR") || dfKind.equals("MATRIX"), df,
                        "BpsimDataFile kind must be VECTOR or MATRIX", errors);
                    String fn = text(df, "fileName");
                    require(!fn.isBlank() && !fn.matches("(?s).*[\\r\\n'{}:].*")
                        && !fn.startsWith("/") && !fn.startsWith("\\") && !fn.contains(".."), df,
                        "BpsimDataFile fileName must be a safe relative filename without delimiters", errors);
                }
                for (EObject ts : list(e, "timeSeries")) {
                    String vl = text(ts, "valueList");
                    require(!vl.isBlank() && !vl.matches("(?s).*[\\r\\n'].*"), ts,
                        "BpsimTimeSeries valueList must be non-blank without quotes or newlines", errors);
                    nonnegative(ts, "cycleTime", errors);
                }
                for (EObject sd : list(e, "standaloneDistributions")) {
                    for (EObject bp : list(sd, "params")) {
                        String pex = text(bp, "expression");
                        if (!pex.isEmpty()) expression(pex, bp, errors);
                    }
                }
                for (EObject disp : list(e, "displays")) {
                    String dKind = text(disp, "kind");
                    require(Set.of("GRAPH", "BAR_GAUGE", "BOOLEAN_INDICATOR", "TEXT").contains(dKind), disp,
                        "Unsupported BpsimDisplay kind: " + dKind, errors);
                    if (dKind.equals("GRAPH")) {
                        List<EObject> exs = list(disp, "expressions");
                        require(!exs.isEmpty(), disp, "GRAPH display requires at least one expression", errors);
                        for (EObject ex : exs) expression(text(ex, "body"), ex, errors);
                    } else if (dKind.equals("BAR_GAUGE") || dKind.equals("BOOLEAN_INDICATOR")) {
                        expression(text(disp, "expression"), disp, errors);
                    } else if (dKind.equals("TEXT")) {
                        String ds = text(disp, "expression");
                        if (!ds.isEmpty()) expression(ds, disp, errors);
                        String fmt = text(disp, "format");
                        require(!fmt.isEmpty(), disp, "TEXT display requires format", errors);
                        initLiteral(fmt, disp, errors);
                    }
                }
            }
            if (kind(e, "FlowElement")) {
                boolean supported = (kind(e, "StartEvent") || kind(e, "EndEvent") || kind(e, "Task")
                    || kind(e, "ExclusiveGateway") || kind(e, "ParallelGateway") || kind(e, "SequenceFlow")
                    || kind(e, "IntermediateCatchEvent") || kind(e, "IntermediateThrowEvent")
                    || kind(e, "BoundaryEvent") || kind(e, "SubProcess"))
                    && !kind(e, "AdHocSubProcess") && !kind(e, "Transaction");
                require(supported, e, "Unsupported flow element; inclusive/complex gateways, call activities, ad-hoc/transaction subprocesses require additional execution semantics", errors);
                if (kind(e, "SubProcess")) {
                    require(!Boolean.TRUE.equals(get(e, "triggeredByEvent")), e, "Event subprocesses are unsupported", errors);
                    require(kind(e.eContainer(), "Process"), e, "Nested SubProcess inside SubProcess is unsupported", errors);
                    require(list(e, "artifacts").isEmpty(), e, "SubProcess artifacts are unsupported", errors);
                    require(list(e, "laneSets").isEmpty(), e, "SubProcess laneSets are unsupported", errors);
                } else {
                    require(kind(e.eContainer(), "Process") || kind(e.eContainer(), "SubProcess"), e,
                        "FlowElements must be inside a Process or SubProcess", errors);
                }
            }
            if (!kind(e, "Task")) {
                for (String f : List.of("resources", "loopCharacteristics"))
                    require(!present(e, f), e, "Unsupported execution feature " + f, errors);
            }
            if (!kind(e, "Process")) {
                require(!present(e, "properties"), e, "Unsupported execution feature properties", errors);
            }
            for (String f : List.of("resourceRoles", "dataInputAssociations", "dataOutputAssociations", "eventDefinitionRefs"))
                require(!present(e, f), e, "Unsupported execution feature " + f, errors);
            require(!Boolean.TRUE.equals(get(e, "isForCompensation")), e, "Compensation activities are unsupported", errors);
            if (kind(e, "Resource")) {
                Object capObj = get(e, "Capacity");
                int cap = capObj instanceof Number ? ((Number) capObj).intValue() : 0;
                require(cap >= 1, e, "Resource Capacity must be a positive integer", errors);
                String rMode = text(e, "ResourceMode");
                require(rMode.isEmpty() || Set.of("RESOURCE", "UNIT", "POOL").contains(rMode), e,
                    "Unsupported ResourceMode: " + rMode, errors);
                String capExpr = text(e, "CapacityExpr");
                if (!capExpr.isEmpty()) expression(capExpr, e, errors);
                boolean hasDt = get(e, "downtime") instanceof EObject || !list(e, "downtimes").isEmpty();
                if (get(e, "downtime") instanceof EObject dt) {
                    validateDowntime(dt, e, errors);
                }
                for (EObject dt : list(e, "downtimes")) {
                    validateDowntime(dt, e, errors);
                }
                if (hasDt) {
                    require(cap <= 100, e, "Resource with downtime supports Capacity <= 100", errors);
                }
                if (rMode.equals("UNIT")) {
                    require(cap == 1 && capExpr.isEmpty() && !hasDt, e,
                        "UNIT ResourceMode requires Capacity=1, no CapacityExpr, and no downtime", errors);
                }
            }
            if (kind(e, "Task")) {
                if (kind(e, "SendTask") || kind(e, "ReceiveTask")) {
                    require(kind(e.eContainer(), "Process"), e, "SendTask/ReceiveTask inside SubProcess is unsupported", errors);
                }
                require(!present(e, "script"), e, "Script execution is unsupported", errors);
                nonnegative(e, "Time", errors);
                nonnegative(e, "QueueMaxValidLength", errors);
                String qPriority = text(e, "QueuePriority");
                if (!qPriority.isEmpty()) expression(qPriority, e, errors);
                Object capObj = get(e, "Capacity");
                int taskCap = capObj instanceof Number ? ((Number) capObj).intValue() : 0;
                require(taskCap >= 1, e, "Task Capacity must be a positive integer", errors);
                if (get(e, "loopCharacteristics") instanceof EObject lc) {
                    require(kind(lc, "MultiInstanceLoopCharacteristics"), lc, "Only parallel MultiInstanceLoopCharacteristics is supported", errors);
                    if (kind(lc, "MultiInstanceLoopCharacteristics")) {
                        require(!Boolean.TRUE.equals(get(lc, "isSequential")), lc, "Sequential multi-instance tasks are unsupported; use parallel multi-instance", errors);
                        for (String f : List.of("loopDataInputRef", "loopDataOutputRef", "inputDataItem", "outputDataItem"))
                            require(!present(lc, f), lc, "Unsupported multi-instance data feature " + f, errors);
                        Object cardObj = get(lc, "loopCardinality");
                        require(cardObj instanceof EObject, lc, "MultiInstanceLoopCharacteristics requires loopCardinality", errors);
                        if (cardObj instanceof EObject card) {
                            String cs = text(card, "JaamSimExpression");
                            if (cs.isEmpty() && get(card, "body") instanceof String) cs = text(card, "body");
                            int k = -1;
                            try { k = Integer.parseInt(cs); } catch (NumberFormatException ignored) {}
                            require(k >= 1 && k <= 10000, card, "loopCardinality must be an integer in 1..10000", errors);
                            if (k >= 1) {
                                if (e.eIsSet(e.eClass().getEStructuralFeature("Capacity")) && taskCap != k)
                                    require(false, e, "Conflicting Task Capacity and MultiInstanceLoopCharacteristics loopCardinality", errors);
                                updates.computeIfAbsent(e, x -> new LinkedHashMap<>()).put("Capacity", k);
                            }
                        }
                    }
                }
                Set<EObject> seenRes = new HashSet<>();
                for (EObject rr : list(e, "resources")) {
                    require(kind(rr, "ResourceRole"), rr, "Task resources entries must be ResourceRole", errors);
                    EObject res = (EObject) get(rr, "resourceRef");
                    require(res != null && !res.eIsProxy() && kind(res, "Resource") && res.eContainer() == defsRoot,
                        rr, "ResourceRole resourceRef must reference a Resource in the same Definitions", errors);
                    if (res != null) {
                        require(seenRes.add(res), e, "Duplicate resourceRef on Task", errors);
                        int resCap = get(res, "Capacity") instanceof Number ? ((Number) get(res, "Capacity")).intValue() : 0;
                        int qty = get(rr, "Quantity") instanceof Number ? ((Number) get(rr, "Quantity")).intValue() : 0;
                        require(qty >= 1, rr, "ResourceRole Quantity must be >= 1", errors);
                        require(resCap < 1 || qty <= resCap, rr, "Requested resource Quantity exceeds Resource Capacity", errors);
                    }
                    require(list(rr, "resourceParameterBindings").isEmpty(), rr, "ResourceParameterBindings are unsupported", errors);
                    require(get(rr, "resourceAssignmentExpression") == null, rr, "ResourceAssignmentExpression is unsupported", errors);
                }
                if (get(e, "downtime") instanceof EObject dt) validateDowntime(dt, e, errors);
                for (EObject dt : list(e, "downtimes")) validateDowntime(dt, e, errors);
                String execMode = text(e, "ExecutionMode");
                require(execMode.isEmpty() || Set.of("SERVER", "SEIZE_RELEASE", "PROCESSOR").contains(execMode), e,
                    "Unsupported Task ExecutionMode: " + execMode, errors);
                String timeExpr = text(e, "TimeExpr");
                if (!timeExpr.isEmpty()) expression(timeExpr, e, errors);
                String capExpr = text(e, "CapacityExpr");
                if (!capExpr.isEmpty()) expression(capExpr, e, errors);
                String batchSizeExpr = text(e, "BatchSizeExpr");
                if (!batchSizeExpr.isEmpty()) expression(batchSizeExpr, e, errors);
                String openCond = text(e, "OpenCondition");
                if (!openCond.isEmpty()) expression(openCond, e, errors);
                boolean hasAnyDt = get(e, "downtime") != null || !list(e, "downtimes").isEmpty();
                if (execMode.equals("SERVER")) {
                    require(list(e, "resources").isEmpty() && taskCap <= 1 && capExpr.isEmpty(), e,
                        "SERVER ExecutionMode cannot use resources or capacity > 1", errors);
                } else if (execMode.equals("SEIZE_RELEASE")) {
                    require(!list(e, "resources").isEmpty() && taskCap <= 1 && capExpr.isEmpty() && !hasAnyDt, e,
                        "SEIZE_RELEASE ExecutionMode requires resources, capacity <= 1, and no downtime", errors);
                }
                String batchMode = text(e, "BatchMode");
                if (!batchMode.isEmpty()) {
                    require(!kind(e, "ReceiveTask"), e, "ReceiveTask cannot specify BatchMode", errors);
                    require(batchMode.equals("PACK") || batchMode.equals("UNPACK"), e,
                        "Task BatchMode must be PACK or UNPACK", errors);
                    Object bsObj = get(e, "BatchSize");
                    int bs = bsObj instanceof Number ? ((Number) bsObj).intValue() : 0;
                    require(bs >= 1, e, "Task BatchSize must be >= 1", errors);
                    require(list(e, "resources").isEmpty() && taskCap <= 1 && capExpr.isEmpty()
                        && get(e, "loopCharacteristics") == null && !hasAnyDt,
                        e, "Batching Task cannot combine resources, multi-instance capacity, or downtime", errors);
                }
                for (EObject ax : list(e, "assignments")) {
                    expression(text(ax, "body"), ax, errors);
                }
                int statCount = 0;
                int logCount = 0;
                for (EObject m : list(e, "metrics")) {
                    String mKind = text(m, "kind");
                    if (mKind.equals("STATISTICS")) {
                        statCount++;
                        expression(text(m, "expression"), m, errors);
                        validateUnit(text(m, "unit"), m, errors);
                    } else if (mKind.equals("ENTITY_LOGGER")) {
                        logCount++;
                        List<EObject> exprs = list(m, "expressions");
                        if (exprs.isEmpty()) {
                            expression(text(m, "expression"), m, errors);
                        } else {
                            for (EObject ex : exprs) expression(text(ex, "body"), ex, errors);
                        }
                    } else {
                        require(false, m, "Unsupported Task BpsimMetric kind: " + mKind + "; use STATISTICS or ENTITY_LOGGER", errors);
                    }
                }
                require(statCount <= 1, e, "At most one STATISTICS metric is supported per Task", errors);
                require(logCount <= 1, e, "At most one ENTITY_LOGGER metric is supported per Task", errors);
            }
            if (kind(e, "Process")) {
                for (EObject pr : list(e, "properties")) {
                    String pName = text(pr, "name");
                    require(validIdent(pName), pr, "Property name must be a valid identifier: " + pName, errors);
                    if (!pName.isEmpty()) require(propNames.add(pName), pr, "Duplicate Property name: " + pName, errors);
                    String initVal = text(pr, "InitialValue");
                    if (initVal.isEmpty()) {
                        updates.computeIfAbsent(pr, k -> new LinkedHashMap<>()).put("InitialValue", "0");
                    } else {
                        initLiteral(initVal, pr, errors);
                    }
                }
                for (EObject a : list(e, "artifacts")) {
                    if (kind(a, "TextAnnotation")) {
                        expression(text(a, "text"), a, errors);
                    } else if (kind(a, "Group")) {
                        List<EObject> elems = list(a, "groupedElements");
                        require(!elems.isEmpty(), a, "Group must reference at least one FlowElement", errors);
                        for (EObject fe : elems) {
                            require(fe != null && !fe.eIsProxy() && kind(fe, "FlowElement") && fe.eContainer() == e && !kind(fe, "BoundaryEvent"),
                                a, "Group members must be non-boundary FlowElements in the same Process", errors);
                        }
                    } else if (kind(a, "Association")) {
                        for (String refName : List.of("sourceRef", "targetRef")) {
                            Object ref = get(a, refName);
                            if (ref instanceof EObject ro) {
                                require(!ro.eIsProxy() && (ro == e || ro.eContainer() == e),
                                    a, "Association " + refName + " must resolve within the same Process", errors);
                            }
                        }
                    } else {
                        require(false, a, "Unsupported Artifact: " + a.eClass().getName() + "; only TextAnnotation, Group, and Association are supported", errors);
                    }
                }
                for (EObject m : list(e, "metrics")) {
                    String mKind = text(m, "kind");
                    if (mKind.equals("EXPRESSION_STATISTICS")) {
                        expression(text(m, "expression"), m, errors);
                        validateUnit(text(m, "unit"), m, errors);
                    } else if (mKind.equals("EXPRESSION_LOGGER")) {
                        nonnegative(m, "interval", errors);
                        List<EObject> exprs = list(m, "expressions");
                        if (exprs.isEmpty()) {
                            expression(text(m, "expression"), m, errors);
                        } else {
                            for (EObject ex : exprs) expression(text(ex, "body"), ex, errors);
                        }
                    } else if (mKind.equals("CUSTOM_OUTPUT")) {
                        String coName = text(m, "name");
                        require(validIdent(coName), m, "CUSTOM_OUTPUT name must be a valid identifier: " + coName, errors);
                        expression(text(m, "expression"), m, errors);
                        validateUnit(text(m, "unit"), m, errors);
                    } else {
                        require(false, m, "Unsupported Process BpsimMetric kind: " + mKind + "; use EXPRESSION_STATISTICS, EXPRESSION_LOGGER, or CUSTOM_OUTPUT", errors);
                    }
                }
                for (EObject ls : list(e, "laneSets")) {
                    Set<EObject> laneSeen = new HashSet<>();
                    for (EObject lane : list(ls, "lanes")) {
                        require(!present(lane, "childLaneSet"), lane, "Nested childLaneSet in Lane is unsupported", errors);
                        List<EObject> refs = list(lane, "flowNodeRefs");
                        require(!refs.isEmpty(), lane, "Lane must reference at least one FlowNode", errors);
                        for (EObject fn : refs) {
                            require(fn != null && !fn.eIsProxy() && kind(fn, "FlowNode") && fn.eContainer() == e && !kind(fn, "BoundaryEvent"),
                                lane, "Lane flowNodeRefs must be non-boundary FlowNodes in the same Process", errors);
                            if (fn != null) require(laneSeen.add(fn), lane, "FlowNode assigned to multiple Lanes in the same LaneSet", errors);
                        }
                        Object partRef = get(lane, "partitionElementRef");
                        if (partRef instanceof EObject pr) {
                            require(!pr.eIsProxy() && kind(pr, "Resource") && pr.eContainer() == defsRoot,
                                lane, "Lane partitionElementRef must reference a Resource in the same Definitions", errors);
                        }
                    }
                }
            }
            if (kind(e, "StartEvent")) {
                for (EObject ax : list(e, "assignments")) {
                    expression(text(ax, "body"), ax, errors);
                }
                for (String f : List.of("FirstArrivalTime", "InterArrivalTime", "EntitiesPerArrival", "MaxNumber")) nonnegative(e, f, errors);
                List<EObject> defs = list(e, "eventDefinitions");
                if (kind(e.eContainer(), "SubProcess")) {
                    require(defs.isEmpty(), e, "SubProcess StartEvent must be a none start event", errors);
                    require(get(e, "interArrivalDistribution") == null && get(e, "firstArrivalDistribution") == null,
                        e, "SubProcess StartEvent cannot have BPSim arrival distributions", errors);
                } else {
                    require(defs.size() <= 1, e, "Multiple start event definitions are unsupported", errors);
                    if (hasEventDef(e, "MessageEventDefinition")) {
                        require(defs.size() == 1, e, "Multiple start event definitions are unsupported", errors);
                        require(get(e, "interArrivalDistribution") == null && get(e, "firstArrivalDistribution") == null,
                            e, "Message StartEvent cannot have BPSim arrival distributions", errors);
                        for (String f : List.of("FirstArrivalTime", "InterArrivalTime", "EntitiesPerArrival", "MaxNumber"))
                            require(!e.eIsSet(e.eClass().getEStructuralFeature(f)), e, "Message StartEvent cannot specify " + f, errors);
                    } else {
                        if (get(e, "interArrivalDistribution") != null || get(e, "firstArrivalDistribution") != null)
                            require(defs.isEmpty(), e, "Start cannot combine a BPSim distribution with a BPMN TimerEventDefinition", errors);
                        for (EObject timer : defs) {
                            require(kind(timer, "TimerEventDefinition"), e, "Only none, timer, or message start events are supported", errors);
                            if (!kind(timer, "TimerEventDefinition")) continue;
                            require(get(timer, "timeDate") == null, timer, "Absolute timer dates are unsupported", errors);
                            require(get(timer, "timeCycle") == null || get(timer, "timeDuration") == null, timer, "Use one timer expression: timeCycle or timeDuration", errors);
                            require(get(timer, "timeCycle") != null || get(timer, "timeDuration") != null, timer, "Timer has no duration/cycle", errors);
                            for (String f : List.of("timeDuration", "timeCycle")) {
                                Object ex = get(timer, f);
                                if (ex instanceof EObject) {
                                    try {
                                        double seconds = seconds((EObject) ex);
                                        require(Double.isFinite(seconds) && seconds >= 0 && (!f.equals("timeCycle") || seconds > 0), timer, "Invalid timer value", errors);
                                        String target = f.equals("timeCycle") ? "InterArrivalTime" : "FirstArrivalTime";
                                        require(!e.eIsSet(e.eClass().getEStructuralFeature(target)), e, "Specify either timer " + f + " or " + target + ", not both", errors);
                                        updates.computeIfAbsent(e, k -> new LinkedHashMap<>()).put(target, seconds);
                                        if (f.equals("timeCycle") && !e.eIsSet(e.eClass().getEStructuralFeature("FirstArrivalTime")))
                                            updates.get(e).put("FirstArrivalTime", seconds);
                                        // A duration-only timer starts the process once unless MaxNumber overrides it.
                                        if (f.equals("timeDuration") && get(timer, "timeCycle") == null && ((Number) get(e, "MaxNumber")).intValue() == 0)
                                            updates.get(e).put("MaxNumber", 1);
                                    } catch (RuntimeException exn) { errors.add(label(timer) + ": " + exn.getMessage()); }
                                }
                            }
                        }
                        // Legacy compatibility policy: zero/unset interval and batch size
                        // mean 1 second and 1 entity. Non-unsettable Ecore numeric fields
                        // cannot reliably distinguish an explicit zero from an omitted value.
                        // BpsimInput rejects unsupported zero arrivals before reaching here.
                        // Preserve staged timer values; validate first, mutate only on success.
                        Map<String,Object> startValues = updates.computeIfAbsent(e, k -> new LinkedHashMap<>());
                        Object interval = startValues.getOrDefault("InterArrivalTime", get(e, "InterArrivalTime"));
                        if (interval instanceof Number && ((Number) interval).doubleValue() == 0)
                            startValues.put("InterArrivalTime", 1.0);
                        if (get(e, "EntitiesPerArrival") instanceof Number && ((Number) get(e, "EntitiesPerArrival")).intValue() == 0)
                            startValues.put("EntitiesPerArrival", 1);
                    }
                }
            } else if (kind(e, "IntermediateThrowEvent")) {
                List<EObject> defs = list(e, "eventDefinitions");
                boolean validThrow = defs.size() == 1 && (kind(defs.get(0), "SignalEventDefinition") || kind(defs.get(0), "MessageEventDefinition"));
                require(validThrow, e, "IntermediateThrowEvent requires one SignalEventDefinition or MessageEventDefinition", errors);
                if (validThrow && kind(defs.get(0), "SignalEventDefinition")) {
                    EObject sig = (EObject) get(defs.get(0), "signalRef");
                    require(sig != null && !sig.eIsProxy() && kind(sig, "Signal") && sig.eContainer() == defsRoot,
                        defs.get(0), "SignalEventDefinition signalRef must reference a Signal in the same Definitions", errors);
                } else if (validThrow && kind(defs.get(0), "MessageEventDefinition")) {
                    require(kind(e.eContainer(), "Process"), e, "Message IntermediateThrowEvent inside SubProcess is unsupported", errors);
                }
            } else if (kind(e, "IntermediateCatchEvent")) {
                nonnegative(e, "DelayDuration", errors);
                List<EObject> defs = list(e, "eventDefinitions");
                require(defs.size() <= 1, e, "Multiple event definitions on IntermediateCatchEvent are unsupported", errors);
                boolean hasBpsimDelay = get(e, "delayDistribution") != null || e.eIsSet(e.eClass().getEStructuralFeature("DelayDuration"));
                if (defs.isEmpty()) {
                    require(hasBpsimDelay, e, "IntermediateCatchEvent requires a TimerEventDefinition, SignalEventDefinition, ConditionalEventDefinition, MessageEventDefinition, or BPSim timing parameter", errors);
                } else {
                    EObject def = defs.get(0);
                    if (kind(def, "SignalEventDefinition")) {
                        require(!hasBpsimDelay, e, "Signal IntermediateCatchEvent cannot specify DelayDuration", errors);
                        EObject sig = (EObject) get(def, "signalRef");
                        require(sig != null && !sig.eIsProxy() && kind(sig, "Signal") && sig.eContainer() == defsRoot,
                            def, "SignalEventDefinition signalRef must reference a Signal in the same Definitions", errors);
                    } else if (kind(def, "MessageEventDefinition")) {
                        require(kind(e.eContainer(), "Process"), e, "Message IntermediateCatchEvent inside SubProcess is unsupported", errors);
                        require(!hasBpsimDelay, e, "Message IntermediateCatchEvent cannot specify DelayDuration", errors);
                    } else if (kind(def, "ConditionalEventDefinition")) {
                        require(!hasBpsimDelay, e, "Conditional IntermediateCatchEvent cannot specify DelayDuration", errors);
                        Object condExpr = get(def, "condition");
                        require(condExpr instanceof EObject, def, "ConditionalEventDefinition requires a condition Expression", errors);
                        if (condExpr instanceof EObject expr) {
                            String cond = condition(expr, errors);
                            updates.computeIfAbsent(e, k -> new LinkedHashMap<>()).put("ConditionExpression", cond);
                        }
                    } else {
                        require(kind(def, "TimerEventDefinition"), e, "Only timer, signal, message, or conditional IntermediateCatchEvent is supported", errors);
                        if (kind(def, "TimerEventDefinition")) {
                            require(get(def, "timeDate") == null && get(def, "timeCycle") == null && get(def, "timeDuration") != null,
                                def, "IntermediateCatchEvent timer requires timeDuration only", errors);
                            require(!hasBpsimDelay, e, "Specify either timer timeDuration or DelayDuration, not both", errors);
                            Object ex = get(def, "timeDuration");
                            if (ex instanceof EObject) {
                                try {
                                    double seconds = seconds((EObject) ex);
                                    require(Double.isFinite(seconds) && seconds >= 0, def, "Invalid timer duration", errors);
                                    updates.computeIfAbsent(e, k -> new LinkedHashMap<>()).put("DelayDuration", seconds);
                                } catch (RuntimeException exn) { errors.add(label(def) + ": " + exn.getMessage()); }
                            }
                        }
                    }
                }
            } else if (kind(e, "BoundaryEvent")) {
                nonnegative(e, "RenegeTime", errors);
                require(Boolean.TRUE.equals(get(e, "cancelActivity")), e, "Only interrupting boundary events (cancelActivity=true) are supported", errors);
                EObject attached = (EObject) get(e, "attachedToRef");
                require(attached != null && !attached.eIsProxy() && kind(attached, "Task") && attached.eContainer() == e.eContainer(),
                    e, "BoundaryEvent must be attached to a Task in the same Process", errors);
                List<EObject> defs = list(e, "eventDefinitions");
                require(defs.size() <= 1, e, "Multiple event definitions on BoundaryEvent are unsupported", errors);
                boolean hasBpsimRenege = get(e, "renegeDistribution") != null || e.eIsSet(e.eClass().getEStructuralFeature("RenegeTime"));
                if (defs.isEmpty()) {
                    require(hasBpsimRenege, e, "BoundaryEvent requires a TimerEventDefinition or BPSim timing parameter", errors);
                } else {
                    EObject timer = defs.get(0);
                    require(kind(timer, "TimerEventDefinition"), e, "Only timer BoundaryEvent is supported", errors);
                    if (kind(timer, "TimerEventDefinition")) {
                        require(get(timer, "timeDate") == null && get(timer, "timeCycle") == null && get(timer, "timeDuration") != null,
                            timer, "BoundaryEvent timer requires timeDuration only", errors);
                        require(!hasBpsimRenege, e, "Specify either timer timeDuration or RenegeTime, not both", errors);
                        Object ex = get(timer, "timeDuration");
                        if (ex instanceof EObject) {
                            try {
                                double seconds = seconds((EObject) ex);
                                require(Double.isFinite(seconds) && seconds >= 0, timer, "Invalid timer duration", errors);
                                updates.computeIfAbsent(e, k -> new LinkedHashMap<>()).put("RenegeTime", seconds);
                            } catch (RuntimeException exn) { errors.add(label(timer) + ": " + exn.getMessage()); }
                        }
                    }
                }
            } else if (kind(e, "EndEvent")) {
                List<EObject> defs = list(e, "eventDefinitions");
                boolean validEnd = defs.isEmpty() || (defs.size() == 1 && kind(defs.get(0), "MessageEventDefinition"));
                require(validEnd, e, "Only none or message end events are supported", errors);
                if (defs.size() == 1 && kind(defs.get(0), "MessageEventDefinition")) {
                    require(kind(e.eContainer(), "Process"), e, "Message EndEvent inside SubProcess is unsupported", errors);
                }
            }
            if (kind(e, "SequenceFlow")) {
                nonnegative(e, "TravelTime", errors);
                String trExpr = text(e, "TravelTimeExpr");
                if (!trExpr.isEmpty()) expression(trExpr, e, errors);
                EObject source = (EObject) get(e, "sourceRef"), target = (EObject) get(e, "targetRef");
                require(source != null && target != null && !source.eIsProxy() && !target.eIsProxy(), e, "Missing/unresolved source or target", errors);
                if (present(e, "BpsimProbability"))
                    require(kind(source, "ExclusiveGateway") && list(source, "outgoing").size() > 1, e,
                        "A routing probability requires an outgoing flow of an exclusive split", errors);
                if (source != null && target != null) {
                    require(source.eContainer() == e.eContainer() && target.eContainer() == e.eContainer(), e, "Cross-process sequence flow", errors);
                    require(list(source, "outgoing").contains(e) && list(target, "incoming").contains(e), e, "Sequence flow and node incoming/outgoing references disagree", errors);
                    require(get(e, "conditionExpression") == null || kind(source, "ExclusiveGateway"), e, "Conditions are only supported on XOR outgoing flows", errors);
                }
            }
            if (kind(e, "FlowNode")) {
                List<EObject> in = list(e, "incoming"), out = list(e, "outgoing");
                for (EObject f : in) require(get(f, "targetRef") == e, e, "Incoming flow has a different target", errors);
                for (EObject f : out) require(get(f, "sourceRef") == e, e, "Outgoing flow has a different source", errors);
                boolean noIncoming = kind(e, "StartEvent") || kind(e, "BoundaryEvent");
                require(!noIncoming || in.isEmpty(), e, (kind(e, "StartEvent") ? "Start" : "BoundaryEvent") + " must have no incoming flows", errors);
                require(noIncoming || !in.isEmpty(), e, "Node has no incoming flow", errors);
                require(kind(e, "EndEvent") ? out.isEmpty() : (kind(e, "ExclusiveGateway") || kind(e, "ParallelGateway")) ? !out.isEmpty() : out.size() == 1,
                    e, "Expected zero outputs for end, one for ordinary nodes, or one/more for gateways", errors);
                if (kind(e, "ParallelGateway")) {
                    boolean isFork = in.size() == 1 && out.size() >= 2;
                    boolean isJoin = in.size() >= 2 && out.size() == 1;
                    require(isFork || isJoin, e, "ParallelGateway must be a fork (1 in, >=2 out) or join (>=2 in, 1 out)", errors);
                    for (EObject f : out)
                        require(get(f, "conditionExpression") == null && get(f, "BpsimProbability") == null, f,
                            "ParallelGateway outgoing flows cannot have conditions or probabilities", errors);
                }
                if (kind(e, "ExclusiveGateway") && !out.isEmpty()) {
                    String choice = text(e, "Choice");
                    if (out.stream().anyMatch(f -> present(f, "BpsimProbability"))) {
                        require(out.size() > 1 && choice.isEmpty() && get(e, "default") == null, e,
                            "Probability routing cannot be combined with Choice or a default flow", errors);
                        double sum = 0;
                        for (EObject f : out) {
                            Object raw = get(f, "BpsimProbability");
                            double p = raw instanceof Number ? ((Number) raw).doubleValue() : Double.NaN;
                            require(Double.isFinite(p) && p >= 0 && p <= 1, f,
                                "Every outgoing flow needs a probability between 0 and 1", errors);
                            require(get(f, "conditionExpression") == null, f,
                                "A probability cannot be combined with a condition expression", errors);
                            sum += p;
                        }
                        require(Math.abs(sum - 1) <= 1e-9, e, "Outgoing probabilities must sum to 1", errors);
                        continue;
                    }
                    EObject fallback = (EObject) get(e, "default");
                    if (out.size() == 1) {
                        require(get(out.get(0), "conditionExpression") == null, e,
                            "Single-output XOR must not have a condition that would be ignored", errors);
                        choice = "1"; // Merge/pass-through: no synchronization or routing decision.
                    }
                    else if (choice.isEmpty()) {
                        require(fallback != null && out.contains(fallback), e, "Conditional XOR needs a default outgoing flow or explicit Choice", errors);
                        if (fallback != null && out.contains(fallback)) {
                            require(get(fallback, "conditionExpression") == null, fallback, "Default flow must not have a condition", errors);
                            choice = Integer.toString(out.indexOf(fallback) + 1);
                            for (int i = out.size() - 1; i >= 0; i--) {
                                EObject f = out.get(i);
                                if (f == fallback) continue;
                                EObject ex = (EObject) get(f, "conditionExpression");
                                String cond = condition(ex, errors);
                                require(!cond.isEmpty(), f, "Non-default XOR flow requires a JaamSim condition", errors);
                                choice = "(" + cond + ") ? " + (i + 1) + " : (" + choice + ")";
                            }
                        }
                    }
                    expression(choice, e, errors);
                    if (choice.matches("[0-9]+")) {
                        try { require(Integer.parseInt(choice) >= 1 && Integer.parseInt(choice) <= out.size(), e, "Choice index out of range", errors); }
                        catch (NumberFormatException ex) { errors.add(label(e) + ": Choice index out of range"); }
                    }
                    updates.computeIfAbsent(e, k -> new LinkedHashMap<>()).put("Choice", choice);
                }
            }
        }
        List<EObject> containers = new ArrayList<>(processes);
        all.stream().filter(e -> kind(e, "SubProcess") && kind(e.eContainer(), "Process")).forEach(containers::add);
        for (EObject p : containers) {
            List<EObject> nodes = list(p, "flowElements").stream().filter(e -> kind(e, "FlowNode")).toList();
            Map<EObject, List<EObject>> taskBoundaries = new LinkedHashMap<>();
            for (EObject n : nodes) {
                if (kind(n, "BoundaryEvent")) {
                    Object attached = get(n, "attachedToRef");
                    if (attached instanceof EObject) {
                        var bound = taskBoundaries.computeIfAbsent((EObject) attached, k -> new ArrayList<>());
                        bound.add(n);
                        require(bound.size() <= 1, (EObject) attached, "At most one BoundaryEvent is supported per Task", errors);
                    }
                }
            }
            long startCount = nodes.stream().filter(e -> kind(e, "StartEvent")).count();
            require(startCount >= 1, p, (kind(p, "SubProcess") ? "SubProcess" : "Process") + " has no start", errors);
            if (kind(p, "SubProcess"))
                require(startCount == 1, p, "SubProcess must have exactly one StartEvent", errors);
            require(nodes.stream().anyMatch(e -> kind(e, "EndEvent")), p, (kind(p, "SubProcess") ? "SubProcess" : "Process") + " has no end", errors);
            Set<EObject> reached = new HashSet<>();
            List<EObject> work = new ArrayList<>(nodes.stream().filter(e -> kind(e, "StartEvent")).toList());
            for (int i = 0; i < work.size(); i++) {
                EObject n = work.get(i);
                if (!reached.add(n)) continue;
                for (EObject f : list(n, "outgoing")) if (get(f, "targetRef") instanceof EObject) work.add((EObject) get(f, "targetRef"));
                for (EObject be : taskBoundaries.getOrDefault(n, List.of())) work.add(be);
            }
            for (EObject n : nodes) require(reached.contains(n), n, "Node is unreachable from every start", errors);
            Set<EObject> terminating = new HashSet<>();
            work = new ArrayList<>(nodes.stream().filter(e -> kind(e, "EndEvent")).toList());
            for (int i = 0; i < work.size(); i++) {
                EObject n = work.get(i);
                if (!terminating.add(n)) continue;
                for (EObject f : list(n, "incoming")) if (get(f, "sourceRef") instanceof EObject) work.add((EObject) get(f, "sourceRef"));
                if (kind(n, "BoundaryEvent") && get(n, "attachedToRef") instanceof EObject) work.add((EObject) get(n, "attachedToRef"));
            }
            for (EObject n : nodes) require(terminating.contains(n), n, "Node has no structural path to an end", errors);
        }
        // Validate Collaboration, Participants, and MessageFlows across Processes.
        Map<EObject, List<EObject>> outMsgFlows = new LinkedHashMap<>();
        Map<EObject, List<EObject>> inMsgFlows = new LinkedHashMap<>();
        for (EObject collab : all.stream().filter(e -> kind(e, "Collaboration") && !kind(e, "Choreography")).toList()) {
            for (String f : List.of("conversations", "conversationLinks", "choreographyRef", "participantAssociations",
                    "messageFlowAssociations", "conversationAssociations", "correlationKeys", "artifacts")) {
                require(!present(collab, f), collab, "Unsupported Collaboration feature " + f, errors);
            }
            Set<EObject> seenProcs = new HashSet<>();
            for (EObject part : list(collab, "participants")) {
                for (String f : List.of("participantMultiplicity", "interfaceRefs", "endPointRefs"))
                    require(!present(part, f), part, "Unsupported Participant feature " + f, errors);
                Object pr = get(part, "processRef");
                require(pr instanceof EObject && !((EObject) pr).eIsProxy() && kind((EObject) pr, "Process") && ((EObject) pr).eContainer() == defsRoot,
                    part, "Participant processRef must reference a Process in the same Definitions (black-box pools are unsupported)", errors);
                if (pr instanceof EObject proc) {
                    require(seenProcs.add(proc), part, "Multiple Participants reference the same Process", errors);
                }
            }
            for (EObject mf : list(collab, "messageFlows")) {
                nonnegative(mf, "TravelTime", errors);
                EObject src = (EObject) get(mf, "sourceRef");
                EObject tgt = (EObject) get(mf, "targetRef");
                require(src != null && tgt != null && !src.eIsProxy() && !tgt.eIsProxy(), mf, "MessageFlow requires sourceRef and targetRef", errors);
                if (src != null && tgt != null) {
                    require(kind(src.eContainer(), "Process") && kind(tgt.eContainer(), "Process") && src.eContainer() != tgt.eContainer(),
                        mf, "MessageFlow must connect nodes in two different Processes", errors);
                    boolean validSrc = kind(src, "SendTask")
                        || (kind(src, "IntermediateThrowEvent") && hasEventDef(src, "MessageEventDefinition"))
                        || (kind(src, "EndEvent") && hasEventDef(src, "MessageEventDefinition"));
                    boolean validTgt = kind(tgt, "ReceiveTask")
                        || (kind(tgt, "StartEvent") && hasEventDef(tgt, "MessageEventDefinition"))
                        || (kind(tgt, "IntermediateCatchEvent") && hasEventDef(tgt, "MessageEventDefinition"));
                    require(validSrc, mf, "MessageFlow sourceRef must be a SendTask, message IntermediateThrowEvent, or message EndEvent", errors);
                    require(validTgt, mf, "MessageFlow targetRef must be a ReceiveTask, message StartEvent, or message IntermediateCatchEvent", errors);
                    outMsgFlows.computeIfAbsent(src, k -> new ArrayList<>()).add(mf);
                    inMsgFlows.computeIfAbsent(tgt, k -> new ArrayList<>()).add(mf);
                }
            }
        }
        for (EObject n : all) {
            boolean isSender = kind(n, "SendTask")
                || (kind(n, "IntermediateThrowEvent") && hasEventDef(n, "MessageEventDefinition"))
                || (kind(n, "EndEvent") && hasEventDef(n, "MessageEventDefinition"));
            boolean isReceiver = kind(n, "ReceiveTask")
                || (kind(n, "StartEvent") && hasEventDef(n, "MessageEventDefinition"))
                || (kind(n, "IntermediateCatchEvent") && hasEventDef(n, "MessageEventDefinition"));
            if (isSender) {
                require(outMsgFlows.getOrDefault(n, List.of()).size() == 1, n,
                    "Sending node requires exactly one outgoing MessageFlow", errors);
            }
            if (isReceiver) {
                require(inMsgFlows.getOrDefault(n, List.of()).size() == 1, n,
                    "Receiving node requires exactly one incoming MessageFlow", errors);
            }
        }
        if (!processes.isEmpty()) {
            long nonMsgStarts = processes.stream()
                .flatMap(p -> list(p, "flowElements").stream())
                .filter(n -> kind(n, "StartEvent") && !hasEventDef(n, "MessageEventDefinition"))
                .count();
            require(nonMsgStarts >= 1, defsRoot != null ? defsRoot : all.get(0),
                "At least one non-message StartEvent is required to drive simulation arrivals", errors);
        }
        if (!errors.isEmpty()) throw new IllegalArgumentException("BPMN preflight failed:\n - " + String.join("\n - ", errors));
        updates.forEach((e, fields) -> fields.forEach((name, value) -> e.eSet(e.eClass().getEStructuralFeature(name), value)));
    }
}
