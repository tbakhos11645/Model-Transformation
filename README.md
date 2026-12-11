# BPMN + BPSim -> JaamSim Model Transformation

End-to-end model transformation pipeline that turns natural-language process descriptions, structured JSON IR, or BPMN 2.0 XMI + BPSim 2.0 XML into Eclipse EMF (`JaamSim`) models, runnable JaamSim `.cfg` simulation models, and extracted headless simulation KPIs.

Supported transformation scope spans Slices 1-5: tasks/subtypes, exclusive/parallel gateways, message/signal/timer/conditional events, boundary timeout reneging, 13 BPSim 2.0 probability distributions, resources (`Seize`/`Release`, `ResourcePool`/`ResourceUnit`, `DowntimeEntity`), `EntityProcessor`, `SubProcess` -> `SubModel`, entity attributes & `Assign`, batching (`Pack`/`Unpack`/`AddTo`/`RemoveFrom`/`Assemble`), observability (`Statistics`, `ExpressionStatistics`, `EntityLogger`, `ExpressionLogger`, `CustomOutputList`), multi-pool `Collaboration` with `MessageFlow` correlation, `Lane` swimlane backdrops/headers, and live GUI KPI HUD panels.

## Repository Layout

```text
com.yourorg.models/    Ecore metamodels (BPMN, JaamSim, BPSim), XSD, generated Java, Sirius .aird
com.yourorg.atl/       ATL EMFTVM transformation rules (Rules/Rules.atl) + compiled .emftvm
com.your.m2t/          Modular Xtend M2T code generator (M2T, LayoutEngine, GuiEmitter, DistributionEmitter, ModelValidator, CfgHelpers)
com.yourorg.main/      Java EMF/ATL runner, BpmnPreflight validator, BpsimInput loader, Eclipse RCP launch configs & sample_in/
frontend/              Optional OpenRouter Text -> JSON IR -> BPMN/BPSim compiler (prompts/ and examples/)
scripts/               Local build/pipeline runners (build_local.py, run_pipeline.py, verify-jaamsim.py, jaamsim_kpi.py, PowerShell verification)
tests/                 Java slice integration suite (tests/java/ + TransformationSmokeTest.java), tests/python/, tests/fixtures/
catalogs/              Reference BPMN/BPSim/JaamSim mapping catalogs and metamodel diagram
docs/                  BUILD_REPRODUCIBILITY.md and historical notes in docs/archive/
build/                 Locked Windows toolchain manifest (toolchain.lock.json)
```

## Quick Start (Web Studio & CLI)

### 0. Launch the Web Studio (Recommended)
Start the local browser GUI to write scenarios in prose, handle interactive clarifications, edit/validate JSON IR, generate `process.xmi` and `scenario.bpsim.xml`, transform to JaamSim `.xmi`/`.cfg`, and inspect every generated file and KPI report:

```powershell
Copy-Item .env.example .env   # Fill in OPENROUTER_API_KEY and optional OPENROUTER_MODEL (never committed)
python frontend/gui_server.py
```

### 1. Compile Xtend, Java & Run Integration Suite
Auto-discovers plugins from `--plugins-dir`, `ECLIPSE_PLUGINS_DIR`, `.build/toolchain/plugins`, or `~/.p2/pool/plugins` and compiles everything cleanly into `.build/`:

```powershell
python scripts/build_local.py
```

Add headless JaamSim CFG verification and behavioral KPI checks:

```powershell
python scripts/build_local.py --jaamsim "C:\Users\antoi\Desktop\JaamSim2025-10.exe" --kpi-suite
```

### 2. Run the Full Pipeline in One Command
From **JSON IR** -> BPMN/BPSim -> ATL/M2T -> JaamSim headless KPIs:

```powershell
python scripts/run_pipeline.py --json frontend/examples/manufacturing.reviewed.json --out .build/demo --jaamsim "C:\Users\antoi\Desktop\JaamSim2025-10.exe"
```

From **natural language text** via OpenRouter (`DEEPSEEK` / any OpenRouter model):

```powershell
Copy-Item .env.example .env   # Fill in OPENROUTER_API_KEY and optional OPENROUTER_MODEL (never committed)
python scripts/run_pipeline.py --text my_process.txt --out .build/text-run --jaamsim "C:\Users\antoi\Desktop\JaamSim2025-10.exe"
```

From **existing BPMN XMI (+ optional BPSim XML)**:

```powershell
python scripts/run_pipeline.py --xmi tests/fixtures/manufacturing.xmi --bpsim tests/fixtures/manufacturing.bpsim.xml --scenario manufacturing --out .build/mfg
```

Pass `--no-sim` to generate `.jaamsim.xmi` and `.cfg` without executing JaamSim, or `--kpi-json path.json` to dump structured KPI metrics.

### 3. OpenRouter Frontend Subcommands
Verify API key configuration (`GET /api/v1/auth/key`), propose JSON IR interactively/single-shot, validate JSON, or compile BPMN/BPSim separately:

```powershell
python frontend/process_input.py check-key
python frontend/process_input.py propose process.txt --out proposal.json
python frontend/process_input.py validate proposal.json
python frontend/process_input.py export proposal.json --out .build/exported --seed 1 --replications 3
```

Never commit `.env` or put real API keys in `.env.example`.

## Eclipse IDE & Reproducible Locked Toolchain

All Eclipse PDE/OSGi project metadata (`.project`, `.classpath`, `META-INF/MANIFEST.MF`, `plugin.xml`, `RunnerApplication.java`, `RunXtend.java`, and `com.yourorg.main/*.launch`) remain intact for Eclipse IDE workflows.

Reproducing the bit-for-bit verified Windows build uses `build/toolchain.lock.json` under 64-bit PowerShell 7:

```powershell
./scripts/prepare-toolchain.ps1 -JaamSimSourceDirectory C:/path/to/jaamsim
./scripts/verify.ps1 -Native
./scripts/verify-eclipse.ps1 -Native
./scripts/verify-reproducibility.ps1 -Native
```

See [docs/BUILD_REPRODUCIBILITY.md](docs/BUILD_REPRODUCIBILITY.md) for toolchain lockfile details.

## Tests

```powershell
python scripts/build_local.py                                            # Xtend + Java + 2,466 assertions
python scripts/verify-jaamsim.py --build-dir .build                      # Headless JaamSim execution across generated CFGs
python scripts/jaamsim_kpi.py --verify-suite --build-dir .build          # Quantitative KPI behavioral assertions
python -m unittest discover -s tests/python -v                           # Frontend + KPI parser Python unit tests
```
