# Alaya Two-Tier Vision Integration Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add QR-paired Alaya Gateway support to TurboMeta Android with fast direct vision, full Alaya Agent vision, conversation continuity, spoken results, and automatic fallback to the existing visual provider.

**Architecture:** Keep Meta DAT capture and Android TTS in `QuickVisionService`. Add an isolated Alaya protocol package, an encrypted connection store, and a pure routing/orchestration layer. The service supplies a captured bitmap and utterance to the orchestrator; the orchestrator selects fast or Agent mode and owns fallback behavior.

**Tech Stack:** Kotlin 2.0, Android SDK 31+, OkHttp 4.12 WebSocket/HTTP, Gson, Kotlin coroutines, AndroidX Security Crypto, JUnit 4, OkHttp MockWebServer.

**Spec:** `docs/superpowers/specs/2026-08-29-alaya-two-tier-vision-design.md`

## Global Constraints

- Preserve all existing uncommitted Android work; stage only files belonging to the current task.
- Do not modify Ray-Ban firmware or Meta DAT pairing/capture behavior.
- Use the existing local “小乐” wake-word flow and Android TTS output.
- Use the confirmed Ray-Ban Bluetooth HFP/SCO input for both local wake detection and the post-wake command; this feature must never open the phone microphone.
- If the glasses input route is unavailable, report the error and keep wake detection disabled without falling back to the phone microphone.
- Never log pairing codes, complete pairing URLs, or raw device tokens.
- Remote Gateway URLs require HTTPS/WSS; cleartext is accepted only for loopback and RFC1918 private IPv4 addresses.
- Level 1 timeout is 15 seconds; Level 2 first-event timeout is 20 seconds and overall timeout is 60 seconds.
- Never replay `chat.send` automatically after reconnect.
- Every production behavior is implemented through RED → GREEN → REFACTOR, with the failing output observed before production code is added.

---

## File Structure

- `android/app/src/main/java/com/smartview/glassai/alaya/AlayaModels.kt`: protocol models, connection state, routing mode, and analysis result types.
- `android/app/src/main/java/com/smartview/glassai/alaya/AlayaPairing.kt`: pairing URL validation and HTTP bind exchange.
- `android/app/src/main/java/com/smartview/glassai/alaya/AlayaCredentialStore.kt`: Keystore-backed paired-device persistence.
- `android/app/src/main/java/com/smartview/glassai/alaya/AlayaGatewayClient.kt`: WebSocket v3 handshake, request correlation, streaming chat, and reconnect state.
- `android/app/src/main/java/com/smartview/glassai/alaya/AlayaGlassesAsrClient.kt`: binary PCM streaming to Alaya glasses ASR.
- `android/app/src/main/java/com/smartview/glassai/audio/GlassesWakeAndCommandCapture.kt`: continuous glasses-HFP PCM ownership, local wake detection, and bounded post-wake command capture.
- `android/app/src/main/java/com/smartview/glassai/alaya/VisionTierRouter.kt`: deterministic local routing rules.
- `android/app/src/main/java/com/smartview/glassai/alaya/AlayaVisionOrchestrator.kt`: Level 1, Level 2, and provider fallback orchestration.
- `android/app/src/main/java/com/smartview/glassai/viewmodels/AlayaSettingsViewModel.kt`: settings presentation and pairing/test-connection commands.
- `android/app/src/main/java/com/smartview/glassai/ui/screens/AlayaPairingScreen.kt`: scanner/manual QR payload UI and connection controls.
- Existing `QuickVisionService.kt`: calls the orchestrator after Meta DAT capture and speaks its final result.
- Existing `SettingsScreen.kt` and navigation resources: expose Alaya controls and work mode.

---

### Task 0: Target-Device Glasses Microphone Feasibility Gate

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/diagnostics/GlassesMicProbe.kt`
- Create: `android/app/src/main/java/com/smartview/glassai/diagnostics/GlassesMicProbeActivity.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/diagnostics/GlassesMicProbeStateTest.kt`
- Create: `android/docs/alaya-glasses-mic-feasibility.md`
- Modify: `android/app/src/main/AndroidManifest.xml`: register the debug probe activity.

**Interfaces:**
- Produces: a debug-only probe that confirms the Android communication device type, captures PCM from HFP/SCO, feeds the existing sherpa wake engine, and starts repeated Meta DAT camera captures.
- Produces: `ProbeReport(routeType, wakeAttempts, wakeSuccesses, cameraAttempts, cameraSuccesses, criticalStreamFailures, unexpectedInputChanges, phoneBatteryDelta, glassesBatteryDelta)`.

- [ ] **Step 1: Write failing state tests**

Test that the probe fails when the selected input is not `TYPE_BLUETOOTH_SCO`, aborts on any unexpected input-device change, records camera critical failures, and passes only after 10 minutes, at least 10 wake attempts, and at least 10 successful concurrent camera operations.

- [ ] **Step 2: Run RED**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.GlassesMicProbeStateTest"`

Expected: probe state types do not exist.

- [ ] **Step 3: Implement the debug probe**

Use `AudioManager.communicationDevice`/audio-device callbacks to record the actual selected input, `AudioRecord(VOICE_COMMUNICATION, 16000, mono, PCM16)` for samples, the existing sherpa detector for “小乐”, and the existing Meta DAT stream/capture API for camera operations. The UI displays route type and counters but never changes to `MIC` when Bluetooth disappears.

