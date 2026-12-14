package smoketests;

import static smoketests.TestSupport.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import org.eclipse.emf.ecore.EObject;
import com.yourorg.main.BpsimInput;
import com.yourorg.main.Main;
import com.your.m2t.M2T;

/** Slice 5 integration tests: Pools, Lanes, Swimlanes, MessageFlows, and CorrelationId synchronization. */
public final class Slice5PoolsLanesGuiTests {
    private Slice5PoolsLanesGuiTests() {}

    public static void run(Path root) throws Exception {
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
        check(laneCfg.contains("Start Position { 0.0 0.0 0.0 m }") && laneCfg.contains("Quote Position { 9.0 0.0 0.0 m }")
            && laneCfg.contains("PackGoods Position { 18.0 -6.0 0.0 m }") && laneCfg.contains("End Position { 21.0 -6.0 0.0 m }")
            && !laneCfg.contains("Define EntityConveyor"), "Lanes mapped to separate horizontal Y bands without zero-delay conveyors");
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
        check(rrCfg.contains("SendDup_PlaceOrder NextComponent { RecvQueue_ReceiveShipment }")
            && rrCfg.contains("MsgFlow_ShipRep NextComponent { MsgQueue_ReceiveShipment }"), "Incoming SequenceFlow & MessageFlow meet at ReceiveTask Combine queues");
        check(rrCfg.contains("Define Duplicate { SendDup_PlaceOrder  NotifyBuyer }") && rrCfg.contains("NotifyBuyer TargetComponentList { MsgFlow_ShipRep }"), "Message IntermediateThrowEvent Duplicate");
        check(rrCfg.contains("Define Group { Pool_P_Buyer  Pool_P_Vendor }"), "Multi-pool Pool groups emitted");
        check(rrCfg.contains("BuyerStart Position { 0.0 0.0 0.0 m }") && rrCfg.contains("VendorStart Position { 12.0 -6.0 0.0 m }")
            && rrCfg.contains("VendorEnd Position { 24.0 -6.0 0.0 m }") && rrCfg.contains("MsgQueue_ReceiveShipment Position { 15.0 -1.8 0.0 m }"), "Pools separated horizontally and vertically without MsgQueue overlap");
        check(rrCfg.contains("MsgFlow_OrderReq LineColour { SteelBlue }")
            && rrCfg.contains("NotifyBuyer NextComponent { VendorEnd }")
            && !rrCfg.contains("Conveyor_"), "MessageFlow styling kept while zero-delay SequenceFlow conveyors omitted");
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
        try { BpsimInput.apply(mfFix.r, msgStartBpsimXml, root.resolve("com.yourorg.models/model/BPSim-2.0.xsd"), "s1"); }
        catch (IllegalArgumentException ex) { check(ex.getMessage().contains("Message StartEvent cannot have BPSim"), ex.getMessage()); rejected = true; }
        check(rejected, "Message StartEvent with BPSim InterTriggerTimer must be rejected");

        // 5. Dashboard BpsimDisplay widgets (Graph, BarGauge, BooleanIndicator, DataSource Text)
        Fixture dispFix = new Fixture("slice5-displays");
        EObject dDefs = dispFix.r.getContents().get(0);
        EObject dStart = dispFix.node("StartEvent", "Start");
        set(dStart, "InterArrivalTime", 5.0);
        EObject dWork = dispFix.node("Task", "Work");
        set(dWork, "Time", 3.0);
        EObject dEnd = dispFix.node("EndEvent", "End");
        dispFix.flow(dStart, dWork, "df1"); dispFix.flow(dWork, dEnd, "df2");

        EObject gDisp = create(dispFix.p, "BpsimDisplay");
        set(gDisp, "id", "QueueGraph"); set(gDisp, "name", "QueueGraph");
        set(gDisp, "kind", "GRAPH"); set(gDisp, "title", "Queue Lengths");
        EObject gx1 = create(dispFix.p, "BpsimExpression"); set(gx1, "body", "[Queue_Work].QueueLength");
        EObject gx2 = create(dispFix.p, "BpsimExpression"); set(gx2, "body", "[Work].Utilisation");
        list(gDisp, "expressions").addAll(List.of(gx1, gx2));

        EObject bDisp = create(dispFix.p, "BpsimDisplay");
        set(bDisp, "id", "UtilGauge"); set(bDisp, "name", "UtilGauge");
        set(bDisp, "kind", "BAR_GAUGE"); set(bDisp, "expression", "[Work].Utilisation");

        EObject indDisp = create(dispFix.p, "BpsimDisplay");
        set(indDisp, "id", "ActiveInd"); set(indDisp, "name", "ActiveInd");
        set(indDisp, "kind", "BOOLEAN_INDICATOR"); set(indDisp, "expression", "![Work].Maintenance");
        set(indDisp, "trueColour", "LimeGreen"); set(indDisp, "falseColour", "Red");

        EObject txtDisp = create(dispFix.p, "BpsimDisplay");
        set(txtDisp, "id", "SummaryText"); set(txtDisp, "name", "SummaryText");
        set(txtDisp, "kind", "TEXT"); set(txtDisp, "expression", "format(\"W=%.0f\", [Work].NumberProcessed)");
        set(txtDisp, "format", "%s");

        list(dDefs, "displays").addAll(List.of(gDisp, bDisp, indDisp, txtDisp));
        Path dispBpmn = work.resolve("displays.bpmn.xmi");
        dispFix.r.setURI(Main.uri(dispBpmn)); dispFix.r.save(Collections.emptyMap());
        Path dispOut = work.resolve("displays-out");
        Main.main(new String[]{dispBpmn.toString(), dispOut.toString(), root.toString(), "120"});
        String dispCfg = Files.readString(Path.of(dispOut + ".cfg"));
        cfgReferences(dispCfg);
        check(dispCfg.contains("Define Graph { QueueGraph }") && dispCfg.contains("QueueGraph Title { 'Queue Lengths' }"), "Graph display emitted");
        check(dispCfg.contains("Define BarGauge { UtilGauge }") && dispCfg.contains("UtilGauge DataSource { '[Work].Utilisation' }"), "BarGauge display emitted");
        check(dispCfg.contains("Define BooleanIndicator { ActiveInd }") && dispCfg.contains("ActiveInd TrueColour { LimeGreen }"), "BooleanIndicator display emitted");
        check(dispCfg.contains("SummaryText DataSource {") && dispCfg.contains("SummaryText Format { '%s' }"), "DataSource-backed Text display emitted");
        check(dispCfg.contains("QueueGraph Position { 0.0 14.0 0.0 m }") && dispCfg.contains("SummaryText Position { 21.0 14.0 0.0 m }"), "Dashboard displays laid out on y = 14.0 row");
        Path rtDisp = work.resolve("rt-displays.cfg");
        new M2T().exportToConfig(Main.resourceSet(root).getResource(Main.uri(Path.of(dispOut + ".jaamsim.xmi")), true), Main.uri(rtDisp));
        check(Files.readString(rtDisp).equals(dispCfg), "Dashboard displays round-trip CFG equality");
    }
}
