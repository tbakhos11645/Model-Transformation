# Wood Workshop 4.0 Experiment

End-to-end validation of the Model-Transformation pipeline (`BPMN+BPSim -> ATL (Rules.atl) -> Xtend (M2T) -> JaamSim`) on the **Wood Workshop 4.0** industrial case study (`JaamSim_Final_Project_Wood_Workshop_4_0_English.pdf`).

## Slice Architecture Decision

Instead of isolating Wood Workshop features into a separate "Slice 6", the metamodel, ATL, Xtend, and schema extensions are integrated directly into the existing horizontal capability slices:

- **Slice 1 (`Slice1DistributionsTests`)**: `BpsimTimeSeries`, `NonStatExponentialDist` (`NONSTAT_EXPONENTIAL`), `Process.operatingTimeSeriesRef` / `TimeSeriesThreshold`, and reusable standalone `sampling_distributions` referenced inside expressions (`[UColor].Value`, `[SizeDist].Value`, `[UInspect].Value`).
- **Slice 2 (`Slice2ResourcesTests`)**: Explicit `ExecutionMode` (`PROCESSOR` / `SEIZE_RELEASE` / `SERVER`), standalone `ResourceUnit` (`mode: "unit"`), multi-`downtimes` lists per resource/station, and calendar vs. `workingTime` (`IntervalWorkingEntity`) breakdown tracking.
- **Slice 4 (`Slice4DataBatchingTests`)**: `BpsimDataFile` (`FileToVector` / `FileToMatrix`), `StartEvent` entity initialization + expression assignments, `Task.OpenCondition` (`ExpressionThreshold` WIP gates), `*Expr` time/capacity/batch overrides, `UseConditionalRouting` attribute/probability `xor` branching, and `ExpressionLogger` / `ExpressionStatistics`.
- **Slice 5 (`Slice5PoolsLanesGuiTests`)**: `BpsimDisplay` dashboard widgets (`Graph`, `BarGauge`, `BooleanIndicator`, `DataSource`-backed `Text`) laid out in a clean GUI row (`y = 14.0`).

## Directory Contents

- `specs/s0_baseline.json` .. `specs/s4_improvement.json`: Reference declarative JSON specs for all 5 scenarios (`S0`–`S4`).
- `prose/*.txt`: Complete natural-language prompts aligned with `frontend/prompts/contract.txt` (including `s0_stationary_check.txt` for stationary Poisson arrival verification).
- `run_experiment.py`: Runs `S0`–`S4` across `N` replications (different `RunIndex` seeds `1..N`), validates exact material balance (`created == conforming + rejected + wip`), computes 95% Student-$t$ confidence intervals, and exports `results/{replications.csv, summary.json, comparison_table.md}`.

## Quick Start

### 1. Run Deterministic Spec Mode (20 replications × 5 scenarios = 100 JaamSim runs)

```bash
python experiments/wood_workshop/run_experiment.py --mode specs --replications 20
```

Outputs are written to `experiments/wood_workshop/results/`:
- `replications.csv`: Per-replication raw KPIs + material balance check.
- `summary.json`: Mean ± 95% CI across replications for all scenarios.
- `comparison_table.md`: Scenario comparison table in Appendix B.3 format.

### 2. Run OpenRouter LLM Mode (`--mode llm`)

1. Set your API key in `.env` (`OPENROUTER_API_KEY=...`, optionally `OPENROUTER_MODEL=...`).
2. Run:

```bash
python experiments/wood_workshop/run_experiment.py --mode llm --replications 20
```

You can also inspect or export any single prose prompt in the Web Studio (`python frontend/gui_server.py`) or CLI (`python frontend/process_input.py propose --input-file experiments/wood_workshop/prose/s0_baseline.txt`).