- [ ] **Step 4: Run GREEN and build the debug APK**

Run: `cd android && ./gradlew.bat testDebugUnitTest assembleDebug`

Expected: PASS.

- [ ] **Step 5: Execute the gate on OPPO Reno8 + Ray-Ban Meta Gen 2**

With the screen off for 10 minutes, attempt “小乐” at least 10 times and perform at least 10 camera captures while the glasses microphone is active. Record exact route type, wake successes, camera successes, stream errors, unexpected route changes, and before/after phone and glasses battery percentages in `android/docs/alaya-glasses-mic-feasibility.md`.

Pass criteria: route remains Bluetooth SCO, no phone-mic fallback, at least 9/10 wake successes, at least 10/10 camera operations, zero critical stream failures, and no persistent camera collapse below 10 fps during capture windows.

- [ ] **Step 6: Gate decision**

If any pass criterion fails, stop before Task 1 and report the measured hardware/firmware limitation. Do not continue by substituting the phone microphone. If all criteria pass, commit the probe and report:

```powershell
git add -- android/app/src/main/java/com/smartview/glassai/diagnostics/GlassesMicProbe.kt android/app/src/main/java/com/smartview/glassai/diagnostics/GlassesMicProbeActivity.kt android/app/src/test/java/com/smartview/glassai/diagnostics/GlassesMicProbeStateTest.kt android/docs/alaya-glasses-mic-feasibility.md
git add -p -- android/app/src/main/AndroidManifest.xml
git commit -m "test(android): validate persistent glasses microphone"
```

---

### Task 1: Protocol Models and Deterministic Vision Routing

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/alaya/AlayaModels.kt`
- Create: `android/app/src/main/java/com/smartview/glassai/alaya/VisionTierRouter.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/alaya/VisionTierRouterTest.kt`

**Interfaces:**
- Produces: `enum class AlayaVisionMode { AUTO, FAST, ALAYA_AGENT }`
- Produces: `enum class VisionTier { LEVEL_1, LEVEL_2, FALLBACK }`
- Produces: `data class RoutingContext(val mode: AlayaVisionMode, val paired: Boolean, val gatewayReady: Boolean)`
- Produces: `fun VisionTierRouter.route(utterance: String, context: RoutingContext): VisionTier`
- Produces shared protocol frame/result data classes used by later tasks.

- [ ] **Step 1: Write the failing router tests**

```kotlin
class VisionTierRouterTest {
    private val router = VisionTierRouter()

    @Test fun `offline Alaya always uses provider fallback`() {
        val context = RoutingContext(AlayaVisionMode.ALAYA_AGENT, paired = true, gatewayReady = false)
        assertEquals(VisionTier.FALLBACK, router.route("记住这是我的药盒", context))
    }

    @Test fun `fast preference always selects level one`() {
        val context = RoutingContext(AlayaVisionMode.FAST, paired = true, gatewayReady = true)
        assertEquals(VisionTier.LEVEL_1, router.route("记住这是我的药盒", context))
    }

    @Test fun `agent preference always selects level two`() {
        val context = RoutingContext(AlayaVisionMode.ALAYA_AGENT, paired = true, gatewayReady = true)
        assertEquals(VisionTier.LEVEL_2, router.route("看看这是什么", context))
    }

    @Test fun `auto sends memory and action requests to level two`() {
        val context = RoutingContext(AlayaVisionMode.AUTO, paired = true, gatewayReady = true)
        listOf("记住这是我的药盒", "比较这两个商品", "结合刚才的内容继续分析", "提醒我晚上吃药")
            .forEach { assertEquals(it, VisionTier.LEVEL_2, router.route(it, context)) }
    }

    @Test fun `auto keeps one shot descriptions in level one`() {
        val context = RoutingContext(AlayaVisionMode.AUTO, paired = true, gatewayReady = true)
        listOf("看看这是什么", "读一下上面的字", "前面是什么颜色")
            .forEach { assertEquals(it, VisionTier.LEVEL_1, router.route(it, context)) }
    }

    @Test fun `ambiguous empty utterance defaults to level one`() {
        val context = RoutingContext(AlayaVisionMode.AUTO, paired = true, gatewayReady = true)
        assertEquals(VisionTier.LEVEL_1, router.route("", context))
    }
}
```

- [ ] **Step 2: Run RED**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.VisionTierRouterTest"`

Expected: compilation fails because `VisionTierRouter`, `RoutingContext`, and enums do not exist.

- [ ] **Step 3: Add minimal models and router**

Implement literal keyword groups without network calls:

```kotlin
class VisionTierRouter {
    private val agentSignals = listOf(
        "记住", "记一下", "查找", "搜索", "比较", "规划", "计划",
        "提醒", "执行", "发送", "创建", "继续分析", "结合刚才", "根据刚才"
    )

    fun route(utterance: String, context: RoutingContext): VisionTier {
        if (!context.paired || !context.gatewayReady) return VisionTier.FALLBACK
        return when (context.mode) {
            AlayaVisionMode.FAST -> VisionTier.LEVEL_1
            AlayaVisionMode.ALAYA_AGENT -> VisionTier.LEVEL_2
            AlayaVisionMode.AUTO -> if (agentSignals.any(utterance::contains)) {
                VisionTier.LEVEL_2
            } else VisionTier.LEVEL_1
        }
    }
}
```

