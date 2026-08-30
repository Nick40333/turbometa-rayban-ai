# Alaya Voice Command Router Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build a phone-microphone voice session in which “小乐” routes approved shortcuts locally and routes all other speech into a continuous Alaya conversation with durable task-event replay.

**Architecture:** Extract routing and session lifecycle from `WakeWordService` into pure, testable components. A whitelist-backed shortcut registry feeds a navigation dispatcher, while a conversation client and a durable tracker independently use the existing Alaya Gateway; local actions never wait for tracking delivery.

**Tech Stack:** Kotlin, Android foreground services, Coroutines/Flow, Jetpack Compose Navigation, DataStore Preferences, OkHttp WebSocket, Gson, Sherpa-ONNX KWS, JUnit 4, AndroidX instrumented tests.

**Spec:** `docs/superpowers/specs/2026-08-29-alaya-voice-command-router-design.md`

## Global Constraints

- Android `minSdk` remains 31, `compileSdk` remains 35, and Java/Kotlin target remains 1.8.
- Phone microphone is the only wake and follow-up command source in this release.
- Built-in actions are exactly `QUICK_VISION`, `LIVE_AI`, `LEAN_EAT`, `WORD_LEARN`, and `LIVE_STREAM`.
- “直播” maps to LiveStream, never RTMPStream.
- All shortcuts execute locally without waiting for Alaya; tracking failures enter a durable FIFO queue.
- Normal Alaya conversation exits on “退出/结束” or 30 seconds of inactivity, reset after a valid user utterance and after a completed Alaya reply.
- Custom phrases can only map to the safe action catalog; arbitrary Intents and class names are forbidden.
- The tracking queue stores no raw image, audio, token, or full sensitive server response.
- WordLearn is a navigable “即将推出” placeholder in this phase.

## File Map

- `services/voice/VoiceShortcut.kt`: safe actions, normalized matching, default synonyms.
- `services/voice/VoiceShortcutStore.kt`: persistent custom phrase mappings.
- `services/voice/VoiceSessionCoordinator.kt`: pure state machine and session decisions.
- `services/voice/VoiceActionDispatcher.kt`: action-to-local-execution contract and Android implementation.
- `services/voice/AlayaConversationClient.kt`: Gateway chat request and streamed reply assembly.
- `services/voice/AlayaTaskTracker.kt`: structured tracking events, durable FIFO and replay.
- `services/voice/VoiceSessionRuntime.kt`: Android/coroutine orchestration around coordinator, ASR, TTS and dispatcher.
- `services/WakeWordService.kt`: foreground-service lifecycle and runtime wiring only.
- `ui/navigation/Navigation.kt`: action broadcast receiver and WordLearn route.
- `ui/screens/WordLearnComingSoonScreen.kt`: phase-one placeholder UI.
- `ui/screens/SettingsScreen.kt`: custom shortcut management entry.
- `services/wakeword/SherpaWakeWordEngine.kt`: centralized tuned KWS configuration.

---

### Task 1: Safe shortcut registry and phrase normalization

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/services/voice/VoiceShortcut.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/services/voice/VoiceShortcutRegistryTest.kt`

**Interfaces:**
- Produces: `enum class VoiceActionId`, `data class VoiceShortcut`, `fun normalizeVoicePhrase(String): String`, and `VoiceShortcutRegistry.resolve(String): VoiceActionId?`.
- Consumes: no earlier task.

- [ ] **Step 1: Write failing registry tests**

```kotlin
class VoiceShortcutRegistryTest {
    @Test fun `built-ins route to safe actions`() {
        val registry = VoiceShortcutRegistry(emptyList())
        assertEquals(VoiceActionId.QUICK_VISION, registry.resolve("小乐，拍照识别。"))
        assertEquals(VoiceActionId.LIVE_AI, registry.resolve("打开实时对话"))
        assertEquals(VoiceActionId.LEAN_EAT, registry.resolve("记录食物"))
        assertEquals(VoiceActionId.WORD_LEARN, registry.resolve("学习单词"))
        assertEquals(VoiceActionId.LIVE_STREAM, registry.resolve("开始直播"))
    }

