package com.your.m2t

import java.nio.charset.StandardCharsets
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.List
import java.util.ArrayList
import org.eclipse.emf.common.util.URI
import org.eclipse.emf.ecore.EObject
import org.eclipse.emf.ecore.resource.Resource

/** Reflective exporter: accepts both generated and dynamic EMF objects. */
class M2T {
  val nameMap = new LinkedHashMap<EObject, String>
  val usedNames = new LinkedHashSet<String>
  val bandMeta = new ArrayList<LinkedHashMap<String, Object>>
  val subModelBandMeta = new ArrayList<LinkedHashMap<String, Object>>
  val types = #["SimEntity", "EntityContainer", "Resource", "ResourcePool", "ResourceUnit", "DowntimeEntity", "SignalThreshold", "ExpressionThreshold", "ExpressionStatistics", "ExpressionLogger", "Group", "Text", "SubModel", "SubModelStart", "SubModelEnd", "EntityGenerator", "EntityConveyor", "EntityDelay", "Branch", "Duplicate", "Combine", "Assemble", "Pack", "Unpack", "AddTo", "RemoveFrom", "Queue", "Server", "EntityProcessor", "Seize", "Release", "Assign", "Statistics", "EntityLogger", "EntitySignal", "EntityGate", "EntitySink"]

