package smoketests;

import static smoketests.TestSupport.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import org.eclipse.emf.ecore.EObject;
import com.yourorg.main.Main;
import com.your.m2t.M2T;

/** Slice 1 integration tests: BPSim 2.0 distributions, delays, and boundary reneging. */
public final class Slice1DistributionsTests {
    private Slice1DistributionsTests() {}

    public static void run(Path root) throws Exception {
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
        check(evCfg.contains("Delay Duration { 5.0 s }") && evCfg.contains("Delay NextComponent { Queue_Work }"), "EntityDelay duration and nextComponent");
        check(evCfg.contains("Queue_Work Priority { 'this.obj.Urgency' }"), "Queue priority exported");
        check(evCfg.contains("Queue_Work FIFO { FALSE }"), "Queue FIFO override exported");
        check(evCfg.contains("Queue_Work MaxValidLength { 12 }"), "Queue MaxValidLength exported");
        check(evCfg.contains("Queue_Work RenegeTime { 10.0 s }") && evCfg.contains("Queue_Work RenegeDestination { EndRenege }"), "BoundaryEvent maps to direct Queue reneging");
        check(!evCfg.contains("Define EntityConveyor"), "Zero-delay slice1-events omits EntityConveyor");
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
        check(renCfg.contains("Queue_Work RenegeTime { 3.0 s }") && renCfg.contains("Queue_Work RenegeDestination { EndRenege }"), "Renege fixture emits 3s renege trigger");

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
            check(!cfg.contains("Conveyor_toHold") && !cfg.contains("Conveyor_toDone") && !cfg.contains("Conveyor_toBalk"), "Zero-delay SequenceFlows omit conveyors");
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

        // 4. TimeSeries schedules, NONSTAT_EXPONENTIAL arrivals, and standalone expression distributions
        Fixture tsFix = new Fixture("slice1-nonstat-ts");
        EObject tsDefs = tsFix.r.getContents().get(0);
        EObject arrTs = create(tsFix.p, "BpsimTimeSeries");
        set(arrTs, "id", "ArrivalTS"); set(arrTs, "name", "ArrivalTS");
        set(arrTs, "unit", "DIMENSIONLESS"); set(arrTs, "cycleTime", 86400.0);
        set(arrTs, "valueList", "{ 0 h 0 } { 8 h 0 } { 12 h 80 } { 24 h 80 }");
        EObject openTs = create(tsFix.p, "BpsimTimeSeries");
        set(openTs, "id", "OpenTS"); set(openTs, "name", "OpenTS");
        set(openTs, "unit", "DIMENSIONLESS"); set(openTs, "cycleTime", 86400.0);
        set(openTs, "valueList", "{ 0 h 0 } { 8 h 1 } { 12 h 0 } { 24 h 0 }");
        list(tsDefs, "timeSeries").addAll(List.of(arrTs, openTs));

        EObject uColor = create(tsFix.p, "BpsimDistribution");
        set(uColor, "name", "UColor");
        set(uColor, "kind", "UNIFORM"); set(uColor, "unit", "DIMENSIONLESS");
        EObject uMin = create(tsFix.p, "BpsimDistributionParam");
        set(uMin, "name", "minValue"); set(uMin, "value", 0.0); set(uMin, "unit", "DIMENSIONLESS");
        EObject uMax = create(tsFix.p, "BpsimDistributionParam");
        set(uMax, "name", "maxValue"); set(uMax, "value", 1.0); set(uMax, "unit", "DIMENSIONLESS");
        list(uColor, "params").addAll(List.of(uMin, uMax));
        list(tsDefs, "standaloneDistributions").add(uColor);

        set(tsFix.process, "id", "Process");
        set(tsFix.process, "operatingTimeSeriesRef", openTs);
        set(tsFix.process, "operatingMinLimit", 0.5);
        EObject uProp = create(tsFix.p, "Property");
        set(uProp, "id", "p_uval"); set(uProp, "name", "uval"); set(uProp, "InitialValue", "0.0");
        list(tsFix.process, "properties").add(uProp);
        EObject tsStart = tsFix.node("StartEvent", "Start");
        EObject nonStat = create(tsFix.p, "BpsimDistribution");
        set(nonStat, "name", "ArrivalDist_Start"); set(nonStat, "kind", "NONSTAT_EXPONENTIAL");
        set(nonStat, "unit", "TIME"); set(nonStat, "timeSeriesRef", arrTs);
        set(tsStart, "interArrivalDistribution", nonStat);
        EObject uAssign = create(tsFix.p, "BpsimExpression");
        set(uAssign, "body", "this.obj.uval = [UColor].Value");
        list(tsStart, "assignments").add(uAssign);
        EObject tsWork = tsFix.node("Task", "Work");
        set(tsWork, "Time", 5.0);
        EObject tsEnd = tsFix.node("EndEvent", "End");
        tsFix.flow(tsStart, tsWork, "f1");
        tsFix.flow(tsWork, tsEnd, "f2");

        Path tsBpmn = work.resolve("nonstat-ts.bpmn.xmi");
        tsFix.r.setURI(Main.uri(tsBpmn)); tsFix.r.save(Collections.emptyMap());
        Path tsXml = work.resolve("nonstat-ts.bpsim.xml");
        Files.writeString(tsXml, "<BPSimData xmlns='http://www.bpsim.org/schemas/2.0'><Scenario id='s1'>"
            + "<ScenarioParameters baseTimeUnit='s'><Duration><FloatingParameter value='3600'/></Duration></ScenarioParameters>"
            + "</Scenario></BPSimData>");
        Path tsOut = work.resolve("nonstat-ts-out");
        Main.main(new String[]{tsBpmn.toString(), tsOut.toString(), root.toString(), "3600", tsXml.toString(), "s1"});
        String tsCfg = Files.readString(Path.of(tsOut + ".cfg"));
        cfgReferences(tsCfg);
        check(tsCfg.contains("Define TimeSeries { ArrivalTS  OpenTS }"), "BpsimTimeSeries emitted");
        check(tsCfg.contains("Define TimeSeriesThreshold { SchedThresh_Process }"), "Operating schedule TimeSeriesThreshold emitted");
        check(tsCfg.indexOf("SchedThresh_Process UnitType { DimensionlessUnit }") < tsCfg.indexOf("SchedThresh_Process TimeSeries { OpenTS }"), "TimeSeriesThreshold UnitType precedes TimeSeries");
        check(tsCfg.indexOf("SchedThresh_Process UnitType { DimensionlessUnit }") < tsCfg.indexOf("SchedThresh_Process MinOpenLimit { 0.5 }"), "TimeSeriesThreshold UnitType precedes MinOpenLimit");
        check(tsCfg.contains("Define NonStatExponentialDist { ArrivalDist_Start }") && tsCfg.contains("ArrivalDist_Start ExpectedArrivals { ArrivalTS }"), "NonStatExponentialDist wired to TimeSeries");
        check(tsCfg.contains("Work OperatingThresholdList { SchedThresh_Process }"), "Task wired to process OperatingThresholdList");
        check(tsCfg.contains("Define UniformDistribution { UColor }") && tsCfg.contains("UColor UnitType { DimensionlessUnit }"), "Standalone dimensionless distribution emitted");
        Path rtTs = work.resolve("rt-nonstat-ts.cfg");
        new M2T().exportToConfig(Main.resourceSet(root).getResource(Main.uri(Path.of(tsOut + ".jaamsim.xmi")), true), Main.uri(rtTs));
        check(Files.readString(rtTs).equals(tsCfg), "TimeSeries + NonStatExponential round-trip CFG equality");
    }
}
