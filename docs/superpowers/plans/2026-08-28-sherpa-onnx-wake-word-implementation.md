# TurboMeta sherpa-onnx Multilingual Wake Word Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace Picovoice Porcupine with one fully offline sherpa-onnx bilingual KWS engine that continuously listens on the Android phone for `Lake`, `小乐`, or `alaya` and triggers the existing Quick Vision flow.

**Architecture:** One foreground microphone service owns a single 16 kHz mono `AudioRecord` stream and one sherpa-onnx bilingual `KeywordSpotter`. A small pure-Kotlin coordinator normalizes detections, enforces the existing 10-second debounce/busy gate, and invokes `QuickVisionService`; native model loading and Android service lifecycle stay behind focused interfaces.

**Tech Stack:** Kotlin 2.0, Android API 31+, Android foreground microphone service, sherpa-onnx Android AAR 1.13.6, bilingual Zipformer KWS model `sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20`, JUnit 4, ADB on OPPO Reno8 5G.

**Spec:** `docs/superpowers/specs/2026-08-28-sherpa-onnx-wake-word-design.md`

## Global Constraints

- Recognize exactly three alternatives: English `Lake`, Chinese `小乐`, and English `alaya`; any one triggers the same Quick Vision action.
- Detection is fully offline and must not require a Picovoice Access Key, `.ppn` file, or network request.
- Use one bilingual KWS model and one microphone stream; do not run separate Chinese and English models.
- Audio format is 16,000 Hz, mono, PCM 16-bit; inference receives normalized float samples in `[-1, 1]` in 100 ms chunks.
- Preserve the 10,000 ms debounce and suppress detections while Quick Vision is processing.
- The service must continue in foreground, background, and lock-screen states when ColorOS permits it.
- Package only the existing `arm64-v8a` and `armeabi-v7a` application ABIs plus the universal debug APK already configured by the project.
- Pin sherpa-onnx and model artifacts to immutable version/tagged URLs and verify SHA-256 checksums before copying them into the app.
- Work from the existing repository without discarding unrelated dirty changes.
- On this Windows checkout, map the repository to `R:` and run Gradle with JDK 17:

```powershell
$env:JAVA_HOME='C:\Program Files\Eclipse Adoptium\jdk-17.0.20.101-hotspot'
$env:ANDROID_HOME="$env:LOCALAPPDATA\Android\Sdk"
& "$env:JAVA_HOME\bin\java.exe" -classpath 'R:\android\gradle\wrapper\gradle-wrapper.jar' org.gradle.wrapper.GradleWrapperMain -p R:\android testDebugUnitTest --no-daemon
```

---

## File Structure

**Create**

- `android/app/libs/sherpa-onnx-1.13.6.aar` — pinned official Android JNI/Kotlin runtime.
- `android/app/src/main/assets/kws-zh-en/` — only the selected chunk-16 INT8 encoder/joiner, decoder, tokens, and generated keywords file.
- `android/app/src/main/java/com/smartview/glassai/services/wakeword/WakeWord.kt` — canonical wake-word enum and result normalization.
- `android/app/src/main/java/com/smartview/glassai/services/wakeword/WakeWordGate.kt` — pure debounce and busy-state policy.
- `android/app/src/main/java/com/smartview/glassai/services/wakeword/WakeWordEngine.kt` — engine lifecycle interface.
- `android/app/src/main/java/com/smartview/glassai/services/wakeword/SherpaWakeWordEngine.kt` — native sherpa-onnx adapter.
- `android/app/src/main/java/com/smartview/glassai/services/WakeWordService.kt` — Android foreground service and one `AudioRecord` loop.
- `android/app/src/test/java/com/smartview/glassai/services/wakeword/WakeWordTest.kt` — keyword normalization tests.
- `android/app/src/test/java/com/smartview/glassai/services/wakeword/WakeWordGateTest.kt` — debounce/busy policy tests.
- `android/app/src/androidTest/java/com/smartview/glassai/services/wakeword/SherpaWakeWordEngineTest.kt` — on-device model-load smoke test.

**Modify**

