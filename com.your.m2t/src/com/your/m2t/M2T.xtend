package com.your.m2t

import java.nio.charset.StandardCharsets
import java.util.ArrayList
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.List
import org.eclipse.emf.common.util.URI
import org.eclipse.emf.ecore.EObject
import org.eclipse.emf.ecore.resource.Resource

import static com.your.m2t.CfgHelpers.*

/** Reflective exporter: accepts both generated and dynamic EMF objects. */
class M2T {
  val nameMap = new LinkedHashMap<EObject, String>
  val usedNames = new LinkedHashSet<String>
  val types = #["FileToVector", "FileToMatrix", "TimeSeries", "TimeSeriesThreshold", "SimEntity", "EntityContainer", "Resource", "ResourcePool", "ResourceUnit", "DowntimeEntity", "SignalThreshold", "ExpressionThreshold", "ExpressionStatistics", "ExpressionLogger", "Group", "Text", "Graph", "BarGauge", "BooleanIndicator", "SubModel", "SubModelStart", "SubModelEnd", "EntityGenerator", "EntityConveyor", "EntityDelay", "Branch", "Duplicate", "Combine", "Assemble", "Pack", "Unpack", "AddTo", "RemoveFrom", "Queue", "Server", "EntityProcessor", "Seize", "Release", "Assign", "Statistics", "EntityLogger", "EntitySignal", "EntityGate", "EntitySink"]

