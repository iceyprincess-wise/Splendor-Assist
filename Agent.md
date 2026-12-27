# Splendor-Assist Agent Rules

> **Canonical rulebook:** See [`AGENTS.md`](./AGENTS.md) in the repository root for the current architecture layout, external Android API boundaries, timing model (60 FPS deduplicated capture / 20 FPS eFootball tick), evidence labels, 5-stage telemetry funnel invariant, and verified Gradle/proof commands.

## Operating Model

Direct repository editing is authorized (6a amendment, 2026-11-19):
- Treat the current `main` branch as the authoritative source of truth.
- Edit the repository directly, verify with the real proof scripts and Gradle test/lint/compile commands, commit cleanly, and push to `main` (or open a PR branch if `main` rejects direct push).
- The legacy `f.py` patch-script workflow applies only to external repositories that still require it, not Splendor-Assist.

## Investigation & Trace Discipline

Do not modify code before establishing the root cause. Trace behavior end-to-end:

`CALLER → DATA SOURCE → STATE → ENGINE → DECISION → ARBITRATION → CONTROL → DISPATCH → OBSERVATION → VERIFICATION`

Separate evidence strictly into:
- `PROVEN`
- `LIKELY`
- `UNVERIFIED`
- `BLOCKED`
- `OUTDATED`

Do not present inferred runtime behavior or unit-test passes as live eFootball gameplay proof.

## Core Quality Requirements

1. **No dead paths or discarded results** — computations that feed gameplay must reach live execution or be removed.
2. **No fabricated/hard-coded telemetry** — log real registry counts, failures, timestamps, and 5-stage funnel outcomes (`contributed` → `arbitrated` → `authorized` → `routed`/`dispatched` | `blocked(reason)` → `effectConfirmed`/`effectFailed`).
3. **No decorative flags** — flags must meaningfully influence runtime behavior.
4. **Watch for regressions** — every change must preserve `PerSourceTouchPolicy`, G2 `over-finger`, `UiExecutionGate`, and `EngineAntiLatency.cleanseDuration()` floors (`62L`/`90L`).
5. **Respect public Android API boundaries** — external overlay + capture + gesture dispatch only; never claim or add memory editing, process hooks, or private Unreal Engine APIs.

## Validation

Always validate using the real tooling documented in [`AGENTS.md`](./AGENTS.md):
- `sh tools/run-proofs.sh`
- `python3 tools/verify-agility-physics-v5.py`
- `./gradlew :core:testDebugUnitTest :app:testDebugUnitTest --no-daemon -Pkotlin.compiler.execution.strategy=in-process`
- `./gradlew :app:lintVitalRelease :app:compileReleaseKotlin --no-daemon -Pkotlin.compiler.execution.strategy=in-process`

Never declare success from source inspection alone when executable validation is available.

## Reporting Format

Use: `PROVEN` / `LIKELY` / `UNVERIFIED` / `BLOCKED` / `OUTDATED`, plus `TRACE`, `ROOT CAUSE`, `PATCH`, `VALIDATION`, `REGRESSION CHECK`, and `REMAINING WORK` (including what still requires real-device eFootball 2027 match validation).
