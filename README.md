# Splendor-Assist

An **external Android Smart Assist companion overlay** for **eFootball 2027**, built strictly on safe, standard Android APIs (`MediaProjection`, `AccessibilityService.dispatchGesture`, API 26+ `continueStroke`, API 29+ thermal APIs, API 31+ ADPF).

> Agent rules and verification standards live in [`AGENTS.md`](./AGENTS.md) (and [`Agent.md`](./Agent.md)).

## What It Is (and Is Not)

- **Is**: A real-time visual perception, canonical world-state estimation, football-intelligence contributor, arbitration, input-dispatch, and closed-loop outcome-verification app that sends standard Android touch gestures cooperating with eFootball's own Smart Assist input processing.
- **Is NOT**: A memory editor, Game Guardian clone, root hook, or game-process patcher. It has **no access** to internal eFootball or Unreal Engine APIs (`UAnimInstance`, `UAnimMontage`, `UCharacterMovementComponent`, player skeleton, or private animation state).

## Timing Model

- **Capture target**: **60 FPS** screen capture (`MemoryCaptureGateEngine.targetFps`), deduplicated via `nativeFrameSame` in `OverlayService`.
- **eFootball game tick**: **20 FPS** (`~50 ms/tick`). Real game state updates flow downstream only when frame content changes.
- **Measured timing domains**: `TimingDomainSnapshot` separates `capturedAtNanos`, `assembledAtMs`, `frameAgeMs`, `measuredDeltaMs`, `captureTargetFps`, `estimatedGameTickMs`, and `displayRefreshHz`.

## Actual Module Layout

Two Gradle modules plus native C/C++ and verification proofs:

- `core/` — Canonical runtime contracts and execution infrastructure:
  - `core/src/main/java/com/assistant/runtime/` — `RuntimeFrame`, `FootballWorldState`, `ActionPhase`, `ActionIntent`, `SmartAssistContext`, `EngineLifecycleState`, `EngineExecutionTelemetry`, `GameplayEngineRegistry`.
  - `core/src/main/java/com/assistant/execution/` — `PerSourceTouchPolicy`, `HybridExecutionTerminal`, `GestureBudgetGate`, `CentralExecutionBus`, `DispatchBounds`.
  - `core/src/main/java/com/assistant/latency/` — `EngineAntiLatency`, `AntiLatencyHub`.
- `app/` — Android service, perception, contributors, decision loop, dispatch, verification, diagnostics:
  - Perception & world state: `OverlayService`, `VisionCore`, `SceneTracker`, `FrameAssembler`, `ActionPhaseEstimator`.
  - Gameplay contributors: **34 registered contributors** (`AppContributorRegistration.EXPECTED_CONTRIBUTOR_COUNT = 34`), including `KickingPostureContributor`, `SmartAssistUltimateCorrectorEngine`, `MagneticFeetContributor`, attacking, passing, crossing, midfield, defending, and GK contributors.
  - Arbitration & decision: `ConAIEngine`, `RuntimeDecisionLoop`.
  - Input dispatch: `SmartAssistAccessibilityEngine`, `ContinuousJoystickStrokeController`, `GestureExecutionAuthority`.
  - Closed-loop verification & telemetry: `ActionOutcomeVerifier`, `EngineCreditStore`, `diagnostic/EngineStateClassifier`, `diagnostic/EngineLogger`.
- `app/src/main/cpp/` — Native C/C++ libraries (`native_kicking_posture.c`, `native_contract.h`, vision/preprocessing and gameplay compute routines).
- `tools/` — Executable proofs (`run-proofs.sh`, `verify-native-contracts.py`, `verify-kicking-posture.py`, `verify-agility-physics-v5.py`, `verify-termux-aapt2.py`).

## Runtime Architecture