    @Test fun `unknown phrase stays unhandled`() {
        assertNull(VoiceShortcutRegistry(emptyList()).resolve("今天上海天气怎么样"))
    }

    @Test fun `custom exact phrase cannot override built-in exact phrase`() {
        val custom = listOf(VoiceShortcut("直播", VoiceActionId.LEAN_EAT))
        assertEquals(VoiceActionId.LIVE_STREAM, VoiceShortcutRegistry(custom).resolve("直播"))
    }
}
```

- [ ] **Step 2: Run the focused tests and confirm RED**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.VoiceShortcutRegistryTest"`

Expected: compilation fails because `VoiceShortcutRegistry` and related types do not exist.

- [ ] **Step 3: Implement the whitelist registry**

```kotlin
enum class VoiceActionId { QUICK_VISION, LIVE_AI, LEAN_EAT, WORD_LEARN, LIVE_STREAM }

data class VoiceShortcut(val phrase: String, val action: VoiceActionId)

fun normalizeVoicePhrase(value: String): String = value
    .lowercase()
    .replace(Regex("[，。！？、,.!?\\s]"), "")
    .removePrefix("小乐")
    .removePrefix("请帮我")

class VoiceShortcutRegistry(custom: List<VoiceShortcut>) {
    fun resolve(utterance: String): VoiceActionId? {
        val phrase = normalizeVoicePhrase(utterance)
        return builtInExact[phrase]
            ?: customExact[phrase]
            ?: builtInSynonyms[phrase]
    }
}
```

Populate immutable exact/synonym maps for every phrase listed in the spec. Drop custom entries whose normalized phrase is blank; because the action is an enum, callers cannot inject an unsafe target.

- [ ] **Step 4: Run tests and commit**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.VoiceShortcutRegistryTest"`

Expected: PASS.

```powershell
git add android/app/src/main/java/com/smartview/glassai/services/voice/VoiceShortcut.kt android/app/src/test/java/com/smartview/glassai/services/voice/VoiceShortcutRegistryTest.kt
git commit -m "feat(android): add safe voice shortcut registry"
```

### Task 2: Persistent custom shortcut mappings

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/services/voice/VoiceShortcutStore.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/services/voice/VoiceShortcutStoreTest.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/ui/screens/SettingsScreen.kt`
- Modify: `android/app/src/main/res/values/strings.xml`
- Modify: `android/app/src/main/res/values-zh-rCN/strings.xml`

**Interfaces:**
- Consumes: `VoiceShortcut`, `VoiceActionId`, `normalizeVoicePhrase` from Task 1.
- Produces: `VoiceShortcutStore.observe(): Flow<List<VoiceShortcut>>`, `save(phrase, action)`, and `delete(phrase)`.

- [ ] **Step 1: Write RED tests around serialization and validation**

Create an internal codec so JVM tests do not need Android DataStore:

```kotlin
@Test fun `codec rejects blank phrase and round trips safe action`() {
    assertFailsWith<IllegalArgumentException> { VoiceShortcutCodec.encode(VoiceShortcut("  ", VoiceActionId.LIVE_AI)) }
    val value = VoiceShortcut("看直播", VoiceActionId.LIVE_STREAM)
    assertEquals(value, VoiceShortcutCodec.decodeOrNull(VoiceShortcutCodec.encode(value)))
}

@Test fun `decode rejects unknown action id`() {
    assertNull(VoiceShortcutCodec.decodeOrNull("打开工具|RUN_ARBITRARY_INTENT"))
}
```

- [ ] **Step 2: Run the test and confirm missing codec/store failure**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.VoiceShortcutStoreTest"`

Expected: FAIL at compile time for missing store and codec.

- [ ] **Step 3: Implement a DataStore-backed store**

Use a `stringSetPreferencesKey("voice_shortcuts")`; encode each mapping as JSON with Gson and decode only `VoiceActionId.valueOf` successes. `save` must normalize and reject blank phrases; duplicate normalized phrases replace the older custom mapping.

```kotlin
interface VoiceShortcutStore {
    fun observe(): Flow<List<VoiceShortcut>>
    suspend fun save(phrase: String, action: VoiceActionId)
    suspend fun delete(phrase: String)
}
```

