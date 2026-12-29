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
  - All **34 registered contributors** (`AppContributorRegistration.EXPECTED_CONTRIBUTOR_COUNT = 34`) migrated onto canonical `FootballWorldState` + `ActionIntent.toContribution()` (unregistered legacy `BodyWeightPressContributor` and `PhysicalBargeContributor` excluded).
  - `FrameAssembler.fuseKinematicsVelocity(...)` blends tracked `PlayerMotionProducer` kinematics with single-frame projections instead of blindly overwriting them (70/30 steady motion, 40/60 sharp turns, preserving tracked velocity when projection is zero, plus `* 20f` ball re-acquisition fallback).
  - Live-v399 device log fixes (`P0-1` through `P2-8`): upstream `PerSourceTouchPolicy` authorization check for all non-`bypassOverFinger` `SMART_ASSIST` requests (`no-touch-auth`), upstream `MatchScreenClassifier` non-match-screen gate + tightened 1-frame dark `MENU` exit, 20-FPS `ControlMappingTrainer.baseMs` baselines (`64f..74f`, `130f` for long holds), `GestureBudgetGate.drainReadyIntent()` stale deferred-intent expiry even while `fingerBlocking == true` (`MOVE` interval `110L`), `SmartAssistAccessibilityEngine` `85L` continued-release timer and current `request.actionClass` check, `REACTIVE_ASSIST` routed through `collectForEngines(REACTIVE_5_DOMAIN_ENGINES)`, `GestureExecutionAuthority.emitTouchTrace()` explicit `origin`, and `HybridExecutionTerminal.lastRouteRejectReason()` separating routine budget/dedup drops from `bus-rejected` decision errors.
  - V401 upgrades (driven by V400 live-device audit): chroma-normalized sunlit/shaded grass filtering (`PitchColorModel`, `native_vision_blob.c`), smooth Y-depth perspective scaling (`PlayerDetector`), non-live `PostPairReader` skip & wider midfield scan cadence (`VisionCore.detectGoal`), far-touchline mid-pitch ball rescue & speed-scaled temporal prior (`BallCandidateEngine`), global nearest-pair association + camera-pan estimate + established-track protection (`EntityAssociationEngine`, `SceneTracker`), spatial ID-churn fallback (`FrameEffectVerifier`, `ActionOutcomeVerifier`), live-match gating in `OmnipotentGoalkeeperEngine`, attacking override unstarvation in `ConAIEngine` (`0.72f`), `AgilityContributor` `MOVE`/`EVADE` split (`64..78 ms` / `72..90 ms`), canonical defender + zero-distance guard in `InstantInterceptContributor`, 20-FPS hints + `frame.entities` fallback + user-intent guard in `SharpTouchTimingContributor`, outfield preference in `SecondBallContributor`, and resolution-scaled close-press radius in `PassingContributor`.
  - V403 Causal Calibration Plane: unified closed-loop `CausalCalibrationPlane` (`:core`), `OutcomePolicy` macro coverage for `THROUGH`/`TACKLE`/`PRESSURE_CALL`/`SWITCH` plus causal-evidence and ambiguous user-overlap drop hooks, user-intent credit-leakage isolation (`UserIntentVision` mask check in `ActionOutcomeVerifier`), causal `EngineCreditStore` updates (including `MOVE`/`EVADE`), per-`ActionClass` dispatch timing in `GestureTimingFeedbackEngine`, and live empirical confidence/adaptation calibration feeding `VisionCore`, `OnlineParameterAdaptationEngine`, and `RuntimeDecisionLoop` without weakening `PerSourceTouchPolicy`, G2 over-finger, `UiExecutionGate`, or `EngineAntiLatency` safety floors.
  - Real 5-stage funnel telemetry wired across `GameplayEngineRegistry`, `RuntimeDecisionLoop`, `SmartAssistAccessibilityEngine`, `ActionOutcomeVerifier`, `EngineStateClassifier`, and `EngineLogger`.
- **Remaining roadmap items**:
  - Real-device eFootball 2027 match validation of the V401 build (measuring track-ID stability, `PASS_ARRIVED` / `FRAME_EFFECT` confirmation rates, `OmnipotentGoalkeeperEngine` non-live suppression, `Passing`/`TruePass`/`Shot` arbitration share, and actual on-screen animation response).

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
