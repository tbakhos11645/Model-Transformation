package com.your.m2t

import java.util.ArrayList
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.List
import java.util.Map
import org.eclipse.emf.ecore.EObject

import static com.your.m2t.CfgHelpers.*

package class LayoutPlan {
  public val positions = new LinkedHashMap<EObject, List<Double>>
  public val bandMeta = new ArrayList<LinkedHashMap<String, Object>>
  public val subModelBandMeta = new ArrayList<LinkedHashMap<String, Object>>
}

/** Coordinates 2D placement for flat flows, multi-pool/multi-lane swimlanes, and isolated SubModels. */
package class LayoutEngine {
  static def LayoutPlan compute(List<EObject> entities, Map<EObject, String> nameMap) {
    val plan = new LayoutPlan
    val positions = plan.positions
    val bandMeta = plan.bandMeta
    val subModelBandMeta = plan.subModelBandMeta
    val auxTypes = #{"FileToVector", "FileToMatrix", "TimeSeries", "TimeSeriesThreshold", "Resource", "ResourcePool", "ResourceUnit", "DowntimeEntity", "SignalThreshold", "ExpressionThreshold", "EntityContainer", "ExpressionStatistics", "ExpressionLogger", "Text", "Graph", "BarGauge", "BooleanIndicator"}
    val dashTypes = #{"Graph", "BarGauge", "BooleanIndicator"}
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
      var dashIdx = 0
      for (e : topEntities) {
        val d = if (depth.containsKey(e)) depth.get(e) else 0
        val lane = if (lanes.containsKey(d)) lanes.get(d) else 0
        val isDash = dashTypes.contains(e.eClass.name) || (e.eClass.name == "Text" && value(e, "dataSource") instanceof String && !(value(e, "dataSource") as String).trim.empty)
        val isAux = auxTypes.contains(e.eClass.name)
        if (e.eClass.name != "SimEntity" && !isAux) lanes.put(d, lane + 1)
        val p = value(e, "position")
        if (p instanceof EObject) {
          positions.put(e, #[coordinate(p, "x"), coordinate(p, "y"), coordinate(p, "z")])
        } else if (isDash) {
          positions.put(e, #[dashIdx * 7.0, 14.0, 0.0])
          dashIdx++
        } else if (isAux) {
          positions.put(e, #[auxIdx * 3.0, 7.0, 0.0])
          auxIdx++
        } else {
          positions.put(e, #[d * 3.0, if (e.eClass.name == "SimEntity") 4.0 else -lane * 3.0, 0.0])
        }
      }
    } else {
      // Place SimEntity, aux, and dashboard entities cleanly in header rows.
      var auxIdx = 0
      var dashIdx = 0
      for (e : topEntities) {
        val p = value(e, "position")
        val isDash = dashTypes.contains(e.eClass.name) || (e.eClass.name == "Text" && value(e, "dataSource") instanceof String && !(value(e, "dataSource") as String).trim.empty)
        if (e.eClass.name == "SimEntity") {
          if (p instanceof EObject) positions.put(e, #[coordinate(p, "x"), coordinate(p, "y"), coordinate(p, "z")])
          else positions.put(e, #[0.0, 4.0, 0.0])
        } else if (isDash) {
          if (p instanceof EObject) positions.put(e, #[coordinate(p, "x"), coordinate(p, "y"), coordinate(p, "z")])
          else {
            positions.put(e, #[dashIdx * 7.0, 14.0, 0.0])
            dashIdx++
          }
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
    plan
  }

  static def List<Double> conveyorMidpoint(EObject source, EObject target, List<Double> start, List<Double> end, List<Double> fallback) {
    if (source !== null && target !== null && start !== null && end !== null) {
      if (Math.abs(start.get(1) - end.get(1)) < 1e-6) {
        if (end.get(0) > start.get(0)) #[(start.get(0) + end.get(0)) / 2.0, start.get(1), 0.0]
        else #[(start.get(0) + end.get(0)) / 2.0, start.get(1) - 1.8, 0.0]
      } else {
        #[(start.get(0) + end.get(0)) / 2.0, (start.get(1) + end.get(1)) / 2.0, 0.0]
      }
    } else fallback
  }

  private static def void runBfs(LinkedHashMap<EObject, Integer> depth, ArrayList<EObject> pending, List<EObject> scope) {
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

  private static def void runIntraBandBfs(LinkedHashMap<EObject, Integer> depth, ArrayList<EObject> pending, LinkedHashMap<EObject, Integer> entityBand, int bIdx, List<EObject> allEntities) {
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

  private static def LinkedHashMap<String, Object> makeBandMeta(String label, double baseY, boolean isSubModel, List<EObject> bandNodes, LinkedHashMap<EObject, List<Double>> positions) {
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
}
