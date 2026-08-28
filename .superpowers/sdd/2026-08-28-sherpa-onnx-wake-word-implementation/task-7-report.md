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

## Event-only observability

- `SherpaWakeWordEngine` logs the canonical mapped label only after `WakeWord.fromEngineResult` succeeds; no raw audio, audio samples, tokens, API keys, or other secrets are logged.
- `WakeWordGateDecision` distinguishes `ACCEPTED`, `BUSY`, and `DEBOUNCED` while preserving the boolean `tryAcquire` API for existing callers.
- `WakeWordService` logs accepted/rejected gate results with the canonical label, Quick Vision dispatch success/failure, and release following `finished` or `error` status.

This creates enough event-only evidence for the next device run to separate model detection/mapping misses from expected busy/debounce suppression and dispatch failures.

## Test-first evidence

Before production changes, focused source contracts were added for navigation lifecycle/duplicate-destination protection and the required runtime boundaries. They were observed RED from `S:\android`:

```powershell
.\gradlew.bat testDebugUnitTest --tests 'com.smartview.glassai.ui.navigation.WakeWordNavigationSourceContractTest' --tests 'com.smartview.glassai.services.wakeword.WakeWordRuntimeObservabilitySourceContractTest' --no-daemon --no-configuration-cache --rerun-tasks
```

Both contracts failed because the receiver and event-boundary logs did not yet exist. After the minimal implementation, the same focused contracts plus `WakeWordGateTest` passed.

Full verification, using JDK 17 and the existing `S:` worktree mapping:

```powershell
.\gradlew.bat verifyWakeWordAssets testDebugUnitTest compileDebugKotlin --no-daemon --no-configuration-cache --rerun-tasks
```

Result: `BUILD SUCCESSFUL`; wake-word assets verified, all debug unit tests passed, and Kotlin compilation succeeded. Existing project deprecation warnings remain in unrelated Bluetooth, RTMP, Compose icon, and theme code.

## Device status

The OPPO device disconnected before this code work; no APK was installed and no runtime claim is made for these changes. On reconnection, first confirm/stop the prior foreground microphone service, install the new APK without clearing data, then perform timestamped attempts for `小乐`, `Lake`, and `alaya` at more than 10-second intervals. The new logs will identify each accepted label, any `BUSY`/`DEBOUNCED` rejection, dispatch outcome, and terminal release.