  def void exportToConfig(Resource model, URI outputUri) {
    nameMap.clear
    usedNames.clear
    bandMeta.clear
    subModelBandMeta.clear
    usedNames.addAll(#["Simulation", "Axis", "Grid100x100", "XY-Grid", "XYZ-Axis", "Clock", "Title", "View1"])
    usedNames.addAll(types)
    usedNames.addAll(#["Entity", "DisplayEntity", "ColladaModel", "OverlayClock", "OverlayText", "View",
      "EntityLabel", "ShapeModel",
      "ExpressionEntity", "TimeSeries", "UniformDistribution", "TriangularDistribution", "NormalDistribution",
      "ExponentialDistribution", "ErlangDistribution", "GammaDistribution", "BetaDistribution",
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
      nameMap.put(e, uniqueName("", sanitizeName(e)))
    for (e : entities.filter[eContainer !== null && eContainer.eClass.name == "SubModel"])
      nameMap.put(e, uniqueName(refName(e.eContainer) + ".", sanitizeName(e)))
    val distributions = all.filter[eClass.name == "Distribution"].toList
    for (d : distributions) nameMap.put(d, uniqueName("", sanitizeName(d)))
    for (d : distributions) {
      val branchRefs = entities.filter[eClass.name == "Branch" && value(it, "choiceDistribution") === d].size
      val distRefCount = branchRefs
        + entities.filter[eClass.name == "EntityGenerator" && (value(it, "firstArrivalDistribution") === d || value(it, "interArrivalDistribution") === d)].size
        + entities.filter[eClass.name == "Server" && value(it, "serviceTimeDistribution") === d].size
        + entities.filter[eClass.name == "EntityProcessor" && value(it, "serviceTimeDistribution") === d].size
        + entities.filter[#{"Pack", "Unpack", "AddTo", "RemoveFrom"}.contains(eClass.name) && value(it, "serviceTimeDistribution") === d].size
        + entities.filter[eClass.name == "EntityConveyor" && value(it, "travelTimeDistribution") === d].size
        + entities.filter[eClass.name == "EntityDelay" && value(it, "durationDistribution") === d].size
        + entities.filter[eClass.name == "Queue" && value(it, "renegeTimeDistribution") === d].size
        + entities.filter[eClass.name == "DowntimeEntity" && (value(it, "firstDowntimeDistribution") === d || value(it, "intervalDistribution") === d || value(it, "durationDistribution") === d)].size
      if (distRefCount == 0)
        throw new IllegalArgumentException("Each exported distribution must be referenced by a supported component")
      if (branchRefs > 1)
        throw new IllegalArgumentException("Each exported branch distribution must belong to one branch")
    }
    for (e : entities) validate(e)
    val positions = layout(entities)
    val text = new StringBuilder("RecordEdits\n\n")
    for (type : types) {
      val elements = entities.filter[eClass.name == type].toList
      if (!elements.empty) text.append("Define " + type + " { " + elements.map[nameMap.get(it)].join("  ") + " }\n")
    }
    val distPositions = new ArrayList<List<Double>>
    for (d : distributions) {
      val distIdx = distributions.indexOf(d)
      exportDistribution(text, d, distIdx + 1, distIdx)
      distPositions.add(#[distIdx * 3.0, 10.0, 0.0])
    }
    val showBands = bandMeta.size >= 2 || !subModelBandMeta.empty
    var String evenModelName = null
    var String oddModelName = null
    var String subModelBandModelName = null
    val bandBgEntries = new ArrayList<List<Object>>
    val bandTitleEntries = new ArrayList<List<Object>>
    if (showBands) {
      evenModelName = uniqueName("", "SwimlaneModel_Even")
      oddModelName = uniqueName("", "SwimlaneModel_Odd")
      if (!subModelBandMeta.empty) subModelBandModelName = uniqueName("", "SubModelBandModel")
      val allBands = new ArrayList<LinkedHashMap<String, Object>>
      allBands.addAll(bandMeta)
      allBands.addAll(subModelBandMeta)
      val bMinX = allBands.filter[bmBoolean(it, "hasNodes")].map[bmDouble(it, "minX")].min
      val bMaxX = allBands.filter[bmBoolean(it, "hasNodes")].map[bmDouble(it, "maxX")].max
      val bandWidth = Math.max(12.0, (bMaxX - bMinX) + 8.0)
      val bandCenterX = (bMinX + bMaxX) / 2.0 - 1.35
      val titleX = bMinX - 3.0
      for (i : 0 ..< allBands.size) {
        val bm = allBands.get(i)
        val minYVal = bmDouble(bm, "minY")
        val maxYVal = bmDouble(bm, "maxY")
        val baseYVal = bmDouble(bm, "baseY")
        val spanY = Math.max(0.0, maxYVal - minYVal)
        val bandHeight = Math.max(4.6, spanY + 2.8)
        val bandCenterY = if (bmBoolean(bm, "hasNodes")) (minYVal + maxYVal) / 2.0 else baseYVal
        val bgName = uniqueName("", "SwimlaneBg_" + (i + 1))
        val titleName = uniqueName("", "SwimlaneTitle_" + (i + 1))
        val modelRef = if (bmBoolean(bm, "isSubModel")) subModelBandModelName else if (i % 2 == 0) evenModelName else oddModelName
        bandBgEntries.add(#[bgName, modelRef, bandCenterX, bandCenterY, bandWidth, bandHeight])
        bandTitleEntries.add(#[titleName, bm.get("label").toString, titleX, bandCenterY])
      }
      val shapeModels = new ArrayList<String>
      shapeModels.add(evenModelName)
      shapeModels.add(oddModelName)
      if (subModelBandModelName !== null) shapeModels.add(subModelBandModelName)
      text.append("Define ShapeModel { " + shapeModels.join("  ") + " }\n")
      text.append("Define Text { " + bandTitleEntries.map[get(0).toString].join("  ") + " }\n")
    }
    val labelEntries = new ArrayList<List<String>>
    for (e : entities) {
      if (!#{"Group", "EntityConveyor", "Text"}.contains(e.eClass.name)) {
        val targetName = nameMap.get(e)
        labelEntries.add(#[allocLabelName(targetName), targetName])
      }
    }
    for (d : distributions) {
      val targetName = nameMap.get(d)
      labelEntries.add(#[allocLabelName(targetName), targetName])
    }
    if (!labelEntries.empty) {
      text.append("Define EntityLabel { " + labelEntries.map[get(0)].join("  ") + " }\n")
    }
    val hudSpecs = buildKpiHud(entities)
    text.append("Define ColladaModel { Axis Grid100x100 }\n")
    val dispEntities = new ArrayList<String>
    dispEntities.addAll(bandBgEntries.map[get(0).toString])
    dispEntities.addAll(#["XY-Grid", "XYZ-Axis"])
    text.append("Define DisplayEntity { " + dispEntities.join("  ") + " }\n")
    val overlays = new ArrayList<String>
    overlays.add("Title")
    overlays.addAll(hudSpecs.map[get(0)])
    text.append("Define OverlayClock { Clock }\nDefine OverlayText { " + overlays.join("  ") + " }\nDefine View { View1 }\n\n")
    val simulation = value(roots.head, "simulation")
    if (simulation instanceof EObject) {
      val s = simulation
      duration(text, s, "runDuration", "RunDuration", "Simulation")
      duration(text, s, "initializationDuration", "InitializationDuration", "Simulation")
      line(text, "Simulation", "ExitAtStop", bool(value(s, "exitAtStop")))
      line(text, "Simulation", "GlobalSubstreamSeed", value(s, "globalSubstreamSeed"))
    }
    line(text, "Simulation", "PrintReport", "TRUE")
    line(text, "Simulation", "RealTime", "TRUE")
    line(text, "Simulation", "SnapToGrid", "TRUE")
    line(text, "Simulation", "ShowLabels", "TRUE")
    line(text, "Simulation", "ShowSubModels", "TRUE")
    line(text, "Simulation", "ShowReferences", "FALSE")
    line(text, "Simulation", "ShowEntityFlow", "TRUE")
    line(text, "Simulation", "ShowModelBuilder", "TRUE")
    line(text, "Simulation", "ShowObjectSelector", "TRUE")
    line(text, "Simulation", "ShowInputEditor", "TRUE")
    line(text, "Simulation", "ShowOutputViewer", "TRUE")
    line(text, "Simulation", "ShowPropertyViewer", "FALSE")
    line(text, "Simulation", "ShowLogViewer", "FALSE")
    for (e : entities) {
      val name = nameMap.get(e)
      text.append("\n# " + e.eClass.name + "\n")
      switch e.eClass.name {
        case "Resource": {
          line(text, name, "Capacity", value(e, "capacity"))
        }
        case "ResourceUnit": {
          reference(text, e, "resourcePool", "ResourcePool")
          emitRefList(text, e, "immediateMaintenanceList", "ImmediateMaintenanceList")
          emitRefList(text, e, "forcedMaintenanceList", "ForcedMaintenanceList")
        }
        case "DowntimeEntity": {
          if (value(e, "firstDowntimeDistribution") !== null || number(e, "firstDowntime") > 0)
            timeOrDist(text, e, "firstDowntime", "firstDowntimeDistribution", "FirstDowntime", name)
          timeOrDist(text, e, "interval", "intervalDistribution", "Interval", name)
          timeOrDist(text, e, "duration", "durationDistribution", "Duration", name)
        }
        case "SignalThreshold": {
          line(text, name, "InitialState", bool(value(e, "initialState")))
        }
        case "ExpressionThreshold": {
          line(text, name, "OpenCondition", quote(value(e, "expression").toString.trim))
        }
        case "SubModel": {
          reference(text, e, "nextComponent", "NextComponent")
        }
        case "SubModelStart": {
          reference(text, e, "nextComponent", "NextComponent")
        }
        case "SubModelEnd": {
        }
        case "EntityGenerator": {
          reference(text, e, "nextComponent", "NextComponent")
          reference(text, e, "prototype", "PrototypeEntity")
          timeOrDist(text, e, "firstArrivalTime", "firstArrivalDistribution", "FirstArrivalTime", name)
          timeOrDist(text, e, "interArrivalTime", "interArrivalDistribution", "InterArrivalTime", name)
          line(text, name, "EntitiesPerArrival", value(e, "entitiesPerArrival"))
          // Repository convention: maxNumber=0 means unlimited.
          if (number(e, "maxNumber") > 0) line(text, name, "MaxNumber", value(e, "maxNumber"))
        }
        case "EntityConveyor": {
          reference(text, e, "nextComponent", "NextComponent")
          timeOrDist(text, e, "travelTime", "travelTimeDistribution", "TravelTime", name)
        }
        case "EntityDelay": {
          reference(text, e, "nextComponent", "NextComponent")
          timeOrDist(text, e, "duration", "durationDistribution", "Duration", name)
        }
        case "Server": {
          reference(text, e, "nextComponent", "NextComponent")
          reference(text, e, "waitQueue", "WaitQueue")
          timeOrDist(text, e, "serviceTime", "serviceTimeDistribution", "ServiceTime", name)
          emitRefList(text, e, "immediateMaintenanceList", "ImmediateMaintenanceList")
          emitRefList(text, e, "forcedMaintenanceList", "ForcedMaintenanceList")
        }
        case "EntityProcessor": {
          reference(text, e, "nextComponent", "NextComponent")
          reference(text, e, "waitQueue", "WaitQueue")
          line(text, name, "Capacity", value(e, "capacity"))
          timeOrDist(text, e, "duration", "serviceTimeDistribution", "ServiceTime", name)
          val resList = value(e, "resourceList") as List<?>
          if (resList !== null && !resList.empty) {
            emitRefList(text, e, "resourceList", "ResourceList")
            line(text, name, "NumberOfUnits", value(e, "numberOfUnits"))
          }
          emitRefList(text, e, "immediateMaintenanceList", "ImmediateMaintenanceList")
          emitRefList(text, e, "forcedMaintenanceList", "ForcedMaintenanceList")
        }
        case "Seize": {
          reference(text, e, "nextComponent", "NextComponent")
          reference(text, e, "waitQueue", "WaitQueue")
          emitRefList(text, e, "resourceList", "ResourceList")
          line(text, name, "NumberOfUnits", value(e, "numberOfUnits"))
        }
        case "Release": {
          reference(text, e, "nextComponent", "NextComponent")
          emitRefList(text, e, "resourceList", "ResourceList")
          line(text, name, "NumberOfUnits", value(e, "numberOfUnits"))
        }
        case "Branch": {
          val targets = value(e, "nextComponentList") as List<?>
          line(text, name, "NextComponentList", targets.map[refName(it)].join("  "))
          val dist = value(e, "choiceDistribution")
          line(text, name, "Choice", if (dist === null) quote(value(e, "choice").toString) else refName(dist))
        }
        case "Duplicate": {
          reference(text, e, "nextComponent", "NextComponent")
          emitRefList(text, e, "targetComponentList", "TargetComponentList")
        }
        case "Combine": {
          reference(text, e, "nextComponent", "NextComponent")
          emitRefList(text, e, "waitQueueList", "WaitQueueList")
          duration(text, e, "duration", "ServiceTime", name)
          val m = value(e, "match")
          if (m instanceof String && !(m as String).trim.empty)
            line(text, name, "Match", quote((m as String).trim))
          line(text, name, "RetainAll", bool(value(e, "retainAll")))
        }
        case "Assemble": {
          reference(text, e, "nextComponent", "NextComponent")
          emitRefList(text, e, "waitQueueList", "WaitQueueList")
          reference(text, e, "prototype", "PrototypeEntity")
          duration(text, e, "duration", "ServiceTime", name)
        }
        case "EntitySignal": {
          reference(text, e, "nextComponent", "NextComponent")
          reference(text, e, "targetSignalThreshold", "TargetSignalThreshold")
          line(text, name, "NewState", bool(value(e, "newState")))
        }
        case "EntityGate": {
          reference(text, e, "nextComponent", "NextComponent")
          reference(text, e, "waitQueue", "WaitQueue")
          emitRefList(text, e, "operatingThresholdList", "OperatingThresholdList")
        }
        case "Assign": {
          reference(text, e, "nextComponent", "NextComponent")
          val exprs = assignExpressions(e)
          line(text, name, "AttributeAssignmentList", exprs.map["{ " + quote(it) + " }"].join(" "))
        }
        case "Pack": {
          reference(text, e, "nextComponent", "NextComponent")
          reference(text, e, "waitQueue", "WaitQueue")
          reference(text, e, "prototypeContainer", "PrototypeEntityContainer")
          line(text, name, "NumberOfEntities", value(e, "numberToPack"))
          timeOrDist(text, e, "serviceTime", "serviceTimeDistribution", "ServiceTime", name)
        }
        case "Unpack": {
          reference(text, e, "nextComponent", "NextComponent")
          reference(text, e, "waitQueue", "WaitQueue")
          timeOrDist(text, e, "serviceTime", "serviceTimeDistribution", "ServiceTime", name)
        }
        case "AddTo": {
          reference(text, e, "nextComponent", "NextComponent")
          reference(text, e, "waitQueue", "WaitQueue")
          reference(text, e, "containerQueue", "ContainerQueue")
          line(text, name, "NumberOfEntities", value(e, "numberToAdd"))
          timeOrDist(text, e, "serviceTime", "serviceTimeDistribution", "ServiceTime", name)
        }
        case "RemoveFrom": {
          reference(text, e, "nextComponent", "NextComponent")
          reference(text, e, "nextForContainers", "NextForContainers")
          reference(text, e, "waitQueue", "WaitQueue")
          line(text, name, "NumberOfEntities", value(e, "numberToRemove"))
          timeOrDist(text, e, "serviceTime", "serviceTimeDistribution", "ServiceTime", name)
        }
        case "Statistics": {
          reference(text, e, "nextComponent", "NextComponent")
          line(text, name, "UnitType", unitKeyword(value(e, "unitType")))
          line(text, name, "SampleValue", quote(value(e, "sampleValue").toString.trim))
        }
        case "EntityLogger": {
          reference(text, e, "nextComponent", "NextComponent")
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
          emitRefList(text, e, "members", "List")
        }
        case "Text": {
          line(text, name, "Format", quote(value(e, "text").toString.trim))
          if (number(e, "textHeight") > 0) line(text, name, "TextHeight", coordinate(e, "textHeight") + " m")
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
            line(text, name, "RenegeTime", refName(value(e, "renegeTimeDistribution")))
          else if (value(e, "renegeDestination") !== null || (isSet(e, "renegeTime") && number(e, "renegeTime") > 0))
            duration(text, e, "renegeTime", "RenegeTime", name)
          val rCond = value(e, "renegeCondition")
          if (rCond instanceof String && !(rCond as String).trim.empty)
            line(text, name, "RenegeCondition", quote((rCond as String).trim))
          if (value(e, "renegeDestination") !== null) reference(text, e, "renegeDestination", "RenegeDestination")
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
        val start = if (source === null) positions.get(e) else positions.get(source)
        val end = positions.get(target)
        val mid = if (source !== null && target !== null && start !== null && end !== null) {
          if (Math.abs(start.get(1) - end.get(1)) < 1e-6) {
            if (end.get(0) > start.get(0)) #[(start.get(0) + end.get(0)) / 2.0, start.get(1), 0.0]
            else #[(start.get(0) + end.get(0)) / 2.0, start.get(1) - 1.8, 0.0]
          } else {
            #[(start.get(0) + end.get(0)) / 2.0, (start.get(1) + end.get(1)) / 2.0, 0.0]
          }
        } else positions.get(e)
        // Points are in the model coordinate system, not relative to Position.
        line(text, name, "Points", "{ " + xyz(start) + " } { " + xyz(mid) + " } { " + xyz(end) + " }")
        if (name.startsWith("MsgFlow_")) line(text, name, "LineColour", "SteelBlue")
      } else if (e.eClass.name != "Group") line(text, name, "Position", xyz(positions.get(e)))
      if (e.eClass.name != "Group") {
        for (feature : #["size", "orientation"]) {
          val point = value(e, feature)
          if (point instanceof EObject)
            line(text, name, if (feature == "size") "Size" else "Orientation",
              coordinate(point, "x") + " " + coordinate(point, "y") + " " + coordinate(point, "z") + if (feature == "size") " m" else " deg")
        }
      }
    }
    if (showBands) {
      text.append("\n# Swimlane Graphics\n")
      line(text, evenModelName, "Shape", "RECTANGLE")
      line(text, evenModelName, "Filled", "TRUE")
      line(text, evenModelName, "FillColour", "240 246 252")
      line(text, evenModelName, "Outlined", "TRUE")
      line(text, evenModelName, "LineColour", "180 198 220")
      line(text, evenModelName, "LineWidth", "1")
      line(text, oddModelName, "Shape", "RECTANGLE")
      line(text, oddModelName, "Filled", "TRUE")
      line(text, oddModelName, "FillColour", "246 247 249")
      line(text, oddModelName, "Outlined", "TRUE")
      line(text, oddModelName, "LineColour", "195 202 212")
      line(text, oddModelName, "LineWidth", "1")
      if (subModelBandModelName !== null) {
        line(text, subModelBandModelName, "Shape", "RECTANGLE")
        line(text, subModelBandModelName, "Filled", "TRUE")
        line(text, subModelBandModelName, "FillColour", "254 250 236")
        line(text, subModelBandModelName, "Outlined", "TRUE")
        line(text, subModelBandModelName, "LineColour", "215 195 140")
        line(text, subModelBandModelName, "LineWidth", "1")
      }
      for (bg : bandBgEntries) {
        val bgN = bg.get(0).toString
        line(text, bgN, "DisplayModel", bg.get(1))
        line(text, bgN, "Position", bg.get(2) + " " + bg.get(3) + " -0.1 m")
        line(text, bgN, "Size", bg.get(4) + " " + bg.get(5) + " 0.0 m")
        line(text, bgN, "Movable", "FALSE")
      }
      for (bt : bandTitleEntries) {
        val tN = bt.get(0).toString
        val lblTxt = sanitizeCfgText(bt.get(1).toString, "Swimlane")
        line(text, tN, "Format", "'" + lblTxt + "'")
        line(text, tN, "TextHeight", "0.5 m")
        line(text, tN, "FontStyle", "BOLD")
        line(text, tN, "FontColour", "25 55 109")
        line(text, tN, "Position", bt.get(2) + " " + bt.get(3) + " 0.0 m")
      }
    }
    if (!labelEntries.empty) {
      text.append("\n# Entity Labels\n")
      for (le : labelEntries) {
        val lName = le.get(0)
        val tName = le.get(1)
        line(text, lName, "Position", "0.0 -0.65 0.0 m")
        line(text, lName, "TextHeight", "0.25 m")
        line(text, lName, "RelativeEntity", tName)
        line(text, lName, "Show", "TRUE")
        line(text, lName, "TargetEntity", tName)
      }
    }
    text.append("\nAxis ColladaFile { <res>/shapes/axis_text.dae }\n")
    text.append("Grid100x100 ColladaFile { <res>/shapes/grid100x100.dae }\n")
    text.append("XY-Grid Description { 'Grid for the X-Y plane (100 m x 100 m)' }\n")
    text.append("XY-Grid Size { 100 100 m }\n")
    text.append("XY-Grid DisplayModel { Grid100x100 }\nXY-Grid Show { FALSE }\nXY-Grid Movable { FALSE }\n")
    text.append("XYZ-Axis Description { 'Unit vectors' }\n")
    text.append("XYZ-Axis Size { 1.125 1.157 1.127 m }\n")
    text.append("XYZ-Axis DisplayModel { Axis }\nXYZ-Axis Show { FALSE }\nXYZ-Axis Movable { FALSE }\n")
    text.append("Clock Description { 'Simulation date and time' }\n")
    text.append("Clock ScreenPosition { 15 15 }\nClock AlignBottom { TRUE }\nClock TextHeight { 10 }\nClock FontColour { gray20 }\nClock FontStyle { ITALIC }\nClock DateFormat { 'yyyy-MMM-dd HH:mm:ss.SSS' }\n")
    val rawTitle = value(roots.head, "name")
    val modelTitle = if (rawTitle !== null && !rawTitle.toString.trim.empty && rawTitle.toString.trim != "SimModel")
      sanitizeCfgText(rawTitle.toString, "BPMN Simulation") else "BPMN Simulation"
    text.append("Title Description { 'Title for the simulation model' }\n")
    text.append("Title ScreenPosition { 15 15 }\nTitle Format { '" + modelTitle + "' }\nTitle TextHeight { 18 }\nTitle FontColour { 150 23 46 }\nTitle FontStyle { BOLD }\n")
    for (i : 0 ..< hudSpecs.size) {
      val h = hudSpecs.get(i)
      val hName = h.get(0)
      val hKind = h.get(1)
      line(text, hName, "ScreenPosition", "15 " + (15 + i * 20))
      line(text, hName, "AlignRight", "TRUE")
      if (hKind == "HEADER") {
        line(text, hName, "Format", h.get(2))
        line(text, hName, "TextHeight", "13")
        line(text, hName, "FontColour", "150 23 46")
        line(text, hName, "FontStyle", "BOLD")
      } else {
        line(text, hName, "TextHeight", "11")
        line(text, hName, "FontColour", "gray20")
        line(text, hName, "DataSource", h.get(2))
        line(text, hName, "Format", h.get(3))
      }
    }
    val allXs = new ArrayList<Double>
    val allYs = new ArrayList<Double>
    for (p : positions.values) {
      allXs.add(p.get(0))
      allYs.add(p.get(1))
    }
    for (dp : distPositions) {
      allXs.add(dp.get(0))
      allYs.add(dp.get(1))
    }
    for (bt : bandTitleEntries) {
      allXs.add((bt.get(2) as Number).doubleValue)
      allYs.add((bt.get(3) as Number).doubleValue)
    }
    val minX = if (allXs.empty) 0.0 else allXs.min
    val maxX = if (allXs.empty) 0.0 else allXs.max
    val minY = if (allYs.empty) 0.0 else allYs.min
    val maxY = if (allYs.empty) 0.0 else allYs.max
    val centerX = (minX + maxX) / 2.0
    val centerY = (minY + maxY) / 2.0
    val camZ = Math.round(Math.max(18.0, Math.max((maxX - minX + 8.0) * 1.15, (maxY - minY + 6.0) * 2.15)) * 100.0) / 100.0
    line(text, "View1", "Description", "'Default view window'")
    line(text, "View1", "ViewCenter", centerX + " " + centerY + " 0 m")
    line(text, "View1", "ViewPosition", centerX + " " + centerY + " " + camZ + " m")
    text.append("View1 ShowWindow { TRUE }\nView1 Lock2D { TRUE }\nView1 SkyboxImage { <res>/images/sky_map_2048x1024.jpg }\n")
    // URIConverter supports file:/ and Eclipse platform:/resource/ destinations.
    val out = model.resourceSet.URIConverter.createOutputStream(outputUri)
    try { out.write(text.toString.getBytes(StandardCharsets.UTF_8)) } finally { out.close }
  }

  private def void exportDistribution(StringBuilder text, EObject d, int seed, int distIdx) {
    val name = refName(d)
    val distPos = (distIdx * 3.0) + " 10.0 0.0 m"
    val kind = value(d, "kind").toString
    val pMap = new LinkedHashMap<String, Double>
    for (p : value(d, "parameters") as List<EObject>) {
      pMap.put(value(p, "name").toString, coordinate(p, "value"))
    }
    val unitVal = value(d, "unit")
    val isDim = unitVal !== null && unitVal.toString == "DIMENSIONLESS"
    val unitKw = if (isDim) "DimensionlessUnit" else "TimeUnit"
    val uSuf = if (isDim) "" else " s"
    switch kind {
      case "DISCRETE": {
        if (!pMap.containsKey("value_0")) {
          val weights = probabilities(d)
          text.append("Define DiscreteDistribution { " + name + " }\n")
          line(text, name, "UnitType", "DimensionlessUnit")
          line(text, name, "RandomSeed", seed)
          line(text, name, "ValueList", (1..weights.size).join(" "))
          line(text, name, "ProbabilityList", weights.join(" "))
        } else {
          val vals = new ArrayList<String>
          val probs = new ArrayList<Double>
          var i = 0
          while (pMap.containsKey("value_" + i)) {
            vals.add(String.valueOf(pMap.get("value_" + i)))
            probs.add(pMap.get("prob_" + i))
            i++
          }
          if (vals.size < 2 || Math.abs(probs.fold(0.0, [a, b | a + b]) - 1.0) > 1e-9)
            throw new IllegalArgumentException("Discrete distribution probabilities must sum to 1: " + name)
          text.append("Define DiscreteDistribution { " + name + " }\n")
          line(text, name, "UnitType", unitKw)
          line(text, name, "RandomSeed", seed)
          line(text, name, "ValueList", vals.join(" ") + uSuf)
          line(text, name, "ProbabilityList", probs.join(" "))
        }
      }
      case "CONTINUOUS": {
        val vals = new ArrayList<String>
        val cumprobs = new ArrayList<Double>
        var i = 0
        while (pMap.containsKey("value_" + i)) {
          vals.add(String.valueOf(pMap.get("value_" + i)))
          cumprobs.add(pMap.get("cumprob_" + i))
          i++
        }
        if (vals.size < 2) throw new IllegalArgumentException("Continuous distribution requires at least 2 points: " + name)
        text.append("Define ContinuousDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "ValueList", vals.join(" ") + uSuf)
        line(text, name, "CumulativeProbabilityList", cumprobs.join(" "))
      }
      case "UNIFORM": {
        text.append("Define UniformDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "MinValue", reqParam(pMap, "minValue", name) + uSuf)
        line(text, name, "MaxValue", reqParam(pMap, "maxValue", name) + uSuf)
      }
      case "TRIANGULAR": {
        text.append("Define TriangularDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "MinValue", reqParam(pMap, "minValue", name) + uSuf)
        line(text, name, "Mode", reqParam(pMap, "mode", name) + uSuf)
        line(text, name, "MaxValue", reqParam(pMap, "maxValue", name) + uSuf)
      }
      case "NORMAL": {
        text.append("Define NormalDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "Mean", reqParam(pMap, "mean", name) + uSuf)
        line(text, name, "StandardDeviation", reqParam(pMap, "standardDeviation", name) + uSuf)
        if (pMap.containsKey("minValue")) line(text, name, "MinValue", pMap.get("minValue") + uSuf)
        if (pMap.containsKey("maxValue")) line(text, name, "MaxValue", pMap.get("maxValue") + uSuf)
      }
      case "EXPONENTIAL": {
        text.append("Define ExponentialDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "Mean", reqParam(pMap, "mean", name) + uSuf)
      }
      case "ERLANG": {
        text.append("Define ErlangDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "Mean", reqParam(pMap, "mean", name) + uSuf)
        line(text, name, "Shape", reqParam(pMap, "shape", name).intValue)
      }
      case "GAMMA": {
        text.append("Define GammaDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "Mean", reqParam(pMap, "mean", name) + uSuf)
        line(text, name, "Shape", reqParam(pMap, "shape", name))
      }
      case "BETA": {
        text.append("Define BetaDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "AlphaParam", reqParam(pMap, "alpha", name))
        line(text, name, "BetaParam", reqParam(pMap, "beta", name))
        line(text, name, "Scale", reqParam(pMap, "scale", name) + uSuf)
      }
      case "WEIBULL": {
        text.append("Define WeibullDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "Shape", reqParam(pMap, "shape", name))
        line(text, name, "Scale", reqParam(pMap, "scale", name) + uSuf)
      }
      case "LOGNORMAL": {
        text.append("Define LogNormalDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "Scale", reqParam(pMap, "scale", name) + uSuf)
        line(text, name, "NormalMean", reqParam(pMap, "normalMean", name))
        line(text, name, "NormalStandardDeviation", reqParam(pMap, "normalStandardDeviation", name))
      }
      case "LOGLOGISTIC": {
        text.append("Define LogLogisticDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "Scale", reqParam(pMap, "scale", name) + uSuf)
        line(text, name, "Shape", reqParam(pMap, "shape", name))
      }
      case "BINOMIAL": {
        val p = reqParam(pMap, "probability", name)
        val n = reqParam(pMap, "trials", name).intValue
        val scale = reqParam(pMap, "scale", name)
        val vals = new ArrayList<String>
        val probs = new ArrayList<Double>
        if (p <= 0.0) {
          vals.add(String.valueOf(0.0 * scale))
          probs.add(1.0)
        } else if (p >= 1.0) {
          vals.add(String.valueOf(n * scale))
          probs.add(1.0)
        } else {
          val logP = Math.log(p)
          val logQ = Math.log(1.0 - p)
          val logFactN = logFactorial(n)
          var sum = 0.0
          for (k : 0..n) {
            val pk = Math.exp(logFactN - logFactorial(k) - logFactorial(n - k) + k * logP + (n - k) * logQ)
            if (pk > 1e-12) {
              vals.add(String.valueOf(k * scale))
              probs.add(pk)
              sum += pk
            }
          }
          val total = sum
          val norm = new ArrayList<Double>
          for (pk : probs) norm.add(pk / total)
          probs.clear
          probs.addAll(norm)
        }
        text.append("Define DiscreteDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "ValueList", vals.join(" ") + uSuf)
        line(text, name, "ProbabilityList", probs.join(" "))
      }
      case "POISSON": {
        val lambda = reqParam(pMap, "mean", name)
        val scale = reqParam(pMap, "scale", name)
        val vals = new ArrayList<String>
        val probs = new ArrayList<Double>
        val logLambda = Math.log(lambda)
        val maxK = Math.min(10000, Math.max(50, Math.ceil(lambda + 10.0 * Math.sqrt(lambda) + 20.0) as int))
        var sum = 0.0
        for (k : 0..maxK) {
          val pk = Math.exp(-lambda + k * logLambda - logFactorial(k))
          if (pk > 1e-12) {
            vals.add(String.valueOf(k * scale))
            probs.add(pk)
            sum += pk
          }
        }
        if (probs.empty) throw new IllegalArgumentException("Poisson distribution produced no support: " + name)
        val total = sum
        val norm = probs.map[it / total].toList
        text.append("Define DiscreteDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "ValueList", vals.join(" ") + uSuf)
        line(text, name, "ProbabilityList", norm.join(" "))
      }
      default:
        throw new IllegalArgumentException("Unsupported distribution kind: " + kind)
    }
    line(text, name, "Position", distPos)
  }

  private def double reqParam(LinkedHashMap<String, Double> map, String key, String distName) {
    val v = map.get(key)
    if (v === null) throw new IllegalArgumentException("Missing parameter " + key + " on distribution " + distName)
    v
  }

  private def double logFactorial(int n) {
    var acc = 0.0
    var i = 2
    while (i <= n) {
      acc += Math.log(i)
      i++
    }
    acc
  }

  /** Breadth-first placement follows execution edges, including queue-to-server pulls.
   * Pool/Lane groups partition entities into readable horizontal swimlanes, and
   * SubModel children are placed in an isolated Y band below the top-level flow. */
  private def LinkedHashMap<EObject, List<Double>> layout(List<EObject> entities) {
    val positions = new LinkedHashMap<EObject, List<Double>>
    val auxTypes = #{"Resource", "ResourcePool", "ResourceUnit", "DowntimeEntity", "SignalThreshold", "ExpressionThreshold", "EntityContainer", "ExpressionStatistics", "ExpressionLogger", "Text"}
    val subModelChildren = entities.filter[eContainer !== null && eContainer.eClass.name == "SubModel"].toList
    val subModelSet = subModelChildren.toSet
    val topEntities = entities.filter[eClass.name != "Group" && !subModelSet.contains(it)].toList

    val poolGroups = entities.filter[eClass.name == "Group" && descText(it).startsWith("POOL:")].toList
    val laneGroups = entities.filter[eClass.name == "Group" && descText(it).startsWith("LANE:")].toList

    if (poolGroups.empty && laneGroups.empty) {
      val depth = new LinkedHashMap<EObject, Integer>
      val pending = new ArrayList<EObject>
      for (e : topEntities.filter[eClass.name == "EntityGenerator"]) {
        depth.put(e, 0)
        pending.add(e)
      }
      runBfs(depth, pending, topEntities)
      val lanes = new LinkedHashMap<Integer, Integer>
      var auxIdx = 0
      for (e : topEntities) {
        val d = if (depth.containsKey(e)) depth.get(e) else 0
        val lane = if (lanes.containsKey(d)) lanes.get(d) else 0
        val isAux = auxTypes.contains(e.eClass.name)
        if (e.eClass.name != "SimEntity" && !isAux) lanes.put(d, lane + 1)
        val p = value(e, "position")
        if (p instanceof EObject) {
          positions.put(e, #[coordinate(p, "x"), coordinate(p, "y"), coordinate(p, "z")])
        } else if (isAux) {
          positions.put(e, #[auxIdx * 3.0, 7.0, 0.0])
          auxIdx++
        } else {
          positions.put(e, #[d * 3.0, if (e.eClass.name == "SimEntity") 4.0 else -lane * 3.0, 0.0])
        }
      }
    } else {
      // Place SimEntity and aux entities cleanly in header rows.
      var auxIdx = 0
      for (e : topEntities) {
        val p = value(e, "position")
        if (e.eClass.name == "SimEntity") {
          if (p instanceof EObject) positions.put(e, #[coordinate(p, "x"), coordinate(p, "y"), coordinate(p, "z")])
          else positions.put(e, #[0.0, 4.0, 0.0])
        } else if (auxTypes.contains(e.eClass.name)) {
          if (p instanceof EObject) positions.put(e, #[coordinate(p, "x"), coordinate(p, "y"), coordinate(p, "z")])
          else {
            positions.put(e, #[auxIdx * 3.0, 7.0, 0.0])
            auxIdx++
          }
        }
      }

      val topFlow = topEntities.filter[eClass.name != "SimEntity" && !auxTypes.contains(eClass.name)].toList
      val msgConveyors = topFlow.filter[eClass.name == "EntityConveyor" && nameMap.get(it).startsWith("MsgFlow_")].toList
      val seqFlow = topFlow.filter[!msgConveyors.contains(it)].toList

      val bandLabels = new ArrayList<String>
      val entityBand = new LinkedHashMap<EObject, Integer>
      if (!poolGroups.empty) {
        for (pg : poolGroups) {
          val pLabel = sanitizeCfgText(descText(pg).substring(5), nameMap.get(pg))
          val pMem = groupMembers(pg).toSet
          val matchingLanes = laneGroups.filter[lg | groupMembers(lg).exists[pMem.contains(it)]].toList
          if (matchingLanes.empty) {
            val idx = bandLabels.size
            bandLabels.add(pLabel)
            for (m : pMem) if (!entityBand.containsKey(m) && seqFlow.contains(m)) entityBand.put(m, idx)
          } else {
            val lanedSet = new LinkedHashSet<EObject>
            for (lg : matchingLanes) lanedSet.addAll(groupMembers(lg))
            val hasUnlanedPrimary = pMem.exists[seqFlow.contains(it) && isPrimaryNode(it) && !lanedSet.contains(it)]
            if (matchingLanes.size == 1 && !hasUnlanedPrimary) {
              val lLabel = sanitizeCfgText(descText(matchingLanes.head).substring(5), nameMap.get(matchingLanes.head))
              val idx = bandLabels.size
              bandLabels.add(pLabel + " / " + lLabel)
              for (m : pMem) if (!entityBand.containsKey(m) && seqFlow.contains(m)) entityBand.put(m, idx)
            } else {
              for (lg : matchingLanes) {
                val lLabel = sanitizeCfgText(descText(lg).substring(5), nameMap.get(lg))
                val idx = bandLabels.size
                bandLabels.add(pLabel + " / " + lLabel)
                for (m : groupMembers(lg)) if (!entityBand.containsKey(m) && seqFlow.contains(m)) entityBand.put(m, idx)
              }
              if (hasUnlanedPrimary) {
                val idx = bandLabels.size
                bandLabels.add(pLabel)
                for (m : pMem) if (!entityBand.containsKey(m) && seqFlow.contains(m) && !lanedSet.contains(m)) entityBand.put(m, idx)
              }
            }
          }
        }
      } else {
        for (lg : laneGroups) {
          val lLabel = sanitizeCfgText(descText(lg).substring(5), nameMap.get(lg))
          val idx = bandLabels.size
          bandLabels.add(lLabel)
          for (m : groupMembers(lg)) if (!entityBand.containsKey(m) && seqFlow.contains(m)) entityBand.put(m, idx)
        }
      }
      if (bandLabels.empty) bandLabels.add("Process")

      // Propagate lane membership to helper Queues, Seize/Release, Assign/Stats/Logger/SendDup, and Conveyors.
      for (iter : 0 ..< 6) {
        var changed = false
        for (e : seqFlow) {
          val b = entityBand.get(e)
          if (b !== null) {
            for (refKey : #["waitQueue", "containerQueue"]) {
              val q = value(e, refKey) as EObject
              if (q !== null && seqFlow.contains(q) && !entityBand.containsKey(q)) { entityBand.put(q, b); changed = true }
            }
            val wql = value(e, "waitQueueList") as List<?>
            if (wql !== null) {
              for (qObj : wql.filter(EObject)) if (seqFlow.contains(qObj) && !entityBand.containsKey(qObj)) {
                entityBand.put(qObj, b); changed = true
              }
            }
            if (e.eClass.name == "EntityDelay") {
              for (sz : seqFlow.filter[eClass.name == "Seize" && value(it, "nextComponent") === e]) {
                if (!entityBand.containsKey(sz)) { entityBand.put(sz, b); changed = true }
                val szQ = value(sz, "waitQueue") as EObject
                if (szQ !== null && seqFlow.contains(szQ) && !entityBand.containsKey(szQ)) { entityBand.put(szQ, b); changed = true }
              }
              val nextRel = value(e, "nextComponent") as EObject
              if (nextRel !== null && nextRel.eClass.name == "Release" && !entityBand.containsKey(nextRel)) {
                entityBand.put(nextRel, b); changed = true
              }
            }
            val nxt = value(e, "nextComponent") as EObject
            if (nxt !== null && seqFlow.contains(nxt) && !entityBand.containsKey(nxt)) {
              val nn = nameMap.get(nxt)
              if (#{"Assign", "Statistics", "EntityLogger"}.contains(nxt.eClass.name) || (nxt.eClass.name == "Duplicate" && nn.startsWith("SendDup_"))) {
                entityBand.put(nxt, b); changed = true
              }
            }
          }
        }
        for (c : seqFlow.filter[eClass.name == "EntityConveyor"]) {
          if (!entityBand.containsKey(c)) {
            val src = seqFlow.findFirst[successors(it, entities).contains(c)]
            val tgt = value(c, "nextComponent") as EObject
            val sb = if (src === null) null else entityBand.get(src)
            val tb = if (tgt === null) null else entityBand.get(tgt)
            if (sb !== null && tb !== null && sb == tb) { entityBand.put(c, sb); changed = true }
            else if (sb !== null) { entityBand.put(c, sb); changed = true }
            else if (tb !== null) { entityBand.put(c, tb); changed = true }
          }
        }
        if (!changed) {
          // Inherit any remaining orphans from neighbor edges.
          for (e : seqFlow) {
            if (!entityBand.containsKey(e)) {
              val sb = seqFlow.filter[entityBand.containsKey(it) && successors(it, entities).contains(e)].map[entityBand.get(it)].head
              if (sb !== null) entityBand.put(e, sb)
              else {
                val tb = successors(e, entities).filter[entityBand.containsKey(it)].map[entityBand.get(it)].head
                if (tb !== null) entityBand.put(e, tb)
              }
            }
          }
        }
      }
      for (e : seqFlow) if (!entityBand.containsKey(e)) entityBand.put(e, 0)

      // Collect Queues owned by a downstream component (for Combine msgQueues that have no intra-band incoming edge).
      val ownedQueues = new LinkedHashSet<EObject>
      val combineMsgOwners = new LinkedHashMap<EObject, EObject>
      for (e : seqFlow) {
        val wq = value(e, "waitQueue") as EObject
        if (wq !== null) ownedQueues.add(wq)
        val cq = value(e, "containerQueue") as EObject
        if (cq !== null) ownedQueues.add(cq)
        val wql = value(e, "waitQueueList") as List<?>
        if (wql !== null) {
          for (qObj : wql) if (qObj instanceof EObject) {
            ownedQueues.add(qObj)
            if (!combineMsgOwners.containsKey(qObj)) combineMsgOwners.put(qObj, e)
          }
        }
      }

      val bandSpacing = 6.0
      if (!poolGroups.empty) {
        val localDepth = new LinkedHashMap<EObject, Integer>
        val unreachedOwnedQueues = new ArrayList<EObject>
        for (bIdx : 0 ..< bandLabels.size) {
          val bandNodes = seqFlow.filter[entityBand.get(it) == bIdx].toList
          val intraPred = new LinkedHashSet<EObject>
          for (src : bandNodes) {
            for (succ : successors(src, entities)) {
              val sBand = entityBand.get(succ)
              if (sBand !== null && sBand.intValue == bIdx && src !== succ) intraPred.add(succ)
            }
          }
          val pending = new ArrayList<EObject>
          for (g : bandNodes.filter[eClass.name == "EntityGenerator"]) {
            if (!localDepth.containsKey(g)) { localDepth.put(g, 0); pending.add(g) }
          }
          for (n : bandNodes.filter[eClass.name != "EntityGenerator"]) {
            if (!intraPred.contains(n) && !ownedQueues.contains(n) && !localDepth.containsKey(n)) {
              localDepth.put(n, 0)
              pending.add(n)
            }
          }
          runIntraBandBfs(localDepth, pending, entityBand, bIdx, entities)
          for (n : bandNodes) {
            if (!localDepth.containsKey(n)) {
              if (ownedQueues.contains(n) && combineMsgOwners.containsKey(n)) unreachedOwnedQueues.add(n)
              else {
                localDepth.put(n, 0)
                val extra = new ArrayList<EObject>
                extra.add(n)
                runIntraBandBfs(localDepth, extra, entityBand, bIdx, entities)
              }
            }
          }
        }

        // Compute horizontal pool X offsets using topological message-trigger propagation.
        val bandOffsetX = new ArrayList<Double>
        val bandHasGen = new ArrayList<Boolean>
        for (bIdx : 0 ..< bandLabels.size) {
          bandOffsetX.add(0.0)
          bandHasGen.add(seqFlow.exists[entityBand.get(it) == bIdx && eClass.name == "EntityGenerator"])
        }
        val msgEdges = new ArrayList<List<EObject>>
        for (mc : msgConveyors) {
          val src = topFlow.findFirst[successors(it, entities).contains(mc)]
          val tgt = value(mc, "nextComponent") as EObject
          if (src !== null && tgt !== null && entityBand.containsKey(src) && entityBand.containsKey(tgt)) {
            msgEdges.add(#[src, tgt])
          }
        }
        for (iter : 0 ..< bandLabels.size) {
          for (bIdx : 0 ..< bandLabels.size) {
            if (!bandHasGen.get(bIdx)) {
              var double minTriggerX = Double.POSITIVE_INFINITY
              for (edge : msgEdges) {
                val src = edge.get(0)
                val tgt = edge.get(1)
                val sb = entityBand.get(src)
                val tb = entityBand.get(tgt)
                if (tb == bIdx && sb != bIdx && !ownedQueues.contains(tgt)) {
                  val sx = bandOffsetX.get(sb) + (if (localDepth.containsKey(src)) localDepth.get(src) else 0) * 3.0
                  if (sx < minTriggerX) minTriggerX = sx
                }
              }
              if (Double.isFinite(minTriggerX)) bandOffsetX.set(bIdx, minTriggerX)
            }
          }
        }

        val cellLanes = new LinkedHashMap<String, Integer>
        for (e : seqFlow) {
          val bIdx = entityBand.get(e)
          val baseY = -bIdx * bandSpacing
          val p = value(e, "position")
          if (p instanceof EObject) {
            positions.put(e, #[coordinate(p, "x"), coordinate(p, "y"), coordinate(p, "z")])
          } else if (unreachedOwnedQueues.contains(e)) {
            val owner = combineMsgOwners.get(e)
            val ownerDepth = if (owner !== null && localDepth.containsKey(owner)) localDepth.get(owner) else 1
            val xPos = bandOffsetX.get(bIdx) + Math.max(0, ownerDepth - 1) * 3.0
            positions.put(e, #[xPos, baseY - 1.8, 0.0])
          } else {
            val d = if (localDepth.containsKey(e)) localDepth.get(e) else 0
            val xPos = bandOffsetX.get(bIdx) + d * 3.0
            val cellKey = bIdx + ":" + Math.round(xPos * 10.0)
            val subLane = if (cellLanes.containsKey(cellKey)) cellLanes.get(cellKey) else 0
            cellLanes.put(cellKey, subLane + 1)
            positions.put(e, #[xPos, baseY - subLane * 2.2, 0.0])
          }
        }
      } else {
        // Single-process multi-lane: global BFS depth across sequence flows, grouped into lane Y bands.
        val depth = new LinkedHashMap<EObject, Integer>
        val pending = new ArrayList<EObject>
        for (e : seqFlow.filter[eClass.name == "EntityGenerator"]) {
          depth.put(e, 0)
          pending.add(e)
        }
        runBfs(depth, pending, seqFlow)
        for (e : seqFlow) {
          if (!depth.containsKey(e) && !ownedQueues.contains(e)) {
            depth.put(e, 0)
            val extra = new ArrayList<EObject>
            extra.add(e)
            runBfs(depth, extra, seqFlow)
          }
        }
        val cellLanes = new LinkedHashMap<String, Integer>
        for (e : seqFlow) {
          val bIdx = entityBand.get(e)
          val baseY = -bIdx * bandSpacing
          val p = value(e, "position")
          if (p instanceof EObject) {
            positions.put(e, #[coordinate(p, "x"), coordinate(p, "y"), coordinate(p, "z")])
          } else {
            val d = if (depth.containsKey(e)) depth.get(e) else 0
            val xPos = d * 3.0
            val cellKey = bIdx + ":" + Math.round(xPos * 10.0)
            val subLane = if (cellLanes.containsKey(cellKey)) cellLanes.get(cellKey) else 0
            cellLanes.put(cellKey, subLane + 1)
            positions.put(e, #[xPos, baseY - subLane * 2.2, 0.0])
          }
        }
      }

      // Position MessageFlow conveyors at the midpoint of their source and target.
      for (mc : msgConveyors) {
        val p = value(mc, "position")
        if (p instanceof EObject) {
          positions.put(mc, #[coordinate(p, "x"), coordinate(p, "y"), coordinate(p, "z")])
        } else {
          val src = topFlow.findFirst[successors(it, entities).contains(mc)]
          val tgt = value(mc, "nextComponent") as EObject
          val sp = if (src === null) null else positions.get(src)
          val tp = if (tgt === null) null else positions.get(tgt)
          if (sp !== null && tp !== null) {
            positions.put(mc, #[(sp.get(0) + tp.get(0)) / 2.0, (sp.get(1) + tp.get(1)) / 2.0, 0.0])
          } else {
            positions.put(mc, #[0.0, 0.0, 0.0])
          }
        }
      }

      // Build band bounds for visual backdrops/headers.
      for (bIdx : 0 ..< bandLabels.size) {
        bandMeta.add(makeBandMeta(bandLabels.get(bIdx), -bIdx * bandSpacing, false, seqFlow.filter[entityBand.get(it) == bIdx].toList, positions))
      }
    }

    // Isolate SubModel child coordinates into dedicated Y bands below top-level flow components.
    val subModels = entities.filter[eClass.name == "SubModel"].toList
    if (!subModels.empty) {
      val topFlowYs = topEntities.filter[eClass.name != "SimEntity" && !auxTypes.contains(eClass.name) && positions.containsKey(it)]
        .map[positions.get(it).get(1)].toList
      val lowestTopY = if (topFlowYs.empty) 0.0 else topFlowYs.min
      for (subIdx : 0 ..< subModels.size) {
        val sm = subModels.get(subIdx)
        val smChildren = subModelChildren.filter[eContainer === sm].toList
        val smPos = positions.get(sm)
        val originX = if (smPos !== null) smPos.get(0) else 0.0
        val baseY = lowestTopY - 6.0 - subIdx * 6.0
        val sDepth = new LinkedHashMap<EObject, Integer>
        val sPending = new ArrayList<EObject>
        for (ss : smChildren.filter[eClass.name == "SubModelStart"]) {
          sDepth.put(ss, 0)
          sPending.add(ss)
        }
        runBfs(sDepth, sPending, smChildren)
        for (c : smChildren) {
          if (!sDepth.containsKey(c)) {
            sDepth.put(c, 0)
            val extra = new ArrayList<EObject>
            extra.add(c)
            runBfs(sDepth, extra, smChildren)
          }
        }
        val sLanes = new LinkedHashMap<Integer, Integer>
        for (c : smChildren) {
          val p = value(c, "position")
          if (p instanceof EObject) {
            positions.put(c, #[coordinate(p, "x"), coordinate(p, "y"), coordinate(p, "z")])
          } else {
            val d = if (sDepth.containsKey(c)) sDepth.get(c) else 0
            val lane = if (sLanes.containsKey(d)) sLanes.get(d) else 0
            sLanes.put(d, lane + 1)
            positions.put(c, #[originX + d * 3.0, baseY - lane * 2.2, 0.0])
          }
        }
        subModelBandMeta.add(makeBandMeta("SubModel: " + sanitizeCfgText(nameMap.get(sm), "SubModel"), baseY, true, smChildren, positions))
      }
    }
    positions
  }

  private def void runBfs(LinkedHashMap<EObject, Integer> depth, ArrayList<EObject> pending, List<EObject> scope) {
    val scopeSet = scope.toSet
    var cursor = 0
    while (cursor < pending.size) {
      val e = pending.get(cursor)
      for (next : successors(e, scope)) {
        if (scopeSet.contains(next) && !depth.containsKey(next)) {
          depth.put(next, depth.get(e) + 1)
          pending.add(next)
        }
      }
      cursor++
    }
  }

  private def void runIntraBandBfs(LinkedHashMap<EObject, Integer> depth, ArrayList<EObject> pending, LinkedHashMap<EObject, Integer> entityBand, int bIdx, List<EObject> allEntities) {
    var cursor = 0
    while (cursor < pending.size) {
      val e = pending.get(cursor)
      for (next : successors(e, allEntities)) {
        val nBand = entityBand.get(next)
        if (nBand !== null && nBand.intValue == bIdx && !depth.containsKey(next)) {
          depth.put(next, depth.get(e) + 1)
          pending.add(next)
        }
      }
      cursor++
    }
  }

  private def LinkedHashMap<String, Object> makeBandMeta(String label, double baseY, boolean isSubModel, List<EObject> bandNodes, LinkedHashMap<EObject, List<Double>> positions) {
    var double minX = Double.POSITIVE_INFINITY
    var double maxX = Double.NEGATIVE_INFINITY
    var double minY = Double.POSITIVE_INFINITY
    var double maxY = Double.NEGATIVE_INFINITY
    var any = false
    for (n : bandNodes) {
      val p = positions.get(n)
      if (p !== null) {
        any = true
        if (p.get(0) < minX) minX = p.get(0)
        if (p.get(0) > maxX) maxX = p.get(0)
        if (p.get(1) < minY) minY = p.get(1)
        if (p.get(1) > maxY) maxY = p.get(1)
      }
    }
    val bm = new LinkedHashMap<String, Object>
    bm.put("label", label)
    bm.put("baseY", Double.valueOf(baseY))
    bm.put("isSubModel", Boolean.valueOf(isSubModel))
    bm.put("hasNodes", Boolean.valueOf(any))
    bm.put("minX", Double.valueOf(if (any) minX else 0.0))
    bm.put("maxX", Double.valueOf(if (any) maxX else 12.0))
    bm.put("minY", Double.valueOf(if (any) minY else baseY))
    bm.put("maxY", Double.valueOf(if (any) maxY else baseY))
    bm
  }

  private def boolean bmBoolean(LinkedHashMap<String, Object> bm, String key) {
    Boolean.TRUE == bm.get(key)
  }

  private def double bmDouble(LinkedHashMap<String, Object> bm, String key) {
    (bm.get(key) as Number).doubleValue
  }

  private def String descText(EObject e) {
    val d = value(e, "groupDescription")
    if (d === null) "" else d.toString
  }

  private def List<EObject> groupMembers(EObject grp) {
    val items = value(grp, "members") as List<?>
    val res = new ArrayList<EObject>
    if (items !== null) for (item : items) if (item instanceof EObject) res.add(item)
    res
  }

  private def boolean isPrimaryNode(EObject e) {
    #{"EntityGenerator", "EntitySink", "Server", "EntityProcessor", "EntityDelay", "Branch", "Duplicate", "Combine", "Assemble", "Pack", "Unpack", "SubModel", "EntitySignal", "EntityGate"}.contains(e.eClass.name)
  }

  private def String allocLabelName(String targetName) {
    val dot = targetName.lastIndexOf('.')
    if (dot > 0) uniqueName(targetName.substring(0, dot + 1), targetName.substring(dot + 1) + "_Label")
    else uniqueName("", targetName + "_Label")
  }

  private def String sanitizeCfgText(String raw, String fallback) {
    if (raw === null) return fallback
    val cleaned = raw.replaceAll("['\"{}\r\n]", " ").trim.replaceAll("\\s+", " ")
    if (cleaned.empty) fallback else cleaned
  }

  private def List<List<String>> buildKpiHud(List<EObject> entities) {
    val hud = new ArrayList<List<String>>
    hud.add(#[uniqueName("", "KpiHud_Header"), "HEADER", "'Live KPIs'"])
    val sinks = entities.filter[eClass.name == "EntitySink"].take(4).toList
    if (sinks.size == 1) {
      val s = nameMap.get(sinks.head)
      hud.add(#[uniqueName("", "KpiHud_Throughput"), "DATA", "'[" + s + "].NumberProcessed'", "'Completed (" + s + "): %.0f'"])
    } else if (sinks.size > 1) {
      val fmtParts = sinks.map[nameMap.get(it) + "=%.0f"].join(" | ")
      val argParts = sinks.map["[" + nameMap.get(it) + "].NumberProcessed"].join(", ")
      hud.add(#[uniqueName("", "KpiHud_Throughput"), "DATA", "'format(\"Completed: " + fmtParts + "\", " + argParts + ")'", "'%s'"])
    }
    var acts = entities.filter[
      #{"Server", "EntityProcessor", "Pack", "Unpack"}.contains(eClass.name)
        && (eContainer === null || eContainer.eClass.name != "SubModel")
    ].take(4).toList
    if (acts.empty) {
      acts = entities.filter[#{"Server", "EntityProcessor", "Pack", "Unpack"}.contains(eClass.name)].take(4).toList
    }
    for (act : acts) {
      val aName = nameMap.get(act)
      val wq = value(act, "waitQueue") as EObject
      val expr = if (wq !== null) {
        val qName = nameMap.get(wq)
        "'format(\"" + aName + ": Util %.1f%% | QAvg %.2f | Done %.0f\", [" + aName + "].Utilisation*100, [" + qName + "].QueueLengthAverage, [" + aName + "].NumberProcessed)'"
      } else {
        "'format(\"" + aName + ": Util %.1f%% | Done %.0f\", [" + aName + "].Utilisation*100, [" + aName + "].NumberProcessed)'"
      }
      hud.add(#[uniqueName("", "KpiHud_Act_" + (hud.size)), "DATA", expr, "'%s'"])
    }
    val resources = entities.filter[#{"Resource", "ResourcePool"}.contains(eClass.name)].take(3).toList
    for (res : resources) {
      val rName = nameMap.get(res)
      val expr = "'format(\"" + rName + ": Seized %.0f | AvgInUse %.2f\", [" + rName + "].UnitsSeized, [" + rName + "].UnitsInUseAverage)'"
      hud.add(#[uniqueName("", "KpiHud_Res_" + (hud.size)), "DATA", expr, "'%s'"])
    }
    hud
  }
  private def List<EObject> successors(EObject e, List<EObject> entities) {
    val result = new ArrayList<EObject>
    val next = value(e, "nextComponent")
    if (next instanceof EObject) result.add(next)
    if (e.eClass.name == "Branch")
      for (target : value(e, "nextComponentList") as List<?>) result.add(target as EObject)
    if (e.eClass.name == "Duplicate")
      for (target : value(e, "targetComponentList") as List<?>) result.add(target as EObject)
    if (e.eClass.name == "RemoveFrom") {
      val nfc = value(e, "nextForContainers")
      if (nfc instanceof EObject) result.add(nfc)
    }
    if (e.eClass.name == "Queue") {
      result.addAll(entities.filter[#{"Server", "EntityProcessor", "Seize", "EntityGate", "Pack", "Unpack", "AddTo", "RemoveFrom"}.contains(eClass.name) && value(it, "waitQueue") === e].toList)
      result.addAll(entities.filter[eClass.name == "AddTo" && value(it, "containerQueue") === e].toList)
      result.addAll(entities.filter[#{"Combine", "Assemble"}.contains(eClass.name) && (value(it, "waitQueueList") as List<?>).contains(e)].toList)
      val renegeDest = value(e, "renegeDestination")
      if (renegeDest instanceof EObject) result.add(renegeDest)
    }
    result
  }
  private def String xyz(List<Double> p) { p.get(0) + " " + p.get(1) + " " + p.get(2) + " m" }

  private def Object value(EObject e, String feature) {
    val f = e.eClass.getEStructuralFeature(feature)
    if (f === null) null else e.eGet(f)
  }
  private def boolean isSet(EObject e, String feature) {
    val f = e.eClass.getEStructuralFeature(feature)
    f !== null && e.eIsSet(f)
  }
  private def double number(EObject e, String feature) {
    val n = coordinate(e, feature)
    if (n < 0) throw new IllegalArgumentException("Invalid " + feature + ": " + n)
    n
  }
  private def double coordinate(EObject e, String feature) {
    val v = value(e, feature)
    if (!(v instanceof Number)) throw new IllegalArgumentException("Missing numeric feature " + feature)
    val n = (v as Number).doubleValue
    if (!Double.isFinite(n)) throw new IllegalArgumentException("Invalid " + feature + ": " + n)
    n
  }
  private def String bool(Object value) { if (Boolean.TRUE == value) "TRUE" else "FALSE" }
  private def void line(StringBuilder text, String name, String keyword, Object value) {
    if (value !== null) text.append(name + " " + keyword + " { " + value + " }\n")
  }
  private def void duration(StringBuilder text, EObject e, String feature, String keyword, String name) {
    line(text, name, keyword, number(e, feature) + " s")
  }
  private def void timeOrDist(StringBuilder text, EObject e, String numFeature, String distFeature, String keyword, String name) {
    val dist = value(e, distFeature)
    if (dist !== null) line(text, name, keyword, refName(dist))
    else duration(text, e, numFeature, keyword, name)
  }
  private def void reference(StringBuilder text, EObject e, String feature, String keyword) {
    line(text, nameMap.get(e), keyword, refName(value(e, feature)))
  }
  private def void emitRefList(StringBuilder text, EObject e, String feature, String keyword) {
    val items = value(e, feature) as List<?>
    if (items !== null && !items.empty)
      line(text, nameMap.get(e), keyword, items.map[refName(it)].join("  "))
  }
  private def void validateRefList(EObject e, String feature) {
    val items = value(e, feature) as List<?>
    if (items !== null) items.forEach[refName(it)]
  }
  private def String refName(Object ref) {
    val name = nameMap.get(ref)
    if (name === null) throw new IllegalArgumentException("Reference has no exported declaration: " + ref)
    name
  }
  private def String sanitizeName(EObject e) {
    val raw = value(e, "name")
    var base = if (raw === null) e.eClass.name else raw.toString.trim.replaceAll("[^A-Za-z0-9_]", "_")
    if (base.empty) base = e.eClass.name
    if (!base.substring(0, 1).matches("[A-Za-z_]")) base = "E_" + base
    base
  }
  private def String uniqueName(String prefix, String base) {
    var candidate = prefix + base
    var suffix = 2
    while (!usedNames.add(candidate)) {
      candidate = prefix + base + "_" + suffix
      suffix = suffix + 1
    }
    candidate
  }
  private def String quote(String text) {
    if (text.contains("'") || text.contains("\n") || text.contains("\r") || text.contains("{") || text.contains("}"))
      throw new IllegalArgumentException("Expression contains unsupported CFG delimiters: " + text)
    "'" + text + "'"
  }
  private def List<Double> probabilities(EObject d) {
    if (d.eClass.name != "Distribution" || value(d, "kind").toString != "DISCRETE")
      throw new IllegalArgumentException("Branch requires a DISCRETE distribution")
    val parameters = value(d, "parameters") as List<EObject>
    val weights = parameters.map [
      if (value(it, "unit").toString != "DIMENSIONLESS")
        throw new IllegalArgumentException("Branch probability must be dimensionless")
      val n = number(it, "value")
      if (n > 1) throw new IllegalArgumentException("Branch probability exceeds 1")
      n
    ].toList
    if (weights.size < 2 || Math.abs(weights.fold(0.0, [a,b | a + b]) - 1) > 1e-9)
      throw new IllegalArgumentException("Branch probabilities must sum to 1")
    weights
  }
  private def String unitKeyword(Object u) {
    if (u === null) return "DimensionlessUnit"
    switch u.toString {
      case "TIME": "TimeUnit"
      case "DISTANCE": "DistanceUnit"
      case "SPEED": "SpeedUnit"
      case "MASS": "MassUnit"
      case "VOLUME": "VolumeUnit"
      case "AREA": "AreaUnit"
      case "ANGLE": "AngleUnit"
      case "ENERGY": "EnergyUnit"
      case "POWER": "PowerUnit"
      case "FORCE": "ForceUnit"
      case "FLOW": "FlowUnit"
      default: "DimensionlessUnit"
    }
  }
  private def List<String> exprBodies(EObject e, String feature) {
    val items = value(e, feature) as List<EObject>
    if (items === null) return #[]
    val out = new ArrayList<String>
    for (item : items) {
      val b = value(item, "body")
      out.add(if (b === null) "" else b.toString.trim)
    }
    out
  }
  private def List<String> assignExpressions(EObject e) {
    val list = exprBodies(e, "assignments")
    if (!list.empty) return list
    val attr = value(e, "attribute")
    val v = value(e, "value")
    if (attr !== null && !attr.toString.trim.empty && v !== null && !v.toString.trim.empty)
      return #["this.obj." + attr.toString.trim + " = " + v.toString.trim]
    #[]
  }
  private def List<String> loggerTraces(EObject e) {
    val list = exprBodies(e, "valueTraces")
    if (!list.empty) return list
    val raw = value(e, "expressions")
    if (raw instanceof String && !(raw as String).trim.empty) return #[(raw as String).trim]
    #[]
  }
  private def void validate(EObject e) {
    val eAttrs = value(e, "attributes") as List<EObject>
    if (eAttrs !== null) {
      for (attr : eAttrs) {
        val an = value(attr, "name")
        if (an === null || !an.toString.trim.matches("[A-Za-z_][A-Za-z0-9_]*"))
          throw new IllegalArgumentException("Invalid Attribute name on " + e.eClass.name)
        val init = value(attr, "initValue")
        if (!(init instanceof EObject)) throw new IllegalArgumentException("Attribute requires initValue Expression")
        val b = value(init as EObject, "body")
        if (b === null || b.toString.trim.empty || b.toString.matches("(?s).*[\\r\\n{}].*"))
          throw new IllegalArgumentException("Invalid Attribute initValue Expression")
      }
    }
    val eCos = value(e, "customOutputs") as List<EObject>
    if (eCos !== null) {
      for (co : eCos) {
        val cn = value(co, "name")
        if (cn === null || !cn.toString.trim.matches("[A-Za-z_][A-Za-z0-9_]*"))
          throw new IllegalArgumentException("Invalid CustomOutput name on " + e.eClass.name)
        val exp = value(co, "exp")
        if (!(exp instanceof EObject)) throw new IllegalArgumentException("CustomOutput requires exp Expression")
        val b = value(exp as EObject, "body")
        if (b === null || b.toString.trim.empty) throw new IllegalArgumentException("CustomOutput requires non-empty Expression")
        quote(b.toString.trim)
      }
    }
    switch e.eClass.name {
      case "EntityGenerator": {
        refName(value(e, "prototype"))
        refName(value(e, "nextComponent"))
        val firstDist = value(e, "firstArrivalDistribution")
        if (firstDist !== null) refName(firstDist) else number(e, "firstArrivalTime")
        val interDist = value(e, "interArrivalDistribution")
        if (interDist !== null) refName(interDist)
        else if (number(e, "interArrivalTime") <= 0)
          throw new IllegalArgumentException("Generator requires positive interArrivalTime")
        if (number(e, "entitiesPerArrival") <= 0)
          throw new IllegalArgumentException("Generator requires positive entitiesPerArrival")
      }
      case "EntityDelay": {
        refName(value(e, "nextComponent"))
        val durDist = value(e, "durationDistribution")
        if (durDist !== null) refName(durDist) else number(e, "duration")
      }
      case "Resource": {
        if (coordinate(e, "capacity") < 1) throw new IllegalArgumentException("Resource capacity must be >= 1")
      }
      case "ResourceUnit": {
        refName(value(e, "resourcePool"))
        validateRefList(e, "immediateMaintenanceList")
        validateRefList(e, "forcedMaintenanceList")
      }
      case "DowntimeEntity": {
        val fDist = value(e, "firstDowntimeDistribution")
        if (fDist !== null) refName(fDist) else number(e, "firstDowntime")
        val iDist = value(e, "intervalDistribution")
        if (iDist !== null) refName(iDist)
        else if (number(e, "interval") <= 0) throw new IllegalArgumentException("Downtime interval must be > 0")
        val dDist = value(e, "durationDistribution")
        if (dDist !== null) refName(dDist)
        else if (number(e, "duration") <= 0) throw new IllegalArgumentException("Downtime duration must be > 0")
      }
      case "Server": {
        val queue = value(e, "waitQueue")
        refName(queue)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("Server.waitQueue must reference a Queue")
        refName(value(e, "nextComponent"))
        val srvDist = value(e, "serviceTimeDistribution")
        if (srvDist !== null) refName(srvDist) else number(e, "serviceTime")
        validateRefList(e, "immediateMaintenanceList")
        validateRefList(e, "forcedMaintenanceList")
      }
      case "EntityProcessor": {
        val queue = value(e, "waitQueue")
        refName(queue)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("EntityProcessor.waitQueue must reference a Queue")
        refName(value(e, "nextComponent"))
        if (coordinate(e, "capacity") < 1) throw new IllegalArgumentException("EntityProcessor capacity must be >= 1")
        val srvDist = value(e, "serviceTimeDistribution")
        if (srvDist !== null) refName(srvDist) else number(e, "duration")
        val resList = value(e, "resourceList") as List<?>
        if (resList !== null && !resList.empty) {
          resList.forEach[refName(it)]
          val units = value(e, "numberOfUnits")
          if (units === null || units.toString.trim.empty)
            throw new IllegalArgumentException("EntityProcessor with ResourceList requires NumberOfUnits")
        }
        validateRefList(e, "immediateMaintenanceList")
        validateRefList(e, "forcedMaintenanceList")
      }
      case "Seize": {
        val queue = value(e, "waitQueue")
        refName(queue)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("Seize.waitQueue must reference a Queue")
        refName(value(e, "nextComponent"))
        val resList = value(e, "resourceList") as List<?>
        if (resList === null || resList.empty) throw new IllegalArgumentException("Seize requires ResourceList")
        resList.forEach[refName(it)]
        val units = value(e, "numberOfUnits")
        if (units === null || units.toString.trim.empty) throw new IllegalArgumentException("Seize requires NumberOfUnits")
      }
      case "Release": {
        refName(value(e, "nextComponent"))
        val resList = value(e, "resourceList") as List<?>
        if (resList === null || resList.empty) throw new IllegalArgumentException("Release requires ResourceList")
        resList.forEach[refName(it)]
        val units = value(e, "numberOfUnits")
        if (units === null || units.toString.trim.empty) throw new IllegalArgumentException("Release requires NumberOfUnits")
      }
      case "EntityConveyor": {
        refName(value(e, "nextComponent"))
        val trDist = value(e, "travelTimeDistribution")
        if (trDist !== null) refName(trDist) else number(e, "travelTime")
      }
      case "Queue": {
        val rDest = value(e, "renegeDestination")
        if (rDest !== null) refName(rDest)
        val rDist = value(e, "renegeTimeDistribution")
        if (rDist !== null) refName(rDist)
        val prio = value(e, "priority")
        if (prio instanceof String && !(prio as String).trim.empty) quote((prio as String).trim)
        val qMatch = value(e, "match")
        if (qMatch instanceof String && !(qMatch as String).trim.empty) quote((qMatch as String).trim)
        val rCond = value(e, "renegeCondition")
        if (rCond instanceof String && !(rCond as String).trim.empty) quote((rCond as String).trim)
      }
      case "ExpressionThreshold": {
        val expr = value(e, "expression")
        if (expr === null || expr.toString.trim.empty) throw new IllegalArgumentException("ExpressionThreshold requires expression")
        quote(expr.toString.trim)
      }
      case "SubModel": {
        refName(value(e, "nextComponent"))
      }
      case "SubModelStart": {
        refName(value(e, "nextComponent"))
      }
      case "Duplicate": {
        refName(value(e, "nextComponent"))
        val targets = value(e, "targetComponentList") as List<?>
        if (targets === null || targets.empty) throw new IllegalArgumentException("Duplicate requires TargetComponentList")
        targets.forEach[refName(it)]
      }
      case "Combine": {
        refName(value(e, "nextComponent"))
        val wq = value(e, "waitQueueList") as List<?>
        if (wq === null || wq.size < 2) throw new IllegalArgumentException("Combine requires at least 2 WaitQueues")
        wq.forEach[refName(it)]
        number(e, "duration")
        val m = value(e, "match")
        if (m instanceof String && !(m as String).trim.empty) quote((m as String).trim)
      }
      case "Assemble": {
        refName(value(e, "nextComponent"))
        refName(value(e, "prototype"))
        val wq = value(e, "waitQueueList") as List<?>
        if (wq === null || wq.size < 2) throw new IllegalArgumentException("Assemble requires at least 2 WaitQueues")
        wq.forEach[refName(it)]
        number(e, "duration")
        val m = value(e, "match")
        if (m instanceof String && !(m as String).trim.empty) quote((m as String).trim)
      }
      case "EntitySignal": {
        refName(value(e, "nextComponent"))
        refName(value(e, "targetSignalThreshold"))
      }
      case "EntityGate": {
        refName(value(e, "nextComponent"))
        val queue = value(e, "waitQueue")
        refName(queue)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("EntityGate.waitQueue must reference a Queue")
        val th = value(e, "operatingThresholdList") as List<?>
        if (th === null || th.empty) throw new IllegalArgumentException("EntityGate requires OperatingThresholdList")
        th.forEach[refName(it)]
      }
      case "Assign": {
        refName(value(e, "nextComponent"))
        val exprs = assignExpressions(e)
        if (exprs.empty) throw new IllegalArgumentException("Assign requires at least one assignment expression")
        for (ex : exprs) {
          if (ex.empty) throw new IllegalArgumentException("Assign expression cannot be blank")
          quote(ex)
        }
      }
      case "Pack": {
        refName(value(e, "nextComponent"))
        val queue = value(e, "waitQueue")
        refName(queue)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("Pack.waitQueue must reference a Queue")
        val proto = value(e, "prototypeContainer")
        refName(proto)
        if (!(proto instanceof EObject) || (proto as EObject).eClass.name != "EntityContainer")
          throw new IllegalArgumentException("Pack.prototypeContainer must reference an EntityContainer")
        if (coordinate(e, "numberToPack") < 1) throw new IllegalArgumentException("Pack numberToPack must be >= 1")
        val stDist = value(e, "serviceTimeDistribution")
        if (stDist !== null) refName(stDist) else number(e, "serviceTime")
      }
      case "Unpack": {
        refName(value(e, "nextComponent"))
        val queue = value(e, "waitQueue")
        refName(queue)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("Unpack.waitQueue must reference a Queue")
        val stDist = value(e, "serviceTimeDistribution")
        if (stDist !== null) refName(stDist) else number(e, "serviceTime")
      }
      case "AddTo": {
        refName(value(e, "nextComponent"))
        val queue = value(e, "waitQueue")
        refName(queue)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("AddTo.waitQueue must reference a Queue")
        val cQueue = value(e, "containerQueue")
        refName(cQueue)
        if (!(cQueue instanceof EObject) || (cQueue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("AddTo.containerQueue must reference a Queue")
        if (coordinate(e, "numberToAdd") < 1) throw new IllegalArgumentException("AddTo numberToAdd must be >= 1")
        val stDist = value(e, "serviceTimeDistribution")
        if (stDist !== null) refName(stDist) else number(e, "serviceTime")
      }
      case "RemoveFrom": {
        refName(value(e, "nextComponent"))
        refName(value(e, "nextForContainers"))
        val queue = value(e, "waitQueue")
        refName(queue)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("RemoveFrom.waitQueue must reference a Queue")
        if (coordinate(e, "numberToRemove") < 1) throw new IllegalArgumentException("RemoveFrom numberToRemove must be >= 1")
        val stDist = value(e, "serviceTimeDistribution")
        if (stDist !== null) refName(stDist) else number(e, "serviceTime")
      }
      case "Statistics": {
        refName(value(e, "nextComponent"))
        val sv = value(e, "sampleValue")
        if (sv === null || sv.toString.trim.empty) throw new IllegalArgumentException("Statistics requires sampleValue")
        quote(sv.toString.trim)
      }
      case "EntityLogger": {
        refName(value(e, "nextComponent"))
        val ds = exprBodies(e, "dataSources")
        if (ds.empty) throw new IllegalArgumentException("EntityLogger requires DataSource expressions")
        for (ex : ds) {
          if (ex.empty) throw new IllegalArgumentException("EntityLogger DataSource expression cannot be blank")
          quote(ex)
        }
      }
      case "ExpressionStatistics": {
        val expr = value(e, "expression")
        if (expr === null || expr.toString.trim.empty) throw new IllegalArgumentException("ExpressionStatistics requires expression")
        quote(expr.toString.trim)
      }
      case "ExpressionLogger": {
        number(e, "interval")
        val traces = loggerTraces(e)
        if (traces.empty) throw new IllegalArgumentException("ExpressionLogger requires ValueTraceList expressions")
        for (ex : traces) {
          if (ex.empty) throw new IllegalArgumentException("ExpressionLogger trace expression cannot be blank")
          quote(ex)
        }
      }
      case "Group": {
        val members = value(e, "members") as List<?>
        if (members === null || members.empty) throw new IllegalArgumentException("Group requires at least one member")
        members.forEach[refName(it)]
      }
      case "Text": {
        val txt = value(e, "text")
        if (txt === null || txt.toString.trim.empty) throw new IllegalArgumentException("Text requires Format text")
        quote(txt.toString.trim)
      }
      case "Branch": {
        val targets = value(e, "nextComponentList") as List<?>
        if (targets === null || targets.empty) throw new IllegalArgumentException("Branch requires destinations")
        targets.forEach[refName(it)]
        val choice = value(e, "choice")
        val dist = value(e, "choiceDistribution")
        if (dist === null) {
          if (choice === null || choice.toString.trim.empty) throw new IllegalArgumentException("Branch requires Choice")
          quote(choice.toString)
        } else {
          if (choice !== null && !choice.toString.trim.empty)
            throw new IllegalArgumentException("Branch cannot specify both an expression and a distribution")
          refName(dist)
          if (!(dist instanceof EObject) || probabilities(dist as EObject).size != targets.size)
            throw new IllegalArgumentException("Branch probabilities must match the destinations")
        }
      }
    }
  }
}
