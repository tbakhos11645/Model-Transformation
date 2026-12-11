package smoketests;

import static smoketests.TestSupport.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.resource.Resource;
import com.yourorg.main.BpsimInput;
import com.yourorg.main.BpmnPreflight;
import com.yourorg.main.Main;
import com.your.m2t.M2T;

/** Baseline integration tests: legacy defaults, topology, XOR, timers, scenarios, replications, and rejections. */
public final class BaselineSliceTests {
    private BaselineSliceTests() {}

    public static void bpsimRouting(Path root) throws Exception {
        Path fixture = root.resolve("tests/fixtures/manufacturing.xmi");
        Path scenario = root.resolve("tests/fixtures/manufacturing.bpsim.xml");
        Path work = Files.createTempDirectory(root.resolve(".build"), "routing-");
        String probabilities = Files.readString(scenario);
        String xmi = Files.readString(fixture);
        for (boolean reverse : new boolean[]{false, true}) {
            Path input = work.resolve(reverse ? "reversed.xmi" : "normal.xmi");
            Files.writeString(input, reverse ? xmi.replace("outgoing=\"passed failed\"", "outgoing=\"failed passed\"") : xmi);
            Path prefix = work.resolve(reverse ? "reversed" : "normal");
            Main.main(new String[]{input.toString(), prefix.toString(), root.toString(), "60", scenario.toString(), "manufacturing"});
            String cfg = Files.readString(Path.of(prefix + ".cfg"));
            check(cfg.contains("Source FirstArrivalTime { 600.0 s }"), "First BPSim release uses the interval");
            check(cfg.contains("Source MaxNumber { 100 }") && cfg.contains("Simulation RunDuration { 72000.0 s }"), "Arrival count and horizon survive BPSim export");
            check(cfg.contains("InspectBranch Choice { Probability_Gate }"), "Branch choice must bind to the distribution");
            check(cfg.contains("Probability_Gate UnitType { DimensionlessUnit }"), "Probability must ignore scenario time units");
            check(cfg.contains("Probability_Gate ValueList { 1 2 }"), "Distribution indices");
            check(cfg.contains(reverse ? "Probability_Gate ProbabilityList { 0.2 0.8 }" : "Probability_Gate ProbabilityList { 0.8 0.2 }"), "Probability must follow the flow, not XML entry order");
            check(cfg.contains(reverse ? "InspectBranch NextComponentList { Queue_Rework  Queue_Pack }"
                : "InspectBranch NextComponentList { Queue_Pack  Queue_Rework }"), "Ordered branch destinations");
            check(cfg.contains("ReworkServer NextComponent { Queue_Inspect }"), "Retry returns to inspection directly");
            check(!cfg.contains("Define EntityConveyor"), "Zero-delay SequenceFlows omit EntityConveyor");
            Path saved = Path.of(prefix + ".jaamsim.xmi"), exported = work.resolve("roundtrip.cfg");
            var rs = Main.resourceSet(root);
            new M2T().exportToConfig(rs.getResource(Main.uri(saved), true), Main.uri(exported));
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
        for (int i = 0; i < invalid.size(); i++) {
            Path input = work.resolve("invalid-" + i + ".xml");
            Path prefix = work.resolve("invalid-" + i);
            Files.writeString(input, invalid.get(i)[0]);
            boolean rejected = false;
            try {
                Main.main(new String[]{fixture.toString(), prefix.toString(), root.toString(), "60", input.toString(), "manufacturing"});
            } catch (IllegalArgumentException e) {
                check(e.getMessage().contains(invalid.get(i)[1]), "Wrong rejection: " + e.getMessage());
                rejected = true;
            }
            check(rejected && !Files.exists(Path.of(prefix + ".cfg")) && !Files.exists(Path.of(prefix + ".jaamsim.xmi")), "Invalid probability configuration must fail before export");
        }
    }

    public static void run(Path root) throws Exception {
        Fixture defaults = linear("legacy-defaults", "Task");
        EObject defaultStart = objects(defaults.r, "StartEvent").get(0);
        BpmnPreflight.validateAndNormalize(defaults.r);
        check(BpmnPreflight.get(defaultStart, "InterArrivalTime").equals(1.0) && BpmnPreflight.get(defaultStart, "EntitiesPerArrival").equals(1), "Legacy defaults normalized before ATL");
        BpmnPreflight.validateAndNormalize(defaults.r);
        check(BpmnPreflight.get(defaultStart, "InterArrivalTime").equals(1.0), "Normalization is idempotent for none starts");
        Fixture explicitZero = linear("legacy-zero", "Task");
        EObject zeroStart = objects(explicitZero.r, "StartEvent").get(0);
        set(zeroStart, "InterArrivalTime", 0.0); set(zeroStart, "EntitiesPerArrival", 0);
        BpmnPreflight.validateAndNormalize(explicitZero.r);
        check(BpmnPreflight.get(zeroStart, "InterArrivalTime").equals(1.0) && BpmnPreflight.get(zeroStart, "EntitiesPerArrival").equals(1), "Documented zero/unset legacy policy");
        Fixture badStart = linear("bad-start", "Task");
        EObject bad = objects(badStart.r, "StartEvent").get(0); set(bad, "EntitiesPerArrival", -1);
        rejects(badStart, "EntitiesPerArrival must be finite and nonnegative");
        check(BpmnPreflight.get(bad, "InterArrivalTime").equals(0.0), "Failed preflight does not apply staged defaults");
        Fixture chain = new Fixture("topology-consecutive");
        EObject cStart = chain.node("StartEvent", "Start"), work1 = chain.node("Task", "Work1"), work2 = chain.node("Task", "Work2"), cEnd = chain.node("EndEvent", "End");
        set(cStart, "FirstArrivalTime", 10.0); set(cStart, "InterArrivalTime", 10.0); set(work1, "Time", 2.0); set(work2, "Time", 3.0);
        chain.flow(cStart, work1, "First"); chain.flow(work1, work2, "Between"); chain.flow(work2, cEnd, "Last");
        String chainCfg = chain.run("topology-consecutive"); cfgReferences(chainCfg);
        check(chainCfg.contains("Work1 NextComponent { Queue_Work2 }") && chainCfg.contains("Work2 WaitQueue { Queue_Work2 }")
            && !chainCfg.contains("Define EntityConveyor"), "Consecutive tasks route directly to the second queue");
        Fixture processes = new Fixture("topology-processes");
        for (String suffix : List.of("A", "B")) {
            if (suffix.equals("B")) { processes.process = create(processes.p, "Process"); list(processes.r.getContents().get(0), "rootElements").add(processes.process); }
            EObject s = processes.node("StartEvent", "Start" + suffix), w = processes.node("Task", "Work" + suffix), e = processes.node("EndEvent", "End" + suffix);
            set(w, "Time", suffix.equals("A") ? 1.0 : 2.0);
            processes.flow(s, w, "In" + suffix); processes.flow(w, e, "Out" + suffix);
        }
        String processCfg = processes.run("topology-processes"); cfgReferences(processCfg);
        Resource processOut = Main.resourceSet(root).getResource(Main.uri(root.resolve(".build/topology-processes.jaamsim.xmi")), true);
        check(objects(processOut, "SimulationModel").size() == 1 && objects(processOut, "Server").size() == 2 && objects(processOut, "EntityGenerator").size() == 2, "Multiple processes are contained in one simulation");
        check(processCfg.contains("WorkA NextComponent { EndA }") && processCfg.contains("WorkB NextComponent { EndB }"), "Independent process destinations preserved");
        Path fourth = root.resolve("com.yourorg.main/sample_in/fourth-bpsim-test.xmi");
        Path fourthScenario = root.resolve("com.yourorg.main/sample_in/fourth-bpsim-test.bpsim.xml");
        Resource mergeInput = Main.resourceSet(root).getResource(Main.uri(fourth), true);
        EObject mergeGateway = objects(mergeInput, "ExclusiveGateway").get(0);
        check(list(mergeGateway, "incoming").size() == 2, "Merge fixture has two inputs");
        set(mergeGateway, "Choice", "999");
        BpsimInput.apply(mergeInput, fourthScenario, root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"), "merge");
        check(BpmnPreflight.get(mergeGateway, "Choice").equals("1"), "BPSim merge overrides stale legacy Choice");
        Main.main(new String[]{fourth.toString(), ".build/fourth-bpsim-test", root.toString(), "60", fourthScenario.toString(), "merge"});
        String fourthCfg = Files.readString(root.resolve(".build/fourth-bpsim-test.cfg")); cfgReferences(fourthCfg);
        check(fourthCfg.contains("Merge Choice { '1' }") && fourthCfg.contains("Merge NextComponentList { Queue_Work }")
            && !fourthCfg.contains("Define EntityConveyor"), "BPSim merge routes directly to task queue");
        Resource conditionalMerge = Main.resourceSet(root).getResource(Main.uri(fourth), true);
        EObject conditionalGateway = objects(conditionalMerge, "ExclusiveGateway").get(0);
        set(list(conditionalGateway, "outgoing").get(0), "conditionExpression", create(conditionalGateway.eClass().getEPackage(), "FormalExpression"));
        try { BpsimInput.apply(conditionalMerge, fourthScenario, root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"), "merge"); throw new AssertionError("Accepted conditional BPSim merge"); }
        catch (IllegalArgumentException expected) { check(expected.getMessage().contains("must not have a condition"), expected.getMessage()); }
        check(BpmnPreflight.get(objects(conditionalMerge, "StartEvent").get(0), "InterArrivalTime").equals(0.0), "Rejected BPSim merge does not apply staged arrivals");
        for (int i = 1; i <= 2; i++) {
            Main.main(new String[]{"com.yourorg.main/sample_in/Ex" + i + "_BPMN.xmi", ".build/ex" + i, root.toString(), "60"});
            String cfg = Files.readString(root.resolve(".build/ex" + i + ".cfg"));
            cfgReferences(cfg);
            check(!cfg.contains("Define EntityConveyor"), "Zero-delay baseline examples must omit EntityConveyors");
            Resource out = Main.resourceSet(root).getResource(Main.uri(root.resolve(".build/ex" + i + ".jaamsim.xmi")), true);
            check(out.getContents().size() == 1, "All target objects must be contained by one root");
            List<EObject> allComps = objects(out, "ProcessComponent");
            for (EObject server : objects(out, "Server")) {
                EObject q = (EObject) BpmnPreflight.get(server, "waitQueue");
                check(allComps.stream().anyMatch(c -> {
                    if (BpmnPreflight.get(c, "nextComponent") == q) return true;
                    Object ncl = c.eClass().getEStructuralFeature("nextComponentList") != null ? BpmnPreflight.get(c, "nextComponentList") : null;
                    return ncl instanceof List<?> && ((List<?>) ncl).contains(q);
                }), "Task inputs must reach the queue");
            }
            M2T exporter = new M2T();
            Path repeat = root.resolve(".build/repeat.cfg");
            exporter.exportToConfig(out, Main.uri(repeat));
            check(cfg.equals(Files.readString(repeat)), "Reloading dynamic XMI must preserve CFG");
            exporter.exportToConfig(out, Main.uri(repeat));
            check(cfg.equals(Files.readString(repeat)), "Exporter state must reset between runs");
            EObject generator = objects(out, "EntityGenerator").get(0);
            set(generator, "nextComponent", create(generator.eClass().getEPackage(), "Queue"));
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
            check(cfg.contains("Start Position { 0.0 0.0 0.0 m }") && cfg.contains("Queue_Work Position { 3.0 0.0 0.0 m }")
                && cfg.contains("Simulation_2 Position { 6.0 0.0 0.0 m }") && cfg.contains("End Position { 9.0 0.0 0.0 m }"), "Layout follows direct queue/server link");
            check(cfg.contains("Start NextComponent { Queue_Work }") && cfg.contains("Simulation_2 NextComponent { End }")
                && !cfg.contains("Define EntityConveyor"), "Direct NextComponent wiring without zero-delay conveyors");
            check(cfg.contains("Simulation ShowEntityFlow { TRUE }"), "Show logical flow connections");
            check(cfg.contains("ServiceTime { 0.0 s }"), "Zero service time must be emitted");
            check(cfg.contains("InterArrivalTime { 2.0 s }") && cfg.contains("EntitiesPerArrival { 2 }") && cfg.contains("FirstArrivalTime { 4.0 s }"), "Explicit arrival inputs");
            cfgReferences(cfg);
        }
        Fixture timed = linear("timed-conveyor", "Task");
        set(objects(timed.r, "SequenceFlow").stream().filter(e -> "toWork".equals(BpmnPreflight.get(e, "id"))).findFirst().orElseThrow(), "TravelTime", 2.5);
        String timedCfg = timed.run("timed-conveyor");
        cfgReferences(timedCfg);
        check(timedCfg.contains("Define EntityConveyor { Conveyor_toWork }") && timedCfg.contains("Conveyor_toWork TravelTime { 2.5 s }")
            && timedCfg.contains("Conveyor_toWork Points { { 0.0 0.0 0.0 m } { 3.0 0.0 0.0 m } { 6.0 0.0 0.0 m } }"), "Timed SequenceFlow emits EntityConveyor with endpoints");
        check(timedCfg.contains("Work NextComponent { End }") && !timedCfg.contains("Conveyor_toEnd"), "Zero-delay sibling flow omits EntityConveyor");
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
        set(objects(merge.r, "SequenceFlow").stream().filter(e -> "merged".equals(BpmnPreflight.get(e, "id"))).findFirst().orElseThrow(), "conditionExpression", merge.expression("false"));
        rejects(merge, "Single-output XOR must not have a condition");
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
        Path scenarioFile = root.resolve(".build/scenario.xml");
        String xml = "<BPSimData xmlns='http://www.bpsim.org/schemas/2.0'><Scenario id='baseline'><ElementParameters elementRef='Start'><ControlParameters><InterTriggerTimer><FloatingParameter value='0.1'/></InterTriggerTimer><TriggerCount><NumericParameter value='3'/></TriggerCount></ControlParameters></ElementParameters><ElementParameters elementRef='Work'><TimeParameters><ProcessingTime><FloatingParameter value='2' timeUnit='s'/></ProcessingTime></TimeParameters></ElementParameters></Scenario></BPSimData>";
        Files.writeString(scenarioFile, xml);
        Main.main(new String[]{bpsim.r.getURI().toFileString(), ".build/bpsim-output", root.toString(), "60", scenarioFile.toString(), "baseline"});
        String bpsimCfg = Files.readString(root.resolve(".build/bpsim-output.cfg"));
        check(bpsimCfg.contains("InterArrivalTime { 6.0 s }"), "BPSim default unit is minutes");
        check(bpsimCfg.contains("ServiceTime { 2.0 s }"), "BPSim local unit override");
        check(bpsimCfg.contains("MaxNumber { 3 }"), "BPSim trigger count");
        String settingsXml = xml.replace("<Scenario id='baseline'>", "<Scenario id='baseline'><ScenarioParameters><Duration><FloatingParameter value='0.5'/></Duration><Warmup><DurationParameter value='PT9S'/></Warmup></ScenarioParameters>");
        Files.writeString(scenarioFile, settingsXml);
        Main.main(new String[]{bpsim.r.getURI().toFileString(), ".build/scenario-settings", root.toString(), "60", scenarioFile.toString(), "baseline"});
        String settingsCfg = Files.readString(root.resolve(".build/scenario-settings.cfg"));
        check(settingsCfg.contains("RunDuration { 21.0 s }") && settingsCfg.contains("InitializationDuration { 9.0 s }"), "Scenario duration overrides CLI, includes warmup, and honors default minutes");
        var settings = BpsimInput.apply(bpsim.r, scenarioFile, root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"), "baseline");
        check(settings.runSeconds(60) == 21 && settings.warmupSeconds() == 9, "Structured scenario settings");
        Files.writeString(scenarioFile, settingsXml.replace("<Duration><FloatingParameter value='0.5'/></Duration>", ""));
        settings = BpsimInput.apply(bpsim.r, scenarioFile, root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"), "baseline");
        check(settings.durationSeconds() == null && settings.runSeconds(60) == 51, "Missing scenario Duration uses CLI total including warmup");
        try { settings.runSeconds(9); throw new AssertionError("Accepted warmup equal to fallback total"); }
        catch (IllegalArgumentException expected) { check(expected.getMessage().contains("greater than Warmup"), expected.getMessage()); }
        Files.writeString(scenarioFile, settingsXml.replace("PT9S", "PT0S"));
        settings = BpsimInput.apply(bpsim.r, scenarioFile, root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"), "baseline");
        check(settings.runSeconds(60) == 30 && settings.warmupSeconds() == 0, "Explicit zero warmup");
        for (String invalid : List.of(settingsXml.replace("value='0.5'", "value='0'"), settingsXml.replace("PT9S", "PT30S"), settingsXml.replace("PT9S", "PT31S"), settingsXml.replace("PT9S", "-PT1S"))) {
            Files.writeString(scenarioFile, invalid);
            try { Main.main(new String[]{bpsim.r.getURI().toFileString(), ".build/scenario-settings", root.toString(), "60", scenarioFile.toString(), "baseline"}); throw new AssertionError("Accepted invalid Duration/Warmup"); }
            catch (IllegalArgumentException expected) { check(settingsCfg.equals(Files.readString(root.resolve(".build/scenario-settings.cfg"))), "Invalid settings preserve prior CFG"); }
        }
        String replicated = xml.replace("<Scenario id='baseline'>", "<Scenario id='baseline'><ScenarioParameters seed='41' replication='3'/>");
        Files.writeString(scenarioFile, replicated);
        String[] replicationArgs = {bpsim.r.getURI().toFileString(), ".build/replication-check", root.toString(), "60", scenarioFile.toString(), "baseline"};
        Main.main(replicationArgs);
        List<String> saved = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String suffix = i == 0 ? "" : String.format(Locale.ROOT, "-replication-%03d", i + 1);
            String cfg = Files.readString(root.resolve(".build/replication-check" + suffix + ".cfg"));
            check(cfg.contains("GlobalSubstreamSeed { " + (41 + i) + " }"), "Distinct replication seeds");
            Resource runModel = Main.resourceSet(root).getResource(Main.uri(root.resolve(".build/replication-check" + suffix + ".jaamsim.xmi")), true);
            check(((Number) BpmnPreflight.get(objects(runModel, "Simulation").get(0), "globalSubstreamSeed")).intValue() == 41 + i, "XMI seed matches CFG");
            saved.add(cfg);
        }
        check(Files.readAllLines(root.resolve(".build/replication-check.runs.txt")).size() == 4, "Exactly three manifest entries");
        Main.main(replicationArgs);
        for (int i = 0; i < 3; i++) check(saved.get(i).equals(Files.readString(root.resolve(".build/replication-check" + (i == 0 ? "" : String.format(Locale.ROOT, "-replication-%03d", i + 1)) + ".cfg"))), "Repeat export is deterministic");
        for (String attributes : List.of("seed='-1'", "seed='2147483648'", "seed='9223372036854775807'", "seed='2147483647' replication='2'", "replication='0'", "replication='-1'", "replication='1001'")) {
            Files.writeString(scenarioFile, xml.replace("<Scenario id='baseline'>", "<Scenario id='baseline'><ScenarioParameters " + attributes + "/>"));
            try { Main.main(replicationArgs); throw new AssertionError("Accepted invalid seed/replication: " + attributes); }
            catch (IllegalArgumentException expected) { check(saved.get(0).equals(Files.readString(root.resolve(".build/replication-check.cfg"))), "Invalid seed/count preserves existing CFG"); }
        }
        for (String attributes : List.of("seed='0'", "seed='2147483647'", "")) {
            Files.writeString(scenarioFile, xml.replace("<Scenario id='baseline'>", "<Scenario id='baseline'><ScenarioParameters " + attributes + "/>"));
            var parsed = BpsimInput.apply(bpsim.r, scenarioFile, root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"), "baseline");
            check(parsed.seed() == (attributes.isEmpty() ? 1 : attributes.contains("2147483647") ? Integer.MAX_VALUE : 0) && parsed.replications() == 1, "Seed boundaries and default replication");
        }
        Main.main(replicationArgs);
        check(Files.readAllLines(root.resolve(".build/replication-check.runs.txt")).size() == 2, "Reducing replications replaces run list; stale outputs excluded");
        check(Files.exists(root.resolve(".build/replication-check-replication-003.cfg")), "Do not delete old potentially edited outputs");
        Files.writeString(scenarioFile, xml.replace("value='3'", "value='0'"));
        try { BpsimInput.apply(bpsim.r, scenarioFile, root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"), "baseline"); throw new AssertionError("Zero count treated as unlimited"); }
        catch (IllegalArgumentException expected) { check(expected.getMessage().contains("zero is not unlimited"), expected.getMessage()); }
        Files.writeString(scenarioFile, xml.replace("value='0.1'", "value='0'"));
        try { BpsimInput.apply(bpsim.r, scenarioFile, root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"), "baseline"); throw new AssertionError("Zero BPSim interval defaulted to one"); }
        catch (IllegalArgumentException expected) { check(expected.getMessage().contains("Instantaneous BPSim arrivals"), expected.getMessage()); }
        Fixture split = xor("bpsim-split");
        Files.writeString(scenarioFile, xml.replace("<ElementParameters elementRef='Work'><TimeParameters><ProcessingTime><FloatingParameter value='2' timeUnit='s'/></ProcessingTime></TimeParameters></ElementParameters>", ""));
        try { BpsimInput.apply(split.r, scenarioFile, root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"), "baseline"); throw new AssertionError("Accepted BPSim split"); }
        catch (IllegalArgumentException expected) { check(expected.getMessage().contains("BPSim Probability is required on every outgoing flow"), expected.getMessage()); }
        check(BpmnPreflight.get(objects(split.r, "StartEvent").get(0), "InterArrivalTime").equals(0.0), "Rejected split preserves source arrivals");
        bpsimRouting(root);
    }
}