- [ ] **Step 4: Add the Settings entry and constrained editor**

Add a “自定义语音快捷指令” section that lists mappings, accepts a phrase, and shows a dropdown containing only the five `VoiceActionId` labels. Save/delete through the store; do not accept route strings or Activity names.

- [ ] **Step 5: Verify and commit**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.VoiceShortcutStoreTest" && ./gradlew.bat assembleDebug`

Expected: tests pass and debug APK assembles.

```powershell
git add android/app/src/main/java/com/smartview/glassai/services/voice android/app/src/main/java/com/smartview/glassai/ui/screens/SettingsScreen.kt android/app/src/main/res/values android/app/src/main/res/values-zh-rCN
git commit -m "feat(android): persist custom voice shortcuts"
```

### Task 3: Voice session state machine

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/services/voice/VoiceSessionCoordinator.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/services/voice/VoiceSessionCoordinatorTest.kt`

**Interfaces:**
- Consumes: `VoiceActionId` from Task 1.
- Produces: `VoiceSessionState`, `VoiceSessionEvent`, `VoiceSessionEffect`, and `VoiceSessionCoordinator.onEvent(event): List<VoiceSessionEffect>`.

- [ ] **Step 1: Write state-transition tests**

```kotlin
@Test fun `unknown command enters Alaya dialog`() {
    val subject = VoiceSessionCoordinator()
    subject.onEvent(VoiceSessionEvent.WakeAccepted("s1"))
    val effects = subject.onEvent(VoiceSessionEvent.CommandRecognized("天气如何", null))
    assertEquals(VoiceSessionState.ALAYA_DIALOG_RESPONDING, subject.state)
    assertTrue(effects.contains(VoiceSessionEffect.SendToAlaya("s1", "天气如何")))
}

@Test fun `shortcut executes locally`() {
    val subject = readyCoordinator("s1")
    val effects = subject.onEvent(VoiceSessionEvent.CommandRecognized("拍照识别", VoiceActionId.QUICK_VISION))
    assertTrue(effects.contains(VoiceSessionEffect.ExecuteShortcut("s1", VoiceActionId.QUICK_VISION)))
}

@Test fun `utterance and reply completion reset thirty second timeout`() {
    val subject = readyCoordinator("s1")
    val utteranceEffects = subject.onEvent(VoiceSessionEvent.CommandRecognized("你好", null))
    assertEquals(listOf(VoiceSessionEffect.CancelTimeout, VoiceSessionEffect.ScheduleTimeout(30_000)), utteranceEffects.takeLast(2))
    val replyEffects = subject.onEvent(VoiceSessionEvent.AlayaReplyCompleted("你好"))
    assertEquals(listOf(VoiceSessionEffect.CancelTimeout, VoiceSessionEffect.ScheduleTimeout(30_000)), replyEffects.takeLast(2))
}

@Test fun `exit words end the session without calling Alaya`() {
    val subject = readyCoordinator("s1")
    val effects = subject.onEvent(VoiceSessionEvent.CommandRecognized("结束", null))
    assertEquals(listOf(VoiceSessionEffect.CancelTimeout, VoiceSessionEffect.EndSession), effects)
    assertFalse(effects.any { it is VoiceSessionEffect.SendToAlaya })
}

@Test fun `a second wake outside idle is ignored`() {
    val subject = VoiceSessionCoordinator()
    subject.onEvent(VoiceSessionEvent.WakeAccepted("s1"))
    assertTrue(subject.onEvent(VoiceSessionEvent.WakeAccepted("s2")).isEmpty())
    assertEquals(VoiceSessionState.CONNECTING_ALAYA, subject.state)
}
```

- [ ] **Step 2: Run tests and confirm RED**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.VoiceSessionCoordinatorTest"`

Expected: missing state-machine types.

- [ ] **Step 3: Implement the pure reducer**