Add Gson-compatible request/response/event frames with exact JSON names from the approved spec. Add `AlayaAnalysisResult(text, tier, conversationId, usedFallback, fallbackReason)`.

- [ ] **Step 4: Run GREEN and regression tests**

Run: `cd android && ./gradlew.bat testDebugUnitTest`

Expected: all unit tests pass.

- [ ] **Step 5: Commit only Task 1 files**

```powershell
git add -- android/app/src/main/java/com/smartview/glassai/alaya/AlayaModels.kt android/app/src/main/java/com/smartview/glassai/alaya/VisionTierRouter.kt android/app/src/test/java/com/smartview/glassai/alaya/VisionTierRouterTest.kt
git commit -m "feat(android): add Alaya vision tier routing"
```

---

### Task 2: Pairing URL Validation and Bind Exchange

**Files:**
- Modify: `android/gradle/libs.versions.toml`
- Modify: `android/app/build.gradle.kts`
- Create: `android/app/src/main/java/com/smartview/glassai/alaya/AlayaPairing.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/alaya/AlayaPairingTest.kt`

**Interfaces:**
- Produces: `data class PairingTarget(val gatewayHttpBase: HttpUrl, val code: String)`
- Produces: `fun AlayaPairingParser.parse(raw: String): PairingTarget`
- Produces: `suspend fun AlayaPairingClient.bind(target: PairingTarget, deviceName: String): Result<AlayaCredentials>`

- [ ] **Step 1: Add only the test dependency needed for a real HTTP boundary test**

Add `mockwebserver = "4.12.0"`, catalog entry `okhttp-mockwebserver`, and `testImplementation(libs.okhttp.mockwebserver)`. This is test infrastructure, not production behavior.

- [ ] **Step 2: Write failing parser and bind tests**

Use literal expectations:

```kotlin
@Test fun `parses https pairing url`() {
    val target = AlayaPairingParser.parse("https://gw.example.com/pair?code=abc123")
    assertEquals("https://gw.example.com/", target.gatewayHttpBase.toString())
    assertEquals("abc123", target.code)
}

@Test fun `accepts cleartext private lan only`() {
    assertEquals("http://192.168.1.20:3377/", AlayaPairingParser.parse(
        "http://192.168.1.20:3377/pair?code=abc"
    ).gatewayHttpBase.toString())
    assertFailsWith<IllegalArgumentException> {
        AlayaPairingParser.parse("http://8.8.8.8/pair?code=abc")
    }
}

@Test fun `bind posts exact contract and returns credentials`() = runBlocking {
    server.enqueue(MockResponse().setBody(
        """{"device_token":"secret","instance_id":"home-pc","device_name":"TurboMeta Android","created_at":1788000000000}"""
    ))
    val result = client.bind(PairingTarget(server.url("/"), "code-1"), "TurboMeta Android").getOrThrow()
    val request = server.takeRequest()
    assertEquals("/pair/bind", request.path)
    assertEquals("POST", request.method)
    assertEquals("home-pc", result.instanceId)
    assertEquals("secret", result.deviceToken)
    assertEquals("""{"code":"code-1","device_name":"TurboMeta Android"}""", request.body.readUtf8())
}
```

Also test missing code, non-HTTP schemes, malformed JSON, 404 expired code, and 401/403 rejection.

- [ ] **Step 3: Run RED**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.AlayaPairingTest"`

Expected: fails because the parser and client are absent.

- [ ] **Step 4: Implement parser and bind client**

Use OkHttp `HttpUrl` rather than string concatenation. Private cleartext hosts are exactly `localhost`, `127.0.0.0/8`, `10.0.0.0/8`, `172.16.0.0/12`, and `192.168.0.0/16`. Build the JSON body with Gson; map non-2xx responses to typed `PairingError` values without including response secrets.

- [ ] **Step 5: Run GREEN**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.AlayaPairingTest"`

Expected: all pairing tests pass.

- [ ] **Step 6: Commit Task 2 files**

```powershell
git add -- android/gradle/libs.versions.toml android/app/build.gradle.kts android/app/src/main/java/com/smartview/glassai/alaya/AlayaPairing.kt android/app/src/test/java/com/smartview/glassai/alaya/AlayaPairingTest.kt
git commit -m "feat(android): add secure Alaya device pairing"
```

---

### Task 3: Encrypted Credential and Mode Storage

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/alaya/AlayaCredentialStore.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/alaya/AlayaConnectionPreferencesTest.kt`
- Create: `android/app/src/androidTest/java/com/smartview/glassai/alaya/AlayaCredentialStoreInstrumentedTest.kt`
- Create: `android/app/src/androidTest/java/com/smartview/glassai/alaya/EncryptedPreferencesTestFixture.kt`
- Modify: `android/gradle/libs.versions.toml`
- Modify: `android/app/build.gradle.kts`

**Interfaces:**
- Produces: `interface AlayaConnectionStore { fun credentials(): AlayaCredentials?; fun save(credentials: AlayaCredentials); fun clear(); fun mode(): AlayaVisionMode; fun setMode(mode: AlayaVisionMode); fun fallbackEnabled(): Boolean; fun setFallbackEnabled(enabled: Boolean) }`
- Produces: `class EncryptedAlayaConnectionStore(context: Context)`.

- [ ] **Step 1: Write failing JVM behavior tests against an in-memory store**

```kotlin
@Test fun `mode defaults to automatic and fallback enabled`() {
    val store = InMemoryAlayaConnectionStore()
    assertEquals(AlayaVisionMode.AUTO, store.mode())
    assertTrue(store.fallbackEnabled())
}

