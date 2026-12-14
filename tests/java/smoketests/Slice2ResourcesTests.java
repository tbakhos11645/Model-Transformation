package smoketests;

import static smoketests.TestSupport.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import org.eclipse.emf.ecore.EObject;
import com.yourorg.main.Main;
import com.your.m2t.M2T;

/** Slice 2 integration tests: resources, ResourcePool/Unit, EntityProcessor, and downtime maintenance. */
public final class Slice2ResourcesTests {
    private Slice2ResourcesTests() {}

    public static void run(Path root) throws Exception {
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
            && seizeCfg.contains("Release_Assemble NextComponent { End }") && !seizeCfg.contains("Define EntityConveyor"), "Direct Release wiring");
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

        // 6. Explicit ExecutionMode (PROCESSOR), ResourceMode (UNIT), and multi-downtime + workingTime
        Fixture unitFix = new Fixture("slice2-unit-multidt");
        EObject uDefs = unitFix.r.getContents().get(0);
        EObject opUnit = create(unitFix.p, "Resource");
        set(opUnit, "id", "CutOp"); set(opUnit, "name", "CutOp");
        set(opUnit, "Capacity", 1); set(opUnit, "ResourceMode", "UNIT");
        list(uDefs, "rootElements").add(opUnit);

        EObject uStart = unitFix.node("StartEvent", "Start");
        set(uStart, "InterArrivalTime", 5.0);
        EObject uProc = unitFix.node("Task", "Cut");
        set(uProc, "Time", 3.0);
        set(uProc, "ExecutionMode", "PROCESSOR");
        set(uProc, "Capacity", 1);
        EObject uRole = create(unitFix.p, "ResourceRole");
        set(uRole, "id", "ur1"); set(uRole, "name", "ur1"); set(uRole, "resourceRef", opUnit); set(uRole, "Quantity", 1);
        list(uProc, "resources").add(uRole);

        EObject dtWork = create(unitFix.p, "BpsimDowntime");
        set(dtWork, "name", "CutBreakdown"); set(dtWork, "immediate", Boolean.TRUE);
        set(dtWork, "workingTime", Boolean.TRUE);
        set(dtWork, "firstDowntime", 50.0); set(dtWork, "interval", 100.0); set(dtWork, "duration", 5.0);
        EObject dtCal = create(unitFix.p, "BpsimDowntime");
        set(dtCal, "name", "CutMaint"); set(dtCal, "immediate", Boolean.FALSE);
        set(dtCal, "workingTime", Boolean.FALSE);
        set(dtCal, "firstDowntime", 120.0); set(dtCal, "interval", 240.0); set(dtCal, "duration", 10.0);
        list(uProc, "downtimes").addAll(List.of(dtWork, dtCal));
        EObject uEnd = unitFix.node("EndEvent", "End");
        unitFix.flow(uStart, uProc, "uf1"); unitFix.flow(uProc, uEnd, "uf2");

        Path uBpmn = work.resolve("unit-multidt.bpmn.xmi");
        unitFix.r.setURI(Main.uri(uBpmn)); unitFix.r.save(Collections.emptyMap());
        Path uOut = work.resolve("unit-multidt-out");
        Main.main(new String[]{uBpmn.toString(), uOut.toString(), root.toString(), "300"});
        String uCfg = Files.readString(Path.of(uOut + ".cfg"));
        cfgReferences(uCfg);
        check(uCfg.contains("Define ResourceUnit { CutOp }"), "ResourceMode UNIT maps to ResourceUnit");
        check(uCfg.contains("Define EntityProcessor { Cut }") && uCfg.contains("Cut ResourceList { CutOp }"), "ExecutionMode PROCESSOR emits EntityProcessor with ResourceList");
        check(uCfg.contains("Cut ImmediateMaintenanceList { CutBreakdown }") && uCfg.contains("Cut ForcedMaintenanceList { CutMaint }"), "Multi-downtimes list emitted on EntityProcessor");
        check(uCfg.contains("CutBreakdown IntervalWorkingEntity { Cut }"), "workingTime=true emits IntervalWorkingEntity");
        Path rtUnit = work.resolve("rt-unit-multidt.cfg");
        new com.your.m2t.M2T().exportToConfig(Main.resourceSet(root).getResource(Main.uri(Path.of(uOut + ".jaamsim.xmi")), true), Main.uri(rtUnit));
        check(Files.readString(rtUnit).equals(uCfg), "ResourceUnit/EntityProcessor/multi-downtime round-trip CFG equality");
    }
}
