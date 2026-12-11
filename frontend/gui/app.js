"use strict";

const STEP_CATEGORIES = {
  1: new Set(["input"]),
  2: new Set(["ir", "meta"]),
  3: new Set(["bpmn", "bpsim"]),
  4: new Set(["jaamsim", "cfg", "kpi"]),
};

const STEP_PREFERRED_ORDER = {
  all: ["model.cfg", "process.xmi", "scenario.bpsim.xml", "accepted.json", "proposed.json", "prose.txt"],
  1: ["prose.txt"],
  2: ["accepted.json", "proposed.json", "metadata.json", "session.json"],
  3: ["process.xmi", "scenario.bpsim.xml"],
  4: ["model.cfg", "model.jaamsim.xmi", "kpi_report.txt", "kpis.json", "model.runs.txt"],
};

const state = {
  runId: null,
  files: [],
  activeFile: null,
  activeContent: "",
  viewStep: "all",
  completedStage: 1,
  kpiData: null,
  kpisCollapsed: false,
  presets: [],
  manufacturingJson: "",
  jaamsimAvailable: false,
  wrapLines: false,
  cfgFiles: [],
};

const $ = (id) => document.getElementById(id);

function escapeHtml(text) {
  return String(text)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

function setStatus(kind, text) {
  const dot = $("status-dot");
  dot.className = `dot dot-${kind}`;
  $("status-text").textContent = text;
}

function setBusy(busy) {
  for (const id of [
    "btn-propose", "btn-run-e2e", "btn-clarify",
    "btn-validate", "btn-export", "btn-transform", "btn-check-key",
  ]) {
    const el = $(id);
    if (el) el.disabled = busy;
  }
}

function updateStepper(stage) {
  state.completedStage = stage;
  document.querySelectorAll(".step").forEach((el) => {
    const num = Number(el.dataset.step);
    el.classList.remove("done", "active");
    if (num < stage) el.classList.add("done");
    else if (num === stage) el.classList.add("active");
    el.classList.toggle("viewing", String(num) === state.viewStep);
  });
}

function filesForStep(stepKey, files = state.files) {
  if (stepKey === "all") return files;
  const cats = STEP_CATEGORIES[stepKey];
  return cats ? files.filter((f) => cats.has(f.category)) : files;
}

function updateStepBadges() {
  for (const k of ["1", "2", "3", "4"]) {
    const cnt = filesForStep(k).length;
    const badge = $(`step-count-${k}`);
    if (badge) {
      badge.textContent = String(cnt);
      badge.classList.toggle("hidden", cnt === 0);
    }
  }
}

function syncKpiVisibility() {
  const panel = $("kpi-panel");
  const hasKpis = Boolean(state.kpiData && state.kpiData.primary);
  const showForStep = state.viewStep === "all" || state.viewStep === "4";
  panel.classList.toggle("hidden", !(hasKpis && showForStep));
  $("kpi-cards").classList.toggle("hidden", state.kpisCollapsed);
  $("btn-toggle-kpis").textContent = state.kpisCollapsed ? "Show KPIs" : "Hide KPIs";
}

async function api(path, options = {}) {
  const resp = await fetch(path, {
    headers: { "Content-Type": "application/json" },
    ...options,
  });
  const data = await resp.json().catch(() => ({}));
  if (!resp.ok) {
    throw new Error(data.error || `Request failed (${resp.status})`);
  }
  return data;
}

async function refreshStatus() {
  const status = await api("/api/status");
  const keyBadge = $("key-badge");
  if (status.has_api_key) {
    keyBadge.className = "pill pill-ok";
    keyBadge.textContent = `Key ready (${status.default_model || "no default model"})`;
  } else {
    keyBadge.className = "pill pill-warn";
    keyBadge.textContent = "No OPENROUTER_API_KEY";
  }

  if (!$("model-input").value && status.default_model) {
    $("model-input").value = status.default_model;
  }

  state.jaamsimAvailable = Boolean(status.jaamsim_available);
  const jBadge = $("jaamsim-badge");
  if (status.jaamsim_available) {
    jBadge.className = "pill pill-ok";
    jBadge.textContent = "JaamSim Ready";
  } else {
    jBadge.className = "pill pill-warn";
    jBadge.textContent = "JaamSim EXE Missing (XMI/CFG Only)";
  }
}

async function refreshPresets() {
  const data = await api("/api/presets");
  state.presets = data.presets || [];
  state.manufacturingJson = data.manufacturing_json || "";
  const sel = $("preset-select");
  sel.innerHTML = '<option value="">Load example preset...</option>';
  for (const p of state.presets) {
    const opt = document.createElement("option");
    opt.value = p.id;
    opt.textContent = p.label;
    sel.appendChild(opt);
  }
  if (state.manufacturingJson) {
    const opt = document.createElement("option");
    opt.value = "__json_manufacturing";
    opt.textContent = "Offline: Manufacturing Reviewed JSON";
    sel.appendChild(opt);
  }
}

async function refreshRunsList() {
  const data = await api("/api/runs");
  const sel = $("runs-select");
  const current = state.runId || "";
  sel.innerHTML = '<option value="">-- Current / None --</option>';
  for (const r of data.runs || []) {
    const tags = [];
    if (r.has_bpmn) tags.push("BPMN");
    if (r.has_cfg) tags.push("CFG");
    if (r.has_kpis) tags.push("KPI");
    const opt = document.createElement("option");
    opt.value = r.run_id;
    opt.textContent = tags.length ? `${r.run_id} [${tags.join("/")}]` : r.run_id;
    sel.appendChild(opt);
  }
  sel.value = current;
}

function showValidationState(res) {
  const badge = $("validation-badge");
  const msg = $("validation-msg");
  msg.classList.remove("hidden", "ok", "err", "warn");
  if (!res.valid) {
    badge.className = "pill pill-err";
    badge.textContent = "Invalid";
    msg.classList.add("err");
    msg.textContent = res.error;
    return;
  }
  if (res.status === "ready") {
    const s = res.summary || {};
    badge.className = "pill pill-ok";
    badge.textContent = "Valid JSON IR";
    msg.classList.add("ok");
    msg.textContent = `Ready: ${s.nodes ?? 0} nodes, ${s.flows ?? 0} flows`
      + (s.pools ? `, ${s.pools} pools` : "")
      + (s.resources ? `, ${s.resources} resources` : "")
      + (s.signals ? `, ${s.signals} signals` : "");
  } else {
    badge.className = "pill pill-warn";
    badge.textContent = res.status;
    msg.classList.add("warn");
    msg.textContent = (res.issues || []).join(" | ");
  }
}

function showClarificationCard(status, issues) {
  const card = $("clarify-card");
  if (status !== "needs_clarification" && status !== "unsupported") {
    card.classList.add("hidden");
    return;
  }
  card.classList.remove("hidden");
  $("clarify-title").textContent = status === "needs_clarification"
    ? "Clarification Needed From Scenario"
    : "Unsupported Feature Reported";
  $("clarify-badge").textContent = status;
  const list = $("clarify-issues");
  list.innerHTML = "";
  for (const item of issues || []) {
    const li = document.createElement("li");
    li.textContent = item;
    list.appendChild(li);
  }
  $("clarify-answer-box").classList.toggle("hidden", status !== "needs_clarification");
}

async function applyProposalResult(res) {
  state.runId = res.run_id;
  if (res.raw_json) {
    $("json-input").value = res.raw_json;
  }
  if (res.validation_error) {
    showValidationState({ valid: false, error: res.validation_error });
    showClarificationCard("ok", []);
  } else {
    showValidationState({
      valid: true,
      status: res.status,
      issues: res.issues || [],
      summary: { nodes: (res.spec?.nodes || []).length, flows: (res.spec?.flows || []).length, pools: (res.spec?.pools || []).length },
    });
    showClarificationCard(res.status, res.issues || []);
  }
  await setRunFiles(res.run_id, res.files || [], "proposed.json", "2");
}

function renderKpis(kpiData) {
  state.kpiData = kpiData && kpiData.primary ? kpiData : null;
  const grid = $("kpi-cards");
  if (!state.kpiData) {
    grid.innerHTML = "";
    syncKpiVisibility();
    return;
  }
  const k = state.kpiData.primary;
  const runNames = Object.keys(kpiData.runs || {});
  $("kpi-meta").textContent = runNames.length > 1
    ? `${runNames.length} replications (showing ${runNames[0]})`
    : (runNames[0] || "");
  const sim = k.simulation || {};
  const tp = k.throughput || {};
  const sinkText = Object.entries(tp.sinks || {})
    .map(([name, info]) => `${name}: ${Math.round(info.completed || 0)}`)
    .join(", ");

  const cards = [
    {
      label: "Throughput",
      value: `${Math.round(tp.total_completed || 0)} completed`,
      sub: `${(tp.rate_per_hour || 0).toFixed(1)}/h` + (sinkText ? ` (${sinkText})` : ""),
    },
    {
      label: "Run Horizon",
      value: `${(sim.run_duration_s || 0).toFixed(1)} s`,
      sub: `Warmup: ${(sim.warmup_s || 0).toFixed(1)} s`,
    },
  ];

  for (const [name, act] of Object.entries(k.activities || {})) {
    const util = act.utilisation_pct != null ? ` | Util ${act.utilisation_pct.toFixed(1)}%` : "";
    cards.push({
      label: `${act.type || "Activity"}: ${name}`,
      value: `Done ${Math.round(act.processed || 0)}`,
      sub: (act.availability_pct != null && act.availability_pct < 99.9 ? `Avail ${act.availability_pct.toFixed(1)}%` : "Active") + util,
    });
  }
  for (const [name, q] of Object.entries(k.queues || {})) {
    const wait = q.avg_wait_s != null ? `, wait ${q.avg_wait_s.toFixed(2)}s` : "";
    const ren = q.reneged > 0 ? `, reneged ${Math.round(q.reneged)}` : "";
    cards.push({
      label: `Queue: ${name}`,
      value: `Avg ${(q.avg_length || 0).toFixed(2)}`,
      sub: `Max ${Math.round(q.max_length || 0)}${wait}${ren}`,
    });
  }
  for (const [name, r] of Object.entries(k.resources || {})) {
    cards.push({
      label: `Resource: ${name}`,
      value: `Avg use ${(r.avg_in_use || 0).toFixed(2)}`,
      sub: `Seized ${Math.round(r.seized || 0)} / Rel ${Math.round(r.released || 0)}`,
    });
  }

  grid.innerHTML = cards.map((c) => `
    <div class="kpi-card">
      <div class="kpi-label">${escapeHtml(c.label)}</div>
      <div class="kpi-value">${escapeHtml(c.value)}</div>
      <div class="kpi-sub">${escapeHtml(c.sub)}</div>
    </div>
  `).join("");
  syncKpiVisibility();
}

function highlightLine(line, filename, searchTerm) {
  let html;
  const lower = filename.toLowerCase();

  if (lower.endsWith(".xml") || lower.endsWith(".xmi")) {
    html = escapeHtml(line).replace(
      /(&lt;\/?[A-Za-z0-9_.:-]+|\/?&gt;|[A-Za-z0-9_.:-]+=|&quot;[^&]*?&quot;|&#39;[^&]*?&#39;)/g,
      (m) => {
        if (m.startsWith("&lt;") || m.endsWith("&gt;")) return `<span class="tok-tag">${m}</span>`;
        if (m.endsWith("=")) return `<span class="tok-attr">${m}</span>`;
        return `<span class="tok-str">${m}</span>`;
      }
    );
  } else if (lower.endsWith(".json")) {
    html = escapeHtml(line).replace(
      /(&quot;(?:\\.|[^&])*?&quot;\s*:|&quot;(?:\\.|[^&])*?&quot;|\b(?:true|false|null)\b|-?\d+(?:\.\d+)?)/g,
      (m) => {
        if (m.endsWith(":")) return `<span class="tok-key">${m}</span>`;
        if (m.startsWith("&quot;")) return `<span class="tok-str">${m}</span>`;
        if (/^(true|false|null)$/.test(m)) return `<span class="tok-bool">${m}</span>`;
        return `<span class="tok-num">${m}</span>`;
      }
    );
  } else if (lower.endsWith(".cfg")) {
    const trimmed = line.trimStart();
    if (trimmed.startsWith("#")) {
      html = `<span class="tok-com">${escapeHtml(line)}</span>`;
    } else {
      html = escapeHtml(line).replace(
        /(\b(?:Define|RecordEdits)\b|^\s*[A-Za-z0-9_.-]+(?=\s+[A-Za-z0-9_]+\s*\{)|&#39;[^&]*?&#39;|\b(?:TRUE|FALSE)\b|-?\b\d+(?:\.\d+)?\b)/g,
        (m) => {
          if (m === "Define" || m === "RecordEdits") return `<span class="tok-kw">${m}</span>`;
          if (m.startsWith("&#39;")) return `<span class="tok-str">${m}</span>`;
          if (m === "TRUE" || m === "FALSE") return `<span class="tok-bool">${m}</span>`;
          if (/^-?\d/.test(m)) return `<span class="tok-num">${m}</span>`;
          return `<span class="tok-key">${m}</span>`;
        }
      );
    }
  } else {
    html = escapeHtml(line);
  }

  if (searchTerm) {
    const safeNeedle = escapeHtml(searchTerm).replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
    const rx = new RegExp(`(${safeNeedle})`, "gi");
    html = html.replace(/(<[^>]+>)|([^<]+)/g, (m, tag, text) =>
      tag ? tag : text.replace(rx, '<mark class="search-hit">$1</mark>')
    );
  }
  return html || "&nbsp;";
}

function renderCodeViewer() {
  const viewer = $("code-viewer");
  if (!state.activeFile) {
    return;
  }
  const needle = ($("file-search-input").value || "").trim();
  const lines = state.activeContent.split(/\r?\n/);
  let matches = 0;
  if (needle) {
    const lowNeedle = needle.toLowerCase();
    for (const ln of lines) {
      let idx = ln.toLowerCase().indexOf(lowNeedle);
      while (idx !== -1) {
        matches++;
        idx = ln.toLowerCase().indexOf(lowNeedle, idx + lowNeedle.length);
      }
    }
    $("search-count").textContent = `${matches} match${matches === 1 ? "" : "es"}`;
  } else {
    $("search-count").textContent = "";
  }

  const rows = lines.map((line, i) =>
    `<tr><td class="ln">${i + 1}</td><td class="code-line">${highlightLine(line, state.activeFile, needle)}</td></tr>`
  ).join("");
  viewer.innerHTML = `<table class="code-table"><tbody>${rows}</tbody></table>`;
  viewer.classList.toggle("wrap", state.wrapLines);
}

async function openFileTab(filename) {
  if (!state.runId || !filename) return;
  const data = await api(`/api/runs/${encodeURIComponent(state.runId)}/files/${encodeURIComponent(filename)}`);
  state.activeFile = filename;
  state.activeContent = data.content || "";

  document.querySelectorAll(".file-tab").forEach((btn) => {
    btn.classList.toggle("active", btn.dataset.file === filename);
  });

  $("file-meta-bar").classList.remove("hidden");
  $("file-path-display").textContent = data.path;
  $("file-stats-display").textContent = `${data.lines} lines | ${data.size_bytes} bytes`;
  $("file-search-input").disabled = false;
  $("btn-copy-file").disabled = false;
  const dl = $("btn-download-file");
  dl.classList.remove("disabled");
  dl.href = `/api/runs/${encodeURIComponent(state.runId)}/files/${encodeURIComponent(filename)}?download=1`;
  dl.setAttribute("download", filename);

  renderCodeViewer();
}

function clearFilePreview(title, message) {
  state.activeFile = null;
  state.activeContent = "";
  $("file-meta-bar").classList.add("hidden");
  $("file-search-input").disabled = true;
  $("search-count").textContent = "";
  $("btn-copy-file").disabled = true;
  $("btn-download-file").classList.add("disabled");
  $("code-viewer").innerHTML = `<div class="empty-viewer"><h3>${escapeHtml(title)}</h3><p>${escapeHtml(message)}</p></div>`;
}

async function selectStepView(stepKey, preferredName = null) {
  state.viewStep = String(stepKey || "all");
  document.querySelectorAll(".step").forEach((el) => {
    el.classList.toggle("viewing", el.dataset.step === state.viewStep);
  });
  document.querySelectorAll(".step-filter-btn").forEach((btn) => {
    btn.classList.toggle("active", btn.dataset.view === state.viewStep);
  });
  syncKpiVisibility();

  const tabs = $("file-tabs");
  tabs.innerHTML = "";
  const visible = filesForStep(state.viewStep);

  if (!visible.length) {
    tabs.innerHTML = state.files.length
      ? `<span class="empty-tabs">No generated files for Step ${escapeHtml(state.viewStep)} yet.</span>`
      : '<span class="empty-tabs">Run any step on the left (or select a past run) to inspect BPMN XMI, BPSim XML, JaamSim XMI, CFG, and KPIs.</span>';
    clearFilePreview(
      state.files.length ? `No files yet for Step ${state.viewStep}` : "No active run yet",
      state.files.length
        ? "Run this step on the left or click All Files above to inspect the files already generated."
        : "Run any step on the left or choose a past run."
    );
    return;
  }

  for (const f of visible) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "file-tab";
    btn.dataset.file = f.name;
    btn.innerHTML = `<span class="cat-badge">${escapeHtml(f.category)}</span> ${escapeHtml(f.label)}`;
    btn.addEventListener("click", () => openFileTab(f.name));
    tabs.appendChild(btn);
  }

  const visibleNames = visible.map((f) => f.name);
  let pick = null;
  if (preferredName && visibleNames.includes(preferredName)) {
    pick = preferredName;
  } else if (state.activeFile && visibleNames.includes(state.activeFile)) {
    pick = state.activeFile;
  } else {
    const order = STEP_PREFERRED_ORDER[state.viewStep] || [];
    pick = order.find((name) => visibleNames.includes(name)) || visibleNames[0];
  }
  await openFileTab(pick);
}

async function setRunFiles(runId, files, preferredName = null, targetView = null) {
  state.runId = runId;
  state.files = files;
  $("active-run-label").textContent = `Active run: ${runId}`;

  const cfgFiles = files.filter((f) => f.name.endsWith(".cfg")).map((f) => f.name);
  state.cfgFiles = cfgFiles;
  $("btn-open-jaamsim").disabled = !(state.jaamsimAvailable && cfgFiles.length > 0);
  updateStepBadges();

  await selectStepView(targetView || state.viewStep || "all", preferredName);
  await refreshRunsList();
}

async function loadRun(runId) {
  if (!runId) return;
  setStatus("busy", `Loading run ${runId}...`);
  const detail = await api(`/api/runs/${encodeURIComponent(runId)}`);
  state.runId = detail.run_id;
  if (detail.prose != null) $("prose-input").value = detail.prose;
  if (detail.accepted_json != null) {
    $("json-input").value = JSON.stringify(JSON.parse(detail.accepted_json), null, 2);
  } else if (detail.proposed_json != null) {
    try {
      $("json-input").value = JSON.stringify(JSON.parse(detail.proposed_json), null, 2);
    } catch {
      $("json-input").value = detail.proposed_json;
    }
  }
  renderKpis(detail.kpis);
  const preferred = detail.files.find((f) => f.name === "model.cfg")?.name || null;
  await setRunFiles(detail.run_id, detail.files || [], preferred, "all");
  const hasCfg = detail.files.some((f) => f.name === "model.cfg");
  const hasBpmn = detail.files.some((f) => f.name === "process.xmi");
  updateStepper(hasCfg ? 4 : hasBpmn ? 3 : 2);
  setStatus("ok", `Loaded run ${detail.run_id} (${detail.files.length} files).`);
}

async function handlePropose() {
  const prose = $("prose-input").value.trim();
  if (!prose) {
    setStatus("err", "Please write or select a scenario in prose first.");
    return null;
  }
  setBusy(true);
  updateStepper(1);
  setStatus("busy", "Calling OpenRouter to extract JSON IR from prose...");
  try {
    const res = await api("/api/propose", {
      method: "POST",
      body: JSON.stringify({
        prose,
        model: $("model-input").value.trim(),
        profile: $("profile-select").value,
        max_retries: Number($("retries-input").value || 1),
        run_name: $("run-name-input").value.trim(),
      }),
    });
    await applyProposalResult(res);
    updateStepper(2);
    if (res.validation_error) {
      setStatus("err", `Proposal saved (${res.run_id}), validation failed: ${res.validation_error}`);
    } else if (res.status === "needs_clarification") {
      setStatus("ok", `Clarification requested (${res.run_id}); answer the questions to continue.`);
    } else {
      setStatus("ok", `JSON IR proposed (${res.run_id}). Review and generate BPMN & BPSim.`);
    }
    return res;
  } catch (err) {
    setStatus("err", err.message);
    return null;
  } finally {
    setBusy(false);
  }
}

async function handleClarify() {
  const answer = $("clarify-input").value.trim();
  if (!state.runId || !answer) return;
  setBusy(true);
  setStatus("busy", "Sending clarification to OpenRouter...");
  try {
    const res = await api("/api/clarify", {
      method: "POST",
      body: JSON.stringify({
        run_id: state.runId,
        answer,
        max_retries: Number($("retries-input").value || 1),
      }),
    });
    $("clarify-input").value = "";
    await applyProposalResult(res);
    setStatus("ok", `Updated proposal (${res.status}).`);
  } catch (err) {
    setStatus("err", err.message);
  } finally {
    setBusy(false);
  }
}

async function handleValidate() {
  const jsonText = $("json-input").value;
  try {
    const res = await api("/api/validate", {
      method: "POST",
      body: JSON.stringify({ json_text: jsonText, profile: $("profile-select").value }),
    });
    showValidationState(res);
    if (res.valid) {
      showClarificationCard(res.status, res.issues || []);
      setStatus("ok", `JSON IR is ${res.status}.`);
    } else {
      setStatus("err", res.error);
    }
    return res;
  } catch (err) {
    setStatus("err", err.message);
    return null;
  }
}

async function handleExport() {
  setBusy(true);
  setStatus("busy", "Generating BPMN XMI and BPSim XML...");
  try {
    const res = await api("/api/export", {
      method: "POST",
      body: JSON.stringify({
        run_id: state.runId,
        run_name: $("run-name-input").value.trim(),
        prose: $("prose-input").value,
        json_text: $("json-input").value,
        profile: $("profile-select").value,
        seed: Number($("seed-input").value || 1),
        replications: Number($("rep-input").value || 1),
      }),
    });
    await setRunFiles(res.run_id, res.files || [], "process.xmi", "3");
    updateStepper(3);
    showValidationState({ valid: true, status: "ready", summary: res.summary });
    setStatus("ok", `Generated process.xmi & scenario.bpsim.xml in ${res.run_id}.`);
    return res;
  } catch (err) {
    setStatus("err", err.message);
    return null;
  } finally {
    setBusy(false);
  }
}

async function handleTransform() {
  if (!state.runId) {
    setStatus("err", "Generate BPMN & BPSim files first.");
    return null;
  }
  setBusy(true);
  setStatus("busy", "Running ATL -> M2T Java transformation & headless JaamSim...");
  try {
    const res = await api("/api/transform", {
      method: "POST",
      body: JSON.stringify({
        run_id: state.runId,
        duration: Number($("duration-input").value || 3600),
        run_sim: $("run-sim-checkbox").checked,
      }),
    });
    renderKpis(res.kpis);
    const preferred = res.sim_ran ? "model.cfg" : "model.jaamsim.xmi";
    await setRunFiles(res.run_id, res.files || [], preferred, "4");
    updateStepper(4);
    const simNote = res.sim_ran
      ? `KPIs extracted (${res.cfg_files.length} CFG run(s)).`
      : res.sim_skipped_reason;
    setStatus("ok", `Transformed to JaamSim (${res.cfg_files.join(", ")}). ${simNote}`);
    return res;
  } catch (err) {
    setStatus("err", err.message);
    return null;
  } finally {
    setBusy(false);
  }
}

async function handleRunEndToEnd() {
  const proposed = await handlePropose();
  if (!proposed || proposed.validation_error || proposed.status !== "ready") {
    return;
  }
  const exported = await handleExport();
  if (!exported) return;
  await handleTransform();
}

function wireEvents() {
  $("btn-check-key").addEventListener("click", async () => {
    setStatus("busy", "Verifying OpenRouter API key...");
    try {
      const info = await api("/api/check-key", { method: "POST", body: "{}" });
      const badge = $("key-badge");
      badge.className = "pill pill-ok";
      badge.textContent = `Verified (${info.label || info.source || "env"})`;
      setStatus("ok", `OpenRouter key valid (source: ${info.source}, model: ${info.default_model || "unset"}).`);
    } catch (err) {
      const badge = $("key-badge");
      badge.className = "pill pill-err";
      badge.textContent = "Key Check Failed";
      setStatus("err", err.message);
    }
  });

  $("preset-select").addEventListener("change", (ev) => {
    const val = ev.target.value;
    if (!val) return;
    if (val === "__json_manufacturing") {
      $("json-input").value = JSON.stringify(JSON.parse(state.manufacturingJson), null, 2);
      showClarificationCard("ok", []);
      handleValidate();
      updateStepper(2);
      setStatus("ok", "Loaded Manufacturing Reviewed JSON directly into Step 2.");
      return;
    }
    const found = state.presets.find((p) => p.id === val);
    if (found) {
      $("prose-input").value = found.prose;
      updateStepper(1);
      setStatus("idle", `Loaded preset "${found.label}". Click Propose JSON or Run End-to-End.`);
    }
  });

  $("runs-select").addEventListener("change", (ev) => {
    if (ev.target.value) loadRun(ev.target.value).catch((e) => setStatus("err", e.message));
  });

  $("btn-new-run").addEventListener("click", () => {
    state.runId = null;
    state.files = [];
    state.viewStep = "all";
    $("runs-select").value = "";
    $("json-input").value = "";
    $("clarify-input").value = "";
    $("validation-msg").classList.add("hidden");
    $("validation-badge").className = "pill pill-muted";
    $("validation-badge").textContent = "Not validated";
    showClarificationCard("ok", []);
    renderKpis(null);
    updateStepBadges();
    selectStepView("all");
    $("active-run-label").textContent = "No active run yet";
    $("btn-open-jaamsim").disabled = true;
    updateStepper(1);
    setStatus("idle", "Cleared workspace for a new scenario.");
  });

  document.querySelectorAll(".step[data-step]").forEach((el) => {
    el.addEventListener("click", () => {
      const stepKey = el.dataset.step;
      const nextView = state.viewStep === stepKey ? "all" : stepKey;
      selectStepView(nextView).catch((e) => setStatus("err", e.message));
    });
  });

  document.querySelectorAll(".step-filter-btn[data-view]").forEach((btn) => {
    btn.addEventListener("click", () => {
      selectStepView(btn.dataset.view).catch((e) => setStatus("err", e.message));
    });
  });

  $("btn-toggle-kpis").addEventListener("click", () => {
    state.kpisCollapsed = !state.kpisCollapsed;
    syncKpiVisibility();
  });

  $("btn-format-json").addEventListener("click", () => {
    try {
      const obj = JSON.parse($("json-input").value);
      $("json-input").value = JSON.stringify(obj, null, 2);
      setStatus("ok", "Formatted JSON.");
    } catch (err) {
      setStatus("err", `Cannot format JSON: ${err.message}`);
    }
  });

  $("btn-propose").addEventListener("click", handlePropose);
  $("btn-run-e2e").addEventListener("click", handleRunEndToEnd);
  $("btn-clarify").addEventListener("click", handleClarify);
  $("btn-validate").addEventListener("click", handleValidate);
  $("btn-export").addEventListener("click", handleExport);
  $("btn-transform").addEventListener("click", handleTransform);

  $("btn-open-jaamsim").addEventListener("click", async () => {
    if (!state.runId) return;
    const cfgName = state.cfgFiles[0] || "model.cfg";
    try {
      await api("/api/open-jaamsim", {
        method: "POST",
        body: JSON.stringify({ run_id: state.runId, cfg_file: cfgName }),
      });
      setStatus("ok", `Launched JaamSim GUI with ${cfgName}.`);
    } catch (err) {
      setStatus("err", err.message);
    }
  });

  $("file-search-input").addEventListener("input", renderCodeViewer);
  $("btn-wrap").addEventListener("click", () => {
    state.wrapLines = !state.wrapLines;
    $("btn-wrap").textContent = state.wrapLines ? "Wrap: On" : "Wrap: Off";
    renderCodeViewer();
  });
  $("btn-copy-file").addEventListener("click", async () => {
    if (!state.activeContent) return;
    await navigator.clipboard.writeText(state.activeContent);
    setStatus("ok", `Copied ${state.activeFile} to clipboard.`);
  });

  $("prose-input").addEventListener("keydown", (ev) => {
    if (ev.ctrlKey && ev.key === "Enter") {
      ev.preventDefault();
      handleRunEndToEnd();
    }
  });
  $("json-input").addEventListener("keydown", (ev) => {
    if (ev.ctrlKey && ev.key === "Enter") {
      ev.preventDefault();
      handleValidate();
    }
  });
}

async function init() {
  wireEvents();
  updateStepper(1);
  try {
    await Promise.all([refreshStatus(), refreshPresets(), refreshRunsList()]);
    setStatus("idle", "Ready.");
  } catch (err) {
    setStatus("err", `Startup error: ${err.message}`);
  }
}

init();
