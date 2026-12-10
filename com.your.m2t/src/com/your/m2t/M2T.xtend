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
  val types = #["SimEntity", "EntityContainer", "Resource", "ResourcePool", "ResourceUnit", "DowntimeEntity", "SignalThreshold", "ExpressionThreshold", "ExpressionStatistics", "ExpressionLogger", "Group", "Text", "SubModel", "SubModelStart", "SubModelEnd", "EntityGenerator", "EntityConveyor", "EntityDelay", "Branch", "Duplicate", "Combine", "Assemble", "Pack", "Unpack", "AddTo", "RemoveFrom", "Queue", "Server", "EntityProcessor", "Seize", "Release", "Assign", "Statistics", "EntityLogger", "EntitySignal", "EntityGate", "EntitySink"]

  def void exportToConfig(Resource model, URI outputUri) {
    nameMap.clear
    usedNames.clear
    usedNames.addAll(#["Simulation", "Axis", "Grid100x100", "XY-Grid", "XYZ-Axis", "Clock", "Title", "View1"])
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
    for (d : distributions) {
      exportDistribution(text, d, distributions.indexOf(d) + 1)
    }
    text.append("Define ColladaModel { Axis Grid100x100 }\n")
    text.append("Define DisplayEntity { XY-Grid XYZ-Axis }\n")
    text.append("Define OverlayClock { Clock }\nDefine OverlayText { Title }\nDefine View { View1 }\n\n")
    val simulation = value(roots.head, "simulation")
    if (simulation instanceof EObject) {
      val s = simulation
      duration(text, s, "runDuration", "RunDuration", "Simulation")
      duration(text, s, "initializationDuration", "InitializationDuration", "Simulation")
      line(text, "Simulation", "ExitAtStop", bool(value(s, "exitAtStop")))
      line(text, "Simulation", "GlobalSubstreamSeed", value(s, "globalSubstreamSeed"))
    }
    line(text, "Simulation", "ShowEntityFlow", "TRUE")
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
          line(text, name, "SampleValue", quote(value(e, "expression").toString.trim))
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
          "{ " + cn + "  { " + quote(value(exp, "body").toString.trim) + " }  " + unitKeyword(value(it, "unit")) + " }"
        ].join(" ")
        line(text, name, "CustomOutputList", cols)
      }
      if (e.eClass.name == "EntityConveyor") {
        val source = entities.findFirst[successors(it, entities).contains(e)]
        val target = value(e, "nextComponent") as EObject
        val start = if (source === null) positions.get(e) else positions.get(source)
        val end = positions.get(target)
        // Points are in the model coordinate system, not relative to Position.
        line(text, name, "Points", "{ " + xyz(start) + " } { " + xyz(positions.get(e)) + " } { " + xyz(end) + " }")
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
    text.append("\nAxis ColladaFile { <res>/shapes/axis_text.dae }\n")
    text.append("Grid100x100 ColladaFile { <res>/shapes/grid100x100.dae }\n")
    text.append("XY-Grid DisplayModel { Grid100x100 }\nXY-Grid Show { FALSE }\n")
    text.append("XYZ-Axis DisplayModel { Axis }\nXYZ-Axis Show { FALSE }\n")
    text.append("Clock ScreenPosition { 15 15 }\nClock DateFormat { 'yyyy-MMM-dd HH:mm:ss.SSS' }\n")
    text.append("Title ScreenPosition { 15 40 }\nTitle Format { 'BPMN Simulation' }\n")
    val minX = if (positions.empty) 0.0 else positions.values.map[get(0)].min
    val maxX = if (positions.empty) 0.0 else positions.values.map[get(0)].max
    val minY = if (positions.empty) 0.0 else positions.values.map[get(1)].min
    val maxY = if (positions.empty) 0.0 else positions.values.map[get(1)].max
    val center = ((minX + maxX) / 2) + " " + ((minY + maxY) / 2)
    line(text, "View1", "ViewCenter", center + " 0 m")
    line(text, "View1", "ViewPosition", center + " " + Math.max(20.0, Math.max(maxX - minX, maxY - minY) * 2) + " m")
    text.append("View1 ShowWindow { TRUE }\nView1 Lock2D { TRUE }\n")
    // URIConverter supports file:/ and Eclipse platform:/resource/ destinations.
    val out = model.resourceSet.URIConverter.createOutputStream(outputUri)
    try { out.write(text.toString.getBytes(StandardCharsets.UTF_8)) } finally { out.close }
  }

  private def void exportDistribution(StringBuilder text, EObject d, int seed) {
    val name = refName(d)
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
            vals.add(pMap.get("value_" + i) + uSuf)
            probs.add(pMap.get("prob_" + i))
            i++
          }
          if (vals.size < 2 || Math.abs(probs.fold(0.0, [a, b | a + b]) - 1.0) > 1e-9)
            throw new IllegalArgumentException("Discrete distribution probabilities must sum to 1: " + name)
          text.append("Define DiscreteDistribution { " + name + " }\n")
          line(text, name, "UnitType", unitKw)
          line(text, name, "RandomSeed", seed)
          line(text, name, "ValueList", vals.join(" "))
          line(text, name, "ProbabilityList", probs.join(" "))
        }
      }
      case "CONTINUOUS": {
        val vals = new ArrayList<String>
        val cumprobs = new ArrayList<Double>
        var i = 0
        while (pMap.containsKey("value_" + i)) {
          vals.add(pMap.get("value_" + i) + uSuf)
          cumprobs.add(pMap.get("cumprob_" + i))
          i++
        }
        if (vals.size < 2) throw new IllegalArgumentException("Continuous distribution requires at least 2 points: " + name)
        text.append("Define ContinuousDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "ValueList", vals.join(" "))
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
          vals.add((0.0 * scale) + uSuf)
          probs.add(1.0)
        } else if (p >= 1.0) {
          vals.add((n * scale) + uSuf)
          probs.add(1.0)
        } else {
          val logP = Math.log(p)
          val logQ = Math.log(1.0 - p)
          val logFactN = logFactorial(n)
          var sum = 0.0
          for (k : 0..n) {
            val pk = Math.exp(logFactN - logFactorial(k) - logFactorial(n - k) + k * logP + (n - k) * logQ)
            if (pk > 1e-12) {
              vals.add((k * scale) + uSuf)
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
        line(text, name, "ValueList", vals.join(" "))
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
            vals.add((k * scale) + uSuf)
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
        line(text, name, "ValueList", vals.join(" "))
        line(text, name, "ProbabilityList", norm.join(" "))
      }
      default:
        throw new IllegalArgumentException("Unsupported distribution kind: " + kind)
    }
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
   * A visited set bounds loops; explicit model positions take precedence. */
  private def layout(List<EObject> entities) {
    val depth = new LinkedHashMap<EObject, Integer>
    val pending = new ArrayList<EObject>
    for (e : entities.filter[#{"EntityGenerator", "SubModelStart"}.contains(eClass.name)]) {
      depth.put(e, 0)
      pending.add(e)
    }
    var cursor = 0
    while (cursor < pending.size) {
      val e = pending.get(cursor)
      for (next : successors(e, entities)) {
        if (!depth.containsKey(next)) {
          depth.put(next, depth.get(e) + 1)
          pending.add(next)
        }
      }
      cursor++
    }
    val auxTypes = #{"Resource", "ResourcePool", "ResourceUnit", "DowntimeEntity", "SignalThreshold", "ExpressionThreshold", "EntityContainer", "ExpressionStatistics", "ExpressionLogger", "Text"}
    val lanes = new LinkedHashMap<Integer, Integer>
    val positions = new LinkedHashMap<EObject, List<Double>>
    var auxIdx = 0
    for (e : entities) {
      if (e.eClass.name != "Group") {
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
    }
    positions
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