- `android/app/build.gradle.kts` — remove Porcupine, add local sherpa AAR and deterministic asset verification.
- `android/gradle/libs.versions.toml` — remove Picovoice version/library aliases.
- `android/app/src/main/AndroidManifest.xml` — replace the service component name while retaining `foregroundServiceType="microphone"`.
- `android/app/src/main/java/com/smartview/glassai/ui/screens/SettingsScreen.kt` — remove Access Key flow and control `WakeWordService` directly.
- `android/app/src/main/java/com/smartview/glassai/ui/screens/QuickVisionScreen.kt` — rename Jarvis-specific local identifiers/comments.
- `android/app/src/main/res/values/strings.xml` — English wake-word and notification copy.
- `android/app/src/main/res/values-zh-rCN/strings.xml` — Chinese wake-word and notification copy.
- `android/README.md` — offline wake-word setup and operation.

**Delete after the replacement service and UI are green**

- `android/app/src/main/java/com/smartview/glassai/services/PorcupineWakeWordService.kt`.

---

### Task 1: Pin sherpa Runtime and Bilingual Model Assets

**Files:**
- Create: `android/app/libs/sherpa-onnx-1.13.6.aar`
- Create: `android/app/src/main/assets/kws-zh-en/encoder.int8.onnx`
- Create: `android/app/src/main/assets/kws-zh-en/decoder.onnx`
- Create: `android/app/src/main/assets/kws-zh-en/joiner.int8.onnx`
- Create: `android/app/src/main/assets/kws-zh-en/tokens.txt`
- Create: `android/app/src/main/assets/kws-zh-en/keywords.txt`
- Modify: `android/app/build.gradle.kts`
- Modify: `android/gradle/libs.versions.toml`

**Interfaces:**
- Produces: asset paths later consumed by `SherpaWakeWordEngine.MODEL_DIR = "kws-zh-en"`.
- Produces: Gradle dependency `implementation(files("libs/sherpa-onnx-1.13.6.aar"))`.

- [ ] **Step 1: Add a failing deterministic asset verification task**

Add to `android/app/build.gradle.kts`:

```kotlin
val requiredWakeWordAssets = listOf(
    "encoder.int8.onnx",
    "decoder.onnx",
    "joiner.int8.onnx",
    "tokens.txt",
    "keywords.txt",
)

tasks.register("verifyWakeWordAssets") {
    doLast {
        val dir = file("src/main/assets/kws-zh-en")
        val missing = requiredWakeWordAssets.filterNot { dir.resolve(it).isFile }
        check(missing.isEmpty()) { "Missing wake-word assets: ${missing.joinToString()}" }
        val keywords = dir.resolve("keywords.txt").readLines().filter { it.isNotBlank() }
        check(keywords.map { it.substringAfter('@') }.toSet() == setOf("LAKE", "XIAO_LE", "ALAYA")) {
            "keywords.txt must contain exactly LAKE, XIAO_LE, and ALAYA"
        }
    }
}
tasks.named("preBuild").configure { dependsOn("verifyWakeWordAssets") }
```

- [ ] **Step 2: Run verification and confirm the expected failure**

Run Gradle task `verifyWakeWordAssets` with the global Gradle command.

Expected: FAIL with `Missing wake-word assets`.

- [ ] **Step 3: Download and checksum pinned official artifacts**

Download:

```text
https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.6/sherpa-onnx-1.13.6.aar
https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20.tar.bz2
https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/checksum.txt
```

Verify each artifact against the release checksum or the GitHub release asset digest returned by `gh api`. Abort if a digest differs.

- [ ] **Step 4: Copy only the required mobile files**

Map the archive files as follows:

```text
encoder-epoch-13-avg-2-chunk-16-left-64.int8.onnx -> encoder.int8.onnx
decoder-epoch-13-avg-2-chunk-16-left-64.onnx      -> decoder.onnx
joiner-epoch-13-avg-2-chunk-16-left-64.int8.onnx  -> joiner.int8.onnx
tokens.txt                                         -> tokens.txt
```

Create `keywords.txt` with the model's `phone+ppinyin` units and explicit canonical labels:

```text
L EY1 K @LAKE
x iǎo l è @XIAO_LE
AH0 L AY1 AH0 @ALAYA
```

Confirm every symbol before `@` exists in `tokens.txt`.

- [ ] **Step 5: Add the sherpa dependency alongside Porcupine temporarily**