```kotlin
enum class VoiceSessionState {
    IDLE, CONNECTING_ALAYA, WAITING_COMMAND, ALAYA_DIALOG_LISTENING,
    ALAYA_DIALOG_RESPONDING, EXECUTING_SHORTCUT, WAITING_FOR_UNLOCK, ENDING
}

sealed interface VoiceSessionEffect {
    data class StartCommandCapture(val sessionId: String) : VoiceSessionEffect
    data class SendToAlaya(val sessionId: String, val text: String) : VoiceSessionEffect
    data class ExecuteShortcut(val sessionId: String, val action: VoiceActionId) : VoiceSessionEffect
    data class Speak(val text: String) : VoiceSessionEffect
    data class ScheduleTimeout(val delayMs: Long) : VoiceSessionEffect
    data object CancelTimeout : VoiceSessionEffect
    data object EndSession : VoiceSessionEffect
}
```

Model events for wake, Gateway ready/failed, recognized command, reply completed/failed, TTS completed, timeout, unlock and action completion. Keep all 30-second timer decisions in this reducer.

In the test file, define `readyCoordinator(sessionId)` by sending `WakeAccepted(sessionId)` followed by `GatewayReady`; this helper must not mutate coordinator state directly.

- [ ] **Step 4: Run full voice state tests and commit**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.VoiceSessionCoordinatorTest"`

Expected: PASS.

```powershell
git add android/app/src/main/java/com/smartview/glassai/services/voice/VoiceSessionCoordinator.kt android/app/src/test/java/com/smartview/glassai/services/voice/VoiceSessionCoordinatorTest.kt
git commit -m "feat(android): add voice session state machine"
```

### Task 4: Alaya continuous conversation adapter

**Files:**
- Modify: `android/app/src/main/java/com/smartview/glassai/alaya/AlayaGatewayClient.kt`
- Create: `android/app/src/main/java/com/smartview/glassai/services/voice/AlayaConversationClient.kt`
- Modify: `android/app/src/test/java/com/smartview/glassai/alaya/AlayaGatewayClientTest.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/services/voice/AlayaConversationClientTest.kt`

**Interfaces:**
- Consumes: existing `AlayaGatewayClient.request` and `chatEvents`.
- Produces: `send(conversationId: String, text: String): Flow<AlayaConversationEvent>` and `sendTrackingPrompt(eventId: String, prompt: String)` whose replies are never exposed to TTS.

- [ ] **Step 1: Add RED protocol tests for `chat.send`**

Use MockWebServer to assert this exact request shape:

```json
{"method":"chat.send","params":{"conversationId":"s1","text":"你好"}}
```

Then emit two `text_delta` events and `done`; assert the adapter produces `Delta("你")`, `Delta("好")`, `Completed("你好")` for `s1` only.

- [ ] **Step 2: Run focused tests and confirm RED**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.AlayaConversationClientTest" --tests "*.AlayaGatewayClientTest"`

Expected: missing adapter/send method assertions fail.

- [ ] **Step 3: Implement the adapter and one-retry boundary**

```kotlin
sealed interface AlayaConversationEvent {
    data class Delta(val text: String) : AlayaConversationEvent
    data class Completed(val fullText: String) : AlayaConversationEvent
    data class Failed(val cause: Throwable) : AlayaConversationEvent
}

interface AlayaConversation {
    fun send(conversationId: String, text: String): Flow<AlayaConversationEvent>
    suspend fun sendTrackingPrompt(eventId: String, prompt: String)
}
```

Register event collection before issuing `chat.send`, accumulate deltas until `Done`, and use a distinct `tracking-$eventId` conversation ID for tracking. Retry a user conversation once only for disconnect/timeout, never for protocol rejection.

- [ ] **Step 4: Verify and commit**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.AlayaConversationClientTest" --tests "*.AlayaGatewayClientTest"`

Expected: PASS.

```powershell
git add android/app/src/main/java/com/smartview/glassai/alaya/AlayaGatewayClient.kt android/app/src/main/java/com/smartview/glassai/services/voice/AlayaConversationClient.kt android/app/src/test/java/com/smartview/glassai
git commit -m "feat(android): add continuous Alaya conversation adapter"
```