  def void exportToConfig(Resource model, URI outputUri) {
    nameMap.clear
    usedNames.clear
    usedNames.addAll(#["Simulation", "Axis", "Grid100x100", "XY-Grid", "XYZ-Axis", "Clock", "Title", "View1"])
    usedNames.addAll(types)
    usedNames.addAll(#["Entity", "DisplayEntity", "ColladaModel", "OverlayClock", "OverlayText", "View",
      "EntityLabel", "ShapeModel",
      "ExpressionEntity", "UniformDistribution", "TriangularDistribution", "NormalDistribution",
      "ExponentialDistribution", "NonStatExponentialDist", "ErlangDistribution", "GammaDistribution", "BetaDistribution",
      "WeibullDistribution", "LogNormalDistribution", "LogLogisticDistribution", "DiscreteDistribution",
      "ContinuousDistribution"])
    val all = model.allContents.toIterable.toList
    val roots = all.filter[eClass.name == "SimulationModel"].toList
    if (roots.size != 1) throw new IllegalArgumentException("Expected one SimulationModel")
    // Reject unsupported semantic objects before opening/truncating the destination.
    for (e : all) {
      if (!types.contains(e.eClass.name) && !#["SimulationModel", "Simulation", "Point3D", "Distribution", "DistributionParameter", "Attribute", "CustomOutput", "Expression"].contains(e.eClass.name))
        throw new IllegalArgumentException("No CFG handler for " + e.eClass.name)
    }
    val entities = all.filter[types.contains(eClass.name)].toList
    for (e : entities.filter[eContainer === null || eContainer.eClass.name != "SubModel"])
      nameMap.put(e, GuiEmitter.uniqueName("", sanitizeName(e), usedNames))
    for (e : entities.filter[eContainer !== null && eContainer.eClass.name == "SubModel"])
      nameMap.put(e, GuiEmitter.uniqueName(refName(e.eContainer, nameMap) + ".", sanitizeName(e), usedNames))
    val distributions = all.filter[eClass.name == "Distribution"].toList
    for (d : distributions) nameMap.put(d, GuiEmitter.uniqueName("", sanitizeName(d), usedNames))

    ModelValidator.validateDistributions(entities, distributions, nameMap)
    for (e : entities) ModelValidator.validateEntity(e, nameMap)

    val plan = LayoutEngine.compute(entities, nameMap)
    val text = new StringBuilder("RecordEdits\n\n")
    for (type : types) {
      val elements = entities.filter[eClass.name == type].toList
      if (!elements.empty) text.append("Define " + type + " { " + elements.map[nameMap.get(it)].join("  ") + " }\n")
    }
    val distPositions = new ArrayList<List<Double>>
    for (d : distributions) {
      val distIdx = distributions.indexOf(d)
      DistributionEmitter.exportDistribution(text, d, distIdx + 1, distIdx, nameMap)
      distPositions.add(#[distIdx * 3.0, 10.0, 0.0])
    }
    val gui = GuiEmitter.prepareAndDefine(text, entities, distributions, plan, nameMap, usedNames)

    val simulation = value(roots.head, "simulation")
    if (simulation instanceof EObject) {
      val s = simulation
      duration(text, s, "runDuration", "RunDuration", "Simulation")
      duration(text, s, "initializationDuration", "InitializationDuration", "Simulation")
      line(text, "Simulation", "ExitAtStop", bool(value(s, "exitAtStop")))
      line(text, "Simulation", "GlobalSubstreamSeed", value(s, "globalSubstreamSeed"))
    }
    GuiEmitter.emitSimulationDefaults(text)

    for (e : entities) {
      emitEntityBody(text, e, entities, plan)
    }
    GuiEmitter.emitGuiSections(text, roots.head, gui, plan, distPositions)

    // URIConverter supports file:/ and Eclipse platform:/resource/ destinations.
    val out = model.resourceSet.URIConverter.createOutputStream(outputUri)
    try { out.write(text.toString.getBytes(StandardCharsets.UTF_8)) } finally { out.close }
  }

  private def void emitEntityBody(StringBuilder text, EObject e, List<EObject> entities, LayoutPlan plan) {
    val name = nameMap.get(e)
    text.append("\n# " + e.eClass.name + "\n")
    switch e.eClass.name {
      case "FileToVector",
      case "FileToMatrix": {
        line(text, name, "DataFile", quote(value(e, "fileName").toString.trim))
      }
      case "TimeSeries": {
        line(text, name, "UnitType", unitKeyword(value(e, "unitType")))
        line(text, name, "Value", value(e, "valueList").toString.trim)
        if (number(e, "cycleTime") > 0) duration(text, e, "cycleTime", "CycleTime", name)
      }
      case "TimeSeriesThreshold": {
        // UnitType must precede TimeSeries and MinOpenLimit in JaamSim CFG.
        line(text, name, "UnitType", unitKeyword(value(e, "unitType")))
        reference(text, e, "timeSeriesRef", "TimeSeries", nameMap)
        line(text, name, "MinOpenLimit", coordinate(e, "minOpenLimit"))
      }
      case "Resource": {
        line(text, name, "Capacity", intOrExpr(e, "capacityExpr", "capacity"))
      }
      case "ResourceUnit": {
        if (value(e, "resourcePool") !== null) reference(text, e, "resourcePool", "ResourcePool", nameMap)
        emitRefList(text, e, "immediateMaintenanceList", "ImmediateMaintenanceList", nameMap)
        emitRefList(text, e, "forcedMaintenanceList", "ForcedMaintenanceList", nameMap)
      }
      case "DowntimeEntity": {
        if (value(e, "intervalWorkingEntity") !== null)
          reference(text, e, "intervalWorkingEntity", "IntervalWorkingEntity", nameMap)
        if (value(e, "firstDowntimeDistribution") !== null || number(e, "firstDowntime") > 0)
          timeOrDist(text, e, "firstDowntime", "firstDowntimeDistribution", "FirstDowntime", name, nameMap)
        timeOrDist(text, e, "interval", "intervalDistribution", "Interval", name, nameMap)
        timeOrDist(text, e, "duration", "durationDistribution", "Duration", name, nameMap)
      }
      case "SignalThreshold": {
        line(text, name, "InitialState", bool(value(e, "initialState")))
      }
      case "ExpressionThreshold": {
        line(text, name, "OpenCondition", quote(value(e, "expression").toString.trim))
      }
      case "SubModel": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
      }
      case "SubModelStart": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
      }
      case "SubModelEnd": {
      }
      case "EntityGenerator": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        reference(text, e, "prototype", "PrototypeEntity", nameMap)
        timeOrDist(text, e, "firstArrivalTime", "firstArrivalDistribution", "FirstArrivalTime", name, nameMap)
        timeOrDist(text, e, "interArrivalTime", "interArrivalDistribution", "InterArrivalTime", name, nameMap)
        line(text, name, "EntitiesPerArrival", value(e, "entitiesPerArrival"))
        // Repository convention: maxNumber=0 means unlimited.
        if (number(e, "maxNumber") > 0) line(text, name, "MaxNumber", value(e, "maxNumber"))
      }
      case "EntityConveyor": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        exprOrTimeOrDist(text, e, "travelTimeExpr", "travelTime", "travelTimeDistribution", "TravelTime", name, nameMap)
      }
      case "EntityDelay": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        exprOrTimeOrDist(text, e, "durationExpr", "duration", "durationDistribution", "Duration", name, nameMap)
      }
      case "Server": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        reference(text, e, "waitQueue", "WaitQueue", nameMap)
        exprOrTimeOrDist(text, e, "serviceTimeExpr", "serviceTime", "serviceTimeDistribution", "ServiceTime", name, nameMap)
        emitRefList(text, e, "immediateMaintenanceList", "ImmediateMaintenanceList", nameMap)
        emitRefList(text, e, "forcedMaintenanceList", "ForcedMaintenanceList", nameMap)
        emitRefList(text, e, "operatingThresholdList", "OperatingThresholdList", nameMap)
      }
      case "EntityProcessor": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        reference(text, e, "waitQueue", "WaitQueue", nameMap)
        line(text, name, "Capacity", intOrExpr(e, "capacityExpr", "capacity"))
        exprOrTimeOrDist(text, e, "serviceTimeExpr", "duration", "serviceTimeDistribution", "ServiceTime", name, nameMap)
        val resList = value(e, "resourceList") as List<?>
        if (resList !== null && !resList.empty) {
          emitRefList(text, e, "resourceList", "ResourceList", nameMap)
          line(text, name, "NumberOfUnits", value(e, "numberOfUnits"))
        }
        emitRefList(text, e, "immediateMaintenanceList", "ImmediateMaintenanceList", nameMap)
        emitRefList(text, e, "forcedMaintenanceList", "ForcedMaintenanceList", nameMap)
        emitRefList(text, e, "operatingThresholdList", "OperatingThresholdList", nameMap)
      }
      case "Seize": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        reference(text, e, "waitQueue", "WaitQueue", nameMap)
        emitRefList(text, e, "resourceList", "ResourceList", nameMap)
        line(text, name, "NumberOfUnits", value(e, "numberOfUnits"))
        emitRefList(text, e, "operatingThresholdList", "OperatingThresholdList", nameMap)
      }
      case "Release": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        emitRefList(text, e, "resourceList", "ResourceList", nameMap)
        line(text, name, "NumberOfUnits", value(e, "numberOfUnits"))
      }
      case "Branch": {
        val targets = value(e, "nextComponentList") as List<?>
        line(text, name, "NextComponentList", targets.map[refName(it, nameMap)].join("  "))
        val dist = value(e, "choiceDistribution")
        line(text, name, "Choice", if (dist === null) quote(value(e, "choice").toString) else refName(dist, nameMap))
      }
      case "Duplicate": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        emitRefList(text, e, "targetComponentList", "TargetComponentList", nameMap)
      }
      case "Combine": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        emitRefList(text, e, "waitQueueList", "WaitQueueList", nameMap)
        duration(text, e, "duration", "ServiceTime", name)
        val m = value(e, "match")
        if (m instanceof String && !(m as String).trim.empty)
          line(text, name, "Match", quote((m as String).trim))
        line(text, name, "RetainAll", bool(value(e, "retainAll")))
      }
      case "Assemble": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        emitRefList(text, e, "waitQueueList", "WaitQueueList", nameMap)
        reference(text, e, "prototype", "PrototypeEntity", nameMap)
        duration(text, e, "duration", "ServiceTime", name)
      }
      case "EntitySignal": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        reference(text, e, "targetSignalThreshold", "TargetSignalThreshold", nameMap)
        line(text, name, "NewState", bool(value(e, "newState")))
      }
      case "EntityGate": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        reference(text, e, "waitQueue", "WaitQueue", nameMap)
        emitRefList(text, e, "operatingThresholdList", "OperatingThresholdList", nameMap)
      }
      case "Assign": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        val exprs = assignExpressions(e)
        line(text, name, "AttributeAssignmentList", exprs.map["{ " + quote(it) + " }"].join(" "))
      }
      case "Pack": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        reference(text, e, "waitQueue", "WaitQueue", nameMap)
        reference(text, e, "prototypeContainer", "PrototypeEntityContainer", nameMap)
        line(text, name, "NumberOfEntities", intOrExpr(e, "numberToPackExpr", "numberToPack"))
        exprOrTimeOrDist(text, e, "serviceTimeExpr", "serviceTime", "serviceTimeDistribution", "ServiceTime", name, nameMap)
        emitRefList(text, e, "operatingThresholdList", "OperatingThresholdList", nameMap)
      }
      case "Unpack": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        reference(text, e, "waitQueue", "WaitQueue", nameMap)
        exprOrTimeOrDist(text, e, "serviceTimeExpr", "serviceTime", "serviceTimeDistribution", "ServiceTime", name, nameMap)
        emitRefList(text, e, "operatingThresholdList", "OperatingThresholdList", nameMap)
      }
      case "AddTo": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        reference(text, e, "waitQueue", "WaitQueue", nameMap)
        reference(text, e, "containerQueue", "ContainerQueue", nameMap)
        line(text, name, "NumberOfEntities", value(e, "numberToAdd"))
        timeOrDist(text, e, "serviceTime", "serviceTimeDistribution", "ServiceTime", name, nameMap)
      }
      case "RemoveFrom": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        reference(text, e, "nextForContainers", "NextForContainers", nameMap)
        reference(text, e, "waitQueue", "WaitQueue", nameMap)
        line(text, name, "NumberOfEntities", value(e, "numberToRemove"))
        timeOrDist(text, e, "serviceTime", "serviceTimeDistribution", "ServiceTime", name, nameMap)
      }
      case "Statistics": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        line(text, name, "UnitType", unitKeyword(value(e, "unitType")))
        line(text, name, "SampleValue", quote(value(e, "sampleValue").toString.trim))
      }
      case "EntityLogger": {
        reference(text, e, "nextComponent", "NextComponent", nameMap)
        line(text, name, "IncludeInitialization", bool(value(e, "includeInitialization")))
        val ds = exprBodies(e, "dataSources")
        line(text, name, "DataSource", ds.map["{ " + quote(it) + " }"].join(" "))
      }
      case "ExpressionStatistics": {
        line(text, name, "UnitType", unitKeyword(value(e, "unitType")))
        line(text, name, "DataSource", quote(value(e, "expression").toString.trim))
      }
      case "ExpressionLogger": {
        if (number(e, "interval") > 0) duration(text, e, "interval", "Interval", name)
        line(text, name, "IncludeInitialization", bool(value(e, "includeInitialization")))
        val traces = loggerTraces(e)
        line(text, name, "ValueTraceList", traces.map["{ " + quote(it) + " }"].join(" "))
      }
      case "Group": {
        emitRefList(text, e, "members", "List", nameMap)
      }
      case "Text": {
        val ds = value(e, "dataSource")
        if (ds instanceof String && !(ds as String).trim.empty) line(text, name, "DataSource", quote((ds as String).trim))
        line(text, name, "Format", quote(value(e, "text").toString.trim))
        if (number(e, "textHeight") > 0) line(text, name, "TextHeight", coordinate(e, "textHeight") + " m")
      }
      case "Graph": {
        val title = value(e, "graphTitle")
        if (title instanceof String && !(title as String).trim.empty) line(text, name, "Title", quote((title as String).trim))
        val ds = exprBodies(e, "dataSources")
        line(text, name, "DataSource", ds.map["{ " + quote(it) + " }"].join(" "))
      }
      case "BarGauge": {
        line(text, name, "DataSource", quote(value(e, "expression").toString.trim))
      }
      case "BooleanIndicator": {
        line(text, name, "DataSource", quote(value(e, "expression").toString.trim))
        val tc = value(e, "trueColour")
        if (tc instanceof String && !(tc as String).trim.empty) line(text, name, "TrueColour", (tc as String).trim)
        val fc = value(e, "falseColour")
        if (fc instanceof String && !(fc as String).trim.empty) line(text, name, "FalseColour", (fc as String).trim)
      }
      case "Queue": {
        val prio = value(e, "priority")
        if (prio instanceof String && !(prio as String).trim.empty)
          line(text, name, "Priority", quote((prio as String).trim))
        val qMatch = value(e, "match")
        if (qMatch instanceof String && !(qMatch as String).trim.empty)
          line(text, name, "Match", quote((qMatch as String).trim))
        // Emit false too: eIsSet cannot distinguish an explicit default-valued false.
        line(text, name, "FIFO", bool(value(e, "fifo")))
        if (value(e, "renegeTimeDistribution") !== null)
          line(text, name, "RenegeTime", refName(value(e, "renegeTimeDistribution"), nameMap))
        else if (value(e, "renegeDestination") !== null || (isSet(e, "renegeTime") && number(e, "renegeTime") > 0))
          duration(text, e, "renegeTime", "RenegeTime", name)
        val rCond = value(e, "renegeCondition")
        if (rCond instanceof String && !(rCond as String).trim.empty)
          line(text, name, "RenegeCondition", quote((rCond as String).trim))
        if (value(e, "renegeDestination") !== null) reference(text, e, "renegeDestination", "RenegeDestination", nameMap)
        if (number(e, "maxValidLength") > 0) line(text, name, "MaxValidLength", value(e, "maxValidLength"))
        if (number(e, "capacity") != 0)
          throw new IllegalArgumentException("Queue.capacity has no implemented JaamSim CFG equivalent; use maxValidLength explicitly")
      }
    }
    val eAttrs = value(e, "attributes") as List<EObject>
    if (eAttrs !== null && !eAttrs.empty) {
      val defs = eAttrs.map[
        val an = value(it, "name").toString.trim
        val init = value(it, "initValue") as EObject
        "{ " + an + "  " + value(init, "body").toString.trim + " }"
      ].join(" ")
      line(text, name, "AttributeDefinitionList", defs)
    }
    val eCos = value(e, "customOutputs") as List<EObject>
    if (eCos !== null && !eCos.empty) {
      val cols = eCos.map[
        val cn = value(it, "name").toString.trim
        val exp = value(it, "exp") as EObject
        "{ " + cn + "  " + quote(value(exp, "body").toString.trim) + "  " + unitKeyword(value(it, "unit")) + " }"
      ].join(" ")
      line(text, name, "CustomOutputList", cols)
    }
    if (e.eClass.name == "EntityConveyor") {
      val source = entities.findFirst[successors(it, entities).contains(e)]
      val target = value(e, "nextComponent") as EObject
      val start = if (source === null) plan.positions.get(e) else plan.positions.get(source)
      val end = plan.positions.get(target)
      val mid = LayoutEngine.conveyorMidpoint(source, target, start, end, plan.positions.get(e))
      // Points are in the model coordinate system, not relative to Position.
      line(text, name, "Points", "{ " + xyz(start) + " } { " + xyz(mid) + " } { " + xyz(end) + " }")
      if (name.startsWith("MsgFlow_")) line(text, name, "LineColour", "SteelBlue")
    } else if (e.eClass.name != "Group") line(text, name, "Position", xyz(plan.positions.get(e)))
    if (e.eClass.name != "Group") {
      for (feature : #["size", "orientation"]) {
        val point = value(e, feature)
        if (point instanceof EObject)
          line(text, name, if (feature == "size") "Size" else "Orientation",
            coordinate(point, "x") + " " + coordinate(point, "y") + " " + coordinate(point, "z") + if (feature == "size") " m" else " deg")
      }
    }
  }
}