In `android/app/build.gradle.kts`, add:

```kotlin
implementation(files("libs/sherpa-onnx-1.13.6.aar"))
```

Keep Porcupine for this task because the old service still compiles until Task 5 removes it.

- [ ] **Step 6: Verify assets and compile**

Run `verifyWakeWordAssets compileDebugKotlin`.

Expected: both tasks PASS; no unresolved sherpa imports in the next tasks once introduced.

- [ ] **Step 7: Commit**

```powershell
git add android/app/libs android/app/src/main/assets/kws-zh-en android/app/build.gradle.kts android/gradle/libs.versions.toml
git commit -m "build: add offline sherpa wake word runtime"
```

---

### Task 2: Add Canonical Wake Words and Debounce Policy

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/services/wakeword/WakeWord.kt`
- Create: `android/app/src/main/java/com/smartview/glassai/services/wakeword/WakeWordGate.kt`
- Test: `android/app/src/test/java/com/smartview/glassai/services/wakeword/WakeWordTest.kt`
- Test: `android/app/src/test/java/com/smartview/glassai/services/wakeword/WakeWordGateTest.kt`

**Interfaces:**
- Produces: `enum class WakeWord { LAKE, XIAO_LE, ALAYA }`.
- Produces: `WakeWord.fromEngineResult(raw: String): WakeWord?`.
- Produces: `WakeWordGate.tryAcquire(nowMs: Long): Boolean` and `WakeWordGate.release()`.

- [ ] **Step 1: Write failing normalization tests**

```kotlin
@Test fun `maps only configured engine labels`() {
    assertEquals(WakeWord.LAKE, WakeWord.fromEngineResult("LAKE"))
    assertEquals(WakeWord.XIAO_LE, WakeWord.fromEngineResult("XIAO_LE"))
    assertEquals(WakeWord.ALAYA, WakeWord.fromEngineResult("ALAYA"))
    assertNull(WakeWord.fromEngineResult("JARVIS"))
    assertNull(WakeWord.fromEngineResult(""))
}
```

- [ ] **Step 2: Run and confirm RED**

Run `testDebugUnitTest --tests 'com.smartview.glassai.services.wakeword.WakeWordTest'`.

Expected: FAIL because `WakeWord` does not exist.

- [ ] **Step 3: Implement the enum and strict normalizer**

```kotlin
enum class WakeWord {
    LAKE, XIAO_LE, ALAYA;

    companion object {
        fun fromEngineResult(raw: String): WakeWord? = entries.firstOrNull { it.name == raw.trim() }
    }
}
```

- [ ] **Step 4: Run normalization tests and confirm GREEN**

Run the same focused test. Expected: PASS.

- [ ] **Step 5: Write failing gate tests**

Cover these exact behaviors:

```kotlin
@Test fun `first detection acquires gate`() = assertTrue(WakeWordGate(10_000).tryAcquire(20_000))

@Test fun `busy gate rejects another detection`() {
    val gate = WakeWordGate(10_000)
    assertTrue(gate.tryAcquire(20_000))
    assertFalse(gate.tryAcquire(31_000))
}

@Test fun `release still honors debounce then allows later detection`() {
    val gate = WakeWordGate(10_000)
    assertTrue(gate.tryAcquire(20_000))
    gate.release()
    assertFalse(gate.tryAcquire(29_999))
    assertTrue(gate.tryAcquire(30_000))
}
```

- [ ] **Step 6: Run and confirm RED**

Run the focused `WakeWordGateTest`. Expected: FAIL because `WakeWordGate` does not exist.

- [ ] **Step 7: Implement minimal gate policy**

Store `busy`, `lastTriggerMs`, and constructor `debounceMs`; synchronize `tryAcquire` and `release` so the audio thread and broadcast receiver cannot race.

- [ ] **Step 8: Run both test classes and confirm GREEN**

Run both focused classes. Expected: all tests PASS.

- [ ] **Step 9: Commit**

```powershell
git add android/app/src/main/java/com/smartview/glassai/services/wakeword android/app/src/test/java/com/smartview/glassai/services/wakeword
git commit -m "feat: add multilingual wake word policy"
```

---

### Task 3: Implement the sherpa-onnx Engine Adapter

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/services/wakeword/WakeWordEngine.kt`
- Create: `android/app/src/main/java/com/smartview/glassai/services/wakeword/SherpaWakeWordEngine.kt`
- Create: `android/app/src/androidTest/java/com/smartview/glassai/services/wakeword/SherpaWakeWordEngineTest.kt`