@Test fun `clearing credentials preserves user mode`() {
    val store = InMemoryAlayaConnectionStore()
    store.setMode(AlayaVisionMode.ALAYA_AGENT)
    store.save(credentials)
    store.clear()
    assertNull(store.credentials())
    assertEquals(AlayaVisionMode.ALAYA_AGENT, store.mode())
}
```

- [ ] **Step 2: Run JVM RED, then add the interface and in-memory implementation**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.AlayaConnectionPreferencesTest"`

Expected RED: missing store types. Implement the minimal types, rerun, and expect PASS.

- [ ] **Step 3: Add AndroidX test dependencies and write the encrypted-store instrumentation test**

Add `androidx.test:runner`, `androidx.test.ext:junit`, and `androidx.test:core` through the catalog. Test save/load/clear using `ApplicationProvider.getApplicationContext()` and a unique test preference filename injected into the store constructor.

```kotlin
@Test fun encryptedStoreRoundTripsAndClearsCredentials() {
    EncryptedPreferencesTestFixture.clear(context, "alaya_credentials_test")
    val store = EncryptedAlayaConnectionStore(context, "alaya_credentials_test")
    store.save(credentials)
    assertEquals("home-pc", store.credentials()?.instanceId)
    assertEquals("secret-token", store.credentials()?.deviceToken)
    store.clear()
    assertNull(store.credentials())
}
```

`EncryptedPreferencesTestFixture.clear` deletes only the unique test preference file and belongs in androidTest, not the production class.

- [ ] **Step 4: Run instrumentation RED**

Run with the connected phone: `cd android && ./gradlew.bat connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.smartview.glassai.alaya.AlayaCredentialStoreInstrumentedTest`

Expected: compilation fails because `EncryptedAlayaConnectionStore` is absent.

- [ ] **Step 5: Implement encrypted persistence**

Reuse the app's existing AndroidX Security pattern (`MasterKey AES256_GCM`, preference keys AES256_SIV, values AES256_GCM). Do not add getters that expose the token to UI display models.

- [ ] **Step 6: Run GREEN on JVM and device**

Run both Task 3 commands. Expected: PASS.

- [ ] **Step 7: Commit Task 3 files**

```powershell
git add -- android/gradle/libs.versions.toml android/app/build.gradle.kts android/app/src/main/java/com/smartview/glassai/alaya/AlayaCredentialStore.kt android/app/src/test/java/com/smartview/glassai/alaya/AlayaConnectionPreferencesTest.kt android/app/src/androidTest/java/com/smartview/glassai/alaya/AlayaCredentialStoreInstrumentedTest.kt android/app/src/androidTest/java/com/smartview/glassai/alaya/EncryptedPreferencesTestFixture.kt
git commit -m "feat(android): persist Alaya pairing securely"
```

---

### Task 4: Gateway WebSocket v3 Client

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/alaya/AlayaGatewayClient.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/alaya/AlayaGatewayClientTest.kt`

**Interfaces:**
- Produces: `suspend fun connect(credentials: AlayaCredentials, localDeviceId: String): GatewayHello`
- Produces: `suspend fun request(method: String, params: Any, timeoutMs: Long): JsonElement`
- Produces: `fun chatEvents(conversationId: String?): Flow<AlayaChatEvent>`
- Produces: `suspend fun close()` and `val state: StateFlow<AlayaConnectionState>`.

- [ ] **Step 1: Write a failing real-WebSocket test with MockWebServer**

The scripted server must send a complete challenge, read the client's connect frame, and return hello:

```kotlin
server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
    override fun onOpen(ws: WebSocket, response: Response) {
        ws.send("""{"type":"event","event":"connect.challenge","payload":{"nonce":"n1","protocolMin":3,"protocolMax":3},"seq":1}""")
    }
    override fun onMessage(ws: WebSocket, text: String) {
        val frame = JsonParser.parseString(text).asJsonObject
        if (frame["method"].asString == "connect") {
            assertEquals("device-token", frame["params"].asJsonObject["auth"].asJsonObject["token"].asString)
            ws.send("""{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{"status":"hello-ok","protocolVersion":3,"serverVersion":"test","methods":["glasses.vision","chat.send"],"events":["chat"]}}""")
        }
    }
}))
```

Assert that connection becomes `READY` only after hello and that missing `chat.send` produces `MissingCapability`.

- [ ] **Step 2: Write failing correlation and streaming tests**

Send two concurrent requests, respond in reverse order, and assert each coroutine receives its own literal payload. For chat, send two `text_delta` events followed by `done` and assert the accumulated result is exactly `前面有一张桌子`.

- [ ] **Step 3: Write failing terminal-behavior tests**

Test request timeout, socket close rejecting pending requests, revoked-token HTTP upgrade failure, malformed frames being ignored without killing a healthy socket, and no automatic replay of a submitted `chat.send`.

- [ ] **Step 4: Run RED**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.AlayaGatewayClientTest"`