```text
eFootball Screen (20 FPS game ticks)
   ↓
MediaProjection Capture (60 FPS target, nativeFrameSame deduplication)
   ↓
VisionCore + SceneTracker + FrameAssembler
   ↓
FootballWorldState + ActionPhaseEstimator (canonical external state)
   ↓
GameplayEngineRegistry (34 contributors + Smart Assist modes -> ActionIntent / EngineContribution)
   ↓
ConAIEngine (arbitration)
   ↓
RuntimeDecisionLoop (duration shaping, anti-latency, intent checks)
   ↓
PerSourceTouchPolicy + GestureBudgetGate + CentralExecutionBus
   ↓
SmartAssistAccessibilityEngine / ContinuousJoystickStrokeController
   ↓
GestureExecutionAuthority (dispatchGesture / Shell backends)
   ↓
eFootball input layer & native animations
   ↓
ActionOutcomeVerifier + EngineExecutionTelemetry (5-stage funnel) + EngineLogger
```

### 5-Stage Engine Telemetry Funnel

`EngineExecutionTelemetry` separates internal calculation from physical effect:

`contributed → arbitrated → authorized → routed/dispatched | blocked(reason) → effectConfirmed / effectFailed`

`EngineLogger` writes `engine.log` with real registry `count`, `failures`, `lastAct` timestamps (`lastContributedMsSnapshot()`), and per-engine funnel counters (`arb`, `auth`, `disp`, `blk`, `eff`, `blkReason`).

## Wave 1 Status & Upgrade Roadmap

- **Implemented in this codebase**:
  - Canonical `FootballWorldState`, `ActionPhase`, `ActionIntent`, `SmartAssistContext`, `TimingDomainSnapshot`, `EngineLifecycleState`, and `EngineExecutionTelemetry` contracts in `:core`.
  - `ActionPhaseEstimator` integrated into `FrameAssembler` and `RuntimeCoordinator`.
  - `KickingPostureContributor` + `native_kicking_posture.c` upgraded (proportional ramp `60°→110°+`, `15 px/s` facing noise floor, exact `sqrtf`, atomic `passTarget.valid` eliminating ball-position fallback, bounded `SceneTracker` carrier fallback, `* 20f` fallback cadence, tangential user-intent harmony, truthful 20 FPS duration hints `62L`/`64L`/`68L`, `ActionIntent.toContribution()`).
  - `SmartAssistUltimateCorrectorEngine` thread-local zero-filled buffers with finite guards.
  - `RuntimeDecisionLoop.chooseRequest()` dead double-clamp fixed so `MOVE`/`DEFEND` hints are respected inside valid bounds (`62L..82L`, `68L..88L`).
  - Real 5-stage funnel telemetry wired across `GameplayEngineRegistry`, `RuntimeDecisionLoop`, `SmartAssistAccessibilityEngine`, `ActionOutcomeVerifier`, `EngineStateClassifier`, and `EngineLogger`.
- **Remaining roadmap waves** (not yet upgraded against `FootballWorldState`):
  - Remaining individual contributors (MagneticFeet, passing, shooting, midfield, defence, GK) migrating incrementally to `FootballWorldState` + `ActionIntent`.
  - Replacing `FrameAssembler` single-frame velocity overwrite with full temporal tracking validation.
  - Real-device eFootball 2027 match validation of gesture acceptance and visual animation response.

## Build, Proof & Test Commands

```sh
# Executable native/JNI/Termux proofs (gcc -Wall -Werror + java -Xcheck:jni)
sh tools/run-proofs.sh
python3 tools/verify-agility-physics-v5.py

# Unit tests
./gradlew :core:testDebugUnitTest :app:testDebugUnitTest --no-daemon -Pkotlin.compiler.execution.strategy=in-process

# Release lint (warningsAsErrors = true, abortOnError = true) & Kotlin compile
./gradlew :app:lintVitalRelease :app:compileReleaseKotlin --no-daemon -Pkotlin.compiler.execution.strategy=in-process
```

CI (`.github/workflows/build-release.yml`) automatically bumps `versionCode` and builds the signed release APK on push to `main`.

## Limitations

- Android's public API surface does not expose eFootball's internal animation controller, player skeleton, or input queue.
- Unit tests and host proofs validate contracts and math; they **do not** replace live on-device eFootball 2027 gameplay testing.
- `PerSourceTouchPolicy` intentionally blocks autonomous `MOVE` gestures when touch authorization is absent to respect physical user input.