**Interfaces:**
- Consumes: `WakeWord.fromEngineResult(String)` from Task 2.
- Produces:

```kotlin
interface WakeWordEngine : AutoCloseable {
    fun accept(samples: FloatArray): WakeWord?
    override fun close()
}
```

- [ ] **Step 1: Write an on-device failing model-load smoke test**

```kotlin
@Test fun loadsBundledModelAndAcceptsSilence() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    SherpaWakeWordEngine(context.assets).use { engine ->
        assertNull(engine.accept(FloatArray(1600)))
    }
}
```

- [ ] **Step 2: Run and confirm RED**

Run `connectedDebugAndroidTest` filtered to `SherpaWakeWordEngineTest` with the OPPO connected.

Expected: compilation FAIL because the engine classes do not exist.

- [ ] **Step 3: Implement `WakeWordEngine` and pinned model configuration**

Configure one `KeywordSpotter`:

```kotlin
KeywordSpotterConfig(
    featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
    modelConfig = OnlineModelConfig(
        transducer = OnlineTransducerModelConfig(
            encoder = "kws-zh-en/encoder.int8.onnx",
            decoder = "kws-zh-en/decoder.onnx",
            joiner = "kws-zh-en/joiner.int8.onnx",
        ),
        tokens = "kws-zh-en/tokens.txt",
        numThreads = 1,
        modelType = "zipformer2",
    ),
    keywordsFile = "kws-zh-en/keywords.txt",
    maxActivePaths = 4,
    keywordsScore = 1.5f,
    keywordsThreshold = 0.25f,
    numTrailingBlanks = 2,
)
```

Create one stream. `accept()` calls `stream.acceptWaveform(samples, 16_000)`, decodes while ready, converts a nonblank result using `WakeWord.fromEngineResult`, resets immediately after a hit, and returns the first configured word. `close()` releases stream then spotter exactly once.

- [ ] **Step 4: Run the device smoke test and confirm GREEN**

Expected: model initializes, silence produces `null`, native resources close without a crash.

- [ ] **Step 5: Commit**

```powershell
git add android/app/src/main/java/com/smartview/glassai/services/wakeword android/app/src/androidTest/java/com/smartview/glassai/services/wakeword
git commit -m "feat: add sherpa multilingual wake word engine"
```

---

### Task 4: Add the Foreground Listening Service

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/services/WakeWordService.kt`
- Modify: `android/app/src/main/AndroidManifest.xml`
- Test: `android/app/src/test/java/com/smartview/glassai/services/wakeword/WakeWordGateTest.kt`

**Interfaces:**
- Consumes: `WakeWordEngine`, `SherpaWakeWordEngine`, `WakeWordGate`.
- Produces: `WakeWordService.ACTION_START`, `ACTION_STOP`, `ACTION_WAKE_WORD_DETECTED`, and `EXTRA_WAKE_WORD`.
- Preserves: `QuickVisionService.ACTION_CAPTURE_AND_ANALYZE` and completion broadcast handling.

- [ ] **Step 1: Extend gate tests for Quick Vision completion**

Add assertions that `release()` after both logical `finished` and `error` paths permits a later trigger after the debounce boundary. Run the focused test and confirm it fails until the service-side status mapping is extracted as `isTerminalQuickVisionStatus(status: String?): Boolean`.

- [ ] **Step 2: Implement the minimal terminal-status helper and confirm GREEN**

```kotlin
internal fun isTerminalQuickVisionStatus(status: String?): Boolean =
    status == "finished" || status == "error"