Expected: missing Gateway client types.

- [ ] **Step 5: Implement the minimal Gateway client**

Use one OkHttp WebSocket, an `AtomicLong` for IDs, and a concurrent pending-request map. Convert the paired HTTP URL to `/remote/ws/v3?device_token=...`; do not put the resulting URL in logs. On challenge send:

```json
{
  "type": "req",
  "id": 1,
  "method": "connect",
  "params": {
    "auth": { "token": "device-token" },
    "protocolMin": 3,
    "protocolMax": 3,
    "role": "operator",
    "localDeviceId": "persistent-uuid",
    "clientName": "TurboMeta Android"
  }
}
```

Reconnect only the transport. Do not retain or resubmit completed/failed application requests.

- [ ] **Step 6: Run GREEN and full unit suite**

Run: `cd android && ./gradlew.bat testDebugUnitTest`

Expected: PASS with no leaked-executor warnings.

- [ ] **Step 7: Commit Task 4 files**

```powershell
git add -- android/app/src/main/java/com/smartview/glassai/alaya/AlayaGatewayClient.kt android/app/src/test/java/com/smartview/glassai/alaya/AlayaGatewayClientTest.kt
git commit -m "feat(android): connect to Alaya Gateway v3"
```

---

### Task 5: Two-Level Vision Orchestration and Fallback

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/alaya/AlayaVisionOrchestrator.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/alaya/AlayaVisionOrchestratorTest.kt`
- Create: `android/app/src/main/java/com/smartview/glassai/alaya/TurboMetaFallbackVisionAdapter.kt`

**Interfaces:**
- Consumes: `VisionTierRouter`, `AlayaGatewayClient`, `AlayaConnectionStore`, and the existing provider vision service.
- Produces: `suspend fun analyze(image: Bitmap, utterance: String, language: String, conversationId: String?): AlayaAnalysisResult`.
- Produces: injected boundaries `AlayaVisionPort`, `FallbackVisionPort`, and `ImageEncoder` so orchestration tests execute real routing logic without Android bitmap or network dependencies.

- [ ] **Step 1: Write failing Level 1 behavior test**

Use specific fakes that return complete protocol payloads. Assert the real orchestrator returns `LEVEL_1`, the direct description, and `usedFallback=false` for “看看这是什么”. The fake Gateway records the actual method and params; assert `glasses.vision`, raw Base64 without a data URI prefix, `format=jpeg`, and the original question.

- [ ] **Step 2: Write failing Level 2 behavior test**

For “记住这是我的药盒”, return `桌上有一个白色药盒` from vision, then stream Agent text `好的，` + `我记住了` + done. Assert:

```kotlin
assertEquals("好的，我记住了", result.text)
assertEquals(VisionTier.LEVEL_2, result.tier)
assertEquals("conv-7", result.conversationId)
assertTrue(sentAgentText.contains("用户问题：记住这是我的药盒"))
assertTrue(sentAgentText.contains("视觉上下文：桌上有一个白色药盒"))
assertFalse(sentAgentText.contains("data:image"))
```

- [ ] **Step 3: Write failing degradation tests**

Cover these independent mutations:

- Gateway unavailable calls fallback exactly once and returns `usedFallback=true`.
- Level 1 timeout calls fallback when enabled.
- Level 2 Agent failure returns the completed Level 1 description and does not call the provider fallback.
- Fallback disabled returns a typed user-facing failure.
- A subsequent Level 2 call forwards the previous `conversationId`.

- [ ] **Step 4: Run RED**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.AlayaVisionOrchestratorTest"`

Expected: missing orchestrator and ports.

- [ ] **Step 5: Implement minimal orchestration**

Apply `withTimeout(15_000)` around `glasses.vision`, `withTimeout(20_000)` for the first chat event, and `withTimeout(60_000)` around the complete Level 2 operation. Compose the Agent text exactly as specified in the design. Resize the longest edge to at most 1080 and encode JPEG at quality 80 in the Android `ImageEncoder` implementation.

- [ ] **Step 6: Run GREEN and regression suite**

Run: `cd android && ./gradlew.bat testDebugUnitTest`

Expected: PASS.

- [ ] **Step 7: Commit Task 5 files without sweeping unrelated VisionAPIService edits**

```powershell
git add -- android/app/src/main/java/com/smartview/glassai/alaya/AlayaVisionOrchestrator.kt android/app/src/main/java/com/smartview/glassai/alaya/TurboMetaFallbackVisionAdapter.kt android/app/src/test/java/com/smartview/glassai/alaya/AlayaVisionOrchestratorTest.kt
git commit -m "feat(android): orchestrate two-level Alaya vision"
```

---

