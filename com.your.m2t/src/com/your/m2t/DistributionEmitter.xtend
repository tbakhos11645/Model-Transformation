package com.your.m2t

import java.util.ArrayList
import java.util.LinkedHashMap
import java.util.List
import java.util.Map
import org.eclipse.emf.ecore.EObject

import static com.your.m2t.CfgHelpers.*

/** Emits JaamSim distribution definitions, parameters, and placement coordinates. */
package class DistributionEmitter {
  static def void exportDistribution(StringBuilder text, EObject d, int seed, int distIdx, Map<EObject, String> nameMap) {
    val name = refName(d, nameMap)
    val distPos = (distIdx * 3.0) + " 10.0 0.0 m"
    val kind = value(d, "kind").toString
    val pMap = new LinkedHashMap<String, Double>
    val pExprMap = new LinkedHashMap<String, String>
    for (p : value(d, "parameters") as List<EObject>) {
      val k = value(p, "name").toString
      val pex = value(p, "expression")
      if (pex instanceof String && !(pex as String).trim.empty) pExprMap.put(k, (pex as String).trim)
      else pMap.put(k, coordinate(p, "value"))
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
        line(text, name, "MinValue", paramOrExpr(pExprMap, pMap, "minValue", uSuf, name))
        line(text, name, "MaxValue", paramOrExpr(pExprMap, pMap, "maxValue", uSuf, name))
      }
      case "TRIANGULAR": {
        text.append("Define TriangularDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "MinValue", paramOrExpr(pExprMap, pMap, "minValue", uSuf, name))
        line(text, name, "Mode", paramOrExpr(pExprMap, pMap, "mode", uSuf, name))
        line(text, name, "MaxValue", paramOrExpr(pExprMap, pMap, "maxValue", uSuf, name))
      }
      case "NORMAL": {
        text.append("Define NormalDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "Mean", paramOrExpr(pExprMap, pMap, "mean", uSuf, name))
        line(text, name, "StandardDeviation", paramOrExpr(pExprMap, pMap, "standardDeviation", uSuf, name))
        if (pMap.containsKey("minValue") || pExprMap.containsKey("minValue"))
          line(text, name, "MinValue", paramOrExpr(pExprMap, pMap, "minValue", uSuf, name))
        if (pMap.containsKey("maxValue") || pExprMap.containsKey("maxValue"))
          line(text, name, "MaxValue", paramOrExpr(pExprMap, pMap, "maxValue", uSuf, name))
      }
      case "EXPONENTIAL": {
        text.append("Define ExponentialDistribution { " + name + " }\n")
        line(text, name, "UnitType", unitKw)
        line(text, name, "RandomSeed", seed)
        line(text, name, "Mean", paramOrExpr(pExprMap, pMap, "mean", uSuf, name))
      }
      case "NONSTAT_EXPONENTIAL": {
        text.append("Define NonStatExponentialDist { " + name + " }\n")
        line(text, name, "ExpectedArrivals", refName(value(d, "expectedArrivalsRef"), nameMap))
        line(text, name, "RandomSeed", seed)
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
        line(text, name, "Shape", paramOrExpr(pExprMap, pMap, "shape", "", name))
        line(text, name, "Scale", paramOrExpr(pExprMap, pMap, "scale", uSuf, name))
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

  private static def String paramOrExpr(LinkedHashMap<String, String> exprMap, LinkedHashMap<String, Double> map, String key, String uSuf, String distName) {
    if (exprMap.containsKey(key)) return quote(exprMap.get(key))
    reqParam(map, key, distName) + uSuf
  }

  private static def double reqParam(LinkedHashMap<String, Double> map, String key, String distName) {
    val v = map.get(key)
    if (v === null) throw new IllegalArgumentException("Missing parameter " + key + " on distribution " + distName)
    v
  }

  private static def double logFactorial(int n) {
    var acc = 0.0
    var i = 2
    while (i <= n) {
      acc += Math.log(i)
      i++
    }
    acc
  }
}