### Task 5: Durable Alaya task tracking and replay

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/services/voice/AlayaTaskTracker.kt`
- Create: `android/app/src/main/java/com/smartview/glassai/services/voice/AlayaTrackingQueueStore.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/services/voice/AlayaTaskTrackerTest.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/services/voice/AlayaTrackingQueueStoreTest.kt`

**Interfaces:**
- Consumes: `VoiceActionId`, `AlayaConversation.sendTrackingPrompt`.
- Produces: `track(event)`, `replayPending()`, `AlayaTrackingEvent`, and FIFO persistence with `eventId` deduplication.

- [ ] **Step 1: Write RED queue and tracker tests**

```kotlin
@Test fun `offline events are durable ordered and deduplicated`() = runTest {
    store.enqueue(event("e1")); store.enqueue(event("e2")); store.enqueue(event("e1"))
    assertEquals(listOf("e1", "e2"), store.pending().map { it.eventId })
}

@Test fun `replay removes only acknowledged head events`() = runTest {
    sender.failOn("e2")
    tracker.replayPending()
    assertEquals(listOf("e2", "e3"), store.pending().map { it.eventId })
}

@Test fun `prompt asks for idempotent task center update without raw media`() {
    val prompt = AlayaTaskPrompt.render(event("e1"))
    assertTrue(prompt.contains("event_id=e1"))
    assertTrue(prompt.contains("幂等"))
    assertTrue(prompt.contains("任务中心"))
    assertFalse(prompt.contains("audio"))
    assertFalse(prompt.contains("image"))
}
```

- [ ] **Step 2: Run tests and confirm RED**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.AlayaTaskTrackerTest" --tests "*.AlayaTrackingQueueStoreTest"`

Expected: missing tracker and queue types.

- [ ] **Step 3: Implement bounded FIFO storage**

```kotlin
data class AlayaTrackingEvent(
    val eventId: String,
    val sessionId: String,
    val actionId: VoiceActionId,
    val phase: TrackingPhase,
    val timestampEpochMs: Long,
    val resultSummary: String,
    val attempts: Int = 0,
)
```

Persist a JSON list under DataStore key `alaya_tracking_queue_v1`, cap at 200, update atomically, redact summaries to 200 characters, and mark a permanently failing head after five attempts so later events can proceed. Replay oldest-first with delays 1s, 2s, 4s, 8s, and 16s.

- [ ] **Step 4: Implement the structured Agent prompt**

The prompt must identify itself as a non-user-visible tracking operation, require idempotency by `event_id`, and request create/update in Alaya task center. Never feed its response into the user conversation stream or TTS.

- [ ] **Step 5: Verify and commit**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.AlayaTaskTrackerTest" --tests "*.AlayaTrackingQueueStoreTest"`

Expected: PASS.

```powershell
git add android/app/src/main/java/com/smartview/glassai/services/voice/AlayaTaskTracker.kt android/app/src/main/java/com/smartview/glassai/services/voice/AlayaTrackingQueueStore.kt android/app/src/test/java/com/smartview/glassai/services/voice
git commit -m "feat(android): queue and replay Alaya task tracking"
```

### Task 6: Safe Android action dispatch, unlock handling, and WordLearn placeholder

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/services/voice/VoiceActionDispatcher.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/services/voice/VoiceActionDispatcherTest.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/MainActivity.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/ui/navigation/Navigation.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/ui/navigation/WakeWordNavigationController.kt`
- Modify: `android/app/src/test/java/com/smartview/glassai/ui/navigation/WakeWordNavigationControllerTest.kt`
- Create: `android/app/src/main/java/com/smartview/glassai/ui/screens/WordLearnComingSoonScreen.kt`
- Modify: `android/app/src/main/res/values/strings.xml`
- Modify: `android/app/src/main/res/values-zh-rCN/strings.xml`

**Interfaces:**
- Consumes: `VoiceActionId`.
- Produces: package-scoped `ACTION_EXECUTE_VOICE_ACTION`, `EXTRA_VOICE_ACTION_ID`, `DispatchResult`, and pending action expiration after 60 seconds.

- [ ] **Step 1: Write RED mapping and lock-state tests**

```kotlin
@Test fun `every safe action maps to the intended route`() {
    assertEquals("quick_vision", routeFor(VoiceActionId.QUICK_VISION))
    assertEquals("live_ai", routeFor(VoiceActionId.LIVE_AI))
    assertEquals("lean_eat", routeFor(VoiceActionId.LEAN_EAT))
    assertEquals("word_learn", routeFor(VoiceActionId.WORD_LEARN))
    assertEquals("live_stream", routeFor(VoiceActionId.LIVE_STREAM))
}