### Task 6: Continuous Glasses-Microphone Wake and Alaya Streaming ASR

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/alaya/AlayaGlassesAsrClient.kt`
- Create: `android/app/src/main/java/com/smartview/glassai/audio/GlassesWakeAndCommandCapture.kt`
- Create: `android/app/src/main/java/com/smartview/glassai/audio/AudioInputRoute.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/managers/BluetoothAudioManager.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/alaya/AlayaGlassesAsrClientTest.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/audio/GlassesWakeAndCommandCaptureTest.kt`

**Interfaces:**
- Produces: `suspend fun AlayaGlassesAsrClient.transcribe(pcm: Flow<ByteArray>, sessionId: String, language: String = "zh"): AsrResult`.
- Produces: `interface AudioInputRoute { suspend fun acquireGlassesInput(timeoutMs: Long): Result<Unit>; fun releaseGlassesInput() }`.
- Produces: `suspend fun GlassesWakeAndCommandCapture.startListening()` and a flow of `WakeDetected`, `CommandFinal`, `NoSpeech`, and `GlassesUnavailable` events.
- Consumes: the existing `BluetoothAudioManager`, with a confirmed SCO-connected state rather than optimistic `startBluetoothSco()` completion.

- [ ] **Step 1: Write failing ASR protocol tests using a real MockWebServer WebSocket**

The server records frame order and sends partial/final events. Assert the first client frame is exactly:

```json
{"language":"zh","sample_rate":16000,"session_id":"op-1"}
```

Assert subsequent frames are binary PCM, `{"action":"stop"}` follows end of input, and only the final event text is returned. Also test server error, no final result, and an 8-second deadline.

- [ ] **Step 2: Run ASR RED**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.AlayaGlassesAsrClientTest"`

Expected: compilation fails because the ASR client is absent.

- [ ] **Step 3: Implement the minimal ASR client**

Convert the paired Gateway base URL to `/remote/ws/glasses-asr?device_token=<token>` without logging the URL. Open a dedicated OkHttp WebSocket, send configuration, forward PCM16 mono chunks as binary messages, send stop, and complete only from the server's final event.

- [ ] **Step 4: Write failing continuous glasses-audio ownership tests**

Use fake route and recorder boundaries, exercising the real capture coordinator:

```kotlin
@Test fun `wake detector receives pcm only after glasses route confirmation`() = runTest {
    capture.startListening()
    assertEquals(listOf("glasses.acquire", "record.start", "sherpa.accept"), events.take(3))
}

@Test fun `unavailable glasses input never opens any phone or glasses recorder`() = runTest {
    route.result = Result.failure(GlassesInputUnavailable)
    capture.startListening()
    assertFalse(events.contains("record.start"))
    assertFalse(events.any { it.startsWith("phone.") })
}
```

Also test 5-second route timeout, wake detection switching the same PCM stream to command buffering without reopening `AudioRecord`, silence returning `NoSpeech`, TTS pausing samples before sherpa sees them, route loss producing `GlassesUnavailable`, and post-TTS reacquisition before listening resumes.

- [ ] **Step 5: Run capture RED**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.GlassesWakeAndCommandCaptureTest"`

Expected: missing capture types.

- [ ] **Step 6: Implement confirmed HFP/SCO capture**

Refine `BluetoothAudioManager` so acquisition suspends until the Bluetooth communication device is confirmed. On supported Android versions, select the connected Bluetooth communication device; retain SCO compatibility behavior for the project's API floor. After confirmation, open one foreground-service-owned `AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000, CHANNEL_IN_MONO, ENCODING_PCM_16BIT, ...)`. Feed every listening-state frame to sherpa; after wake, feed subsequent frames to Alaya ASR without changing devices or opening a second recorder.

Use amplitude-based speech start/trailing-silence detection only to decide when to send stop: 1.2 seconds trailing silence after speech, 8 seconds overall. Alaya final text remains authoritative.

- [ ] **Step 7: Run GREEN and regression suite**

Run: `cd android && ./gradlew.bat testDebugUnitTest`

Expected: PASS.

- [ ] **Step 8: Commit Task 6 files, patch-staging the existing Bluetooth manager**

```powershell
git add -- android/app/src/main/java/com/smartview/glassai/alaya/AlayaGlassesAsrClient.kt android/app/src/main/java/com/smartview/glassai/audio/GlassesWakeAndCommandCapture.kt android/app/src/main/java/com/smartview/glassai/audio/AudioInputRoute.kt android/app/src/test/java/com/smartview/glassai/alaya/AlayaGlassesAsrClientTest.kt android/app/src/test/java/com/smartview/glassai/audio/GlassesWakeAndCommandCaptureTest.kt
git add -p -- android/app/src/main/java/com/smartview/glassai/managers/BluetoothAudioManager.kt
git commit -m "feat(android): capture Alaya commands from glasses mic"
```

---

### Task 7: QuickVision Service Integration and Spoken Results

**Files:**
- Modify: `android/app/src/main/java/com/smartview/glassai/services/QuickVisionService.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/services/PorcupineWakeWordService.kt`
- Create: `android/app/src/main/java/com/smartview/glassai/services/QuickVisionAnalysisCoordinator.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/services/QuickVisionAnalysisCoordinatorTest.kt`
- Modify: `android/app/src/main/res/values/strings.xml`
- Modify: `android/app/src/main/res/values-zh-rCN/strings.xml`

**Interfaces:**
- Consumes: `AlayaVisionOrchestrator.analyze`.
- Produces: a coordinator result containing spoken text, stored model label (`Alaya Vision`, `Alaya Agent`, or existing provider model), conversation ID, and fallback announcement.

- [ ] **Step 1: Write failing coordinator tests**

