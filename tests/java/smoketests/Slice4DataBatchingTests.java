package smoketests;

import static smoketests.TestSupport.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import com.yourorg.main.Main;
import com.your.m2t.M2T;

/** Slice 4 integration tests: entity attributes, Assign, Pack/Unpack/AddTo/RemoveFrom/Assemble, metrics, and artifacts. */
public final class Slice4DataBatchingTests {
    private Slice4DataBatchingTests() {}

    public static void run(Path root) throws Exception {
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
            && dfCfg.contains("Stats_Inspect NextComponent { End }")
            && !dfCfg.contains("Define EntityConveyor"), "Post-task Assign -> Statistics -> End chain");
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
        set(aFlow1, "TravelTime", 2.0);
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
        check(afCfg.contains("Define Group { WorkCell }") && afCfg.contains("WorkCell List { Work  Conveyor_toWork }") && !afCfg.contains("Conveyor_toEnd"), "Group mapped with member list");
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

        // 6. Data files (FileToVector/FileToMatrix), StartEvent assignments, OpenCondition (ExpressionThreshold), *Expr bindings, and conditional routing
        Files.writeString(work.resolve("vec.txt"), "5 0.6 10\n");
        Files.writeString(work.resolve("mat.txt"), "1 3\n2 4\n");
        Fixture wwDfFix = new Fixture("slice4-datafiles");
        EObject wwDfDefs = wwDfFix.r.getContents().get(0);
        EObject vec = create(wwDfFix.p, "BpsimDataFile");
        set(vec, "id", "VecParams"); set(vec, "name", "VecParams"); set(vec, "kind", "VECTOR"); set(vec, "fileName", "vec.txt");
        EObject mat = create(wwDfFix.p, "BpsimDataFile");
        set(mat, "id", "MatParams"); set(mat, "name", "MatParams"); set(mat, "kind", "MATRIX"); set(mat, "fileName", "mat.txt");
        list(wwDfDefs, "dataFiles").addAll(List.of(vec, mat));

        EObject colorProp = create(wwDfFix.p, "Property");
        set(colorProp, "id", "p_color"); set(colorProp, "name", "color"); set(colorProp, "InitialValue", "1");
        list(wwDfFix.process, "properties").add(colorProp);

        EObject wwStart = wwDfFix.node("StartEvent", "Start");
        set(wwStart, "InterArrivalTime", 4.0);
        EObject startAssign = create(wwDfFix.p, "BpsimExpression");
        set(startAssign, "body", "this.obj.color = 1");
        list(wwStart, "assignments").add(startAssign);

        EObject wwWork = wwDfFix.node("Task", "Work");
        set(wwWork, "TimeExpr", "[MatParams].Value(1)(2) * 1[min]");
        set(wwWork, "OpenCondition", "[Queue_Work].QueueLength < [VecParams].Value(3)");

        EObject wwXor = wwDfFix.node("ExclusiveGateway", "Route");
        set(wwXor, "UseConditionalRouting", Boolean.TRUE);
        EObject wwPack = wwDfFix.node("Task", "Palletize");
        set(wwPack, "BatchMode", "PACK");
        set(wwPack, "BatchSizeExpr", "[VecParams].Value(1)");
        set(wwPack, "Time", 0.5);
        EObject wwEndA = wwDfFix.node("EndEvent", "EndA");
        EObject wwEndB = wwDfFix.node("EndEvent", "EndB");

        EObject flowIn = wwDfFix.flow(wwStart, wwWork, "fIn");
        set(flowIn, "TravelTimeExpr", "[VecParams].Value(1) * 1[s]");
        wwDfFix.flow(wwWork, wwXor, "fWorkXor");
        EObject fCond = wwDfFix.flow(wwXor, wwPack, "fCond");
        EObject fExpr = create(wwDfFix.p, "FormalExpression");
        set(fExpr, "id", "ce_1"); set(fExpr, "language", "JaamSim"); set(fExpr, "JaamSimExpression", "this.obj.color == 1");
        set(fCond, "conditionExpression", fExpr);
        EObject fDef = wwDfFix.flow(wwXor, wwEndB, "fDef");
        set(wwXor, "default", fDef);
        wwDfFix.flow(wwPack, wwEndA, "fPackEnd");

        Path wwDfBpmn = work.resolve("datafiles.bpmn.xmi");
        wwDfFix.r.setURI(Main.uri(wwDfBpmn)); wwDfFix.r.save(Collections.emptyMap());
        Path wwDfOut = work.resolve("datafiles-out");
        Main.main(new String[]{wwDfBpmn.toString(), wwDfOut.toString(), root.toString(), "120"});
        String wwDfCfg = Files.readString(Path.of(wwDfOut + ".cfg"));
        cfgReferences(wwDfCfg);
        check(wwDfCfg.contains("Define FileToVector { VecParams }") && wwDfCfg.contains("VecParams DataFile { 'vec.txt' }"), "FileToVector emitted");
        check(wwDfCfg.contains("Define FileToMatrix { MatParams }") && wwDfCfg.contains("MatParams DataFile { 'mat.txt' }"), "FileToMatrix emitted");
        check(wwDfCfg.contains("Define ExpressionThreshold { Thresh_Work }") && wwDfCfg.contains("Work OperatingThresholdList { Thresh_Work }"), "OpenCondition maps to ExpressionThreshold");
        check(wwDfCfg.contains("Init_Start AttributeAssignmentList { { 'this.obj.color = 1' } }"), "StartEvent assignments emit InitAssign Assign");
        check(wwDfCfg.contains("Conveyor_fIn TravelTime { '[VecParams].Value(1) * 1[s]' }"), "TravelTimeExpr expression emitted");
        check(wwDfCfg.contains("Work ServiceTime { '[MatParams].Value(1)(2) * 1[min]' }"), "TimeExpr expression emitted");
        check(wwDfCfg.contains("Palletize NumberOfEntities { '[VecParams].Value(1)' }"), "BatchSizeExpr expression emitted");
        check(wwDfCfg.contains("Define Branch { Route }") && wwDfCfg.contains("Route Choice { '(this.obj.color == 1) ? 1 : (2)' }"), "UseConditionalRouting emits expression Branch");
        Path wwRtDf = work.resolve("rt-datafiles.cfg");
        new M2T().exportToConfig(Main.resourceSet(root).getResource(Main.uri(Path.of(wwDfOut + ".jaamsim.xmi")), true), Main.uri(wwRtDf));
        check(Files.readString(wwRtDf).equals(wwDfCfg), "Data files and *Expr round-trip CFG equality");
    }
}
