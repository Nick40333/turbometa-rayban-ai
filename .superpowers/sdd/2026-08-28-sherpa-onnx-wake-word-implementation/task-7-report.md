# Task 7 Report — Wake-word Dispatch Visibility and Runtime Boundaries

Date: 2026-08-29

## Evidence-driven scope

The Task 7 monitor captured eight successful `QuickVisionService` starts, frame captures, analysis results, record saves, and terminal `finished` statuses. It did not contain a wake-word dispatch exception, listener failure, crash, or foreground-service restriction. The problem was therefore not a Quick Vision service start failure.

Two confirmed gaps were addressed without changing model assets or detection parameters:

1. A foreground TurboMeta activity had no receiver for the package-scoped `WakeWordService.ACTION_WAKE_WORD_DETECTED` broadcast, so a successful wake did not take the visible app to `Screen.QuickVision`.
2. The runtime did not log the canonical detected label, gate decision, dispatch outcome, or terminal gate release, so Lake/alaya misses could not be assigned to detection, mapping, debounce, or busy suppression.

`keywordsScore`, `keywordsThreshold`, `numTrailingBlanks`, model assets, and inference-thread configuration were not changed.

## Product narrowing and TTS recovery

The product now exposes and accepts only **小乐**. `keywords.txt` contains exactly `x iǎo l è @XIAO_LE`; the Gradle asset verifier checksum and exact-label assertion were updated accordingly. The `WakeWord` runtime policy no longer has Lake/alaya enum values, and the settings copy, foreground notification, and Android README no longer claim that either alternative is supported. The bundled bilingual model files remain unchanged.

The OPPO evidence supplied for this phase identifies a separate Quick Vision result-audio boundary: `pm query-services -a android.intent.action.TTS_SERVICE` returned one enabled engine, `com.iflytek.speechsuite/.TtsService`; `tts_default_synth` was null; and the old implicit `TextToSpeech(this, this)` initialization returned `status=-1`.

`QuickVisionService` now reads the configured secure default when present, discovers visible `TTS_SERVICE` providers, and uses a pure deterministic selector: an enabled configured package first, then other enabled packages sorted by package name. There is no vendor hard-code, secure-setting mutation, or software installation. The manifest declares the TTS service query for package visibility. If no usable engine remains, the service emits an actionable error and continues without a crash.

The review hardening moves all asynchronous TTS behavior into `TtsCoordinator`. Each candidate attempt owns a generation token, requested package, engine reference, and cancellable timeout. An immediate constructor callback is retained until that attempt receives its engine reference; stale callbacks and the outer return from a retired attempt cannot overwrite a newer selection. A timeout, non-success init, framework-reported engine mismatch, or missing required language releases that engine and advances exactly once to the next deterministic candidate. `destroy()` invalidates attempts, cancels timers, terminates a pending utterance, and shuts down engines, so late callbacks cannot make a destroyed service ready.

A candidate is accepted only after both the system prompt locale and configured result locale are supported. For `zh-CN`, the configured result locale is `Locale.SIMPLIFIED_CHINESE`; no system-language fallback is used for a Chinese result. The coordinator installs one listener per selected engine, owns matching utterance IDs, handles enqueue failure, timeout, cancellation, and duplicate callbacks exactly once, and is used by the service for bounded terminal error/no-image/no-device narration before stopping.

Android's public `TextToSpeech` API exposes `getDefaultEngine()`, not a current-engine getter. The Android adapter therefore reports active-engine identity as unknown rather than falsely treating the user's default package as this explicit instance's identity. The coordinator skips only that comparison when identity is unknown, while retaining mismatch rejection for adapters that can genuinely report identity; the fake-engine contract covers both paths. This cannot independently prove an undocumented internal fallback on a multi-engine device, so the post-review OPPO run must confirm the selected-package and candidate-rejection logs. On the recorded OPPO state there is one enabled candidate, `com.iflytek.speechsuite`.

TTS event logs are event-only: configured/selected package, init status, language result/availability, enqueue result, completion/error, and timeout. They exclude the utterance text, vision result, audio, credentials, and other secrets. `speakAndWait` now waits for the matching utterance `onDone`/`onError` callback, treats enqueue failure as terminal, and returns after a bounded 30-second timeout when callbacks never arrive.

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
.\gradlew.bat clean verifyWakeWordAssets testDebugUnitTest compileDebugKotlin assembleDebug --no-daemon --no-configuration-cache --no-build-cache
```

Result: `BUILD SUCCESSFUL in 30s`; 44 tasks executed. Wake-word assets verified, all debug unit tests passed, Kotlin compilation succeeded, and the debug APK assembled. Existing project deprecation warnings remain in unrelated Bluetooth, RTMP, Compose icon, and theme code.

TDD evidence for this phase:

- New `TtsEngineSelectorTest` and `TtsUtteranceCompletionTest` were first run RED because their pure production types did not exist; after implementation they passed.
- The updated `WakeWordTest` and `WakeWordCopyContractTest` were first run RED against the prior three-label policy and copy; after the single-keyword change they passed.
- The selector contract covers enabled configured preference, deterministic enabled fallback, and no enabled engine. The completion contract covers exactly-once done/error terminal completion and the timeout terminal state.
- The review's `TtsCoordinatorTest` was first run RED because the coordinator interfaces and outcomes did not exist. Its fake-engine behavior tests now cover callback-before-constructor-return ownership, stale callbacks, per-candidate timeout fallback, reported engine mismatch, unknown identity acceptance, destruction during initialization, both-locale acceptance, matching/wrong utterance IDs, enqueue error, timeout, cancellation, duplicate completion, and listener non-replacement.

An initial clean verification launched from the physical path containing Chinese characters made Gradle's test executor report `ClassNotFoundException` for every compiled test class, including unrelated pre-existing tests. The `.class` files were present, and a clean rerun from the existing ASCII `S:\android` mapping executed the entire suite successfully. This is a workspace path/tooling boundary, not a test or product-source failure.

## Device status

The OPPO device is connected but no APK was installed and no runtime claim is made for these changes. Do not change system TTS settings. After review, install without clearing data, confirm/stop the prior foreground microphone service as needed, then perform timestamped `小乐` attempts at more than 10-second intervals. The new logs will identify the selected TTS package, init/language/enqueue/completion outcome, each accepted label, any `BUSY`/`DEBOUNCED` rejection, dispatch outcome, and terminal release.