Test that a normal Alaya result speaks only the final answer; a fallback result speaks `Alaya暂不可用，已使用快速识图。` followed by the provider result; and Level 2 retains `conversationId` for the next invocation. Assert observable returned speech text and state, not calls to a mock TTS object.

- [ ] **Step 2: Run RED**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.QuickVisionAnalysisCoordinatorTest"`

Expected: coordinator does not exist.

- [ ] **Step 3: Implement coordinator and wire the captured bitmap path**

Replace only the analysis call inside `QuickVisionService`:

```kotlin
val analysis = analysisCoordinator.analyze(
    image = image,
    utterance = intentUtterance.orEmpty(),
    language = apiKeyManager.getOutputLanguage()
)
```

Consume `GlassesWakeAndCommandCapture` events from the foreground wake service. `CommandFinal` supplies `utterance`; `NoSpeech` uses the literal default “看看这是什么”. `GlassesUnavailable` reports “眼镜麦克风不可用” and ends without capturing from the phone. Save the final text and model label through existing `QuickVisionStorage`, broadcast the result, and call `speakAndWait` before marking the service finished.

- [ ] **Step 4: Preserve wake lockout through TTS completion**

Ensure the wake foreground service owns the glasses recorder, pauses PCM delivery before TTS, and resumes only after `speakAndWait` plus confirmed HFP/SCO reacquisition. Rename the legacy Porcupine service/class in a focused refactor if it still owns the wake lifecycle; no Picovoice dependency may be reintroduced.

- [ ] **Step 5: Run GREEN and build**

Run:

```powershell
cd android
./gradlew.bat testDebugUnitTest
./gradlew.bat assembleDebug
```

Expected: tests and debug APK build pass.

- [ ] **Step 6: Commit only integration hunks**

Review the pre-existing dirty diffs first and use patch staging when files overlap:

```powershell
git diff -- android/app/src/main/java/com/smartview/glassai/services/QuickVisionService.kt android/app/src/main/java/com/smartview/glassai/services/PorcupineWakeWordService.kt
git add -p -- android/app/src/main/java/com/smartview/glassai/services/QuickVisionService.kt android/app/src/main/java/com/smartview/glassai/services/PorcupineWakeWordService.kt
git add -- android/app/src/main/java/com/smartview/glassai/services/QuickVisionAnalysisCoordinator.kt android/app/src/test/java/com/smartview/glassai/services/QuickVisionAnalysisCoordinatorTest.kt android/app/src/main/res/values/strings.xml android/app/src/main/res/values-zh-rCN/strings.xml
git commit -m "feat(android): speak Alaya quick vision results"
```

---

### Task 8: Pairing and Alaya Settings UI

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/viewmodels/AlayaSettingsViewModel.kt`
- Create: `android/app/src/main/java/com/smartview/glassai/ui/screens/AlayaPairingScreen.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/viewmodels/AlayaSettingsViewModelTest.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/ui/screens/SettingsScreen.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/ui/navigation/Navigation.kt`
- Modify: `android/app/src/main/res/values/strings.xml`
- Modify: `android/app/src/main/res/values-zh-rCN/strings.xml`
- Modify: `android/app/src/main/AndroidManifest.xml`: declare camera permission for local ZXing scanning.
- Modify: `android/gradle/libs.versions.toml`: add ZXing embedded and kotlinx-coroutines-test.
- Modify: `android/app/build.gradle.kts`: add scanner implementation and coroutine test dependency.

**Interfaces:**
- Produces `AlayaSettingsState` with paired instance, redacted status, mode, fallback flag, connection-test phase, and user message.
- Produces commands `pair(rawQrPayload)`, `testConnection()`, `setMode(mode)`, `setFallbackEnabled(enabled)`, `removeLocalBinding()`.

- [ ] **Step 1: Add `org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1` to the version catalog/test dependencies, then write failing ViewModel/state-reducer tests**

Keep network and encrypted storage behind the Task 2–4 interfaces. Test the real state transitions:

```kotlin
@Test fun `successful pairing shows instance without exposing token`() = runTest {
    viewModel.pair("https://gw.example.com/pair?code=abc")
    val state = viewModel.state.value
    assertEquals("home-pc", state.instanceName)
    assertTrue(state.paired)
    assertFalse(state.toString().contains("secret-token"))
}

@Test fun `connection test distinguishes missing capabilities`() = runTest {
    gateway.hello = hello(methods = listOf("chat.send"))
    viewModel.testConnection()
    assertEquals(ConnectionTestResult.MISSING_VISION, viewModel.state.value.testResult)
}
```

Also test invalid QR, expired code, revoked token, selecting each mode, fallback toggle, and removing local binding.

- [ ] **Step 2: Run RED, implement the ViewModel, then run GREEN**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.AlayaSettingsViewModelTest"`

Expected RED: missing ViewModel. After minimal implementation, expected PASS.

- [ ] **Step 3: Add the offline-capable QR scanner dependency and UI navigation**

Add `com.journeyapps:zxing-android-embedded:4.3.0` through the version catalog and declare camera permission. Add an “Alaya连接” settings section with pairing state, test connection, re-pair/remove controls, three-mode selector, and fallback switch. Add a dedicated screen using ZXing's `ScanContract`, plus a paste field for the pairing URL. ZXing decoding runs locally and does not require Google Play Services or external network access.