@Test fun `locked device defers a single action for sixty seconds`() {
    val dispatcher = VoiceActionDispatcher(fakePlatform(locked = true), clockAt(1_000))
    assertEquals(DispatchResult.PendingUnlock, dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1"))
    assertEquals(VoiceActionId.LIVE_AI, dispatcher.pendingAction()?.action)
}

@Test fun `expired pending action is not navigated after unlock`() {
    val clock = MutableElapsedClock(1_000)
    val platform = fakePlatform(locked = true)
    val dispatcher = VoiceActionDispatcher(platform, clock)
    dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1")
    platform.locked = false
    clock.nowMs = 61_001
    assertEquals(DispatchResult.Expired, dispatcher.resumePendingAfterUnlock())
    assertTrue(platform.navigatedActions.isEmpty())
}
```

Define `VoiceActionPlatform`, `ElapsedClock`, `MutableElapsedClock`, `fakePlatform`, and `clockAt` as internal abstractions/fakes in the production and test files respectively; Android APIs remain behind `VoiceActionPlatform` so these tests run on the JVM.

- [ ] **Step 2: Run tests and confirm RED**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.VoiceActionDispatcherTest" --tests "*.WakeWordNavigationControllerTest"`

Expected: missing dispatcher and dynamic route behavior.

- [ ] **Step 3: Implement dispatcher and navigation receiver**

Send an explicit package-scoped broadcast containing only the enum name. `TurboMetaNavigation` parses with `VoiceActionId.valueOf` inside `runCatching`, maps through exhaustive `routeFor`, and uses `launchSingleTop`. Replace the old “wake always opens QuickVision” receiver behavior.

- [ ] **Step 4: Add WordLearn placeholder route**

Add `Screen.WordLearn`, a Compose screen with localized “单词学习功能即将推出” copy and a back button. Do not add learning data, networking or progress storage.

- [ ] **Step 5: Implement unlock resumption**

Keep one in-memory `PendingVoiceAction(action, createdElapsedMs)` in `MainActivity`; on `onResume`, execute only when `KeyguardManager.isDeviceLocked == false` and age is at most 60,000 ms. Clear it after execution or expiry.

- [ ] **Step 6: Verify and commit**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.VoiceActionDispatcherTest" --tests "*.WakeWordNavigationControllerTest" && ./gradlew.bat assembleDebug`

Expected: PASS and assembled APK.

```powershell
git add android/app/src/main/java/com/smartview/glassai/MainActivity.kt android/app/src/main/java/com/smartview/glassai/services/voice/VoiceActionDispatcher.kt android/app/src/main/java/com/smartview/glassai/ui android/app/src/main/res android/app/src/test/java/com/smartview/glassai
git commit -m "feat(android): dispatch voice actions through safe navigation"
```

### Task 7: Runtime orchestration and WakeWordService integration

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/services/voice/VoiceSessionRuntime.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/services/voice/VoiceSessionRuntimeTest.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/audio/PhoneWakeAndCommandCapture.kt`
- Modify: `android/app/src/test/java/com/smartview/glassai/audio/PhoneWakeAndCommandCaptureTest.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/services/WakeWordService.kt`
- Modify: `android/app/src/test/java/com/smartview/glassai/services/wakeword/WakeWordServiceSourceContractTest.kt`

**Interfaces:**
- Consumes: coordinator, registry/store, conversation, tracker, dispatcher and existing `TtsCoordinator`.
- Produces: a single runtime that owns command capture, TTS pause/resume, timeout jobs and session cleanup.

- [ ] **Step 1: Extend capture tests for repeated command turns**

Add `beginCommandCapture()` and `finishCurrentCommand()` behavior so the same microphone pipeline can return from TTS to another command turn without reinitializing KWS. Assert frames are ignored while `ttsSpeaking == true`, and that a second command produces a second `CommandFinal` only after explicit re-arm.

- [ ] **Step 2: Write RED runtime tests with fakes**

```kotlin
@Test fun `shortcut dispatch does not wait for tracker`() = runTest {
    tracker.blockSends()
    runtime.onCommand("拍照识别")
    assertEquals(listOf(VoiceActionId.QUICK_VISION), dispatcher.actions)
    assertEquals(listOf("requested", "started"), tracker.queuedPhases())
}

@Test fun `unknown command speaks streamed Alaya reply then rearms listening`() = runTest {
    conversation.replyWith("你", "好")
    runtime.onCommand("今天怎么样")
    tts.completeCurrent()
    assertEquals(listOf("你好"), tts.spokenTexts)
    assertEquals(2, capture.commandArmCount)
}

@Test fun `tts pauses microphone until utterance terminal`() = runTest {
    conversation.replyWith("完成")
    runtime.onCommand("帮我总结")
    assertTrue(capture.ttsSpeaking)
    tts.completeCurrent()
    assertFalse(capture.ttsSpeaking)
}

@Test fun `gateway recovery triggers tracking replay`() = runTest {
    runtime.onGatewayState(AlayaConnectionState.READY)
    assertEquals(1, tracker.replayCalls)
}

@Test fun `no speech retries once then ends and releases gate`() = runTest {
    runtime.onNoSpeech(); runtime.onNoSpeech()
    assertEquals(VoiceSessionState.IDLE, runtime.state)
    assertEquals(1, gate.releaseCount)
}
```

Implement `FakeConversation`, `FakeCapture`, `FakeTts`, `FakeTracker`, `FakeDispatcher`, and `FakeGate` as private test doubles in `VoiceSessionRuntimeTest.kt`; construct the runtime with those explicit interfaces rather than Android singletons.

- [ ] **Step 3: Run focused tests and confirm RED**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.VoiceSessionRuntimeTest" --tests "*.PhoneWakeAndCommandCaptureTest"`

Expected: missing runtime and repeated-capture API.

- [ ] **Step 4: Implement effect execution in `VoiceSessionRuntime`**

Use one `SupervisorJob`, one timeout `Job?`, and one mutex protecting session effects. Translate coordinator effects into capture, Gateway, TTS, dispatcher and tracker calls. On every terminal path: cancel timeout, clear `ttsSpeaking`, release `WakeWordGate`, and re-arm KWS.

- [ ] **Step 5: Reduce `WakeWordService` to lifecycle wiring**

Replace `dispatchQuickVision(event.text)` and the quick-vision-only gate release with runtime event forwarding. Construct the existing credential store, ASR client, Gateway client, TTS adapter, shortcut store, tracker and dispatcher once in `onCreate`/startup, and close them in `onDestroy`.

- [ ] **Step 6: Verify voice and existing QuickVision regressions**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.VoiceSessionRuntimeTest" --tests "*.PhoneWakeAndCommandCaptureTest" --tests "*.WakeWordServiceSourceContractTest" --tests "*.QuickVisionAnalysisCoordinatorTest"`

Expected: PASS.

- [ ] **Step 7: Commit**

```powershell
git add android/app/src/main/java/com/smartview/glassai/services android/app/src/main/java/com/smartview/glassai/audio android/app/src/test/java/com/smartview/glassai
git commit -m "feat(android): orchestrate Alaya wake voice sessions"
```

### Task 8: Configure and validate Sherpa wake sensitivity

**Files:**
- Modify: `android/app/src/main/java/com/smartview/glassai/services/wakeword/SherpaWakeWordEngine.kt`
- Create: `android/app/src/main/java/com/smartview/glassai/services/wakeword/SherpaWakeWordConfig.kt`
- Modify: `android/app/src/test/java/com/smartview/glassai/services/wakeword/WakeWordTest.kt`
- Modify: `android/app/src/test/java/com/smartview/glassai/services/wakeword/WakeWordRuntimeObservabilityTest.kt`

**Interfaces:**
- Consumes: existing Sherpa assets and engine.
- Produces: `SherpaWakeWordConfig.DEFAULT` with score 2.0, threshold 0.15 and max active paths 8.

- [ ] **Step 1: Write RED configuration tests**

```kotlin
@Test fun `default sensitivity matches approved device baseline`() {
    assertEquals(2.0f, SherpaWakeWordConfig.DEFAULT.keywordsScore)
    assertEquals(0.15f, SherpaWakeWordConfig.DEFAULT.keywordsThreshold)
    assertEquals(8, SherpaWakeWordConfig.DEFAULT.maxActivePaths)
}
```

- [ ] **Step 2: Run and confirm missing config failure**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.WakeWordTest"`

Expected: compile failure for missing `SherpaWakeWordConfig`.

- [ ] **Step 3: Add immutable configuration and inject it**

```kotlin
data class SherpaWakeWordConfig(
    val keywordsScore: Float,
    val keywordsThreshold: Float,
    val maxActivePaths: Int,
) {
    companion object { val DEFAULT = SherpaWakeWordConfig(2.0f, 0.15f, 8) }
}
```

Make `SherpaWakeWordEngine` consume this object and log non-secret parameter values at initialization.

- [ ] **Step 4: Verify assets, unit tests and commit**

Run: `cd android && ./gradlew.bat verifyWakeWordAssets testDebugUnitTest --tests "*.WakeWordTest" --tests "*.WakeWordRuntimeObservabilityTest"`

Expected: asset verification and tests pass.

```powershell
git add android/app/src/main/java/com/smartview/glassai/services/wakeword android/app/src/test/java/com/smartview/glassai/services/wakeword
git commit -m "fix(android): tune Xiao Le wake sensitivity"
```

### Task 9: End-to-end verification and device acceptance

**Files:**
- Create: `android/app/src/androidTest/java/com/smartview/glassai/services/voice/VoiceActionNavigationInstrumentedTest.kt`
- Create: `android/docs/alaya-voice-command-acceptance.md`
- Modify: `android/CHANGELOG.md`

**Interfaces:**
- Consumes: all prior tasks.
- Produces: executable navigation smoke test and a recorded OPPO Reno8 5G acceptance checklist.

- [ ] **Step 1: Add an instrumented safe-action smoke test**

For each enum action, send the explicit application-scoped broadcast and assert the expected route/screen semantic text becomes visible. Include an assertion that `LIVE_STREAM` never resolves to `rtmp_stream`.

- [ ] **Step 2: Run the complete JVM suite and build checks**

Run: `cd android && ./gradlew.bat clean verifyWakeWordAssets testDebugUnitTest assembleDebug`

Expected: BUILD SUCCESSFUL with all JVM tests passing.

- [ ] **Step 3: Install and run instrumented tests on the connected phone**

Run:

```powershell
cd android
adb devices
./gradlew.bat installDebug installDebugAndroidTest
./gradlew.bat connectedDebugAndroidTest
```

Expected: the OPPO device is listed as `device`; installation succeeds; all instrumented tests pass.

- [ ] **Step 4: Execute the manual acceptance matrix**

Record pass/fail and timestamp for: foreground and background unlocked routing; locked-device deferred action; five shortcuts; normal two-turn Alaya conversation; “退出/结束”; 30-second timeout; TTS non-self-trigger; Alaya-offline local execution; reconnect FIFO replay; QuickVision provider fallback; and 20 near-field “小乐” trials plus a 10-minute ambient false-trigger observation.

- [ ] **Step 5: Update release notes and commit verification artifacts**

Add concise behavior and known limitation notes: tracking uses `chat.send` Agent instructions and therefore cannot guarantee task-center persistence until Alaya exposes a formal task API.

```powershell
git add android/app/src/androidTest/java/com/smartview/glassai/services/voice/VoiceActionNavigationInstrumentedTest.kt android/docs/alaya-voice-command-acceptance.md android/CHANGELOG.md
git commit -m "test(android): verify Alaya voice command flow"
```

- [ ] **Step 6: Final repository verification**

Run: `git status --short && git log --oneline -9`

Expected: no uncommitted files from this feature and nine focused commits ending with the verification commit.
