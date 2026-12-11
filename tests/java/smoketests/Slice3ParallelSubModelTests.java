package smoketests;

import static smoketests.TestSupport.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import org.eclipse.emf.ecore.EObject;
import com.yourorg.main.Main;
import com.your.m2t.M2T;

/** Slice 3 integration tests: ParallelGateway fork/join, Signal/Conditional thresholds, and SubProcess/SubModel. */
public final class Slice3ParallelSubModelTests {
    private Slice3ParallelSubModelTests() {}

    public static void run(Path root) throws Exception {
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
        check(parCfg.contains("Split NextComponent { Queue_BranchA }") && parCfg.contains("Split TargetComponentList { Queue_BranchB }"), "Duplicate direct branch wiring");
        check(parCfg.contains("BranchA NextComponent { Queue_Join_fAJoin }") && parCfg.contains("BranchB NextComponent { Queue_Join_fBJoin }"), "Join incoming branches target per-branch JoinQueues directly");
        check(parCfg.contains("Join WaitQueueList { Queue_Join_fAJoin  Queue_Join_fBJoin }") && parCfg.contains("Join RetainAll { FALSE }")
            && parCfg.contains("Join ServiceTime { 0.0 s }") && parCfg.contains("Join NextComponent { End }") && !parCfg.contains("Define EntityConveyor"), "Combine WaitQueueList and direct wiring");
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
        check(spCfg.contains("Cell.InnerStart NextComponent { Cell.Queue_InnerWork }") && spCfg.contains("Cell.InnerWork NextComponent { Cell.InnerEnd }")
            && spCfg.contains("Cell NextComponent { End }") && !spCfg.contains("Define EntityConveyor"), "Direct SubModel entry/exit wiring");
        check(spCfg.contains("Cell.InnerStart Position { 3.0 -6.0 0.0 m }") && spCfg.contains("Cell.InnerEnd Position { 12.0 -6.0 0.0 m }"), "SubModel children isolated below main flow");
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
}