Do not render the token or full pairing URL. Display connection test phases separately: reachability, authentication, handshake, and required-method verification.

- [ ] **Step 4: Build and inspect Compose compilation**

Run: `cd android && ./gradlew.bat assembleDebug`

Expected: debug APK builds.

- [ ] **Step 5: Commit UI changes carefully around the dirty Settings file**

```powershell
git add -p -- android/app/src/main/java/com/smartview/glassai/ui/screens/SettingsScreen.kt android/app/src/main/res/values/strings.xml android/app/src/main/res/values-zh-rCN/strings.xml
git add -- android/app/src/main/java/com/smartview/glassai/viewmodels/AlayaSettingsViewModel.kt android/app/src/main/java/com/smartview/glassai/ui/screens/AlayaPairingScreen.kt android/app/src/test/java/com/smartview/glassai/viewmodels/AlayaSettingsViewModelTest.kt android/app/src/main/java/com/smartview/glassai/ui/navigation/Navigation.kt
git commit -m "feat(android): add Alaya pairing and mode settings"
```

---

### Task 9: Approval Handling, End-to-End Verification, and Release Build

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/alaya/AlayaApprovalCoordinator.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/alaya/AlayaApprovalCoordinatorTest.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/alaya/AlayaGatewayClient.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/ui/screens/AlayaPairingScreen.kt`: host the explicit approval dialog introduced in Task 9.
- Create: `android/docs/alaya-device-acceptance.md`

**Interfaces:**
- Produces: pending approval state with request ID, description, risk class, and explicit approve/deny operations.
- Consumes: Alaya approval events; sends `chat.approval_respond` with `{request_id, approved, always_allow:false}`.

- [ ] **Step 1: Write failing approval safety tests**

```kotlin
@Test fun `sensitive request remains pending until explicit decision`() {
    coordinator.onApprovalRequested(ApprovalRequest("r1", "发送消息", Risk.SENSITIVE))
    assertEquals("r1", coordinator.state.value.pending?.requestId)
    assertTrue(gateway.sentResponses.isEmpty())
}

@Test fun `approve sends one explicit non persistent approval`() = runTest {
    coordinator.onApprovalRequested(ApprovalRequest("r1", "发送消息", Risk.SENSITIVE))
    coordinator.approve()
    assertEquals(ApprovalResponse("r1", approved = true, alwaysAllow = false), gateway.sentResponses.single())
}
```

Also test deny, dismiss-as-deny, duplicate events, and disconnect clearing pending UI without approving.

- [ ] **Step 2: Run RED, implement, and run GREEN**

Run: `cd android && ./gradlew.bat testDebugUnitTest --tests "*.AlayaApprovalCoordinatorTest"`

Expected RED: missing coordinator. After implementation, expected PASS.

- [ ] **Step 3: Run the complete automated verification set**

```powershell
cd android
./gradlew.bat clean testDebugUnitTest assembleDebug
./gradlew.bat connectedDebugAndroidTest
./gradlew.bat assembleRelease
```

Expected: all commands exit 0. Record the generated debug and universal release APK paths.

- [ ] **Step 4: Install on the connected phone and run the acceptance matrix**

Use `adb devices` to confirm an authorized device, then install the debug APK with `adb install -r`. Execute and record these literal cases in `android/docs/alaya-device-acceptance.md`:

1. “小乐，看看这是什么” returns and speaks a Level 1 answer.
2. “小乐，记住这是我的药盒” returns and speaks a Level 2 answer.
3. A follow-up reuses the same conversation.
4. Stopping Alaya causes one provider fallback and the fallback announcement.
5. Revoking the phone in Alaya requires re-pairing while provider vision still works.
6. A sensitive tool request waits for explicit approval.
7. Speaking output does not retrigger the wake-word service.
8. Disconnecting the Ray-Ban HFP input reports “眼镜麦克风不可用” and never records the command through the phone microphone.

- [ ] **Step 5: Verify secrets and regressions**

Clear Logcat, exercise pairing and one request, then search logs for the known test token prefix and full pairing code. Expected: no matches. Verify glasses registration, camera capture, existing direct provider vision, records, wake detection, and TTS still work.

- [ ] **Step 6: Commit final safety and acceptance artifacts**

```powershell
git add -- android/app/src/main/java/com/smartview/glassai/alaya/AlayaApprovalCoordinator.kt android/app/src/test/java/com/smartview/glassai/alaya/AlayaApprovalCoordinatorTest.kt android/docs/alaya-device-acceptance.md
git add -p -- android/app/src/main/java/com/smartview/glassai/alaya/AlayaGatewayClient.kt android/app/src/main/java/com/smartview/glassai/ui/screens/AlayaPairingScreen.kt
git commit -m "feat(android): require approval for Alaya actions"
```

---

## Final Review Gates

- Inspect `git status --short` and confirm pre-existing unrelated changes remain unstaged and intact.
- Inspect every task commit with `git show --stat` and confirm no raw token, APK, local config, or diagnostic file was committed.
- Run `git diff --check` from the repository root.
- Run `cd android && ./gradlew.bat testDebugUnitTest assembleDebug assembleRelease` once more after the last commit.
- Do not claim device completion unless the eight acceptance cases are recorded against a real Ray-Ban Meta connection.
