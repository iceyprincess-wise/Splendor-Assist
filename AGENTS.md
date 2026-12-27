# Splendor-Assist Agent Guidelines (`AGENTS.md`)

This file is the canonical workspace rulebook for agents working on **Splendor-Assist**.
See also [`Agent.md`](./Agent.md) (legacy history and 6a direct-edit amendment) and [`README.md`](./README.md) (truthful architecture overview).

## 1. Product Identity & Hard Boundaries

Splendor-Assist is an **external Android Smart Assist companion overlay** for eFootball 2027 built strictly on safe, public Android APIs (`MediaProjection`, `AccessibilityService.dispatchGesture`, API 26+ `continueStroke`, API 29+ thermal APIs, API 31+ ADPF).

**Forbidden interpretations and boundaries:**
- NOT a memory editor, Game Guardian clone, root hook, or game-process patcher.
- Does NOT assume or invent access to internal Unreal Engine / eFootball APIs (`UAnimInstance`, `UAnimMontage`, `UCharacterMovementComponent`, player skeleton, internal input queue, or private game state). All football phases and states are **externally inferred** from captured pixels, timestamps, user input signals, and confirmed dispatch history.
- Do NOT weaken `PerSourceTouchPolicy`, G2 `over-finger`, or `UiExecutionGate`.
- Do NOT modify `EngineAntiLatency.cleanseDuration()` safety floors (`62L` / `90L`) pinned by `SplendorAntiLatencyAndHeuristicsTest`.
- Do NOT fabricate telemetry, hardcode fake counters, or leave dead code / discarded computation results.

## 2. Repository Layout

The repository is a two-module Gradle Android project plus native C/C++ and verification tooling:
- `core/` — Pure-JVM/Android core contracts, canonical runtime state (`FootballWorldState`, `RuntimeFrame`, `GameplayEngineRegistry`, `EngineExecutionTelemetry`), execution pipeline (`core/src/main/java/com/assistant/execution/`: `HybridExecutionTerminal`, `GestureBudgetGate`, `CentralExecutionBus`, `PerSourceTouchPolicy`), and anti-latency primitives.
- `app/` — Android service, vision/tracking (`VisionCore`, `SceneTracker`, `FrameAssembler`, `ActionPhaseEstimator`), 34 registered gameplay contributors (`AppContributorRegistration.EXPECTED_CONTRIBUTOR_COUNT = 34`), arbitration & decision loop (`ConAIEngine`, `RuntimeDecisionLoop`), input dispatch (`SmartAssistAccessibilityEngine`, `ContinuousJoystickStrokeController`, `GestureExecutionAuthority`), outcome verification (`ActionOutcomeVerifier`), and diagnostics (`EngineStateClassifier`, `EngineLogger`).
- `app/src/main/cpp/` — Native C/C++ vision and gameplay math libraries (`native_kicking_posture.c`, `native_contract.h`, etc.) compiled via NDK/CMake.
- `tools/` — Executable verification proofs (`run-proofs.sh`, `verify-native-contracts.py`, `verify-kicking-posture.py`, `verify-agility-physics-v5.py`, `verify-termux-aapt2.py`).

## 3. Timing & Frame-Rate Model

Always separate timing domains — never conflate them:
- **Capture cadence**: Splendor-Assist targets **60 FPS** screen capture (`MemoryCaptureGateEngine.targetFps`), deduplicated via `nativeFrameSame` in `OverlayService`.
- **Game tick cadence**: eFootball runs at **20 FPS** (`~50 ms/tick`). Deduplicated capture passes real game updates downstream at the game's actual rate.
- **Measured `dt`**: Prefer per-second velocities (`velocityXPerSecond`/`velocityYPerSecond`) and measured `TimingDomainSnapshot.measuredDeltaMs`. Only use fallback `* 20f` conversion when explicitly converting a 20 FPS per-frame delta.

## 4. Operating & Editing Model

Per the `Agent.md` 6a amendment, agents edit the repository directly, verify with the real native/JVM/Gradle toolchain, commit cleanly, and push to `main` (or open a PR branch if protected). Do not re-impose manual `f.py` patch-script workflows on Splendor-Assist.

Before changing code:
1. Read and trace the live `main` branch as the single source of truth.
2. Trace the full path end-to-end:
   `CALLER → DATA SOURCE → STATE → ENGINE → DECISION → ARBITRATION → CONTROL → DISPATCH → GAME RESPONSE → OBSERVATION → VERIFICATION`
3. Keep changes scoped to verified root causes; avoid speculative rewrites or unrelated cleanup.
4. Keep `RuntimeFrame` constructor parameters backward-compatible by appending defaulted fields at the end.

## 5. Evidence Standards & 5-Stage Engine Audit Invariant

Classify every finding strictly as:
- `PROVEN` — verified directly in code, test output, or executable proof.
- `LIKELY` — strongly supported by trace, not yet exercised end-to-end.
- `UNVERIFIED` — plausible hypothesis awaiting direct trace or live device capture.
- `BLOCKED` — cannot be achieved or observed inside the public Android API boundary (e.g., UE internal animation state) or unavailable external source.
- `OUTDATED` — stale comment/doc/claim superseded by live `main`.

**Effective-engine invariant:**
> `contributed` ≠ `dispatched` ≠ `effectConfirmed`.

Every engine audit and telemetry view tracks the 5-stage funnel in `EngineExecutionTelemetry`:
1. `contributed` — contributor produced a valid `EngineContribution` / `ActionIntent`.
2. `arbitrated` — survived `ConAIEngine` arbitration.
3. `authorized` — passed `PerSourceTouchPolicy` and intent gates.
4. `routed` / `dispatched` (or `blocked(reason)`) — reached execution bus and Android `dispatchGesture` / backend.
5. `effectConfirmed` / `effectFailed` — causal visual outcome verified by `ActionOutcomeVerifier`.

Unit tests and host proofs verify code logic and contracts; they **never** prove that eFootball accepted a gesture or triggered a specific on-screen animation. Always distinguish code/test verification from real-device match validation.

## 6. Verification Commands

Run from repository root:
```sh
# 1. Native/JNI/Termux proofs (gcc -Wall -Werror + java -Xcheck:jni)
sh tools/run-proofs.sh
python3 tools/verify-agility-physics-v5.py

# 2. Unit tests (use in-process Kotlin compiler strategy to match CI and avoid hangs)
./gradlew :core:testDebugUnitTest :app:testDebugUnitTest --no-daemon -Pkotlin.compiler.execution.strategy=in-process

# 3. Release lint (warningsAsErrors = true, abortOnError = true) & Kotlin compile
./gradlew :app:lintVitalRelease :app:compileReleaseKotlin --no-daemon -Pkotlin.compiler.execution.strategy=in-process
```

Note: `.github/workflows/build-release.yml` automatically bumps `versionCode` and builds the signed release APK on push to `main`.
