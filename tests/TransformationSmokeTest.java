import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.HashSet;
import java.util.regex.Pattern;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.m2m.atl.emftvm.compiler.AtlToEmftvmCompiler;
import org.eclipse.m2m.atl.engine.compiler.CompileTimeError;
import com.yourorg.main.Main;
import com.yourorg.main.BpmnPreflight;
import com.your.m2t.M2T;

/** Standalone integration checks; fixtures/output live only in .build. */
public class TransformationSmokeTest {
    static Path root;
    static int checks;
    static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }
    static void set(EObject e, String name, Object value) { e.eSet(e.eClass().getEStructuralFeature(name), value); }
    @SuppressWarnings("unchecked")
    static List<EObject> list(EObject e, String name) { return (List<EObject>) BpmnPreflight.get(e, name); }
    static List<EObject> objects(Resource r, String name) {
        List<EObject> result = new ArrayList<>();
        r.getAllContents().forEachRemaining(e -> { if (BpmnPreflight.kind(e, name)) result.add(e); });
        return result;
    }
    static EObject create(EPackage p, String type) { return p.getEFactoryInstance().create((EClass) p.getEClassifier(type)); }
    static class Fixture {
        ResourceSet rs = Main.resourceSet(root);
        Resource r;
        EPackage p;
        EObject process;
        Fixture(String name) {
            r = rs.createResource(Main.uri(root.resolve(".build/" + name + ".bpmn.xmi")));
            p = rs.getPackageRegistry().getEPackage("http://www.omg.org/spec/BPMN/20100524/MODEL-XMI");
            EObject definitions = create(p, "Definitions");
            r.getContents().add(definitions);
            process = create(p, "Process");
            list(definitions, "rootElements").add(process);
        }
        EObject node(String type, String id) {
            EObject n = create(p, type);
            set(n, "id", id);
            set(n, "name", id);
            list(process, "flowElements").add(n);
            if (type.equals("StartEvent")) set(n, "MaxNumber", 3);
            return n;
        }
        EObject flow(EObject from, EObject to, String id) {
            EObject f = node("SequenceFlow", id);
            set(f, "sourceRef", from); set(f, "targetRef", to);
            if (!list(from, "outgoing").contains(f)) list(from, "outgoing").add(f);
            if (!list(to, "incoming").contains(f)) list(to, "incoming").add(f);
            return f;
        }
        EObject expression(String text) {
            EObject e = create(p, "FormalExpression");
            set(e, "language", "JaamSim"); set(e, "JaamSimExpression", text);
            return e;
        }
        String run(String name) throws Exception {
            r.save(Collections.emptyMap());
            Main.main(new String[]{r.getURI().toFileString(), ".build/" + name, root.toString(), "60"});
            return Files.readString(root.resolve(".build/" + name + ".cfg"));
        }
    }
    static Fixture linear(String name, String taskType) {
        Fixture f = new Fixture(name);
        EObject start = f.node("StartEvent", "Start");
        EObject task = f.node(taskType, "Work");
        EObject end = f.node("EndEvent", "End");
        f.flow(start, task, "toWork"); f.flow(task, end, "toEnd");
        return f;
    }
    static Fixture xor(String name) {
        Fixture f = new Fixture(name);
        EObject start = f.node("StartEvent", "Start");
        EObject gw = f.node("ExclusiveGateway", "Route");
        EObject end = f.node("EndEvent", "End");
        f.flow(start, gw, "in");
        EObject fallback = f.flow(gw, end, "defaultPath");
        EObject conditional = f.flow(gw, end, "conditionalPath");
        set(gw, "default", fallback);
        set(conditional, "conditionExpression", f.expression("this.NumberProcessed <= 2"));
        return f;
    }
    static void rejects(Fixture f, String message) {
        try { BpmnPreflight.validateAndNormalize(f.r); throw new AssertionError("Accepted invalid fixture: " + message); }
        catch (IllegalArgumentException expected) { check(expected.getMessage().contains(message), expected.getMessage()); }
    }
    static void cfgReferences(String cfg) {
        HashSet<String> declared = new HashSet<>();
        declared.add("Simulation");
        var definitions = Pattern.compile("(?m)^Define \\w+ \\{ ([^}]+) }").matcher(cfg);
        while (definitions.find()) for (String n : definitions.group(1).trim().split("\\s+"))
            check(declared.add(n), "Duplicate CFG name " + n);
        var references = Pattern.compile("(?m)^\\S+ (?:NextComponent|NextComponentList|WaitQueue|PrototypeEntity|PrototypeEntityContainer|ContainerQueue|NextForContainers|RenegeDestination|ResourcePool|ResourceList|ImmediateMaintenanceList|ForcedMaintenanceList|TargetComponentList|WaitQueueList|TargetSignalThreshold|OperatingThresholdList|List) \\{ ([^}]+) }").matcher(cfg);
        while (references.find()) for (String n : references.group(1).trim().split("\\s+"))
            check(declared.contains(n), "Missing CFG declaration " + n);
        var distRefs = Pattern.compile("(?m)^\\S+ (?:ServiceTime|InterArrivalTime|FirstArrivalTime|TravelTime|Duration|RenegeTime|FirstDowntime|Interval) \\{ ([A-Za-z_][A-Za-z0-9_.]*) }").matcher(cfg);
        while (distRefs.find())
            check(declared.contains(distRefs.group(1)), "Missing distribution CFG declaration " + distRefs.group(1));
    }

    static void slice1DistributionsAndEvents(Path root) throws Exception {
        Path work = Files.createTempDirectory(root.resolve(".build"), "slice1-");
        // 1. BPMN timer IntermediateCatchEvent + interrupting timer BoundaryEvent + Queue attributes
        Fixture ev = new Fixture("slice1-events");
        EObject urgencyProp = create(ev.p, "Property");
        set(urgencyProp, "id", "Prop_Urgency"); set(urgencyProp, "name", "Urgency"); set(urgencyProp, "InitialValue", "1");
        list(ev.process, "properties").add(urgencyProp);
        EObject start = ev.node("StartEvent", "Start");
        EObject delay = ev.node("IntermediateCatchEvent", "Delay");
        EObject delayTimer = create(ev.p, "TimerEventDefinition");
        set(delayTimer, "timeDuration", ev.expression("PT5S"));
        list(delay, "eventDefinitions").add(delayTimer);
        EObject workTask = ev.node("Task", "Work");
        set(workTask, "Time", 4.0);
        set(workTask, "QueuePriority", "this.obj.Urgency");
        set(workTask, "QueueFifo", Boolean.FALSE);
        set(workTask, "QueueMaxValidLength", 12);
        EObject boundary = ev.node("BoundaryEvent", "Timeout");
        set(boundary, "attachedToRef", workTask);
        set(boundary, "cancelActivity", true);
        EObject bTimer = create(ev.p, "TimerEventDefinition");
        set(bTimer, "timeDuration", ev.expression("PT10S"));
        list(boundary, "eventDefinitions").add(bTimer);
        EObject endOk = ev.node("EndEvent", "EndOk");
        EObject endRenege = ev.node("EndEvent", "EndRenege");
        ev.flow(start, delay, "f1");
        ev.flow(delay, workTask, "f2");
        ev.flow(workTask, endOk, "f3");
        ev.flow(boundary, endRenege, "fRenege");
        String evCfg = ev.run("slice1-events");
        cfgReferences(evCfg);
        check(evCfg.contains("Define EntityDelay { Delay }"), "IntermediateCatchEvent maps to EntityDelay");
        check(evCfg.contains("Delay Duration { 5.0 s }") && evCfg.contains("Delay NextComponent { Conveyor_f2 }"), "EntityDelay duration and nextComponent");
        check(evCfg.contains("Queue_Work Priority { 'this.obj.Urgency' }"), "Queue priority exported");
        check(evCfg.contains("Queue_Work FIFO { FALSE }"), "Queue FIFO override exported");
        check(evCfg.contains("Queue_Work MaxValidLength { 12 }"), "Queue MaxValidLength exported");
        check(evCfg.contains("Queue_Work RenegeTime { 10.0 s }") && evCfg.contains("Queue_Work RenegeDestination { Conveyor_fRenege }"), "BoundaryEvent maps to Queue reneging");
        check(evCfg.contains("Conveyor_fRenege NextComponent { EndRenege }"), "Renege conveyor reaches alternate end");
        check(evCfg.contains("Simulation PrintReport { TRUE }") && evCfg.contains("Simulation ShowLabels { TRUE }")
            && evCfg.contains("Define EntityLabel {") && evCfg.contains("KpiHud_Header"), "GUI window, labels, PrintReport, and KPI HUD emitted");

        // Compact reneging behavioral fixture (Work takes 8s, arrivals every 1s, timeout reneges after 3s)
        Fixture ren = new Fixture("slice1-renege");
        EObject rStart = ren.node("StartEvent", "Start");
        set(rStart, "InterArrivalTime", 1.0); set(rStart, "MaxNumber", 5);
        EObject rWork = ren.node("Task", "Work");
        set(rWork, "Time", 8.0);
        EObject rBnd = ren.node("BoundaryEvent", "Timeout");
        set(rBnd, "attachedToRef", rWork); set(rBnd, "cancelActivity", true);
        EObject rBndT = create(ren.p, "TimerEventDefinition");
        set(rBndT, "timeDuration", ren.expression("PT3S"));
        list(rBnd, "eventDefinitions").add(rBndT);
        EObject rOk = ren.node("EndEvent", "EndOk");
        EObject rRen = ren.node("EndEvent", "EndRenege");
        ren.flow(rStart, rWork, "rf1"); ren.flow(rWork, rOk, "rf2"); ren.flow(rBnd, rRen, "rfRen");
        String renCfg = ren.run("slice1-renege");
        cfgReferences(renCfg);
        check(renCfg.contains("Queue_Work RenegeTime { 3.0 s }") && renCfg.contains("Queue_Work RenegeDestination { Conveyor_rfRen }"), "Renege fixture emits 3s renege trigger");

        // Reject non-interrupting boundary event and multiple boundary events per task
        set(boundary, "cancelActivity", false);
        rejects(ev, "Only interrupting boundary events");
        set(boundary, "cancelActivity", true);
        EObject boundary2 = ev.node("BoundaryEvent", "Timeout2");
        set(boundary2, "attachedToRef", workTask);
        EObject bTimer2 = create(ev.p, "TimerEventDefinition");
        set(bTimer2, "timeDuration", ev.expression("PT3S"));
        list(boundary2, "eventDefinitions").add(bTimer2);
        EObject endRenege2 = ev.node("EndEvent", "EndRenege2");
        ev.flow(boundary2, endRenege2, "fRenege2");
        rejects(ev, "At most one BoundaryEvent");

        // 2. All 13 BPSim 2.0 distributions + TransferTime + Priority + BPSim IntermediateCatchEvent/BoundaryEvent
        List<String[]> distCases = List.of(
            new String[]{"<UniformDistribution min='2' max='6' timeUnit='s'/>", "Define UniformDistribution { ServiceDist_Work }", "ServiceDist_Work MinValue { 2.0 s }", "ServiceDist_Work MaxValue { 6.0 s }"},
            new String[]{"<TriangularDistribution min='1' mode='3' max='5' timeUnit='min'/>", "Define TriangularDistribution { ServiceDist_Work }", "ServiceDist_Work MinValue { 60.0 s }", "ServiceDist_Work Mode { 180.0 s }", "ServiceDist_Work MaxValue { 300.0 s }"},
            new String[]{"<NormalDistribution mean='10' standardDeviation='2' timeUnit='s'/>", "Define NormalDistribution { ServiceDist_Work }", "ServiceDist_Work Mean { 10.0 s }", "ServiceDist_Work StandardDeviation { 2.0 s }", "ServiceDist_Work MinValue { 0.0 s }"},
            new String[]{"<TruncatedNormalDistribution mean='10' standardDeviation='2' min='4' max='16' timeUnit='s'/>", "Define NormalDistribution { ServiceDist_Work }", "ServiceDist_Work MinValue { 4.0 s }", "ServiceDist_Work MaxValue { 16.0 s }"},
            new String[]{"<NegativeExponentialDistribution mean='5' timeUnit='s'/>", "Define ExponentialDistribution { ServiceDist_Work }", "ServiceDist_Work Mean { 5.0 s }"},
            new String[]{"<ErlangDistribution mean='12' k='3' timeUnit='s'/>", "Define ErlangDistribution { ServiceDist_Work }", "ServiceDist_Work Mean { 12.0 s }", "ServiceDist_Work Shape { 3 }"},
            new String[]{"<GammaDistribution shape='2' scale='3' timeUnit='s'/>", "Define GammaDistribution { ServiceDist_Work }", "ServiceDist_Work Mean { 6.0 s }", "ServiceDist_Work Shape { 2.0 }"},
            new String[]{"<BetaDistribution shape='2' scale='5' timeUnit='s'/>", "Define BetaDistribution { ServiceDist_Work }", "ServiceDist_Work AlphaParam { 2.0 }", "ServiceDist_Work BetaParam { 5.0 }", "ServiceDist_Work Scale { 1.0 s }"},
            new String[]{"<WeibullDistribution shape='1.5' scale='4' timeUnit='s'/>", "Define WeibullDistribution { ServiceDist_Work }", "ServiceDist_Work Shape { 1.5 }", "ServiceDist_Work Scale { 4.0 s }"},
            new String[]{"<LogNormalDistribution mean='1.0' standardDeviation='0.5' timeUnit='s'/>", "Define LogNormalDistribution { ServiceDist_Work }", "ServiceDist_Work Scale { 1.0 s }", "ServiceDist_Work NormalMean { 1.0 }", "ServiceDist_Work NormalStandardDeviation { 0.5 }"},
            new String[]{"<PoissonDistribution mean='2.0' timeUnit='s'/>", "Define DiscreteDistribution { ServiceDist_Work }", "ServiceDist_Work UnitType { TimeUnit }", "ServiceDist_Work ValueList { 0.0 1.0"},
            new String[]{"<BinomialDistribution probability='0.5' trials='2' timeUnit='s'/>", "Define DiscreteDistribution { ServiceDist_Work }", "ServiceDist_Work ValueList { 0.0 1.0 2.0 s }", "ServiceDist_Work ProbabilityList { 0.25 0.5 0.25 }"},
            new String[]{"<UserDistribution discrete='true' timeUnit='s'><UserDistributionDataPoint probability='0.3'><NumericParameter value='2'/></UserDistributionDataPoint><UserDistributionDataPoint probability='0.7'><NumericParameter value='5'/></UserDistributionDataPoint></UserDistribution>", "Define DiscreteDistribution { ServiceDist_Work }", "ServiceDist_Work ValueList { 2.0 5.0 s }", "ServiceDist_Work ProbabilityList { 0.3 0.7 }"},
            new String[]{"<UserDistribution discrete='false' timeUnit='s'><UserDistributionDataPoint probability='0.0'><FloatingParameter value='1.0'/></UserDistributionDataPoint><UserDistributionDataPoint probability='1.0'><FloatingParameter value='4.0'/></UserDistributionDataPoint></UserDistribution>", "Define ContinuousDistribution { ServiceDist_Work }", "ServiceDist_Work ValueList { 1.0 4.0 s }", "ServiceDist_Work CumulativeProbabilityList { 0.0 1.0 }"}
        );
        for (int i = 0; i < distCases.size(); i++) {
            String[] tc = distCases.get(i);
            Fixture f = new Fixture("slice1-dist-" + i);
            EObject s = f.node("StartEvent", "Start");
            EObject ice = f.node("IntermediateCatchEvent", "Hold");
            EObject t = f.node("Task", "Work");
            EObject be = f.node("BoundaryEvent", "Balk");
            set(be, "attachedToRef", t);
            set(be, "cancelActivity", true);
            EObject e1 = f.node("EndEvent", "EndDone");
            EObject e2 = f.node("EndEvent", "EndBalk");
            f.flow(s, ice, "toHold");
            f.flow(ice, t, "toWork");
            f.flow(t, e1, "toDone");
            f.flow(be, e2, "toBalk");
            Path bpmnPath = work.resolve("dist-" + i + ".bpmn.xmi");
            f.r.setURI(Main.uri(bpmnPath));
            f.r.save(Collections.emptyMap());
            String bpsimXml = "<BPSimData xmlns='http://www.bpsim.org/schemas/2.0'><Scenario id='s1'>"
                + "<ScenarioParameters baseTimeUnit='s'><Duration><FloatingParameter value='120'/></Duration></ScenarioParameters>"
                + "<ElementParameters elementRef='Start'><ControlParameters><InterTriggerTimer><NegativeExponentialDistribution mean='10'/></InterTriggerTimer><TriggerCount><NumericParameter value='5'/></TriggerCount></ControlParameters></ElementParameters>"
                + "<ElementParameters elementRef='Hold'><TimeParameters><Duration><UniformDistribution min='1' max='3'/></Duration></TimeParameters></ElementParameters>"
                + "<ElementParameters elementRef='toWork'><TimeParameters><TransferTime><FloatingParameter value='1.5'/></TransferTime></TimeParameters></ElementParameters>"
                + "<ElementParameters elementRef='Work'><TimeParameters><ProcessingTime>" + tc[0] + "</ProcessingTime></TimeParameters><PriorityParameters><Priority><NumericParameter value='2'/></Priority></PriorityParameters></ElementParameters>"
                + "<ElementParameters elementRef='Balk'><TimeParameters><WaitTime><NegativeExponentialDistribution mean='8'/></WaitTime></TimeParameters></ElementParameters>"
                + "</Scenario></BPSimData>";
            Path xmlPath = work.resolve("dist-" + i + ".bpsim.xml");
            Files.writeString(xmlPath, bpsimXml);
            Path prefix = work.resolve("out-" + i);
            Main.main(new String[]{bpmnPath.toString(), prefix.toString(), root.toString(), "60", xmlPath.toString(), "s1"});
            String cfg = Files.readString(Path.of(prefix + ".cfg"));
            cfgReferences(cfg);
            check(cfg.contains("Start FirstArrivalTime { ArrivalDist_Start }") && cfg.contains("Start InterArrivalTime { ArrivalDist_Start }"), "Stochastic start reuses arrival distribution");
            check(cfg.contains("Hold Duration { DelayDist_Hold }"), "Stochastic IntermediateCatchEvent duration");
            check(cfg.contains("Conveyor_toWork TravelTime { 1.5 s }"), "BPSim TransferTime on SequenceFlow");
            check(cfg.contains("Queue_Work Priority { '2' }") && cfg.contains("Queue_Work RenegeTime { RenegeDist_Balk }"), "BPSim Priority and stochastic renege");
            check(cfg.contains("Work ServiceTime { ServiceDist_Work }"), "Server wired to ServiceDist_Work");
            for (int k = 1; k < tc.length; k++) check(cfg.contains(tc[k]), "Dist case " + i + " missing: " + tc[k]);
            // Round-trip XMI -> CFG check
            Path rt = work.resolve("rt-" + i + ".cfg");
            new M2T().exportToConfig(Main.resourceSet(root).getResource(Main.uri(Path.of(prefix + ".jaamsim.xmi")), true), Main.uri(rt));
            check(Files.readString(rt).equals(cfg), "Round-trip CFG mismatch for dist case " + i);
        }

        // 3. Invalid distributions must fail before writing CFG/XMI
        Fixture base = linear("slice1-invalid", "Task");
        Path baseBpmn = work.resolve("invalid-base.bpmn.xmi");
        base.r.setURI(Main.uri(baseBpmn));
        base.r.save(Collections.emptyMap());
        List<String[]> invalidDists = List.of(
            new String[]{"<UniformDistribution min='5' max='5'/>", "0 <= min < max"},
            new String[]{"<NormalDistribution mean='5' standardDeviation='0'/>", "standardDeviation > 0"},
            new String[]{"<NegativeExponentialDistribution mean='0'/>", "mean > 0"},
            new String[]{"<ErlangDistribution mean='5' k='2.5'/>", "integer k >= 1"},
            new String[]{"<UserDistribution discrete='true'><UserDistributionDataPoint probability='0.4'><NumericParameter value='1'/></UserDistributionDataPoint><UserDistributionDataPoint probability='0.4'><NumericParameter value='2'/></UserDistributionDataPoint></UserDistribution>", "sum to 1"},
            new String[]{"<UserDistribution discrete='false'><UserDistributionDataPoint probability='0.1'><NumericParameter value='1'/></UserDistributionDataPoint><UserDistributionDataPoint probability='1.0'><NumericParameter value='2'/></UserDistributionDataPoint></UserDistribution>", "start at 0.0"}
        );
        for (int i = 0; i < invalidDists.size(); i++) {
            String xmlBad = "<BPSimData xmlns='http://www.bpsim.org/schemas/2.0'><Scenario id='s1'>"
                + "<ElementParameters elementRef='Start'><ControlParameters><InterTriggerTimer><FloatingParameter value='1' timeUnit='s'/></InterTriggerTimer></ControlParameters></ElementParameters>"
                + "<ElementParameters elementRef='Work'><TimeParameters><ProcessingTime>" + invalidDists.get(i)[0] + "</ProcessingTime></TimeParameters></ElementParameters>"
                + "</Scenario></BPSimData>";
            Path xmlPath = work.resolve("bad-dist-" + i + ".xml");
            Files.writeString(xmlPath, xmlBad);
            Path prefix = work.resolve("bad-dist-out-" + i);
            boolean rejected = false;
            try {
                Main.main(new String[]{baseBpmn.toString(), prefix.toString(), root.toString(), "60", xmlPath.toString(), "s1"});
            } catch (IllegalArgumentException expected) {
                check(expected.getMessage().contains(invalidDists.get(i)[1]), "Wrong dist rejection: " + expected.getMessage());
                rejected = true;
            }
            check(rejected && !Files.exists(Path.of(prefix + ".cfg")) && !Files.exists(Path.of(prefix + ".jaamsim.xmi")), "Invalid distribution must fail before export");
        }
    }
    static void bpsimRouting(Path root) throws Exception {
        Path fixture = root.resolve("tests/fixtures/manufacturing.xmi");
        Path scenario = root.resolve("tests/fixtures/manufacturing.bpsim.xml");
        Path work = Files.createTempDirectory(root.resolve(".build"), "routing-");
        String probabilities = Files.readString(scenario);
        String xmi = Files.readString(fixture);
        for (boolean reverse : new boolean[]{false,true}) {
            Path input = work.resolve(reverse ? "reversed.xmi" : "normal.xmi");
            Files.writeString(input, reverse ? xmi.replace("outgoing=\"passed failed\"", "outgoing=\"failed passed\"") : xmi);
            Path prefix = work.resolve(reverse ? "reversed" : "normal");
            Main.main(new String[]{input.toString(),prefix.toString(),root.toString(),"60",scenario.toString(),"manufacturing"});
            String cfg = Files.readString(Path.of(prefix+".cfg"));
            check(cfg.contains("Source FirstArrivalTime { 600.0 s }"), "First BPSim release uses the interval");
            check(cfg.contains("Source MaxNumber { 100 }") && cfg.contains("Simulation RunDuration { 72000.0 s }"), "Arrival count and horizon survive BPSim export");
            check(cfg.contains("InspectBranch Choice { Probability_Gate }"), "Branch choice must bind to the distribution");
            check(cfg.contains("Probability_Gate UnitType { DimensionlessUnit }"), "Probability must ignore scenario time units");
            check(cfg.contains("Probability_Gate ValueList { 1 2 }"), "Distribution indices");
            check(cfg.contains(reverse ? "Probability_Gate ProbabilityList { 0.2 0.8 }" : "Probability_Gate ProbabilityList { 0.8 0.2 }"), "Probability must follow the flow, not XML entry order");
            check(cfg.contains(reverse ? "InspectBranch NextComponentList { Conveyor_failed  Conveyor_passed }"
                : "InspectBranch NextComponentList { Conveyor_passed  Conveyor_failed }"), "Ordered branch destinations");
            check(cfg.contains("Conveyor_retry NextComponent { Queue_Inspect }"), "Retry returns to inspection");
            Path saved = Path.of(prefix+".jaamsim.xmi"), exported = work.resolve("roundtrip.cfg");
            var rs = Main.resourceSet(root);
            new M2T().exportToConfig(rs.getResource(Main.uri(saved),true), Main.uri(exported));
            check(Files.readString(exported).equals(cfg), "Reloaded distribution must export identically");
        }
        String missing = probabilities.replaceFirst("(?s)<ElementParameters elementRef=\"failed\">.*?</ElementParameters>", "");
        String duplicate = probabilities.replace("</Scenario>", "<ElementParameters elementRef='passed'><ControlParameters><Probability><FloatingParameter value='0.8'/></Probability></ControlParameters></ElementParameters></Scenario>");
        List<String[]> invalid = List.of(
            new String[]{missing, "required on every outgoing flow"},
            new String[]{probabilities.replace("0.20", "0.15"), "sum to 1"},
            new String[]{probabilities.replace("0.20", "1.1"), "between 0 and 1"},
            new String[]{probabilities.replace("0.20", "-0.2"), "finite and nonnegative"},
            new String[]{probabilities.replace("value=\"0.20\"", "value=\"0.20\" timeUnit=\"s\""), "dimensionless"},
            new String[]{probabilities.replace("<FloatingParameter value=\"0.20\"", "<DurationParameter value=\"PT0.2S\""), "dimensionless"},
            new String[]{probabilities.replace("elementRef=\"failed\"", "elementRef=\"retry\""), "outgoing SequenceFlow of an exclusive split"},
            new String[]{duplicate, "Duplicate BPSim Probability"}
        );
        for (int i=0;i<invalid.size();i++) {
            Path input=work.resolve("invalid-"+i+".xml");
            Path prefix=work.resolve("invalid-"+i);
            Files.writeString(input,invalid.get(i)[0]);
            boolean rejected=false;
            try {
                Main.main(new String[]{fixture.toString(),prefix.toString(),root.toString(),"60",input.toString(),"manufacturing"});
            } catch (IllegalArgumentException e) {
                check(e.getMessage().contains(invalid.get(i)[1]), "Wrong rejection: "+e.getMessage());
                rejected=true;
            }
            check(rejected && !Files.exists(Path.of(prefix+".cfg")) && !Files.exists(Path.of(prefix+".jaamsim.xmi")), "Invalid probability configuration must fail before export");
        }
    }

    public static void main(String[] args) throws Exception {
        root = Path.of(args[0]);
        try (InputStream in = Files.newInputStream(root.resolve("com.yourorg.atl/Rules/Rules.atl"))) {
            CompileTimeError[] problems = new AtlToEmftvmCompiler().compile(in,
                root.resolve("com.yourorg.atl/Rules/Rules.emftvm").toString());
            for (CompileTimeError p : problems) {
                System.out.println(p.getSeverity() + " " + p.getLocation() + ": " + p.getDescription());
                check(!"error".equalsIgnoreCase(p.getSeverity()), "ATL compilation failed");
            }
        }
        Fixture defaults=linear("legacy-defaults","Task");
        EObject defaultStart=objects(defaults.r,"StartEvent").get(0);
        BpmnPreflight.validateAndNormalize(defaults.r);
        check(BpmnPreflight.get(defaultStart,"InterArrivalTime").equals(1.0) && BpmnPreflight.get(defaultStart,"EntitiesPerArrival").equals(1),"Legacy defaults normalized before ATL");
        BpmnPreflight.validateAndNormalize(defaults.r);
        check(BpmnPreflight.get(defaultStart,"InterArrivalTime").equals(1.0),"Normalization is idempotent for none starts");
        Fixture explicitZero=linear("legacy-zero","Task");
        EObject zeroStart=objects(explicitZero.r,"StartEvent").get(0);
        set(zeroStart,"InterArrivalTime",0.0); set(zeroStart,"EntitiesPerArrival",0);
        BpmnPreflight.validateAndNormalize(explicitZero.r);
        check(BpmnPreflight.get(zeroStart,"InterArrivalTime").equals(1.0) && BpmnPreflight.get(zeroStart,"EntitiesPerArrival").equals(1),"Documented zero/unset legacy policy");
        Fixture badStart=linear("bad-start","Task");
        EObject bad=objects(badStart.r,"StartEvent").get(0); set(bad,"EntitiesPerArrival",-1);
        rejects(badStart,"EntitiesPerArrival must be finite and nonnegative");
        check(BpmnPreflight.get(bad,"InterArrivalTime").equals(0.0),"Failed preflight does not apply staged defaults");
        Fixture chain=new Fixture("topology-consecutive");
        EObject cStart=chain.node("StartEvent","Start"), work1=chain.node("Task","Work1"), work2=chain.node("Task","Work2"), cEnd=chain.node("EndEvent","End");
        set(cStart,"FirstArrivalTime",10.0);set(cStart,"InterArrivalTime",10.0);set(work1,"Time",2.0);set(work2,"Time",3.0);
        chain.flow(cStart,work1,"First");chain.flow(work1,work2,"Between");chain.flow(work2,cEnd,"Last");
        String chainCfg=chain.run("topology-consecutive"); cfgReferences(chainCfg);
        check(chainCfg.contains("Work1 NextComponent { Conveyor_Between }") && chainCfg.contains("Conveyor_Between NextComponent { Queue_Work2 }") && chainCfg.contains("Work2 WaitQueue { Queue_Work2 }"),"Consecutive tasks route through the second queue");
        Fixture processes=new Fixture("topology-processes");
        for(String suffix:List.of("A","B")) {
            if(suffix.equals("B")){processes.process=create(processes.p,"Process");list(processes.r.getContents().get(0),"rootElements").add(processes.process);}
            EObject s=processes.node("StartEvent","Start"+suffix), w=processes.node("Task","Work"+suffix), e=processes.node("EndEvent","End"+suffix);
            set(w,"Time",suffix.equals("A")?1.0:2.0);
            processes.flow(s,w,"In"+suffix);processes.flow(w,e,"Out"+suffix);
        }
        String processCfg=processes.run("topology-processes"); cfgReferences(processCfg);
        Resource processOut=Main.resourceSet(root).getResource(Main.uri(root.resolve(".build/topology-processes.jaamsim.xmi")),true);
        check(objects(processOut,"SimulationModel").size()==1 && objects(processOut,"Server").size()==2 && objects(processOut,"EntityGenerator").size()==2,"Multiple processes are contained in one simulation");
        check(processCfg.contains("Conveyor_OutA NextComponent { EndA }") && processCfg.contains("Conveyor_OutB NextComponent { EndB }"),"Independent process destinations preserved");
        Path fourth=root.resolve("com.yourorg.main/sample_in/fourth-bpsim-test.xmi");
        Path fourthScenario=root.resolve("com.yourorg.main/sample_in/fourth-bpsim-test.bpsim.xml");
        Resource mergeInput=Main.resourceSet(root).getResource(Main.uri(fourth),true);
        EObject mergeGateway=objects(mergeInput,"ExclusiveGateway").get(0);
        check(list(mergeGateway,"incoming").size()==2,"Merge fixture has two inputs");
        set(mergeGateway,"Choice","999");
        com.yourorg.main.BpsimInput.apply(mergeInput,fourthScenario,root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"),"merge");
        check(BpmnPreflight.get(mergeGateway,"Choice").equals("1"),"BPSim merge overrides stale legacy Choice");
        Main.main(new String[]{fourth.toString(),".build/fourth-bpsim-test",root.toString(),"60",fourthScenario.toString(),"merge"});
        String fourthCfg=Files.readString(root.resolve(".build/fourth-bpsim-test.cfg"));cfgReferences(fourthCfg);
        check(fourthCfg.contains("Merge Choice { '1' }") && fourthCfg.contains("Conveyor_ToWork NextComponent { Queue_Work }"),"BPSim merge routes to task queue");
        Resource conditionalMerge=Main.resourceSet(root).getResource(Main.uri(fourth),true);
        EObject conditionalGateway=objects(conditionalMerge,"ExclusiveGateway").get(0);
        set(list(conditionalGateway,"outgoing").get(0),"conditionExpression",create(conditionalGateway.eClass().getEPackage(),"FormalExpression"));
        try {com.yourorg.main.BpsimInput.apply(conditionalMerge,fourthScenario,root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"),"merge");throw new AssertionError("Accepted conditional BPSim merge");}
        catch(IllegalArgumentException expected){check(expected.getMessage().contains("must not have a condition"),expected.getMessage());}
        check(BpmnPreflight.get(objects(conditionalMerge,"StartEvent").get(0),"InterArrivalTime").equals(0.0),"Rejected BPSim merge does not apply staged arrivals");
        for (int i = 1; i <= 2; i++) {
            Main.main(new String[]{"com.yourorg.main/sample_in/Ex" + i + "_BPMN.xmi", ".build/ex" + i, root.toString(), "60"});
            String cfg = Files.readString(root.resolve(".build/ex" + i + ".cfg"));
            cfgReferences(cfg);
            check(cfg.contains("TravelTime { 0.0 s }"), "Conveyors must have no fabricated delay");
            Resource out = Main.resourceSet(root).getResource(Main.uri(root.resolve(".build/ex" + i + ".jaamsim.xmi")), true);
            check(out.getContents().size() == 1, "All target objects must be contained by one root");
            for (EObject server : objects(out, "Server")) {
                EObject q = (EObject) BpmnPreflight.get(server, "waitQueue");
                check(objects(out, "EntityConveyor").stream().anyMatch(c -> BpmnPreflight.get(c, "nextComponent") == q), "Task inputs must reach the queue");
            }
            M2T exporter = new M2T();
            Path repeat = root.resolve(".build/repeat.cfg");
            exporter.exportToConfig(out, Main.uri(repeat));
            check(cfg.equals(Files.readString(repeat)), "Reloading dynamic XMI must preserve CFG");
            exporter.exportToConfig(out, Main.uri(repeat));
            check(cfg.equals(Files.readString(repeat)), "Exporter state must reset between runs");
            EObject conveyor = objects(out, "EntityConveyor").get(0);
            set(conveyor, "nextComponent", create(conveyor.eClass().getEPackage(), "Queue"));
            try { exporter.exportToConfig(out, Main.uri(repeat)); throw new AssertionError("Accepted undeclared reference"); }
            catch (IllegalArgumentException expected) { check(cfg.equals(Files.readString(repeat)), "Invalid export must preserve the existing CFG"); }
        }
        for (String type : List.of("Task", "UserTask", "ServiceTask", "ManualTask", "ScriptTask", "BusinessRuleTask")) {
            Fixture f = linear("subtype-" + type, type);
            EObject start = objects(f.r, "StartEvent").get(0);
            set(start, "InterArrivalTime", 2.0); set(start, "EntitiesPerArrival", 2); set(start, "FirstArrivalTime", 4.0);
            EObject task = objects(f.r, "Task").get(0);
            set(task, "name", "Simulation"); // Reserved UI name must get a suffix.
            String cfg = f.run("subtype-" + type);
            check(cfg.contains("Define Server { Simulation_2 }"), "Inherited names/reserved names");
            check(cfg.contains("Start Position { 0.0 0.0 0.0 m }") && cfg.contains("Queue_Work Position { 6.0 0.0 0.0 m }")
                && cfg.contains("Simulation_2 Position { 9.0 0.0 0.0 m }") && cfg.contains("End Position { 15.0 0.0 0.0 m }"), "Layout follows execution including queue/server link");
            check(cfg.contains("Conveyor_toWork Points { { 0.0 0.0 0.0 m } { 3.0 0.0 0.0 m } { 6.0 0.0 0.0 m } }")
                && cfg.contains("Conveyor_toEnd Points { { 9.0 0.0 0.0 m } { 12.0 0.0 0.0 m } { 15.0 0.0 0.0 m } }"), "Conveyors join actual source and destination positions");
            check(cfg.contains("Simulation ShowEntityFlow { TRUE }"), "Show logical flow connections");
            check(cfg.contains("ServiceTime { 0.0 s }"), "Zero service time must be emitted");
            check(cfg.contains("InterArrivalTime { 2.0 s }") && cfg.contains("EntitiesPerArrival { 2 }") && cfg.contains("FirstArrivalTime { 4.0 s }"), "Explicit arrival inputs");
            cfgReferences(cfg);
        }
        Fixture collision = linear("collision", "Task");
        set(objects(collision.r, "StartEvent").get(0), "name", "Same name");
        set(objects(collision.r, "EndEvent").get(0), "name", "Same-name");
        String collisionCfg = collision.run("collision");
        check(collisionCfg.contains("Same_name_2"), "Normalized names must be globally unique");
        cfgReferences(collisionCfg);
        Fixture conditional = xor("conditional");
        String conditionalCfg = conditional.run("conditional");
        check(conditionalCfg.contains("Choice { '(this.NumberProcessed <= 2) ? 2 : (1)' }"), "Default branch/index order");
        cfgReferences(conditionalCfg);
        Fixture merge = linear("merge", "Task");
        EObject oldFlow = objects(merge.r, "SequenceFlow").get(1);
        EObject end = objects(merge.r, "EndEvent").get(0);
        EObject gw = merge.node("ExclusiveGateway", "Merge");
        list(end, "incoming").remove(oldFlow); set(oldFlow, "targetRef", gw); list(gw, "incoming").add(oldFlow);
        merge.flow(gw, end, "merged");
        check(merge.run("merge").contains("Choice { '1' }"), "XOR merge needs no Choice input");
        set(objects(merge.r,"SequenceFlow").stream().filter(e->"merged".equals(BpmnPreflight.get(e,"id"))).findFirst().orElseThrow(),"conditionExpression",merge.expression("false"));
        rejects(merge,"Single-output XOR must not have a condition");
        Fixture timer = linear("timer", "Task");
        EObject start = objects(timer.r, "StartEvent").get(0);
        EObject timerDef = create(timer.p, "TimerEventDefinition");
        set(timerDef, "timeCycle", timer.expression("R/PT5S")); list(start, "eventDefinitions").add(timerDef);
        String timerCfg = timer.run("timer");
        check(timerCfg.contains("FirstArrivalTime { 5.0 s }") && timerCfg.contains("InterArrivalTime { 5.0 s }"), "Timer cycle conversion");
        Fixture inclusive = linear("inclusive", "Task"); inclusive.node("InclusiveGateway", "Unsupported");
        rejects(inclusive, "Unsupported flow element");
        Fixture negative = linear("negative", "Task"); set(objects(negative.r, "Task").get(0), "Time", -1.0);
        rejects(negative, "Time must be finite and nonnegative");
        Fixture missing = xor("missing-choice"); set(objects(missing.r, "ExclusiveGateway").get(0), "default", null);
        rejects(missing, "needs a default");
        Fixture language = xor("language"); set(objects(language.r, "FormalExpression").get(0), "language", "XPath");
        rejects(language, "language must be JaamSim");
        Fixture disconnected = linear("disconnected", "Task");
        EObject sf = objects(disconnected.r, "SequenceFlow").get(0); set(sf, "targetRef", null);
        rejects(disconnected, "Missing/unresolved source or target");
        Fixture script = linear("script", "ScriptTask"); set(objects(script.r, "ScriptTask").get(0), "script", "doSomething()");
        rejects(script, "Script execution is unsupported");
        Fixture duration = linear("duration", "Task");
        EObject durationStart = objects(duration.r, "StartEvent").get(0); set(durationStart, "MaxNumber", 0);
        EObject durationTimer = create(duration.p, "TimerEventDefinition");
        set(durationTimer, "timeDuration", duration.expression("PT2S")); list(durationStart, "eventDefinitions").add(durationTimer);
        String durationCfg = duration.run("duration");
        check(durationCfg.contains("FirstArrivalTime { 2.0 s }") && durationCfg.contains("MaxNumber { 1 }"), "Duration-only timer should fire once");
        Fixture bpsim = linear("bpsim", "Task");
        bpsim.r.save(Collections.emptyMap());
        Path scenarioFile=root.resolve(".build/scenario.xml");
        String xml="<BPSimData xmlns='http://www.bpsim.org/schemas/2.0'><Scenario id='baseline'><ElementParameters elementRef='Start'><ControlParameters><InterTriggerTimer><FloatingParameter value='0.1'/></InterTriggerTimer><TriggerCount><NumericParameter value='3'/></TriggerCount></ControlParameters></ElementParameters><ElementParameters elementRef='Work'><TimeParameters><ProcessingTime><FloatingParameter value='2' timeUnit='s'/></ProcessingTime></TimeParameters></ElementParameters></Scenario></BPSimData>";
        Files.writeString(scenarioFile,xml);
        Main.main(new String[]{bpsim.r.getURI().toFileString(),".build/bpsim-output",root.toString(),"60",scenarioFile.toString(),"baseline"});
        String bpsimCfg=Files.readString(root.resolve(".build/bpsim-output.cfg"));
        check(bpsimCfg.contains("InterArrivalTime { 6.0 s }"),"BPSim default unit is minutes");
        check(bpsimCfg.contains("ServiceTime { 2.0 s }"),"BPSim local unit override");
        check(bpsimCfg.contains("MaxNumber { 3 }"),"BPSim trigger count");
        String settingsXml=xml.replace("<Scenario id='baseline'>", "<Scenario id='baseline'><ScenarioParameters><Duration><FloatingParameter value='0.5'/></Duration><Warmup><DurationParameter value='PT9S'/></Warmup></ScenarioParameters>");
        Files.writeString(scenarioFile,settingsXml);
        Main.main(new String[]{bpsim.r.getURI().toFileString(),".build/scenario-settings",root.toString(),"60",scenarioFile.toString(),"baseline"});
        String settingsCfg=Files.readString(root.resolve(".build/scenario-settings.cfg"));
        check(settingsCfg.contains("RunDuration { 21.0 s }") && settingsCfg.contains("InitializationDuration { 9.0 s }"),"Scenario duration overrides CLI, includes warmup, and honors default minutes");
        var settings=com.yourorg.main.BpsimInput.apply(bpsim.r,scenarioFile,root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"),"baseline");
        check(settings.runSeconds(60)==21 && settings.warmupSeconds()==9,"Structured scenario settings");
        Files.writeString(scenarioFile,settingsXml.replace("<Duration><FloatingParameter value='0.5'/></Duration>",""));
        settings=com.yourorg.main.BpsimInput.apply(bpsim.r,scenarioFile,root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"),"baseline");
        check(settings.durationSeconds()==null && settings.runSeconds(60)==51,"Missing scenario Duration uses CLI total including warmup");
        try { settings.runSeconds(9); throw new AssertionError("Accepted warmup equal to fallback total"); }
        catch(IllegalArgumentException expected){check(expected.getMessage().contains("greater than Warmup"),expected.getMessage());}
        Files.writeString(scenarioFile,settingsXml.replace("PT9S","PT0S"));
        settings=com.yourorg.main.BpsimInput.apply(bpsim.r,scenarioFile,root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"),"baseline");
        check(settings.runSeconds(60)==30 && settings.warmupSeconds()==0,"Explicit zero warmup");
        for(String invalid : List.of(settingsXml.replace("value='0.5'","value='0'"),settingsXml.replace("PT9S","PT30S"),settingsXml.replace("PT9S","PT31S"),settingsXml.replace("PT9S","-PT1S"))) {
            Files.writeString(scenarioFile,invalid);
            try { Main.main(new String[]{bpsim.r.getURI().toFileString(),".build/scenario-settings",root.toString(),"60",scenarioFile.toString(),"baseline"}); throw new AssertionError("Accepted invalid Duration/Warmup"); }
            catch(IllegalArgumentException expected){check(settingsCfg.equals(Files.readString(root.resolve(".build/scenario-settings.cfg"))),"Invalid settings preserve prior CFG");}
        }
        String replicated=xml.replace("<Scenario id='baseline'>","<Scenario id='baseline'><ScenarioParameters seed='41' replication='3'/>");
        Files.writeString(scenarioFile,replicated);
        String[] replicationArgs={bpsim.r.getURI().toFileString(),".build/replication-check",root.toString(),"60",scenarioFile.toString(),"baseline"};
        Main.main(replicationArgs);
        List<String> saved=new ArrayList<>();
        for(int i=0;i<3;i++) {
            String suffix=i==0?"":String.format(java.util.Locale.ROOT,"-replication-%03d",i+1);
            String cfg=Files.readString(root.resolve(".build/replication-check"+suffix+".cfg"));
            check(cfg.contains("GlobalSubstreamSeed { "+(41+i)+" }"),"Distinct replication seeds");
            Resource runModel=Main.resourceSet(root).getResource(Main.uri(root.resolve(".build/replication-check"+suffix+".jaamsim.xmi")),true);
            check(((Number)BpmnPreflight.get(objects(runModel,"Simulation").get(0),"globalSubstreamSeed")).intValue()==41+i,"XMI seed matches CFG");
            saved.add(cfg);
        }
        check(Files.readAllLines(root.resolve(".build/replication-check.runs.txt")).size()==4,"Exactly three manifest entries");
        Main.main(replicationArgs);
        for(int i=0;i<3;i++)check(saved.get(i).equals(Files.readString(root.resolve(".build/replication-check"+(i==0?"":String.format(java.util.Locale.ROOT,"-replication-%03d",i+1))+".cfg"))),"Repeat export is deterministic");
        for(String attributes:List.of("seed='-1'","seed='2147483648'","seed='9223372036854775807'","seed='2147483647' replication='2'","replication='0'","replication='-1'","replication='1001'")) {
            Files.writeString(scenarioFile,xml.replace("<Scenario id='baseline'>","<Scenario id='baseline'><ScenarioParameters "+attributes+"/>"));
            try { Main.main(replicationArgs); throw new AssertionError("Accepted invalid seed/replication: "+attributes); }
            catch(IllegalArgumentException expected){check(saved.get(0).equals(Files.readString(root.resolve(".build/replication-check.cfg"))),"Invalid seed/count preserves existing CFG");}
        }
        for(String attributes:List.of("seed='0'","seed='2147483647'","")) {
            Files.writeString(scenarioFile,xml.replace("<Scenario id='baseline'>","<Scenario id='baseline'><ScenarioParameters "+attributes+"/>"));
            var parsed=com.yourorg.main.BpsimInput.apply(bpsim.r,scenarioFile,root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"),"baseline");
            check(parsed.seed()==(attributes.isEmpty()?1:attributes.contains("2147483647")?Integer.MAX_VALUE:0) && parsed.replications()==1,"Seed boundaries and default replication");
        }
        Main.main(replicationArgs);
        check(Files.readAllLines(root.resolve(".build/replication-check.runs.txt")).size()==2,"Reducing replications replaces run list; stale outputs excluded");
        check(Files.exists(root.resolve(".build/replication-check-replication-003.cfg")),"Do not delete old potentially edited outputs");
        Files.writeString(scenarioFile,xml.replace("value='3'","value='0'"));
        try { com.yourorg.main.BpsimInput.apply(bpsim.r,scenarioFile,root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"),"baseline"); throw new AssertionError("Zero count treated as unlimited"); }
        catch(IllegalArgumentException expected) { check(expected.getMessage().contains("zero is not unlimited"),expected.getMessage()); }
        Files.writeString(scenarioFile,xml.replace("value='0.1'","value='0'"));
        try {com.yourorg.main.BpsimInput.apply(bpsim.r,scenarioFile,root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"),"baseline");throw new AssertionError("Zero BPSim interval defaulted to one");}
        catch(IllegalArgumentException expected){check(expected.getMessage().contains("Instantaneous BPSim arrivals"),expected.getMessage());}
        Fixture split=xor("bpsim-split");
        Files.writeString(scenarioFile,xml.replace("<ElementParameters elementRef='Work'><TimeParameters><ProcessingTime><FloatingParameter value='2' timeUnit='s'/></ProcessingTime></TimeParameters></ElementParameters>",""));
        try {com.yourorg.main.BpsimInput.apply(split.r,scenarioFile,root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"),"baseline");throw new AssertionError("Accepted BPSim split");}
        catch(IllegalArgumentException expected){check(expected.getMessage().contains("BPSim Probability is required on every outgoing flow"),expected.getMessage());}
        check(BpmnPreflight.get(objects(split.r,"StartEvent").get(0),"InterArrivalTime").equals(0.0),"Rejected split preserves source arrivals");
        bpsimRouting(root);
        slice1DistributionsAndEvents(root);
        slice2ResourcesCapacityAndDowntime(root);
        slice3ParallelSignalsAndSubModels(root);
        slice4DataBatchingObservabilityAndArtifacts(root);
        slice5PoolsLanesAndMessageFlows(root);
        System.out.println("PASS: " + checks + " assertions; Xtend/Java/EMFTVM compilation, examples, topology, subtypes, XOR, timers, distributions, events, resources, downtime, parallel, signals, submodels, data, batching, observability, artifacts, pools, lanes, names and rejection checks");
    }

    static void slice2ResourcesCapacityAndDowntime(Path root) throws Exception {
        Path work = Files.createTempDirectory(root.resolve(".build"), "slice2-");
        // 1. BPMN Resource + ResourceRole/Performer -> Resource, Queue, Seize, EntityDelay, Release
        Fixture rFix = new Fixture("slice2-seize");
        EObject defs = rFix.r.getContents().get(0);
        EObject tech = create(rFix.p, "Resource");
        set(tech, "id", "Tech"); set(tech, "name", "Tech"); set(tech, "Capacity", 3);
        EObject tool = create(rFix.p, "Resource");
        set(tool, "id", "Tool"); set(tool, "name", "Tool"); set(tool, "Capacity", 2);
        list(defs, "rootElements").add(tech);
        list(defs, "rootElements").add(tool);
        EObject s = rFix.node("StartEvent", "Start");
        EObject t = rFix.node("UserTask", "Assemble");
        set(t, "Time", 5.0);
        EObject rr1 = create(rFix.p, "Performer");
        set(rr1, "id", "rr1"); set(rr1, "name", "rr1"); set(rr1, "resourceRef", tech); set(rr1, "Quantity", 2);
        EObject rr2 = create(rFix.p, "ResourceRole");
        set(rr2, "id", "rr2"); set(rr2, "name", "rr2"); set(rr2, "resourceRef", tool); set(rr2, "Quantity", 1);
        list(t, "resources").add(rr1);
        list(t, "resources").add(rr2);
        EObject e = rFix.node("EndEvent", "End");
        rFix.flow(s, t, "f1"); rFix.flow(t, e, "f2");
        String seizeCfg = rFix.run("slice2-seize");
        cfgReferences(seizeCfg);
        check(seizeCfg.contains("Define Resource { Tech  Tool }"), "Resources declared");
        check(seizeCfg.contains("Tech Capacity { 3 }") && seizeCfg.contains("Tool Capacity { 2 }"), "Resource capacities exported");
        check(seizeCfg.contains("Define Seize { Seize_Assemble }") && seizeCfg.contains("Define Release { Release_Assemble }"), "Seize/Release emitted");
        check(seizeCfg.contains("Seize_Assemble WaitQueue { Queue_Assemble }") && seizeCfg.contains("Seize_Assemble ResourceList { Tech  Tool }")
            && seizeCfg.contains("Seize_Assemble NumberOfUnits { 2 1 }") && seizeCfg.contains("Seize_Assemble NextComponent { Assemble_2 }"), "Seize wiring");
        check(seizeCfg.contains("Assemble_2 Duration { 5.0 s }") && seizeCfg.contains("Assemble_2 NextComponent { Release_Assemble }"), "EntityDelay inside Seize/Release");
        check(seizeCfg.contains("Release_Assemble ResourceList { Tech  Tool }") && seizeCfg.contains("Release_Assemble NumberOfUnits { 2 1 }")
            && seizeCfg.contains("Release_Assemble NextComponent { Conveyor_f2 }"), "Release wiring");
        // Round-trip XMI -> CFG check
        Path rtSeize = work.resolve("rt-seize.cfg");
        new M2T().exportToConfig(Main.resourceSet(root).getResource(Main.uri(root.resolve(".build/slice2-seize.jaamsim.xmi")), true), Main.uri(rtSeize));
        check(Files.readString(rtSeize).equals(seizeCfg), "Seize/Release round-trip CFG equality");

        // 2. Parallel MultiInstanceLoopCharacteristics + Resource -> EntityProcessor
        Fixture mi = new Fixture("slice2-processor");
        EObject miDefs = mi.r.getContents().get(0);
        EObject bay = create(mi.p, "Resource");
        set(bay, "id", "Bay"); set(bay, "name", "Bay"); set(bay, "Capacity", 4);
        list(miDefs, "rootElements").add(bay);
        EObject miStart = mi.node("StartEvent", "Start");
        EObject miTask = mi.node("Task", "BatchWork");
        set(miTask, "Time", 12.0);
        EObject lc = create(mi.p, "MultiInstanceLoopCharacteristics");
        set(lc, "isSequential", false);
        set(lc, "loopCardinality", mi.expression("3"));
        set(miTask, "loopCharacteristics", lc);
        EObject miRole = create(mi.p, "ResourceRole");
        set(miRole, "id", "miRole"); set(miRole, "name", "miRole"); set(miRole, "resourceRef", bay); set(miRole, "Quantity", 1);
        list(miTask, "resources").add(miRole);
        EObject miEnd = mi.node("EndEvent", "End");
        mi.flow(miStart, miTask, "f1"); mi.flow(miTask, miEnd, "f2");
        String procCfg = mi.run("slice2-processor");
        cfgReferences(procCfg);
        check(procCfg.contains("Define EntityProcessor { BatchWork }"), "MultiInstance Task maps to EntityProcessor");
        check(procCfg.contains("BatchWork WaitQueue { Queue_BatchWork }") && procCfg.contains("BatchWork Capacity { 3 }")
            && procCfg.contains("BatchWork ServiceTime { 12.0 s }") && procCfg.contains("BatchWork ResourceList { Bay }")
            && procCfg.contains("BatchWork NumberOfUnits { 1 }"), "EntityProcessor settings");

        // 3. BPSim ResourceParameters (Quantity, Selection, Availability -> ResourcePool + ResourceUnit + DowntimeEntity)
        Fixture bpRes = new Fixture("slice2-bpsim-res");
        EObject bpDefs = bpRes.r.getContents().get(0);
        EObject op = create(bpRes.p, "Resource");
        set(op, "id", "Operator"); set(op, "name", "Operator");
        list(bpDefs, "rootElements").add(op);
        EObject bpS = bpRes.node("StartEvent", "Start");
        EObject bpT = bpRes.node("Task", "Inspect");
        EObject bpE = bpRes.node("EndEvent", "End");
        bpRes.flow(bpS, bpT, "f1"); bpRes.flow(bpT, bpE, "f2");
        Path bpPath = work.resolve("bpsim-res.bpmn.xmi");
        bpRes.r.setURI(Main.uri(bpPath));
        bpRes.r.save(Collections.emptyMap());
        String bpXml = "<BPSimData xmlns='http://www.bpsim.org/schemas/2.0'><Scenario id='s1'>"
            + "<ScenarioParameters baseTimeUnit='s'><Duration><FloatingParameter value='3600'/></Duration></ScenarioParameters>"
            + "<ElementParameters elementRef='Start'><ControlParameters><InterTriggerTimer><FloatingParameter value='10'/></InterTriggerTimer><TriggerCount><NumericParameter value='10'/></TriggerCount></ControlParameters></ElementParameters>"
            + "<ElementParameters elementRef='Operator'><ResourceParameters><Availability><FloatingParameter value='0.9'/></Availability><Quantity><NumericParameter value='2'/></Quantity></ResourceParameters></ElementParameters>"
            + "<ElementParameters elementRef='Inspect'><TimeParameters><ProcessingTime><FloatingParameter value='5'/></ProcessingTime></TimeParameters><ResourceParameters><Selection><ExpressionParameter value=\"bpsim:getResource('Operator', 1)\"/></Selection><Availability><FloatingParameter value='0.95'/></Availability></ResourceParameters></ElementParameters>"
            + "</Scenario></BPSimData>";
        Path bpXmlPath = work.resolve("bpsim-res.bpsim.xml");
        Files.writeString(bpXmlPath, bpXml);
        Path bpPrefix = work.resolve("bpsim-res-out");
        Main.main(new String[]{bpPath.toString(), bpPrefix.toString(), root.toString(), "60", bpXmlPath.toString(), "s1"});
        String bpCfg = Files.readString(Path.of(bpPrefix + ".cfg"));
        cfgReferences(bpCfg);
        check(bpCfg.contains("Define ResourcePool { Operator }"), "Resource with Availability < 1 maps to ResourcePool");
        check(bpCfg.contains("Define ResourceUnit { Operator_Unit  Operator_Unit_2 }"), "Capacity=2 creates 2 ResourceUnits");
        check(bpCfg.contains("Define DowntimeEntity { Downtime_Operator  Downtime_Inspect }"), "Availability < 1 emits DowntimeEntity");
        check(bpCfg.contains("Operator_Unit ResourcePool { Operator }") && bpCfg.contains("Operator_Unit ForcedMaintenanceList { Downtime_Operator }"), "ResourceUnit pool and maintenance");
        check(bpCfg.contains("Define EntityProcessor { Inspect }") && bpCfg.contains("Inspect ResourceList { Operator }")
            && bpCfg.contains("Inspect ForcedMaintenanceList { Downtime_Inspect }"), "Task with Resource + Downtime uses EntityProcessor");
        check(bpCfg.contains("Downtime_Operator Interval { 3600.0 s }") && bpCfg.contains("Downtime_Inspect Duration { "), "Downtime interval and duration exported");
        Path rtBp = work.resolve("rt-bpsim-res.cfg");
        new M2T().exportToConfig(Main.resourceSet(root).getResource(Main.uri(Path.of(bpPrefix + ".jaamsim.xmi")), true), Main.uri(rtBp));
        check(Files.readString(rtBp).equals(bpCfg), "BPSim Resource/Downtime round-trip CFG equality");

        // 4. Plain Task with immediate DowntimeEntity + stochastic distributions -> Server with ImmediateMaintenanceList
        Fixture dtFix = linear("slice2-server-dt", "Task");
        EObject dtTask = objects(dtFix.r, "Task").get(0);
        set(dtTask, "Time", 3.0);
        EObject dt = create(dtFix.p, "BpsimDowntime");
        set(dt, "name", "Failure"); set(dt, "immediate", true);
        set(dt, "interval", 0.0); set(dt, "duration", 0.0);
        EObject dtIvDist = create(dtFix.p, "BpsimDistribution");
        set(dtIvDist, "name", "MTBF"); set(dtIvDist, "kind", "EXPONENTIAL"); set(dtIvDist, "unit", "TIME");
        EObject dtIvParam = create(dtFix.p, "BpsimDistributionParam");
        set(dtIvParam, "name", "mean"); set(dtIvParam, "value", 100.0); set(dtIvParam, "unit", "TIME");
        list(dtIvDist, "params").add(dtIvParam);
        set(dt, "intervalDistribution", dtIvDist);
        EObject dtDurDist = create(dtFix.p, "BpsimDistribution");
        set(dtDurDist, "name", "MTTR"); set(dtDurDist, "kind", "UNIFORM"); set(dtDurDist, "unit", "TIME");
        EObject pMin = create(dtFix.p, "BpsimDistributionParam");
        set(pMin, "name", "minValue"); set(pMin, "value", 5.0); set(pMin, "unit", "TIME");
        EObject pMax = create(dtFix.p, "BpsimDistributionParam");
        set(pMax, "name", "maxValue"); set(pMax, "value", 15.0); set(pMax, "unit", "TIME");
        list(dtDurDist, "params").add(pMin); list(dtDurDist, "params").add(pMax);
        set(dt, "durationDistribution", dtDurDist);
        set(dtTask, "downtime", dt);
        String dtCfg = dtFix.run("slice2-server-dt");
        cfgReferences(dtCfg);
        check(dtCfg.contains("Define Server { Work }") && dtCfg.contains("Work ImmediateMaintenanceList { Failure }"), "Server immediate maintenance");
        check(dtCfg.contains("Failure Interval { MTBF }") && dtCfg.contains("Failure Duration { MTTR }"), "Stochastic downtime distributions");

        // 5. Rejections: StandardLoopCharacteristics, sequential MultiInstance, Quantity > Capacity, duplicate resourceRef, invalid Availability/Selection/Downtime
        Fixture stdLoop = linear("slice2-stdloop", "Task");
        set(objects(stdLoop.r, "Task").get(0), "loopCharacteristics", create(stdLoop.p, "StandardLoopCharacteristics"));
        rejects(stdLoop, "Only parallel MultiInstanceLoopCharacteristics");

        Fixture seqMi = linear("slice2-seqmi", "Task");
        EObject seqLc = create(seqMi.p, "MultiInstanceLoopCharacteristics");
        set(seqLc, "isSequential", true); set(seqLc, "loopCardinality", seqMi.expression("2"));
        set(objects(seqMi.r, "Task").get(0), "loopCharacteristics", seqLc);
        rejects(seqMi, "Sequential multi-instance tasks are unsupported");

        Fixture overQty = linear("slice2-overqty", "Task");
        EObject oRes = create(overQty.p, "Resource");
        set(oRes, "id", "R1"); set(oRes, "name", "R1"); set(oRes, "Capacity", 1);
        list(overQty.r.getContents().get(0), "rootElements").add(oRes);
        EObject oRole = create(overQty.p, "ResourceRole");
        set(oRole, "id", "or1"); set(oRole, "name", "or1"); set(oRole, "resourceRef", oRes); set(oRole, "Quantity", 2);
        list(objects(overQty.r, "Task").get(0), "resources").add(oRole);
        rejects(overQty, "exceeds Resource Capacity");

        set(oRole, "Quantity", 1);
        EObject oRole2 = create(overQty.p, "ResourceRole");
        set(oRole2, "id", "or2"); set(oRole2, "name", "or2"); set(oRole2, "resourceRef", oRes); set(oRole2, "Quantity", 1);
        list(objects(overQty.r, "Task").get(0), "resources").add(oRole2);
        rejects(overQty, "Duplicate resourceRef");

        Fixture badDt = linear("slice2-baddt", "Task");
        EObject badDtObj = create(badDt.p, "BpsimDowntime");
        set(badDtObj, "name", "BadDt"); set(badDtObj, "interval", 0.0); set(badDtObj, "duration", 5.0);
        set(objects(badDt.r, "Task").get(0), "downtime", badDtObj);
        rejects(badDt, "Downtime interval must be finite and positive");

        for (String[] badBp : List.of(
            new String[]{bpXml.replace("0.9", "1.5"), "Availability must be in (0, 1]"},
            new String[]{bpXml.replace("Operator', 1", "MissingRes', 1"), "Unknown BPMN Resource"}
        )) {
            Path badXml = work.resolve("bad-bp.xml");
            Path badOut = work.resolve("bad-bp-out");
            Files.writeString(badXml, badBp[0]);
            boolean rejected = false;
            try { Main.main(new String[]{bpPath.toString(), badOut.toString(), root.toString(), "60", badXml.toString(), "s1"}); }
            catch (IllegalArgumentException ex) { check(ex.getMessage().contains(badBp[1]), "Wrong Slice 2 rejection: " + ex.getMessage()); rejected = true; }
            check(rejected && !Files.exists(Path.of(badOut + ".cfg")), "Invalid BPSim resource config must fail before export");
        }
    }

    static void slice3ParallelSignalsAndSubModels(Path root) throws Exception {
        Path work = Files.createTempDirectory(root.resolve(".build"), "slice3-");
        // 1. ParallelGateway fork -> 2 branches -> ParallelGateway join
        Fixture par = new Fixture("slice3-parallel");
        EObject pStart = par.node("StartEvent", "Start");
        EObject fork = par.node("ParallelGateway", "Split");
        EObject tA = par.node("Task", "BranchA"); set(tA, "Time", 3.0);
        EObject tB = par.node("Task", "BranchB"); set(tB, "Time", 5.0);
        EObject join = par.node("ParallelGateway", "Join");
        EObject pEnd = par.node("EndEvent", "End");
        par.flow(pStart, fork, "fStart");
        par.flow(fork, tA, "fToA");
        par.flow(fork, tB, "fToB");
        par.flow(tA, join, "fAJoin");
        par.flow(tB, join, "fBJoin");
        par.flow(join, pEnd, "fEnd");
        String parCfg = par.run("slice3-parallel");
        cfgReferences(parCfg);
        check(parCfg.contains("Define Duplicate { Split }") && parCfg.contains("Define Combine { Join }"), "ParallelGateway maps to Duplicate and Combine");
        check(parCfg.contains("Split NextComponent { Conveyor_fToA }") && parCfg.contains("Split TargetComponentList { Conveyor_fToB }"), "Duplicate branch wiring");
        check(parCfg.contains("Conveyor_fAJoin NextComponent { Queue_Join_fAJoin }") && parCfg.contains("Conveyor_fBJoin NextComponent { Queue_Join_fBJoin }"), "Join incoming conveyors target per-branch JoinQueues");
        check(parCfg.contains("Join WaitQueueList { Queue_Join_fAJoin  Queue_Join_fBJoin }") && parCfg.contains("Join RetainAll { FALSE }")
            && parCfg.contains("Join ServiceTime { 0.0 s }") && parCfg.contains("Join NextComponent { Conveyor_fEnd }"), "Combine WaitQueueList and wiring");
        Path rtPar = work.resolve("rt-par.cfg");
        new M2T().exportToConfig(Main.resourceSet(root).getResource(Main.uri(root.resolve(".build/slice3-parallel.jaamsim.xmi")), true), Main.uri(rtPar));
        check(Files.readString(rtPar).equals(parCfg), "ParallelGateway round-trip CFG equality");

        // 2. Signal Throw/Catch + Conditional Catch -> SignalThreshold, EntitySignal, ExpressionThreshold, EntityGate
        Fixture sigFix = new Fixture("slice3-signals");
        EObject sigDefs = sigFix.r.getContents().get(0);
        EObject sig = create(sigFix.p, "Signal");
        set(sig, "id", "GoSignal"); set(sig, "name", "GoSignal");
        list(sigDefs, "rootElements").add(sig);
        EObject sStart = sigFix.node("StartEvent", "Start");
        EObject sThrow = sigFix.node("IntermediateThrowEvent", "EmitGo");
        EObject throwDef = create(sigFix.p, "SignalEventDefinition");
        set(throwDef, "signalRef", sig);
        list(sThrow, "eventDefinitions").add(throwDef);
        EObject sCatch = sigFix.node("IntermediateCatchEvent", "WaitGo");
        EObject catchDef = create(sigFix.p, "SignalEventDefinition");
        set(catchDef, "signalRef", sig);
        list(sCatch, "eventDefinitions").add(catchDef);
        EObject cCatch = sigFix.node("IntermediateCatchEvent", "WaitCond");
        EObject condDef = create(sigFix.p, "ConditionalEventDefinition");
        set(condDef, "condition", sigFix.expression("[Queue_WaitCond].QueueLength >= 1"));
        list(cCatch, "eventDefinitions").add(condDef);
        EObject sEnd = sigFix.node("EndEvent", "End");
        sigFix.flow(sStart, sThrow, "sf1");
        sigFix.flow(sThrow, sCatch, "sf2");
        sigFix.flow(sCatch, cCatch, "sf3");
        sigFix.flow(cCatch, sEnd, "sf4");
        String sigCfg = sigFix.run("slice3-signals");
        cfgReferences(sigCfg);
        check(sigCfg.contains("Define SignalThreshold { GoSignal }") && sigCfg.contains("GoSignal InitialState { FALSE }"), "Signal maps to SignalThreshold");
        check(sigCfg.contains("Define EntitySignal { EmitGo }") && sigCfg.contains("EmitGo TargetSignalThreshold { GoSignal }") && sigCfg.contains("EmitGo NewState { TRUE }"), "IntermediateThrowEvent maps to EntitySignal");
        check(sigCfg.contains("Define ExpressionThreshold { Cond_WaitCond }") && sigCfg.contains("Cond_WaitCond OpenCondition { '[Queue_WaitCond].QueueLength >= 1' }"), "ConditionalEventDefinition maps to ExpressionThreshold");
        check(sigCfg.contains("Define EntityGate { WaitGo  WaitCond }"), "Signal/Conditional catch events map to EntityGate");
        check(sigCfg.contains("WaitGo WaitQueue { Queue_WaitGo }") && sigCfg.contains("WaitGo OperatingThresholdList { GoSignal }"), "Signal EntityGate wiring");
        check(sigCfg.contains("WaitCond WaitQueue { Queue_WaitCond }") && sigCfg.contains("WaitCond OperatingThresholdList { Cond_WaitCond }"), "Conditional EntityGate wiring");

        // 3. SubProcess with inner StartEvent -> Task (BPSim distribution) -> EndEvent -> SubModel + dot-scoped internals
        Fixture spFix = new Fixture("slice3-submodel");
        EObject topStart = spFix.node("StartEvent", "Start");
        EObject sp = spFix.node("SubProcess", "Cell");
        EObject spStart = create(spFix.p, "StartEvent"); set(spStart, "id", "InnerStart"); set(spStart, "name", "InnerStart");
        EObject spTask = create(spFix.p, "Task"); set(spTask, "id", "InnerWork"); set(spTask, "name", "InnerWork");
        EObject spEnd = create(spFix.p, "EndEvent"); set(spEnd, "id", "InnerEnd"); set(spEnd, "name", "InnerEnd");
        list(sp, "flowElements").addAll(List.of(spStart, spTask, spEnd));
        EObject spF1 = create(spFix.p, "SequenceFlow"); set(spF1, "id", "inF1"); set(spF1, "sourceRef", spStart); set(spF1, "targetRef", spTask);
        list(spStart, "outgoing").add(spF1); list(spTask, "incoming").add(spF1);
        EObject spF2 = create(spFix.p, "SequenceFlow"); set(spF2, "id", "inF2"); set(spF2, "sourceRef", spTask); set(spF2, "targetRef", spEnd);
        list(spTask, "outgoing").add(spF2); list(spEnd, "incoming").add(spF2);
        list(sp, "flowElements").addAll(List.of(spF1, spF2));
        EObject topEnd = spFix.node("EndEvent", "End");
        spFix.flow(topStart, sp, "topF1");
        spFix.flow(sp, topEnd, "topF2");
        Path spPath = work.resolve("submodel.bpmn.xmi");
        spFix.r.setURI(Main.uri(spPath));
        spFix.r.save(Collections.emptyMap());
        String spXml = "<BPSimData xmlns='http://www.bpsim.org/schemas/2.0'><Scenario id='s1'>"
            + "<ScenarioParameters baseTimeUnit='s'><Duration><FloatingParameter value='100'/></Duration></ScenarioParameters>"
            + "<ElementParameters elementRef='Start'><ControlParameters><InterTriggerTimer><FloatingParameter value='5'/></InterTriggerTimer><TriggerCount><NumericParameter value='4'/></TriggerCount></ControlParameters></ElementParameters>"
            + "<ElementParameters elementRef='InnerWork'><TimeParameters><ProcessingTime><UniformDistribution min='2' max='4'/></ProcessingTime></TimeParameters></ElementParameters>"
            + "</Scenario></BPSimData>";
        Path spXmlPath = work.resolve("submodel.bpsim.xml");
        Files.writeString(spXmlPath, spXml);
        Path spPrefix = work.resolve("submodel-out");
        Main.main(new String[]{spPath.toString(), spPrefix.toString(), root.toString(), "60", spXmlPath.toString(), "s1"});
        String spCfg = Files.readString(Path.of(spPrefix + ".cfg"));
        cfgReferences(spCfg);
        check(spCfg.contains("Define SubModel { Cell }") && spCfg.contains("Define SubModelStart { Cell.InnerStart }") && spCfg.contains("Define SubModelEnd { Cell.InnerEnd }"), "SubModel and dot-scoped boundary components");
        check(spCfg.contains("Define Server { Cell.InnerWork }") && spCfg.contains("Cell.InnerWork ServiceTime { ServiceDist_InnerWork }"), "BPSim distribution inside SubModel");
        check(spCfg.contains("ServiceDist_InnerWork Position { 0.0 10.0 0.0 m }"), "Distribution placed cleanly in dist row");
        check(spCfg.contains("Cell.InnerStart NextComponent { Cell.Conveyor_inF1 }") && spCfg.contains("Cell.Conveyor_inF2 NextComponent { Cell.InnerEnd }")
            && spCfg.contains("Cell NextComponent { Conveyor_topF2 }"), "SubModel entry/exit wiring");
        check(spCfg.contains("Cell.InnerStart Position { 6.0 -6.0 0.0 m }") && spCfg.contains("Cell.InnerEnd Position { 21.0 -6.0 0.0 m }"), "SubModel children isolated below main flow");
        Path rtSp = work.resolve("rt-submodel.cfg");
        new M2T().exportToConfig(Main.resourceSet(root).getResource(Main.uri(Path.of(spPrefix + ".jaamsim.xmi")), true), Main.uri(rtSp));
        check(Files.readString(rtSp).equals(spCfg), "SubModel round-trip CFG equality");

        // 4. Rejections: mixed ParallelGateway, pass-through ParallelGateway, non-JaamSim conditional event, Throw without Signal, event/nested/multi-start SubProcess, BPSim on SubProcess StartEvent
        Fixture badPar = new Fixture("slice3-badpar");
        EObject bs = badPar.node("StartEvent", "S"), bp = badPar.node("ParallelGateway", "P"), be = badPar.node("EndEvent", "E");
        badPar.flow(bs, bp, "f1"); badPar.flow(bp, be, "f2");
        rejects(badPar, "ParallelGateway must be a fork");

        EObject bs2 = badPar.node("StartEvent", "S2"), be2 = badPar.node("EndEvent", "E2");
        badPar.flow(bs2, bp, "f3"); badPar.flow(bp, be2, "f4");
        rejects(badPar, "ParallelGateway must be a fork");

        Fixture badCond = linear("slice3-badcond", "Task");
        EObject badIce = badCond.node("IntermediateCatchEvent", "Cond");
        EObject badCondDef = create(badCond.p, "ConditionalEventDefinition");
        EObject badExpr = create(badCond.p, "FormalExpression");
        set(badExpr, "language", "FEEL"); set(badExpr, "JaamSimExpression", "x > 1");
        set(badCondDef, "condition", badExpr);
        list(badIce, "eventDefinitions").add(badCondDef);
        EObject bcTask = objects(badCond.r, "Task").get(0);
        EObject bcFlow = list(bcTask, "outgoing").get(0);
        EObject bcEnd = objects(badCond.r, "EndEvent").get(0);
        list(bcEnd, "incoming").remove(bcFlow); set(bcFlow, "targetRef", badIce); list(badIce, "incoming").add(bcFlow);
        badCond.flow(badIce, bcEnd, "toEnd2");
        rejects(badCond, "Condition language must be JaamSim");

        Fixture badThrow = linear("slice3-badthrow", "Task");
        EObject btNode = badThrow.node("IntermediateThrowEvent", "T");
        EObject btTask = objects(badThrow.r, "Task").get(0);
        EObject btFlow = list(btTask, "outgoing").get(0);
        EObject btEnd = objects(badThrow.r, "EndEvent").get(0);
        list(btEnd, "incoming").remove(btFlow); set(btFlow, "targetRef", btNode); list(btNode, "incoming").add(btFlow);
        badThrow.flow(btNode, btEnd, "toEnd2");
        rejects(badThrow, "IntermediateThrowEvent requires one SignalEventDefinition");

        // SubProcess rejections
        Fixture badSp = new Fixture("slice3-badsp");
        EObject bspS = badSp.node("StartEvent", "S"), bsp = badSp.node("SubProcess", "SP"), bspE = badSp.node("EndEvent", "E");
        badSp.flow(bspS, bsp, "f1"); badSp.flow(bsp, bspE, "f2");
        EObject bspInS = create(badSp.p, "StartEvent"); set(bspInS, "id", "InS"); set(bspInS, "name", "InS");
        EObject bspInE = create(badSp.p, "EndEvent"); set(bspInE, "id", "InE"); set(bspInE, "name", "InE");
        EObject bspInF = create(badSp.p, "SequenceFlow"); set(bspInF, "id", "inF"); set(bspInF, "sourceRef", bspInS); set(bspInF, "targetRef", bspInE);
        list(bspInS, "outgoing").add(bspInF); list(bspInE, "incoming").add(bspInF);
        list(bsp, "flowElements").addAll(List.of(bspInS, bspInE, bspInF));
        set(bsp, "triggeredByEvent", true);
        rejects(badSp, "Event subprocesses are unsupported");

        set(bsp, "triggeredByEvent", false);
        EObject bspInS2 = create(badSp.p, "StartEvent"); set(bspInS2, "id", "InS2"); set(bspInS2, "name", "InS2");
        EObject bspInF2 = create(badSp.p, "SequenceFlow"); set(bspInF2, "id", "inF2"); set(bspInF2, "sourceRef", bspInS2); set(bspInF2, "targetRef", bspInE);
        list(bspInS2, "outgoing").add(bspInF2); list(bspInE, "incoming").add(bspInF2);
        list(bsp, "flowElements").addAll(List.of(bspInS2, bspInF2));
        rejects(badSp, "SubProcess must have exactly one StartEvent");

        String badSpXml = spXml.replace("elementRef='InnerWork'><TimeParameters><ProcessingTime><UniformDistribution min='2' max='4'/></ProcessingTime></TimeParameters>",
            "elementRef='InnerStart'><ControlParameters><InterTriggerTimer><FloatingParameter value='1'/></InterTriggerTimer></ControlParameters>");
        Path badSpXmlPath = work.resolve("bad-sp.bpsim.xml");
        Path badSpOut = work.resolve("bad-sp-out");
        Files.writeString(badSpXmlPath, badSpXml);
        boolean rejected = false;
        try { Main.main(new String[]{spPath.toString(), badSpOut.toString(), root.toString(), "60", badSpXmlPath.toString(), "s1"}); }
        catch (IllegalArgumentException ex) { check(ex.getMessage().contains("SubProcess StartEvent cannot have BPSim"), "Wrong SubProcess BPSim rejection: " + ex.getMessage()); rejected = true; }
        check(rejected && !Files.exists(Path.of(badSpOut + ".cfg")), "BPSim on SubProcess StartEvent must fail before export");
    }

    static void slice4DataBatchingObservabilityAndArtifacts(Path root) throws Exception {
        Path work = Files.createTempDirectory(root.resolve(".build"), "slice4-");
        // 1. Data/Properties + Assign + BPSim ResultRequest & traceOutput
        Fixture df = new Fixture("slice4-data");
        EObject prop1 = create(df.p, "Property");
        set(prop1, "id", "Prop_Priority"); set(prop1, "name", "Priority"); set(prop1, "InitialValue", "1");
        list(df.process, "properties").add(prop1);
        EObject dStart = df.node("StartEvent", "Start");
        EObject dTask = df.node("Task", "Inspect");
        EObject dEnd = df.node("EndEvent", "End");
        df.flow(dStart, dTask, "f1");
        df.flow(dTask, dEnd, "f2");
        Path dfBpmn = work.resolve("data.bpmn.xmi");
        df.r.setURI(Main.uri(dfBpmn));
        df.r.save(Collections.emptyMap());
        String dfXml = "<BPSimData xmlns='http://www.bpsim.org/schemas/2.0'><Scenario id='s1'>"
            + "<ScenarioParameters traceOutput='true'><PropertyParameters>"
            + "<Property name='Score'><FloatingParameter value='0.5'/></Property>"
            + "<Property name='Flag'><BooleanParameter value='true'/></Property>"
            + "</PropertyParameters></ScenarioParameters>"
            + "<ElementParameters elementRef='Start'><ControlParameters><InterTriggerTimer><FloatingParameter value='2' timeUnit='s'/></InterTriggerTimer></ControlParameters></ElementParameters>"
            + "<ElementParameters elementRef='Inspect'>"
            + "<TimeParameters><ProcessingTime><ResultRequest>mean</ResultRequest><FloatingParameter value='3' timeUnit='s'/></ProcessingTime></TimeParameters>"
            + "<PropertyParameters><Property name='Score'><ExpressionParameter value='this.obj.Score + 1'/></Property><QueueLength><ResultRequest>max</ResultRequest></QueueLength></PropertyParameters>"
            + "</ElementParameters>"
            + "</Scenario></BPSimData>";
        Path dfXmlPath = work.resolve("data.bpsim.xml");
        Files.writeString(dfXmlPath, dfXml);
        Path dfOut = work.resolve("data-out");
        Main.main(new String[]{dfBpmn.toString(), dfOut.toString(), root.toString(), "60", dfXmlPath.toString(), "s1"});
        String dfCfg = Files.readString(Path.of(dfOut + ".cfg"));
        cfgReferences(dfCfg);
        check(dfCfg.contains("Entity1 AttributeDefinitionList { { Priority  1 } { Score  0.5 } { Flag  TRUE } }"), "SimEntity AttributeDefinitionList from BPMN + BPSim");
        check(dfCfg.contains("Define Assign { Assign_Inspect }")
            && dfCfg.contains("Assign_Inspect AttributeAssignmentList { { 'this.obj.Score = this.obj.Score + 1' } }"), "Assign from BPSim Task Property");
        check(dfCfg.contains("Inspect NextComponent { Assign_Inspect }")
            && dfCfg.contains("Assign_Inspect NextComponent { Stats_Inspect }")
            && dfCfg.contains("Stats_Inspect NextComponent { Conveyor_f2 }"), "Post-task Assign -> Statistics -> Conveyor chain");
        check(dfCfg.contains("Define Statistics { Stats_Inspect }")
            && dfCfg.contains("Stats_Inspect UnitType { TimeUnit }")
            && dfCfg.contains("Stats_Inspect SampleValue { 'this.obj.TotalTime' }"), "Statistics from ResultRequest");
        check(dfCfg.contains("Define ExpressionStatistics { QueueStats_Inspect }")
            && dfCfg.contains("QueueStats_Inspect DataSource { '[Queue_Inspect].QueueLength' }")
            && dfCfg.contains("QueueStats_Inspect Position { 3.0 7.0 0.0 m }"), "ExpressionStatistics from QueueLength ResultRequest");
        check(dfCfg.contains("Define ExpressionLogger { ScenarioTrace }")
            && dfCfg.contains("ScenarioTrace ValueTraceList { { '[Queue_Inspect].QueueLength' } }"), "ExpressionLogger from traceOutput");
        Path rtDf = work.resolve("rt-data.cfg");
        new M2T().exportToConfig(Main.resourceSet(root).getResource(Main.uri(Path.of(dfOut + ".jaamsim.xmi")), true), Main.uri(rtDf));
        check(Files.readString(rtDf).equals(dfCfg), "Slice 4 data/observability round-trip CFG equality");

        // 2. Pack + EntityContainer + Unpack with BPSim distribution
        Fixture bf = new Fixture("slice4-batch");
        EObject bStart = bf.node("StartEvent", "Start");
        EObject bPack = bf.node("Task", "PackBox");
        set(bPack, "BatchMode", "PACK"); set(bPack, "BatchSize", 4);
        EObject bUnpack = bf.node("Task", "UnpackBox");
        set(bUnpack, "BatchMode", "UNPACK");
        EObject bEnd = bf.node("EndEvent", "End");
        bf.flow(bStart, bPack, "bf1"); bf.flow(bPack, bUnpack, "bf2"); bf.flow(bUnpack, bEnd, "bf3");
        Path bfBpmn = work.resolve("batch.bpmn.xmi");
        bf.r.setURI(Main.uri(bfBpmn));
        bf.r.save(Collections.emptyMap());
        String bfXml = "<BPSimData xmlns='http://www.bpsim.org/schemas/2.0'><Scenario id='s1'>"
            + "<ElementParameters elementRef='Start'><ControlParameters><InterTriggerTimer><FloatingParameter value='1' timeUnit='s'/></InterTriggerTimer></ControlParameters></ElementParameters>"
            + "<ElementParameters elementRef='PackBox'><TimeParameters><ProcessingTime><UniformDistribution min='1' max='3' timeUnit='s'/></ProcessingTime></TimeParameters></ElementParameters>"
            + "<ElementParameters elementRef='UnpackBox'><TimeParameters><ProcessingTime><FloatingParameter value='2' timeUnit='s'/></ProcessingTime></TimeParameters></ElementParameters>"
            + "</Scenario></BPSimData>";
        Path bfXmlPath = work.resolve("batch.bpsim.xml");
        Files.writeString(bfXmlPath, bfXml);
        Path bfOut = work.resolve("batch-out");
        Main.main(new String[]{bfBpmn.toString(), bfOut.toString(), root.toString(), "60", bfXmlPath.toString(), "s1"});
        String bfCfg = Files.readString(Path.of(bfOut + ".cfg"));
        cfgReferences(bfCfg);
        check(bfCfg.contains("Define EntityContainer { Container_PackBox }") && bfCfg.contains("Container_PackBox Position { 0.0 7.0 0.0 m }"), "EntityContainer prototype created in aux row");
        check(bfCfg.contains("Define Pack { PackBox }") && bfCfg.contains("PackBox PrototypeEntityContainer { Container_PackBox }")
            && bfCfg.contains("PackBox NumberOfEntities { 4 }") && bfCfg.contains("PackBox WaitQueue { Queue_PackBox }")
            && bfCfg.contains("PackBox ServiceTime { ServiceDist_PackBox }"), "Pack wiring and distribution");
        check(bfCfg.contains("Define Unpack { UnpackBox }") && bfCfg.contains("UnpackBox WaitQueue { Queue_UnpackBox }")
            && bfCfg.contains("UnpackBox ServiceTime { 2.0 s }"), "Unpack wiring and time");
        Path rtBf = work.resolve("rt-batch.cfg");
        new M2T().exportToConfig(Main.resourceSet(root).getResource(Main.uri(Path.of(bfOut + ".jaamsim.xmi")), true), Main.uri(rtBf));
        check(Files.readString(rtBf).equals(bfCfg), "Batching round-trip CFG equality");

        // 3. Direct Process/Task observability + TextAnnotation + Group + Association
        Fixture af = linear("slice4-artifacts", "Task");
        EObject aTask = objects(af.r, "Task").get(0);
        EObject aFlow1 = objects(af.r, "SequenceFlow").get(0);
        EObject coM = create(af.p, "BpsimMetric");
        set(coM, "name", "ScaledTime"); set(coM, "kind", "CUSTOM_OUTPUT"); set(coM, "unit", "TIME"); set(coM, "expression", "this.TotalTime * 2");
        EObject esM = create(af.p, "BpsimMetric");
        set(esM, "name", "WIPStats"); set(esM, "kind", "EXPRESSION_STATISTICS"); set(esM, "unit", "DIMENSIONLESS"); set(esM, "expression", "[Work].NumberInProgress");
        EObject elM = create(af.p, "BpsimMetric");
        set(elM, "name", "KPI_Log"); set(elM, "kind", "EXPRESSION_LOGGER"); set(elM, "interval", 10.0); set(elM, "includeInitialization", true);
        EObject elEx1 = create(af.p, "BpsimExpression"); set(elEx1, "body", "[Queue_Work].QueueLength");
        EObject elEx2 = create(af.p, "BpsimExpression"); set(elEx2, "body", "[Work].Utilisation");
        list(elM, "expressions").addAll(List.of(elEx1, elEx2));
        list(af.process, "metrics").addAll(List.of(coM, esM, elM));

        EObject tStatM = create(af.p, "BpsimMetric");
        set(tStatM, "name", "WorkStats"); set(tStatM, "kind", "STATISTICS"); set(tStatM, "unit", "TIME"); set(tStatM, "expression", "this.obj.TotalTime");
        EObject tLogM = create(af.p, "BpsimMetric");
        set(tLogM, "name", "EntityTrace"); set(tLogM, "kind", "ENTITY_LOGGER"); set(tLogM, "includeInitialization", false);
        EObject tlEx1 = create(af.p, "BpsimExpression"); set(tlEx1, "body", "this.obj.Name");
        EObject tlEx2 = create(af.p, "BpsimExpression"); set(tlEx2, "body", "this.SimTime/1[s]");
        list(tLogM, "expressions").addAll(List.of(tlEx1, tlEx2));
        list(aTask, "metrics").addAll(List.of(tStatM, tLogM));

        EObject note = create(af.p, "TextAnnotation");
        set(note, "id", "note1"); set(note, "text", "Main machining step");
        EObject grp = create(af.p, "Group");
        set(grp, "id", "grp1"); set(grp, "name", "WorkCell");
        list(grp, "groupedElements").addAll(List.of(aTask, aFlow1));
        EObject assoc = create(af.p, "Association");
        set(assoc, "id", "assoc1"); set(assoc, "sourceRef", note); set(assoc, "targetRef", aTask);
        list(af.process, "artifacts").addAll(List.of(note, grp, assoc));

        String afCfg = af.run("slice4-artifacts");
        cfgReferences(afCfg);
        check(afCfg.contains("Entity1 CustomOutputList { { ScaledTime  'this.TotalTime * 2'  TimeUnit } }"), "CustomOutputList emitted on SimEntity");
        check(afCfg.contains("WorkStats NextComponent { EntityTrace }") && afCfg.contains("EntityTrace DataSource { { 'this.obj.Name' } { 'this.SimTime/1[s]' } }"), "Statistics -> EntityLogger chain");
        check(afCfg.contains("KPI_Log Interval { 10.0 s }") && afCfg.contains("KPI_Log IncludeInitialization { TRUE }")
            && afCfg.contains("KPI_Log ValueTraceList { { '[Queue_Work].QueueLength' } { '[Work].Utilisation' } }"), "ExpressionLogger with interval and multiple traces");
        check(afCfg.contains("Define Text { Note_note1 }") && afCfg.contains("Note_note1 Format { 'Main machining step' }"), "TextAnnotation mapped to Text");
        check(afCfg.contains("Define Group { WorkCell }") && afCfg.contains("WorkCell List { Work  Conveyor_toWork }"), "Group mapped with member list");
        check(!afCfg.contains("WorkCell Position"), "Group must not emit Position");
        Path rtAf = work.resolve("rt-artifacts.cfg");
        new M2T().exportToConfig(Main.resourceSet(root).getResource(Main.uri(root.resolve(".build/slice4-artifacts.jaamsim.xmi")), true), Main.uri(rtAf));
        check(Files.readString(rtAf).equals(afCfg), "Artifacts and observability round-trip CFG equality");

        // 4. Direct M2T unit test covering Assemble, AddTo, and RemoveFrom
        ResourceSet directRs = Main.resourceSet(root);
        EPackage jPkg = directRs.getPackageRegistry().getEPackage("http://www.example.org/jaamsim");
        Resource jRes = directRs.createResource(Main.uri(work.resolve("direct-containers.jaamsim.xmi")));
        EObject jModel = create(jPkg, "SimulationModel");
        EObject jSim = create(jPkg, "Simulation");
        set(jSim, "runDuration", 60.0);
        set(jModel, "simulation", jSim);
        EObject protoEnt = create(jPkg, "SimEntity"); set(protoEnt, "name", "Part");
        EObject cEnt = create(jPkg, "EntityContainer"); set(cEnt, "name", "Bin");
        list(jModel, "entities").addAll(List.of(protoEnt, cEnt));
        EObject jGen = create(jPkg, "EntityGenerator"); set(jGen, "name", "Gen"); set(jGen, "prototype", protoEnt);
        set(jGen, "interArrivalTime", 1.0); set(jGen, "entitiesPerArrival", 1);
        EObject qItem = create(jPkg, "Queue"); set(qItem, "name", "QItem");
        EObject qCont = create(jPkg, "Queue"); set(qCont, "name", "QContainer");
        EObject qUnp = create(jPkg, "Queue"); set(qUnp, "name", "QUnpack");
        EObject jAdd = create(jPkg, "AddTo"); set(jAdd, "name", "LoadBin"); set(jAdd, "waitQueue", qItem); set(jAdd, "containerQueue", qCont); set(jAdd, "numberToAdd", 2);
        EObject jRem = create(jPkg, "RemoveFrom"); set(jRem, "name", "UnloadBin"); set(jRem, "waitQueue", qUnp); set(jRem, "numberToRemove", 1);
        EObject jAssem = create(jPkg, "Assemble"); set(jAssem, "name", "JoinParts"); set(jAssem, "prototype", protoEnt); set(jAssem, "duration", 1.5);
        list(jAssem, "waitQueueList").addAll(List.of(qItem, qCont));
        EObject jSink = create(jPkg, "EntitySink"); set(jSink, "name", "SinkMain");
        EObject jSinkC = create(jPkg, "EntitySink"); set(jSinkC, "name", "SinkContainer");
        set(jGen, "nextComponent", jAdd);
        set(jAdd, "nextComponent", jRem);
        set(jRem, "nextComponent", jAssem);
        set(jRem, "nextForContainers", jSinkC);
        set(jAssem, "nextComponent", jSink);
        list(jModel, "components").addAll(List.of(jGen, qItem, qCont, qUnp, jAdd, jRem, jAssem, jSink, jSinkC));
        jRes.getContents().add(jModel);
        Path directCfgPath = work.resolve("direct-containers.cfg");
        new M2T().exportToConfig(jRes, Main.uri(directCfgPath));
        String directCfg = Files.readString(directCfgPath);
        cfgReferences(directCfg);
        check(directCfg.contains("Define AddTo { LoadBin }") && directCfg.contains("LoadBin ContainerQueue { QContainer }") && directCfg.contains("LoadBin NumberOfEntities { 2 }"), "Direct M2T AddTo");
        check(directCfg.contains("Define RemoveFrom { UnloadBin }") && directCfg.contains("UnloadBin NextForContainers { SinkContainer }") && directCfg.contains("UnloadBin NumberOfEntities { 1 }"), "Direct M2T RemoveFrom");
        check(directCfg.contains("Define Assemble { JoinParts }") && directCfg.contains("JoinParts PrototypeEntity { Part }") && directCfg.contains("JoinParts WaitQueueList { QItem  QContainer }"), "Direct M2T Assemble");

        // 5. Slice 4 rejections
        Fixture badProp = linear("slice4-badprop", "Task");
        EObject bp = create(badProp.p, "Property"); set(bp, "id", "bp1"); set(bp, "name", "1Bad");
        list(badProp.process, "properties").add(bp);
        rejects(badProp, "Property name must be a valid identifier");

        set(bp, "name", "Score");
        EObject bpDup = create(badProp.p, "Property"); set(bpDup, "id", "bp2"); set(bpDup, "name", "Score");
        list(badProp.process, "properties").add(bpDup);
        rejects(badProp, "Duplicate Property name");

        Fixture badBatch = linear("slice4-badbatch", "Task");
        EObject bbTask = objects(badBatch.r, "Task").get(0);
        set(bbTask, "BatchMode", "MERGE");
        rejects(badBatch, "Task BatchMode must be PACK or UNPACK");
        set(bbTask, "BatchMode", "PACK"); set(bbTask, "BatchSize", 0);
        rejects(badBatch, "Task BatchSize must be >= 1");
        set(bbTask, "BatchSize", 2);
        EObject bbRes = create(badBatch.p, "Resource"); set(bbRes, "id", "R1"); set(bbRes, "name", "R1");
        list(badBatch.r.getContents().get(0), "rootElements").add(bbRes);
        EObject bbRole = create(badBatch.p, "ResourceRole"); set(bbRole, "id", "rr1"); set(bbRole, "name", "rr1"); set(bbRole, "resourceRef", bbRes);
        list(bbTask, "resources").add(bbRole);
        rejects(badBatch, "Batching Task cannot combine resources");

        Fixture badGrp = linear("slice4-badgrp", "Task");
        EObject bg = create(badGrp.p, "Group"); set(bg, "id", "bg1");
        list(badGrp.process, "artifacts").add(bg);
        rejects(badGrp, "Group must reference at least one FlowElement");
        EObject bBoundary = badGrp.node("BoundaryEvent", "B1");
        set(bBoundary, "attachedToRef", objects(badGrp.r, "Task").get(0));
        EObject btTimer = create(badGrp.p, "TimerEventDefinition"); set(btTimer, "timeDuration", badGrp.expression("PT1S"));
        list(bBoundary, "eventDefinitions").add(btTimer);
        EObject bEnd2 = badGrp.node("EndEvent", "End2");
        badGrp.flow(bBoundary, bEnd2, "fB");
        list(bg, "groupedElements").add(bBoundary);
        rejects(badGrp, "Group members must be non-boundary FlowElements");

        Fixture badNote = linear("slice4-badnote", "Task");
        EObject bn = create(badNote.p, "TextAnnotation"); set(bn, "id", "bn1"); set(bn, "text", "bad 'text'");
        list(badNote.process, "artifacts").add(bn);
        rejects(badNote, "Use an unquoted JaamSim expression");

        Fixture badMetric = linear("slice4-badmetric", "Task");
        EObject bmTask = objects(badMetric.r, "Task").get(0);
        EObject m1 = create(badMetric.p, "BpsimMetric"); set(m1, "name", "s1"); set(m1, "kind", "STATISTICS"); set(m1, "expression", "this.obj.TotalTime");
        EObject m2 = create(badMetric.p, "BpsimMetric"); set(m2, "name", "s2"); set(m2, "kind", "STATISTICS"); set(m2, "expression", "this.obj.TotalTime");
        list(bmTask, "metrics").addAll(List.of(m1, m2));
        rejects(badMetric, "At most one STATISTICS metric");
    }

    static EObject addNodeTo(Fixture f, EObject proc, String type, String id) {
        return addNodeTo(f, proc, type, id, false);
    }

    static EObject addNodeTo(Fixture f, EObject proc, String type, String id, boolean msgStart) {
        EObject n = create(f.p, type);
        set(n, "id", id);
        set(n, "name", id);
        list(proc, "flowElements").add(n);
        if (type.equals("StartEvent") && msgStart) {
            list(n, "eventDefinitions").add(create(f.p, "MessageEventDefinition"));
        } else if (type.equals("StartEvent")) {
            set(n, "MaxNumber", 3);
        }
        return n;
    }

    static EObject addFlowTo(Fixture f, EObject proc, EObject from, EObject to, String id) {
        EObject sf = addNodeTo(f, proc, "SequenceFlow", id);
        set(sf, "sourceRef", from); set(sf, "targetRef", to);
        list(from, "outgoing").add(sf);
        list(to, "incoming").add(sf);
        return sf;
    }

    static void slice5PoolsLanesAndMessageFlows(Path root) throws Exception {
        Path work = Files.createTempDirectory(root.resolve(".build"), "slice5-");
        // 1. Single Process with Resource-backed Lane and role-only Lane -> Groups + Seize/Release
        Fixture lf = new Fixture("slice5-lanes");
        EObject lDefs = lf.r.getContents().get(0);
        EObject salesRes = create(lf.p, "Resource");
        set(salesRes, "id", "SalesStaff"); set(salesRes, "name", "SalesStaff"); set(salesRes, "Capacity", 2);
        list(lDefs, "rootElements").add(salesRes);
        EObject lStart = lf.node("StartEvent", "Start");
        EObject lSales = lf.node("Task", "Quote"); set(lSales, "Time", 3.0);
        EObject rr = create(lf.p, "ResourceRole"); set(rr, "id", "rrSales"); set(rr, "name", "rrSales"); set(rr, "resourceRef", salesRes);
        list(lSales, "resources").add(rr);
        EObject lWh = lf.node("Task", "PackGoods"); set(lWh, "Time", 4.0);
        EObject lEnd = lf.node("EndEvent", "End");
        lf.flow(lStart, lSales, "lf1"); lf.flow(lSales, lWh, "lf2"); lf.flow(lWh, lEnd, "lf3");
        EObject laneSet = create(lf.p, "LaneSet"); set(laneSet, "id", "ls1");
        EObject lane1 = create(lf.p, "Lane"); set(lane1, "id", "LaneSales"); set(lane1, "name", "Sales"); set(lane1, "partitionElementRef", salesRes);
        list(lane1, "flowNodeRefs").addAll(List.of(lStart, lSales));
        EObject lane2 = create(lf.p, "Lane"); set(lane2, "id", "LaneWh"); set(lane2, "name", "Warehouse");
        list(lane2, "flowNodeRefs").addAll(List.of(lWh, lEnd));
        list(laneSet, "lanes").addAll(List.of(lane1, lane2));
        list(lf.process, "laneSets").add(laneSet);
        String laneCfg = lf.run("slice5-lanes");
        cfgReferences(laneCfg);
        check(laneCfg.contains("Define Group { Sales  Warehouse }"), "Lanes exported as Groups");
        check(laneCfg.contains("Sales List { Start  Quote }") && laneCfg.contains("Warehouse List { PackGoods  End }"), "Lane members list exported");
        check(laneCfg.contains("Define Seize { Seize_Quote }") && laneCfg.contains("Seize_Quote ResourceList { SalesStaff }"), "Resource-backed lane task uses Seize");
        check(laneCfg.contains("Start Position { 0.0 0.0 0.0 m }") && laneCfg.contains("Quote Position { 12.0 0.0 0.0 m }")
            && laneCfg.contains("PackGoods Position { 24.0 -6.0 0.0 m }") && laneCfg.contains("End Position { 30.0 -6.0 0.0 m }"), "Lanes mapped to separate horizontal Y bands");
        check(laneCfg.contains("Define ShapeModel { SwimlaneModel_Even  SwimlaneModel_Odd }")
            && laneCfg.contains("SwimlaneTitle_1 Format { 'Sales' }") && laneCfg.contains("SwimlaneTitle_2 Format { 'Warehouse' }"), "Swimlane visual backdrops and headers emitted");

        // 2. Multi-pool fire-and-forget + message EndEvent handoff with BPSim TransferTime distribution on MessageFlow
        Fixture mfFix = new Fixture("slice5-msg-fire");
        EObject mfDefs = mfFix.r.getContents().get(0);
        set(mfFix.process, "id", "CustProc"); set(mfFix.process, "name", "Customer");
        EObject supProc = create(mfFix.p, "Process"); set(supProc, "id", "SupProc"); set(supProc, "name", "Supplier");
        EObject shpProc = create(mfFix.p, "Process"); set(shpProc, "id", "ShpProc"); set(shpProc, "name", "Shipper");
        list(mfDefs, "rootElements").addAll(List.of(supProc, shpProc));

        EObject cS = addNodeTo(mfFix, mfFix.process, "StartEvent", "CustStart");
        EObject cSend = addNodeTo(mfFix, mfFix.process, "SendTask", "SendOrder");
        EObject cE = addNodeTo(mfFix, mfFix.process, "EndEvent", "CustEnd");
        addFlowTo(mfFix, mfFix.process, cS, cSend, "cf1"); addFlowTo(mfFix, mfFix.process, cSend, cE, "cf2");

        EObject sS = addNodeTo(mfFix, supProc, "StartEvent", "SupStart", true);
        EObject sWork = addNodeTo(mfFix, supProc, "Task", "BuildOrder");
        EObject sE = addNodeTo(mfFix, supProc, "EndEvent", "SupEnd");
        list(sE, "eventDefinitions").add(create(mfFix.p, "MessageEventDefinition"));
        addFlowTo(mfFix, supProc, sS, sWork, "sf1"); addFlowTo(mfFix, supProc, sWork, sE, "sf2");

        EObject hS = addNodeTo(mfFix, shpProc, "StartEvent", "ShpStart", true);
        EObject hWork = addNodeTo(mfFix, shpProc, "Task", "Deliver");
        EObject hE = addNodeTo(mfFix, shpProc, "EndEvent", "ShpEnd");
        addFlowTo(mfFix, shpProc, hS, hWork, "hf1"); addFlowTo(mfFix, shpProc, hWork, hE, "hf2");

        EObject collab = create(mfFix.p, "Collaboration"); set(collab, "id", "Collab1");
        EObject p1 = create(mfFix.p, "Participant"); set(p1, "id", "P_Cust"); set(p1, "name", "Customer"); set(p1, "processRef", mfFix.process);
        EObject p2 = create(mfFix.p, "Participant"); set(p2, "id", "P_Sup"); set(p2, "name", "Supplier"); set(p2, "processRef", supProc);
        EObject p3 = create(mfFix.p, "Participant"); set(p3, "id", "P_Shp"); set(p3, "name", "Shipper"); set(p3, "processRef", shpProc);
        list(collab, "participants").addAll(List.of(p1, p2, p3));
        EObject msg1 = create(mfFix.p, "MessageFlow"); set(msg1, "id", "OrderMsg"); set(msg1, "sourceRef", cSend); set(msg1, "targetRef", sS);
        EObject msg2 = create(mfFix.p, "MessageFlow"); set(msg2, "id", "DispatchMsg"); set(msg2, "sourceRef", sE); set(msg2, "targetRef", hS);
        list(collab, "messageFlows").addAll(List.of(msg1, msg2));
        list(mfDefs, "rootElements").add(collab);
        Path mfBpmn = work.resolve("msg-fire.bpmn.xmi");
        mfFix.r.setURI(Main.uri(mfBpmn)); mfFix.r.save(Collections.emptyMap());
        String mfXml = "<BPSimData xmlns='http://www.bpsim.org/schemas/2.0'><Scenario id='s1'>"
            + "<ElementParameters elementRef='CustStart'><ControlParameters><InterTriggerTimer><FloatingParameter value='5' timeUnit='s'/></InterTriggerTimer><TriggerCount><NumericParameter value='3'/></TriggerCount></ControlParameters></ElementParameters>"
            + "<ElementParameters elementRef='OrderMsg'><TimeParameters><TransferTime><UniformDistribution min='1' max='3' timeUnit='s'/></TransferTime></TimeParameters></ElementParameters>"
            + "<ElementParameters elementRef='DispatchMsg'><TimeParameters><TransferTime><FloatingParameter value='2' timeUnit='s'/></TransferTime></TimeParameters></ElementParameters>"
            + "</Scenario></BPSimData>";
        Path mfXmlPath = work.resolve("msg-fire.bpsim.xml");
        Files.writeString(mfXmlPath, mfXml);
        Path mfOut = work.resolve("msg-fire-out");
        Main.main(new String[]{mfBpmn.toString(), mfOut.toString(), root.toString(), "60", mfXmlPath.toString(), "s1"});
        String mfCfg = Files.readString(Path.of(mfOut + ".cfg"));
        cfgReferences(mfCfg);
        check(!mfCfg.contains("CorrelationId"), "Fire-and-forget pools without ReceiveTask/MessageCatch do not emit CorrelationId");
        check(mfCfg.contains("Define Duplicate { SendDup_SendOrder }") && mfCfg.contains("SendDup_SendOrder TargetComponentList { MsgFlow_OrderMsg }"), "SendTask Duplicate targets MessageFlow conveyor");
        check(mfCfg.contains("Define UniformDistribution { MsgTransferDist_OrderMsg }") && mfCfg.contains("MsgFlow_OrderMsg TravelTime { MsgTransferDist_OrderMsg }"), "MessageFlow TransferTime distribution");
        check(mfCfg.contains("Define EntityDelay { SupStart  SupEnd  ShpStart }") && mfCfg.contains("SupEnd NextComponent { MsgFlow_DispatchMsg }"), "Message Start/End Event mapped to EntityDelay");
        Path rtMf = work.resolve("rt-msg-fire.cfg");
        new M2T().exportToConfig(Main.resourceSet(root).getResource(Main.uri(Path.of(mfOut + ".jaamsim.xmi")), true), Main.uri(rtMf));
        check(Files.readString(rtMf).equals(mfCfg), "Fire-and-forget multi-pool round-trip CFG equality");

        // 3. Multi-pool Request-Reply with CorrelationId + Combine.Match (ReceiveTask + MessageThrowEvent/MessageCatchEvent)
        Fixture rrFix = new Fixture("slice5-req-reply");
        EObject rrDefs = rrFix.r.getContents().get(0);
        set(rrFix.process, "id", "BuyerProc");
        EObject vendProc = create(rrFix.p, "Process"); set(vendProc, "id", "VendorProc");
        list(rrDefs, "rootElements").add(vendProc);

        EObject bStart = addNodeTo(rrFix, rrFix.process, "StartEvent", "BuyerStart");
        EObject bSend = addNodeTo(rrFix, rrFix.process, "SendTask", "PlaceOrder"); set(bSend, "Time", 1.0);
        EObject bRecv = addNodeTo(rrFix, rrFix.process, "ReceiveTask", "ReceiveShipment"); set(bRecv, "Time", 2.0);
        EObject bEnd = addNodeTo(rrFix, rrFix.process, "EndEvent", "BuyerEnd");
        addFlowTo(rrFix, rrFix.process, bStart, bSend, "bf1");
        addFlowTo(rrFix, rrFix.process, bSend, bRecv, "bf2");
        addFlowTo(rrFix, rrFix.process, bRecv, bEnd, "bf3");

        EObject vStart = addNodeTo(rrFix, vendProc, "StartEvent", "VendorStart", true);
        EObject vBuild = addNodeTo(rrFix, vendProc, "Task", "Build"); set(vBuild, "Time", 5.0);
        EObject vThrow = addNodeTo(rrFix, vendProc, "IntermediateThrowEvent", "NotifyBuyer");
        list(vThrow, "eventDefinitions").add(create(rrFix.p, "MessageEventDefinition"));
        EObject vEnd = addNodeTo(rrFix, vendProc, "EndEvent", "VendorEnd");
        addFlowTo(rrFix, vendProc, vStart, vBuild, "vf1");
        addFlowTo(rrFix, vendProc, vBuild, vThrow, "vf2");
        addFlowTo(rrFix, vendProc, vThrow, vEnd, "vf3");

        EObject rrCollab = create(rrFix.p, "Collaboration"); set(rrCollab, "id", "Collab2");
        EObject bp1 = create(rrFix.p, "Participant"); set(bp1, "id", "P_Buyer"); set(bp1, "processRef", rrFix.process);
        EObject bp2 = create(rrFix.p, "Participant"); set(bp2, "id", "P_Vendor"); set(bp2, "processRef", vendProc);
        list(rrCollab, "participants").addAll(List.of(bp1, bp2));
        EObject mReq = create(rrFix.p, "MessageFlow"); set(mReq, "id", "OrderReq"); set(mReq, "sourceRef", bSend); set(mReq, "targetRef", vStart);
        EObject mRep = create(rrFix.p, "MessageFlow"); set(mRep, "id", "ShipRep"); set(mRep, "sourceRef", vThrow); set(mRep, "targetRef", bRecv);
        list(rrCollab, "messageFlows").addAll(List.of(mReq, mRep));
        list(rrDefs, "rootElements").add(rrCollab);
        String rrCfg = rrFix.run("slice5-req-reply");
        cfgReferences(rrCfg);
        check(rrCfg.contains("Entity1 AttributeDefinitionList { { CorrelationId  0 } }"), "CorrelationId attribute auto-defined on SimEntity");
        check(rrCfg.contains("Define Assign { Corr_BuyerStart }") && rrCfg.contains("Corr_BuyerStart AttributeAssignmentList { { 'this.obj.CorrelationId = this.NumberAdded' } }"), "CorrelationId stamped on BuyerStart");
        check(rrCfg.contains("Define Combine { RecvSync_ReceiveShipment }")
            && rrCfg.contains("RecvSync_ReceiveShipment WaitQueueList { RecvQueue_ReceiveShipment  MsgQueue_ReceiveShipment }")
            && rrCfg.contains("RecvSync_ReceiveShipment Match { 'this.obj.CorrelationId' }")
            && rrCfg.contains("RecvSync_ReceiveShipment NextComponent { Queue_ReceiveShipment }"), "ReceiveTask sync Combine + Match + internal Task Queue");
        check(rrCfg.contains("Conveyor_bf2 NextComponent { RecvQueue_ReceiveShipment }")
            && rrCfg.contains("MsgFlow_ShipRep NextComponent { MsgQueue_ReceiveShipment }"), "Incoming SequenceFlow & MessageFlow meet at ReceiveTask Combine queues");
        check(rrCfg.contains("Define Duplicate { SendDup_PlaceOrder  NotifyBuyer }") && rrCfg.contains("NotifyBuyer TargetComponentList { MsgFlow_ShipRep }"), "Message IntermediateThrowEvent Duplicate");
        check(rrCfg.contains("Define Group { Pool_P_Buyer  Pool_P_Vendor }"), "Multi-pool Pool groups emitted");
        check(rrCfg.contains("BuyerStart Position { 0.0 0.0 0.0 m }") && rrCfg.contains("VendorStart Position { 15.0 -6.0 0.0 m }")
            && rrCfg.contains("VendorEnd Position { 36.0 -6.0 0.0 m }") && rrCfg.contains("MsgQueue_ReceiveShipment Position { 21.0 -1.8 0.0 m }"), "Pools separated horizontally and vertically without MsgQueue overlap");
        check(rrCfg.contains("MsgFlow_OrderReq LineColour { SteelBlue }")
            && rrCfg.contains("Conveyor_vf3 Points { { 30.0 -6.0 0.0 m } { 33.0 -6.0 0.0 m } { 36.0 -6.0 0.0 m } }"), "MessageFlow styling and flat Vendor conveyor Y band");
        Path rtRr = work.resolve("rt-req-reply.cfg");
        new M2T().exportToConfig(Main.resourceSet(root).getResource(Main.uri(root.resolve(".build/slice5-req-reply.jaamsim.xmi")), true), Main.uri(rtRr));
        check(Files.readString(rtRr).equals(rrCfg), "Request-reply multi-pool round-trip CFG equality");

        // Message IntermediateCatchEvent case
        Fixture mcFix = new Fixture("slice5-msg-catch");
        EObject mcDefs = mcFix.r.getContents().get(0);
        set(mcFix.process, "id", "MainP");
        EObject subP = create(mcFix.p, "Process"); set(subP, "id", "SideP");
        list(mcDefs, "rootElements").add(subP);
        EObject mS1 = addNodeTo(mcFix, mcFix.process, "StartEvent", "S1");
        EObject mSend = addNodeTo(mcFix, mcFix.process, "SendTask", "Ask");
        EObject mCatch = addNodeTo(mcFix, mcFix.process, "IntermediateCatchEvent", "AwaitAck");
        list(mCatch, "eventDefinitions").add(create(mcFix.p, "MessageEventDefinition"));
        EObject mE1 = addNodeTo(mcFix, mcFix.process, "EndEvent", "E1");
        addFlowTo(mcFix, mcFix.process, mS1, mSend, "mf1"); addFlowTo(mcFix, mcFix.process, mSend, mCatch, "mf2"); addFlowTo(mcFix, mcFix.process, mCatch, mE1, "mf3");
        EObject mS2 = addNodeTo(mcFix, subP, "StartEvent", "S2", true);
        EObject mE2 = addNodeTo(mcFix, subP, "EndEvent", "E2");
        list(mE2, "eventDefinitions").add(create(mcFix.p, "MessageEventDefinition"));
        addFlowTo(mcFix, subP, mS2, mE2, "sf1");
        EObject mcCollab = create(mcFix.p, "Collaboration"); set(mcCollab, "id", "Cmc");
        EObject mfA = create(mcFix.p, "MessageFlow"); set(mfA, "id", "AskMsg"); set(mfA, "sourceRef", mSend); set(mfA, "targetRef", mS2);
        EObject mfB = create(mcFix.p, "MessageFlow"); set(mfB, "id", "AckMsg"); set(mfB, "sourceRef", mE2); set(mfB, "targetRef", mCatch);
        list(mcCollab, "messageFlows").addAll(List.of(mfA, mfB));
        list(mcDefs, "rootElements").add(mcCollab);
        String mcCfg = mcFix.run("slice5-msg-catch");
        cfgReferences(mcCfg);
        check(mcCfg.contains("Define Combine { AwaitAck }") && mcCfg.contains("AwaitAck Match { 'this.obj.CorrelationId' }"), "Message IntermediateCatchEvent maps to Combine with Match");

        // 4. Rejections
        // Same-pool MessageFlow
        set(mfA, "targetRef", mCatch);
        rejects(mcFix, "MessageFlow must connect nodes in two different Processes");
        set(mfA, "targetRef", mS2);

        // Black-box Participant
        EObject bbPart = create(mcFix.p, "Participant"); set(bbPart, "id", "BlackBox");
        list(mcCollab, "participants").add(bbPart);
        rejects(mcFix, "black-box pools are unsupported");
        list(mcCollab, "participants").remove(bbPart);

        // SendTask without MessageFlow
        Fixture noMf = linear("slice5-nomf", "SendTask");
        rejects(noMf, "Sending node requires exactly one outgoing MessageFlow");

        // ReceiveTask without MessageFlow
        Fixture noRcvMf = linear("slice5-norcvmf", "ReceiveTask");
        rejects(noRcvMf, "Receiving node requires exactly one incoming MessageFlow");

        // Empty Lane & node in duplicate Lanes
        Fixture badLane = linear("slice5-badlane", "Task");
        EObject bls = create(badLane.p, "LaneSet"); set(bls, "id", "bls1");
        EObject bl1 = create(badLane.p, "Lane"); set(bl1, "id", "bl1");
        list(bls, "lanes").add(bl1);
        list(badLane.process, "laneSets").add(bls);
        rejects(badLane, "Lane must reference at least one FlowNode");

        EObject blTask = objects(badLane.r, "Task").get(0);
        list(bl1, "flowNodeRefs").add(blTask);
        EObject bl2 = create(badLane.p, "Lane"); set(bl2, "id", "bl2");
        list(bl2, "flowNodeRefs").add(blTask);
        list(bls, "lanes").add(bl2);
        rejects(badLane, "FlowNode assigned to multiple Lanes");

        // Message StartEvent with BPSim InterTriggerTimer
        Path msgStartBpsimXml = work.resolve("bad-msg-start.xml");
        Files.writeString(msgStartBpsimXml, "<BPSimData xmlns='http://www.bpsim.org/schemas/2.0'><Scenario id='s1'>"
            + "<ElementParameters elementRef='CustStart'><ControlParameters><InterTriggerTimer><FloatingParameter value='5' timeUnit='s'/></InterTriggerTimer></ControlParameters></ElementParameters>"
            + "<ElementParameters elementRef='SupStart'><ControlParameters><InterTriggerTimer><FloatingParameter value='5' timeUnit='s'/></InterTriggerTimer></ControlParameters></ElementParameters>"
            + "</Scenario></BPSimData>");
        boolean rejected = false;
        try { com.yourorg.main.BpsimInput.apply(mfFix.r, msgStartBpsimXml, root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"), "s1"); }
        catch (IllegalArgumentException ex) { check(ex.getMessage().contains("Message StartEvent cannot have BPSim"), ex.getMessage()); rejected = true; }
        check(rejected, "Message StartEvent with BPSim InterTriggerTimer must be rejected");
    }
}
