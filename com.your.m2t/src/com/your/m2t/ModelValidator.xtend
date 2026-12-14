package com.your.m2t

import java.util.List
import java.util.Map
import org.eclipse.emf.ecore.EObject

import static com.your.m2t.CfgHelpers.*

/** Validates JaamSim semantic entities and distribution references before CFG generation. */
package class ModelValidator {
  static def void validateDistributions(List<EObject> entities, List<EObject> distributions, Map<EObject, String> nameMap) {
    val exprTexts = new java.util.ArrayList<String>
    for (e : entities) {
      for (f : #["choice", "expression", "sampleValue", "dataSource", "serviceTimeExpr", "durationExpr", "travelTimeExpr", "capacityExpr", "numberToPackExpr"]) {
        val v = value(e, f)
        if (v instanceof String && !(v as String).trim.empty) exprTexts.add(v as String)
      }
      exprTexts.addAll(assignExpressions(e))
      exprTexts.addAll(exprBodies(e, "dataSources"))
      exprTexts.addAll(loggerTraces(e))
      val cos = value(e, "customOutputs") as List<EObject>
      if (cos !== null) for (co : cos) {
        val exp = value(co, "exp") as EObject
        if (exp !== null) {
          val b = value(exp, "body")
          if (b instanceof String) exprTexts.add(b)
        }
      }
    }
    for (d : distributions) {
      if (value(d, "kind").toString == "NONSTAT_EXPONENTIAL") {
        refName(value(d, "expectedArrivalsRef"), nameMap)
      }
      val branchRefs = entities.filter[eClass.name == "Branch" && value(it, "choiceDistribution") === d].size
      val distToken = "[" + nameMap.get(d) + "]"
      val exprRefs = exprTexts.filter[contains(distToken)].size
      val distRefCount = branchRefs
        + exprRefs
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
  }

  static def void validateEntity(EObject e, Map<EObject, String> nameMap) {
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
        refName(value(e, "prototype"), nameMap)
        refName(value(e, "nextComponent"), nameMap)
        val firstDist = value(e, "firstArrivalDistribution")
        if (firstDist !== null) refName(firstDist, nameMap) else number(e, "firstArrivalTime")
        val interDist = value(e, "interArrivalDistribution")
        if (interDist !== null) refName(interDist, nameMap)
        else if (number(e, "interArrivalTime") <= 0)
          throw new IllegalArgumentException("Generator requires positive interArrivalTime")
        if (number(e, "entitiesPerArrival") <= 0)
          throw new IllegalArgumentException("Generator requires positive entitiesPerArrival")
      }
      case "FileToVector",
      case "FileToMatrix": {
        val fn = value(e, "fileName")
        if (fn === null || fn.toString.trim.empty) throw new IllegalArgumentException(e.eClass.name + " requires fileName")
        quote(fn.toString.trim)
      }
      case "TimeSeries": {
        val vl = value(e, "valueList")
        if (vl === null || vl.toString.trim.empty) throw new IllegalArgumentException("TimeSeries requires valueList")
        number(e, "cycleTime")
      }
      case "TimeSeriesThreshold": {
        refName(value(e, "timeSeriesRef"), nameMap)
        coordinate(e, "minOpenLimit")
      }
      case "EntityDelay": {
        refName(value(e, "nextComponent"), nameMap)
        val dex = value(e, "durationExpr")
        if (dex instanceof String && !(dex as String).trim.empty) quote((dex as String).trim)
        else {
          val durDist = value(e, "durationDistribution")
          if (durDist !== null) refName(durDist, nameMap) else number(e, "duration")
        }
      }
      case "Resource": {
        val cex = value(e, "capacityExpr")
        if (cex instanceof String && !(cex as String).trim.empty) quote((cex as String).trim)
        else if (coordinate(e, "capacity") < 1) throw new IllegalArgumentException("Resource capacity must be >= 1")
      }
      case "ResourceUnit": {
        if (value(e, "resourcePool") !== null) refName(value(e, "resourcePool"), nameMap)
        validateRefList(e, "immediateMaintenanceList", nameMap)
        validateRefList(e, "forcedMaintenanceList", nameMap)
      }
      case "DowntimeEntity": {
        if (value(e, "intervalWorkingEntity") !== null) refName(value(e, "intervalWorkingEntity"), nameMap)
        val fDist = value(e, "firstDowntimeDistribution")
        if (fDist !== null) refName(fDist, nameMap) else number(e, "firstDowntime")
        val iDist = value(e, "intervalDistribution")
        if (iDist !== null) refName(iDist, nameMap)
        else if (number(e, "interval") <= 0) throw new IllegalArgumentException("Downtime interval must be > 0")
        val dDist = value(e, "durationDistribution")
        if (dDist !== null) refName(dDist, nameMap)
        else if (number(e, "duration") <= 0) throw new IllegalArgumentException("Downtime duration must be > 0")
      }
      case "Server": {
        val queue = value(e, "waitQueue")
        refName(queue, nameMap)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("Server.waitQueue must reference a Queue")
        refName(value(e, "nextComponent"), nameMap)
        val sex = value(e, "serviceTimeExpr")
        if (sex instanceof String && !(sex as String).trim.empty) quote((sex as String).trim)
        else {
          val srvDist = value(e, "serviceTimeDistribution")
          if (srvDist !== null) refName(srvDist, nameMap) else number(e, "serviceTime")
        }
        validateRefList(e, "immediateMaintenanceList", nameMap)
        validateRefList(e, "forcedMaintenanceList", nameMap)
        validateRefList(e, "operatingThresholdList", nameMap)
      }
      case "EntityProcessor": {
        val queue = value(e, "waitQueue")
        refName(queue, nameMap)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("EntityProcessor.waitQueue must reference a Queue")
        refName(value(e, "nextComponent"), nameMap)
        val cex = value(e, "capacityExpr")
        if (cex instanceof String && !(cex as String).trim.empty) quote((cex as String).trim)
        else if (coordinate(e, "capacity") < 1) throw new IllegalArgumentException("EntityProcessor capacity must be >= 1")
        val sex = value(e, "serviceTimeExpr")
        if (sex instanceof String && !(sex as String).trim.empty) quote((sex as String).trim)
        else {
          val srvDist = value(e, "serviceTimeDistribution")
          if (srvDist !== null) refName(srvDist, nameMap) else number(e, "duration")
        }
        val resList = value(e, "resourceList") as List<?>
        if (resList !== null && !resList.empty) {
          resList.forEach[refName(it, nameMap)]
          val units = value(e, "numberOfUnits")
          if (units === null || units.toString.trim.empty)
            throw new IllegalArgumentException("EntityProcessor with ResourceList requires NumberOfUnits")
        }
        validateRefList(e, "immediateMaintenanceList", nameMap)
        validateRefList(e, "forcedMaintenanceList", nameMap)
        validateRefList(e, "operatingThresholdList", nameMap)
      }
      case "Seize": {
        val queue = value(e, "waitQueue")
        refName(queue, nameMap)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("Seize.waitQueue must reference a Queue")
        refName(value(e, "nextComponent"), nameMap)
        val resList = value(e, "resourceList") as List<?>
        if (resList === null || resList.empty) throw new IllegalArgumentException("Seize requires ResourceList")
        resList.forEach[refName(it, nameMap)]
        val units = value(e, "numberOfUnits")
        if (units === null || units.toString.trim.empty) throw new IllegalArgumentException("Seize requires NumberOfUnits")
        validateRefList(e, "operatingThresholdList", nameMap)
      }
      case "Release": {
        refName(value(e, "nextComponent"), nameMap)
        val resList = value(e, "resourceList") as List<?>
        if (resList === null || resList.empty) throw new IllegalArgumentException("Release requires ResourceList")
        resList.forEach[refName(it, nameMap)]
        val units = value(e, "numberOfUnits")
        if (units === null || units.toString.trim.empty) throw new IllegalArgumentException("Release requires NumberOfUnits")
      }
      case "EntityConveyor": {
        refName(value(e, "nextComponent"), nameMap)
        val tex = value(e, "travelTimeExpr")
        if (tex instanceof String && !(tex as String).trim.empty) quote((tex as String).trim)
        else {
          val trDist = value(e, "travelTimeDistribution")
          if (trDist !== null) refName(trDist, nameMap) else number(e, "travelTime")
        }
      }
      case "Queue": {
        val rDest = value(e, "renegeDestination")
        if (rDest !== null) refName(rDest, nameMap)
        val rDist = value(e, "renegeTimeDistribution")
        if (rDist !== null) refName(rDist, nameMap)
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
        refName(value(e, "nextComponent"), nameMap)
      }
      case "SubModelStart": {
        refName(value(e, "nextComponent"), nameMap)
      }
      case "Duplicate": {
        refName(value(e, "nextComponent"), nameMap)
        val targets = value(e, "targetComponentList") as List<?>
        if (targets === null || targets.empty) throw new IllegalArgumentException("Duplicate requires TargetComponentList")
        targets.forEach[refName(it, nameMap)]
      }
      case "Combine": {
        refName(value(e, "nextComponent"), nameMap)
        val wq = value(e, "waitQueueList") as List<?>
        if (wq === null || wq.size < 2) throw new IllegalArgumentException("Combine requires at least 2 WaitQueues")
        wq.forEach[refName(it, nameMap)]
        number(e, "duration")
        val m = value(e, "match")
        if (m instanceof String && !(m as String).trim.empty) quote((m as String).trim)
      }
      case "Assemble": {
        refName(value(e, "nextComponent"), nameMap)
        refName(value(e, "prototype"), nameMap)
        val wq = value(e, "waitQueueList") as List<?>
        if (wq === null || wq.size < 2) throw new IllegalArgumentException("Assemble requires at least 2 WaitQueues")
        wq.forEach[refName(it, nameMap)]
        number(e, "duration")
        val m = value(e, "match")
        if (m instanceof String && !(m as String).trim.empty) quote((m as String).trim)
      }
      case "EntitySignal": {
        refName(value(e, "nextComponent"), nameMap)
        refName(value(e, "targetSignalThreshold"), nameMap)
      }
      case "EntityGate": {
        refName(value(e, "nextComponent"), nameMap)
        val queue = value(e, "waitQueue")
        refName(queue, nameMap)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("EntityGate.waitQueue must reference a Queue")
        val th = value(e, "operatingThresholdList") as List<?>
        if (th === null || th.empty) throw new IllegalArgumentException("EntityGate requires OperatingThresholdList")
        th.forEach[refName(it, nameMap)]
      }
      case "Assign": {
        refName(value(e, "nextComponent"), nameMap)
        val exprs = assignExpressions(e)
        if (exprs.empty) throw new IllegalArgumentException("Assign requires at least one assignment expression")
        for (ex : exprs) {
          if (ex.empty) throw new IllegalArgumentException("Assign expression cannot be blank")
          quote(ex)
        }
      }
      case "Pack": {
        refName(value(e, "nextComponent"), nameMap)
        val queue = value(e, "waitQueue")
        refName(queue, nameMap)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("Pack.waitQueue must reference a Queue")
        val proto = value(e, "prototypeContainer")
        refName(proto, nameMap)
        if (!(proto instanceof EObject) || (proto as EObject).eClass.name != "EntityContainer")
          throw new IllegalArgumentException("Pack.prototypeContainer must reference an EntityContainer")
        val pex = value(e, "numberToPackExpr")
        if (pex instanceof String && !(pex as String).trim.empty) quote((pex as String).trim)
        else if (coordinate(e, "numberToPack") < 1) throw new IllegalArgumentException("Pack numberToPack must be >= 1")
        val sex = value(e, "serviceTimeExpr")
        if (sex instanceof String && !(sex as String).trim.empty) quote((sex as String).trim)
        else {
          val stDist = value(e, "serviceTimeDistribution")
          if (stDist !== null) refName(stDist, nameMap) else number(e, "serviceTime")
        }
        validateRefList(e, "operatingThresholdList", nameMap)
      }
      case "Unpack": {
        refName(value(e, "nextComponent"), nameMap)
        val queue = value(e, "waitQueue")
        refName(queue, nameMap)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("Unpack.waitQueue must reference a Queue")
        val sex = value(e, "serviceTimeExpr")
        if (sex instanceof String && !(sex as String).trim.empty) quote((sex as String).trim)
        else {
          val stDist = value(e, "serviceTimeDistribution")
          if (stDist !== null) refName(stDist, nameMap) else number(e, "serviceTime")
        }
        validateRefList(e, "operatingThresholdList", nameMap)
      }
      case "AddTo": {
        refName(value(e, "nextComponent"), nameMap)
        val queue = value(e, "waitQueue")
        refName(queue, nameMap)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("AddTo.waitQueue must reference a Queue")
        val cQueue = value(e, "containerQueue")
        refName(cQueue, nameMap)
        if (!(cQueue instanceof EObject) || (cQueue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("AddTo.containerQueue must reference a Queue")
        if (coordinate(e, "numberToAdd") < 1) throw new IllegalArgumentException("AddTo numberToAdd must be >= 1")
        val stDist = value(e, "serviceTimeDistribution")
        if (stDist !== null) refName(stDist, nameMap) else number(e, "serviceTime")
      }
      case "RemoveFrom": {
        refName(value(e, "nextComponent"), nameMap)
        refName(value(e, "nextForContainers"), nameMap)
        val queue = value(e, "waitQueue")
        refName(queue, nameMap)
        if (!(queue instanceof EObject) || (queue as EObject).eClass.name != "Queue")
          throw new IllegalArgumentException("RemoveFrom.waitQueue must reference a Queue")
        if (coordinate(e, "numberToRemove") < 1) throw new IllegalArgumentException("RemoveFrom numberToRemove must be >= 1")
        val stDist = value(e, "serviceTimeDistribution")
        if (stDist !== null) refName(stDist, nameMap) else number(e, "serviceTime")
      }
      case "Statistics": {
        refName(value(e, "nextComponent"), nameMap)
        val sv = value(e, "sampleValue")
        if (sv === null || sv.toString.trim.empty) throw new IllegalArgumentException("Statistics requires sampleValue")
        quote(sv.toString.trim)
      }
      case "EntityLogger": {
        refName(value(e, "nextComponent"), nameMap)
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
        members.forEach[refName(it, nameMap)]
      }
      case "Text": {
        val ds = value(e, "dataSource")
        if (ds instanceof String && !(ds as String).trim.empty) quote((ds as String).trim)
        val txt = value(e, "text")
        if (txt === null || txt.toString.trim.empty) throw new IllegalArgumentException("Text requires Format text")
        quote(txt.toString.trim)
      }
      case "Graph": {
        val ds = exprBodies(e, "dataSources")
        if (ds.empty) throw new IllegalArgumentException("Graph requires DataSource expressions")
        for (ex : ds) {
          if (ex.empty) throw new IllegalArgumentException("Graph DataSource cannot be blank")
          quote(ex)
        }
      }
      case "BarGauge",
      case "BooleanIndicator": {
        val expr = value(e, "expression")
        if (expr === null || expr.toString.trim.empty) throw new IllegalArgumentException(e.eClass.name + " requires expression")
        quote(expr.toString.trim)
      }
      case "Branch": {
        val targets = value(e, "nextComponentList") as List<?>
        if (targets === null || targets.empty) throw new IllegalArgumentException("Branch requires destinations")
        targets.forEach[refName(it, nameMap)]
        val choice = value(e, "choice")
        val dist = value(e, "choiceDistribution")
        if (dist === null) {
          if (choice === null || choice.toString.trim.empty) throw new IllegalArgumentException("Branch requires Choice")
          quote(choice.toString)
        } else {
          if (choice !== null && !choice.toString.trim.empty)
            throw new IllegalArgumentException("Branch cannot specify both an expression and a distribution")
          refName(dist, nameMap)
          if (!(dist instanceof EObject) || probabilities(dist as EObject).size != targets.size)
            throw new IllegalArgumentException("Branch probabilities must match the destinations")
        }
      }
    }
  }
}
