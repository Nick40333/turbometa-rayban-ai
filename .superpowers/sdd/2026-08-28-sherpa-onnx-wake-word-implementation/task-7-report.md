# Task 7 Report — Wake-word Dispatch Visibility and Runtime Boundaries

Date: 2026-08-29

## Evidence-driven scope

The Task 7 monitor captured eight successful `QuickVisionService` starts, frame captures, analysis results, record saves, and terminal `finished` statuses. It did not contain a wake-word dispatch exception, listener failure, crash, or foreground-service restriction. The problem was therefore not a Quick Vision service start failure.

Two confirmed gaps were addressed without changing model assets or detection parameters:

1. A foreground TurboMeta activity had no receiver for the package-scoped `WakeWordService.ACTION_WAKE_WORD_DETECTED` broadcast, so a successful wake did not take the visible app to `Screen.QuickVision`.
2. The runtime did not log the canonical detected label, gate decision, dispatch outcome, or terminal gate release, so Lake/alaya misses could not be assigned to detection, mapping, debounce, or busy suppression.

`keywords.txt`, `keywordsScore`, `keywordsThreshold`, `numTrailingBlanks`, model assets, and inference-thread configuration were not changed.

## Navigation behavior

`TurboMetaNavigation` now owns a dynamic receiver using `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)`. Its filter accepts only the app's wake-word action, matching the sender's package-scoped broadcast.

The receiver is registered for the composition lifetime and unregistered in `DisposableEffect.onDispose`. It navigates only when the activity lifecycle is at least `RESUMED`; backgrounded or locked apps do not launch an activity and continue service-only processing. It also returns when the current route is already Quick Vision and uses `launchSingleTop`, preventing duplicate Quick Vision destinations from repeated accepted broadcasts.

The navigation decision is now isolated in the pure `WakeWordNavigationController`, rather than asserted through source text. Its executable tests cover a resumed wake event, a background event, an already-Quick-Vision route, and an event delivered after disposal. The Android receiver activates the controller before registration and deactivates it before unregistering, so a lifecycle teardown cannot navigate through a stale handler.

## Event-only observability

- `SherpaWakeWordEngine` logs the canonical mapped label only after `WakeWord.fromEngineResult` succeeds; no raw audio, audio samples, tokens, API keys, or other secrets are logged.
- `WakeWordGateDecision` distinguishes `ACCEPTED`, `BUSY`, and `DEBOUNCED` while preserving the boolean `tryAcquire` API for existing callers.
- `WakeWordGate.release()` is synchronized and returns whether it actually changed `busy` to idle. `WakeWordService` logs a terminal release only when that transition is true, so Quick Vision's duplicate `finished` broadcasts and terminal statuses received while the gate is already idle do not claim a second release.
- `WakeWordService` logs accepted/rejected gate results with the canonical label and Quick Vision dispatch success/failure.

This creates enough event-only evidence for the next device run to separate model detection/mapping misses from expected busy/debounce suppression and dispatch failures.

## Test-first evidence

The initial source-token contracts were replaced by executable behavior tests. Before the review fix's production changes, the focused test command was observed RED from `S:\android` because `WakeWordNavigationController` and `releaseWakeWordGateForTerminalStatus` did not exist:

```powershell
.\gradlew.bat testDebugUnitTest --tests 'com.smartview.glassai.ui.navigation.WakeWordNavigationControllerTest' --tests 'com.smartview.glassai.services.wakeword.WakeWordRuntimeObservabilityTest' --no-daemon --no-configuration-cache --rerun-tasks
```

After the minimal implementation, the same focused tests plus `WakeWordGateTest` passed. `WakeWordRuntimeObservabilityTest` executes gate-decision values, accepted/rejected dispatch, dispatch failure/release, one real terminal release, and duplicate/unrelated terminal no-ops; it does not inspect source text.

Full verification, using JDK 17 and the existing `S:` worktree mapping:

```powershell
.\gradlew.bat verifyWakeWordAssets testDebugUnitTest compileDebugKotlin --no-daemon --no-configuration-cache --rerun-tasks
```

Result: `BUILD SUCCESSFUL`; wake-word assets verified, all debug unit tests passed, and Kotlin compilation succeeded. Existing project deprecation warnings remain in unrelated Bluetooth, RTMP, Compose icon, and theme code.

## Device status

The OPPO device disconnected before this code work; no APK was installed and no runtime claim is made for these changes. On reconnection, first confirm/stop the prior foreground microphone service, install the new APK without clearing data, then perform timestamped attempts for `小乐`, `Lake`, and `alaya` at more than 10-second intervals. The new logs will identify each accepted label, any `BUSY`/`DEBOUNCED` rejection, dispatch outcome, and terminal release.
