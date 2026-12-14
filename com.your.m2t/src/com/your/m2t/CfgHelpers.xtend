package com.your.m2t

import java.util.ArrayList
import java.util.List
import java.util.Map
import org.eclipse.emf.ecore.EObject

/** Shared EMF reflection, CFG formatting, and graph-traversal helpers for M2T modules. */
package class CfgHelpers {
  static def Object value(EObject e, String feature) {
    val f = e.eClass.getEStructuralFeature(feature)
    if (f === null) null else e.eGet(f)
  }

  static def boolean isSet(EObject e, String feature) {
    val f = e.eClass.getEStructuralFeature(feature)
    f !== null && e.eIsSet(f)
  }

  static def double number(EObject e, String feature) {
    val n = coordinate(e, feature)
    if (n < 0) throw new IllegalArgumentException("Invalid " + feature + ": " + n)
    n
  }

  static def double coordinate(EObject e, String feature) {
    val v = value(e, feature)
    if (!(v instanceof Number)) throw new IllegalArgumentException("Missing numeric feature " + feature)
    val n = (v as Number).doubleValue
    if (!Double.isFinite(n)) throw new IllegalArgumentException("Invalid " + feature + ": " + n)
    n
  }

  static def String bool(Object v) {
    if (Boolean.TRUE == v) "TRUE" else "FALSE"
  }

  static def void line(StringBuilder text, String name, String keyword, Object v) {
    if (v !== null) text.append(name + " " + keyword + " { " + v + " }\n")
  }

  static def void duration(StringBuilder text, EObject e, String feature, String keyword, String name) {
    line(text, name, keyword, number(e, feature) + " s")
  }

  static def void timeOrDist(StringBuilder text, EObject e, String numFeature, String distFeature, String keyword, String name, Map<EObject, String> nameMap) {
    val dist = value(e, distFeature)
    if (dist !== null) line(text, name, keyword, refName(dist, nameMap))
    else duration(text, e, numFeature, keyword, name)
  }

  static def void exprOrTimeOrDist(StringBuilder text, EObject e, String exprFeature, String numFeature, String distFeature, String keyword, String name, Map<EObject, String> nameMap) {
    val expr = value(e, exprFeature)
    if (expr instanceof String && !(expr as String).trim.empty) line(text, name, keyword, quote((expr as String).trim))
    else timeOrDist(text, e, numFeature, distFeature, keyword, name, nameMap)
  }

  static def Object intOrExpr(EObject e, String exprFeature, String intFeature) {
    val expr = value(e, exprFeature)
    if (expr instanceof String && !(expr as String).trim.empty) quote((expr as String).trim)
    else value(e, intFeature)
  }

  static def void reference(StringBuilder text, EObject e, String feature, String keyword, Map<EObject, String> nameMap) {
    line(text, nameMap.get(e), keyword, refName(value(e, feature), nameMap))
  }

  static def void emitRefList(StringBuilder text, EObject e, String feature, String keyword, Map<EObject, String> nameMap) {
    val items = value(e, feature) as List<?>
    if (items !== null && !items.empty)
      line(text, nameMap.get(e), keyword, items.map[refName(it, nameMap)].join("  "))
  }

  static def void validateRefList(EObject e, String feature, Map<EObject, String> nameMap) {
    val items = value(e, feature) as List<?>
    if (items !== null) items.forEach[refName(it, nameMap)]
  }

  static def String refName(Object ref, Map<EObject, String> nameMap) {
    val name = nameMap.get(ref)
    if (name === null) throw new IllegalArgumentException("Reference has no exported declaration: " + ref)
    name
  }

  static def String sanitizeName(EObject e) {
    val raw = value(e, "name")
    var base = if (raw === null) e.eClass.name else raw.toString.trim.replaceAll("[^A-Za-z0-9_]", "_")
    if (base.empty) base = e.eClass.name
    if (!base.substring(0, 1).matches("[A-Za-z_]")) base = "E_" + base
    base
  }

  static def String sanitizeCfgText(String raw, String fallback) {
    if (raw === null) return fallback
    val cleaned = raw.replaceAll("['\"{}\r\n]", " ").trim.replaceAll("\\s+", " ")
    if (cleaned.empty) fallback else cleaned
  }

  static def String quote(String text) {
    if (text.contains("'") || text.contains("\n") || text.contains("\r") || text.contains("{") || text.contains("}"))
      throw new IllegalArgumentException("Expression contains unsupported CFG delimiters: " + text)
    "'" + text + "'"
  }

  static def List<Double> probabilities(EObject d) {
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
    if (weights.size < 2 || Math.abs(weights.fold(0.0, [a, b | a + b]) - 1) > 1e-9)
      throw new IllegalArgumentException("Branch probabilities must sum to 1")
    weights
  }

  static def String unitKeyword(Object u) {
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

  static def List<String> exprBodies(EObject e, String feature) {
    val items = value(e, feature) as List<EObject>
    if (items === null) return #[]
    val out = new ArrayList<String>
    for (item : items) {
      val b = value(item, "body")
      out.add(if (b === null) "" else b.toString.trim)
    }
    out
  }

  static def List<String> assignExpressions(EObject e) {
    val list = exprBodies(e, "assignments")
    if (!list.empty) return list
    val attr = value(e, "attribute")
    val v = value(e, "value")
    if (attr !== null && !attr.toString.trim.empty && v !== null && !v.toString.trim.empty)
      return #["this.obj." + attr.toString.trim + " = " + v.toString.trim]
    #[]
  }

  static def List<String> loggerTraces(EObject e) {
    val list = exprBodies(e, "valueTraces")
    if (!list.empty) return list
    val raw = value(e, "expressions")
    if (raw instanceof String && !(raw as String).trim.empty) return #[(raw as String).trim]
    #[]
  }

  static def String xyz(List<Double> p) {
    p.get(0) + " " + p.get(1) + " " + p.get(2) + " m"
  }

  static def List<EObject> successors(EObject e, List<EObject> entities) {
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

  static def String descText(EObject e) {
    val d = value(e, "groupDescription")
    if (d === null) "" else d.toString
  }

  static def List<EObject> groupMembers(EObject grp) {
    val items = value(grp, "members") as List<?>
    val res = new ArrayList<EObject>
    if (items !== null) for (item : items) if (item instanceof EObject) res.add(item)
    res
  }

  static def boolean isPrimaryNode(EObject e) {
    #{"EntityGenerator", "EntitySink", "Server", "EntityProcessor", "EntityDelay", "Branch", "Duplicate", "Combine", "Assemble", "Pack", "Unpack", "SubModel", "EntitySignal", "EntityGate"}.contains(e.eClass.name)
  }

  static def boolean bmBoolean(Map<String, Object> bm, String key) {
    Boolean.TRUE == bm.get(key)
  }

  static def double bmDouble(Map<String, Object> bm, String key) {
    (bm.get(key) as Number).doubleValue
  }
}
