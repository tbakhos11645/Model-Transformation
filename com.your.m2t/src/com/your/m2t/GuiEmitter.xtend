package com.your.m2t

import java.util.ArrayList
import java.util.LinkedHashMap
import java.util.List
import java.util.Map
import java.util.Set
import org.eclipse.emf.ecore.EObject

import static com.your.m2t.CfgHelpers.*

package class GuiContext {
  public boolean showBands
  public String evenModelName
  public String oddModelName
  public String subModelBandModelName
  public val bandBgEntries = new ArrayList<List<Object>>
  public val bandTitleEntries = new ArrayList<List<Object>>
  public val labelEntries = new ArrayList<List<String>>
  public val hudSpecs = new ArrayList<List<String>>
}

/** Emits swimlane backdrops/headers, EntityLabels, live KPI OverlayText HUD, and View1 framing. */
package class GuiEmitter {
  static def String uniqueName(String prefix, String base, Set<String> usedNames) {
    var candidate = prefix + base
    var suffix = 2
    while (!usedNames.add(candidate)) {
      candidate = prefix + base + "_" + suffix
      suffix = suffix + 1
    }
    candidate
  }

  static def GuiContext prepareAndDefine(
    StringBuilder text,
    List<EObject> entities,
    List<EObject> distributions,
    LayoutPlan plan,
    Map<EObject, String> nameMap,
    Set<String> usedNames
  ) {
    val gui = new GuiContext
    gui.showBands = plan.bandMeta.size >= 2 || !plan.subModelBandMeta.empty
    if (gui.showBands) {
      gui.evenModelName = uniqueName("", "SwimlaneModel_Even", usedNames)
      gui.oddModelName = uniqueName("", "SwimlaneModel_Odd", usedNames)
      if (!plan.subModelBandMeta.empty) gui.subModelBandModelName = uniqueName("", "SubModelBandModel", usedNames)
      val allBands = new ArrayList<LinkedHashMap<String, Object>>
      allBands.addAll(plan.bandMeta)
      allBands.addAll(plan.subModelBandMeta)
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
        val bgName = uniqueName("", "SwimlaneBg_" + (i + 1), usedNames)
        val titleName = uniqueName("", "SwimlaneTitle_" + (i + 1), usedNames)
        val modelRef = if (bmBoolean(bm, "isSubModel")) gui.subModelBandModelName else if (i % 2 == 0) gui.evenModelName else gui.oddModelName
        gui.bandBgEntries.add(#[bgName, modelRef, bandCenterX, bandCenterY, bandWidth, bandHeight])
        gui.bandTitleEntries.add(#[titleName, bm.get("label").toString, titleX, bandCenterY])
      }
      val shapeModels = new ArrayList<String>
      shapeModels.add(gui.evenModelName)
      shapeModels.add(gui.oddModelName)
      if (gui.subModelBandModelName !== null) shapeModels.add(gui.subModelBandModelName)
      text.append("Define ShapeModel { " + shapeModels.join("  ") + " }\n")
      text.append("Define Text { " + gui.bandTitleEntries.map[get(0).toString].join("  ") + " }\n")
    }
    for (e : entities) {
      if (!#{"Group", "EntityConveyor", "Text", "Graph"}.contains(e.eClass.name)) {
        val targetName = nameMap.get(e)
        gui.labelEntries.add(#[allocLabelName(targetName, usedNames), targetName])
      }
    }
    for (d : distributions) {
      val targetName = nameMap.get(d)
      gui.labelEntries.add(#[allocLabelName(targetName, usedNames), targetName])
    }
    if (!gui.labelEntries.empty) {
      text.append("Define EntityLabel { " + gui.labelEntries.map[get(0)].join("  ") + " }\n")
    }
    gui.hudSpecs.addAll(buildKpiHud(entities, nameMap, usedNames))
    text.append("Define ColladaModel { Axis Grid100x100 }\n")
    val dispEntities = new ArrayList<String>
    dispEntities.addAll(gui.bandBgEntries.map[get(0).toString])
    dispEntities.addAll(#["XY-Grid", "XYZ-Axis"])
    text.append("Define DisplayEntity { " + dispEntities.join("  ") + " }\n")
    val overlays = new ArrayList<String>
    overlays.add("Title")
    overlays.addAll(gui.hudSpecs.map[get(0)])
    text.append("Define OverlayClock { Clock }\nDefine OverlayText { " + overlays.join("  ") + " }\nDefine View { View1 }\n\n")
    gui
  }

  static def void emitSimulationDefaults(StringBuilder text) {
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
  }

  static def void emitGuiSections(
    StringBuilder text,
    EObject rootModel,
    GuiContext gui,
    LayoutPlan plan,
    List<List<Double>> distPositions
  ) {
    if (gui.showBands) {
      text.append("\n# Swimlane Graphics\n")
      line(text, gui.evenModelName, "Shape", "RECTANGLE")
      line(text, gui.evenModelName, "Filled", "TRUE")
      line(text, gui.evenModelName, "FillColour", "240 246 252")
      line(text, gui.evenModelName, "Outlined", "TRUE")
      line(text, gui.evenModelName, "LineColour", "180 198 220")
      line(text, gui.evenModelName, "LineWidth", "1")
      line(text, gui.oddModelName, "Shape", "RECTANGLE")
      line(text, gui.oddModelName, "Filled", "TRUE")
      line(text, gui.oddModelName, "FillColour", "246 247 249")
      line(text, gui.oddModelName, "Outlined", "TRUE")
      line(text, gui.oddModelName, "LineColour", "195 202 212")
      line(text, gui.oddModelName, "LineWidth", "1")
      if (gui.subModelBandModelName !== null) {
        line(text, gui.subModelBandModelName, "Shape", "RECTANGLE")
        line(text, gui.subModelBandModelName, "Filled", "TRUE")
        line(text, gui.subModelBandModelName, "FillColour", "254 250 236")
        line(text, gui.subModelBandModelName, "Outlined", "TRUE")
        line(text, gui.subModelBandModelName, "LineColour", "215 195 140")
        line(text, gui.subModelBandModelName, "LineWidth", "1")
      }
      for (bg : gui.bandBgEntries) {
        val bgN = bg.get(0).toString
        line(text, bgN, "DisplayModel", bg.get(1))
        line(text, bgN, "Position", bg.get(2) + " " + bg.get(3) + " -0.1 m")
        line(text, bgN, "Size", bg.get(4) + " " + bg.get(5) + " 0.0 m")
        line(text, bgN, "Movable", "FALSE")
      }
      for (bt : gui.bandTitleEntries) {
        val tN = bt.get(0).toString
        val lblTxt = sanitizeCfgText(bt.get(1).toString, "Swimlane")
        line(text, tN, "Format", "'" + lblTxt + "'")
        line(text, tN, "TextHeight", "0.5 m")
        line(text, tN, "FontStyle", "BOLD")
        line(text, tN, "FontColour", "25 55 109")
        line(text, tN, "Position", bt.get(2) + " " + bt.get(3) + " 0.0 m")
      }
    }
    if (!gui.labelEntries.empty) {
      text.append("\n# Entity Labels\n")
      for (le : gui.labelEntries) {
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
    val rawTitle = value(rootModel, "name")
    val modelTitle = if (rawTitle !== null && !rawTitle.toString.trim.empty && rawTitle.toString.trim != "SimModel")
      sanitizeCfgText(rawTitle.toString, "BPMN Simulation") else "BPMN Simulation"
    text.append("Title Description { 'Title for the simulation model' }\n")
    text.append("Title ScreenPosition { 15 15 }\nTitle Format { '" + modelTitle + "' }\nTitle TextHeight { 18 }\nTitle FontColour { 150 23 46 }\nTitle FontStyle { BOLD }\n")
    for (i : 0 ..< gui.hudSpecs.size) {
      val h = gui.hudSpecs.get(i)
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
    for (p : plan.positions.values) {
      allXs.add(p.get(0))
      allYs.add(p.get(1))
    }
    for (dp : distPositions) {
      allXs.add(dp.get(0))
      allYs.add(dp.get(1))
    }
    for (bt : gui.bandTitleEntries) {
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
  }

  private static def String allocLabelName(String targetName, Set<String> usedNames) {
    val dot = targetName.lastIndexOf('.')
    if (dot > 0) uniqueName(targetName.substring(0, dot + 1), targetName.substring(dot + 1) + "_Label", usedNames)
    else uniqueName("", targetName + "_Label", usedNames)
  }

  private static def List<List<String>> buildKpiHud(List<EObject> entities, Map<EObject, String> nameMap, Set<String> usedNames) {
    val hud = new ArrayList<List<String>>
    hud.add(#[uniqueName("", "KpiHud_Header", usedNames), "HEADER", "'Live KPIs'"])
    val sinks = entities.filter[eClass.name == "EntitySink"].take(4).toList
    if (sinks.size == 1) {
      val s = nameMap.get(sinks.head)
      hud.add(#[uniqueName("", "KpiHud_Throughput", usedNames), "DATA", "'[" + s + "].NumberProcessed'", "'Completed (" + s + "): %.0f'"])
    } else if (sinks.size > 1) {
      val fmtParts = sinks.map[nameMap.get(it) + "=%.0f"].join(" | ")
      val argParts = sinks.map["[" + nameMap.get(it) + "].NumberProcessed"].join(", ")
      hud.add(#[uniqueName("", "KpiHud_Throughput", usedNames), "DATA", "'format(\"Completed: " + fmtParts + "\", " + argParts + ")'", "'%s'"])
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
      hud.add(#[uniqueName("", "KpiHud_Act_" + hud.size, usedNames), "DATA", expr, "'%s'"])
    }
    val resources = entities.filter[#{"Resource", "ResourcePool"}.contains(eClass.name)].take(3).toList
    for (res : resources) {
      val rName = nameMap.get(res)
      val expr = "'format(\"" + rName + ": Seized %.0f | AvgInUse %.2f\", [" + rName + "].UnitsSeized, [" + rName + "].UnitsInUseAverage)'"
      hud.add(#[uniqueName("", "KpiHud_Res_" + hud.size, usedNames), "DATA", expr, "'%s'"])
    }
    hud
  }
}