```

- [ ] **Step 3: Implement one-microphone foreground service**

Use these fixed audio values:

```kotlin
private const val SAMPLE_RATE = 16_000
private const val CHUNK_SAMPLES = 1_600
private const val DEBOUNCE_MS = 10_000L
```

Required lifecycle order:

1. Validate `RECORD_AUDIO`.
2. Call `startForeground()` immediately on service start.
3. Construct `SherpaWakeWordEngine`.
4. Construct one initialized `AudioRecord` using `MediaRecorder.AudioSource.MIC`, mono, PCM 16-bit, and a buffer at least twice `getMinBufferSize()`.
5. Start one named worker thread.
6. Convert each successful `ShortArray` read with `sample / 32768.0f` and pass only the returned sample count.
7. On a detected word, call `gate.tryAcquire(SystemClock.elapsedRealtime())`; broadcast the canonical label and start `QuickVisionService` only when true.
8. On terminal Quick Vision status, call `gate.release()`.
9. On stop/destroy: mark loop false, stop and release `AudioRecord`, join the worker with a bounded timeout, close the engine, unregister receiver, remove foreground notification, and stop self.

- [ ] **Step 4: Replace manifest registration**

Replace `.services.PorcupineWakeWordService` with `.services.WakeWordService`, preserving `android:exported="false"` and `android:foregroundServiceType="microphone"`.

- [ ] **Step 5: Compile the new service while the old UI remains intact**

Run `compileDebugKotlin`. Keep `PorcupineWakeWordService.kt` and its dependency for this task so the existing Settings screen still compiles; Task 5 switches all call sites and removes both together.

- [ ] **Step 6: Run unit tests and service compilation**

Run `testDebugUnitTest compileDebugKotlin`.

Expected: all unit tests PASS and no Porcupine references remain in production Kotlin or manifest.

- [ ] **Step 7: Commit**

```powershell
git add android/app/src/main/AndroidManifest.xml android/app/src/main/java/com/smartview/glassai/services android/app/src/test/java/com/smartview/glassai/services/wakeword
git commit -m "feat: run offline wake word foreground service"
```

---

### Task 5: Remove Access Key UI and Update Product Copy

**Files:**
- Modify: `android/app/src/main/java/com/smartview/glassai/ui/screens/SettingsScreen.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/ui/screens/QuickVisionScreen.kt`
- Modify: `android/app/src/main/res/values/strings.xml`
- Modify: `android/app/src/main/res/values-zh-rCN/strings.xml`
- Modify: `android/app/build.gradle.kts`
- Modify: `android/gradle/libs.versions.toml`
- Delete: `android/app/src/main/java/com/smartview/glassai/services/PorcupineWakeWordService.kt`
- Test: `android/app/src/test/java/com/smartview/glassai/services/wakeword/WakeWordCopyContractTest.kt`

**Interfaces:**
- Consumes: `WakeWordService.ACTION_START` and `ACTION_STOP`.
- Produces: settings switch requiring only microphone permission, with no credential dialog.

- [ ] **Step 1: Write a failing copy/source contract test**

The test reads both string XML files and asserts:

- Each contains `Lake`, `alaya`, and `小乐` in the enabled-description string.
- Neither contains `Jarvis`.
- Production sources contain no `PorcupineWakeWordService`, `Picovoice Access Key`, or `porcupine_access_key`.

Run the focused test. Expected: FAIL on current strings and source references.

- [ ] **Step 2: Simplify Settings state and service controls**

Remove `hasPicovoiceKey`, the Access Key dialog, key save/get calls, and the key-required branch. Keep microphone permission handling. Start/stop `WakeWordService` directly and persist the user's enabled choice in `wake_word_prefs` / `wake_word_enabled`.

Delete `PorcupineWakeWordService.kt`, remove `implementation(libs.picovoice.porcupine)` from `app/build.gradle.kts`, and remove the Picovoice version/library aliases from `libs.versions.toml` in the same change so no broken intermediate compile is committed.

- [ ] **Step 3: Update all user-visible copy**

Use these meanings consistently:

```text
English: Say "Lake", "小乐", or "alaya" to trigger Quick Vision
Chinese: 说“Lake”、“小乐”或“alaya”触发快速识图
Notification: Listening for Lake / 小乐 / alaya
```

Rename local `jarvisTipText` and comments to neutral wake-word names.

- [ ] **Step 4: Run focused test and confirm GREEN**

Expected: copy/source contract passes and settings compilation succeeds.

- [ ] **Step 5: Commit**

```powershell
git add android/app/build.gradle.kts android/gradle/libs.versions.toml android/app/src/main/java/com/smartview/glassai/services android/app/src/main/java/com/smartview/glassai/ui android/app/src/main/res android/app/src/test/java/com/smartview/glassai/services/wakeword
git commit -m "feat: expose keyless multilingual wake words"
```

---

### Task 6: Document, Build, and Install the Offline Wake Word APK

**Files:**
- Modify: `android/README.md`
- Verify: `android/app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`

**Interfaces:**
- Consumes all prior tasks.
- Produces an installed debug APK on device `9PFYVCTC4TRONBSS`.

- [ ] **Step 1: Update README before final verification**

Remove Picovoice signup/key instructions. Document that the three wake words are bundled, offline, use the phone microphone, require the foreground notification and microphone permission, and may require ColorOS battery/background allowances.

- [ ] **Step 2: Run the full automated suite**

Run:

```text
verifyWakeWordAssets testDebugUnitTest connectedDebugAndroidTest assembleDebug
```

Expected: zero failed tests; `assembleDebug` completes successfully.

- [ ] **Step 3: Inspect the APK contents**

Use `apkanalyzer` or `aapt2` plus archive listing to confirm:

- `lib/arm64-v8a/libsherpa-onnx-jni.so` exists.
- All five `assets/kws-zh-en/*` files exist.
- No Picovoice native libraries, `Jarvis` strings, or Porcupine service component remain.

- [ ] **Step 4: Install without clearing user data**

```powershell
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& $adb install -r 'R:\android\app\build\outputs\apk\debug\app-arm64-v8a-debug.apk'
```

Expected: `Success`.

- [ ] **Step 5: Start listening and inspect runtime logs**

Enable wake-word detection in Settings, then verify logcat contains one successful model initialization, one initialized `AudioRecord`, and one listening worker. It must contain no native load error, model-path error, microphone-permission error, or repeated worker creation.

- [ ] **Step 6: Commit documentation**

```powershell
git add android/README.md
git commit -m "docs: explain offline multilingual wake words"
```

---

### Task 7: OPPO Real-Device Wake Word Acceptance and Tuning

**Files:**
- Modify only if evidence requires tuning: `android/app/src/main/java/com/smartview/glassai/services/wakeword/SherpaWakeWordEngine.kt`
- Test evidence: `.diagnostics/wake-word-acceptance.md` (do not commit unless requested)

**Interfaces:**
- Produces verified thresholds for the OPPO Reno8 5G and the three accepted phrases.

- [ ] **Step 1: Verify each phrase at normal distance**

At 0.5–1 meter in a quiet room, speak each of `Lake`, `小乐`, and `alaya` ten times. Record detections and misses from logcat using the canonical result labels.

- [ ] **Step 2: Verify common lifecycle states**

Repeat at least one successful detection with TurboMeta foregrounded, backgrounded, and the phone locked. Confirm Quick Vision starts once and listening resumes after both success and forced API failure.

- [ ] **Step 3: Verify debounce and busy suppression**

Say the same word repeatedly within ten seconds and while Quick Vision is processing. Confirm exactly one Quick Vision task is created and the next valid trigger works after release plus debounce.

- [ ] **Step 4: Run a 30-minute noise test**

Leave television or conversational audio playing without intentionally saying the keywords. Record false triggers, CPU behavior, service restarts, and native-memory trend.

- [ ] **Step 5: Tune only from recorded evidence**

If misses are high, lower that keyword's inline `#threshold` or increase its inline `:score` in `keywords.txt`. If false triggers occur, raise the affected keyword threshold. Keep global starting values `score=1.5`, `threshold=0.25`, and `numTrailingBlanks=2`; make one parameter change per test cycle.

- [ ] **Step 6: Re-run full verification after tuning**

Run `verifyWakeWordAssets testDebugUnitTest connectedDebugAndroidTest assembleDebug`, reinstall, and repeat the affected acceptance case.

- [ ] **Step 7: Commit verified tuning if changed**

```powershell
git add android/app/src/main/assets/kws-zh-en/keywords.txt android/app/src/main/java/com/smartview/glassai/services/wakeword/SherpaWakeWordEngine.kt
git commit -m "fix: tune multilingual wake word detection"
```
