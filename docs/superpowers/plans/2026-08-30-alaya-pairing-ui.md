# Alaya Pairing UI Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a secure, China-friendly Alaya QR/paste pairing flow so the existing wake-word ASR and dialog runtime can obtain persisted Alaya credentials.

**Architecture:** A pure Kotlin controller owns pairing state and calls the existing parser, pairing client, and encrypted store through narrow ports. A Compose screen renders that state and launches a bundled ZXing scanner; Settings and Navigation only expose the entry point. WakeWordService remains unchanged because it already refreshes credentials per ASR request.

**Tech Stack:** Kotlin, coroutines/StateFlow, Jetpack Compose Navigation, AndroidViewModel, EncryptedSharedPreferences, OkHttp, ZXing Android Embedded 4.3.0, JUnit4.

**Spec:** `docs/superpowers/specs/2026-08-30-alaya-pairing-ui-design.md`

## Global Constraints

- QR decoding must work without Google Play online services.
- Never expose the device token, instance ID, pairing code, or full gateway URL in UI, logs, tests, or reports.
- Reuse `AlayaPairingParser`, `AlayaPairingClient`, and `EncryptedAlayaConnectionStore`; do not duplicate protocol parsing or storage.
- Debug accepts only explicit local RFC1918/loopback HTTP policy; Release continues to reject cleartext HTTP.
- Successful binding is not reported until encrypted `save()` has completed synchronously and can be read back.
- Existing WakeWordService and QuickVision consumers continue to refresh credentials from the shared store.
- Scanner cancellation and bind failures do not overwrite existing valid credentials.

---

### Task 1: Pairing state controller

**Files:**
- Create: `android/app/src/main/java/com/smartview/glassai/alaya/AlayaConnectionController.kt`
- Create: `android/app/src/test/java/com/smartview/glassai/alaya/AlayaConnectionControllerTest.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/alaya/AlayaPairing.kt`

**Interfaces:**
- Consumes: `AlayaPairingParser.parse(raw, transportPolicy)`, `AlayaPairingClient.bind(target, deviceName)`, `AlayaConnectionStore.credentials/save/clear`.
- Produces: `AlayaPairingBinder`, `AlayaConnectionUiState`, and `AlayaConnectionController.submit(rawPayload)` / `clear()` / `refresh()`.

- [ ] **Step 1: Write failing controller tests**

Cover literal behaviors: existing credentials produce `Connected("RayBan Meta")`; empty store produces `Disconnected`; valid input enters `Binding` then saves and exposes only device name; parser failure produces `Error(InvalidQr)` without calling binder; bind failure preserves old credentials; a second submit during Binding is ignored; clear removes credentials.

```kotlin
@Test fun `successful bind saves before exposing connected state`() = runTest {
    val store = RecordingStore()
    val controller = controller(store, binder = { Result.success(CREDENTIALS) })
    controller.submit("turbometa://alaya/pair?code=abc&gateway=https://alaya.local")
    assertEquals(listOf("save"), store.events)
    assertEquals(AlayaConnectionUiState.Connected("RayBan Meta"), controller.state.value)
    assertFalse(controller.state.value.toString().contains("secret-token"))
}
```

- [ ] **Step 2: Run RED tests**

Run:

```powershell
./gradlew.bat testDebugUnitTest --tests 'com.smartview.glassai.alaya.AlayaConnectionControllerTest'
```

Expected: compilation fails because controller types do not exist.

- [ ] **Step 3: Add narrow binder interface and controller**

```kotlin
fun interface AlayaPairingBinder {
    suspend fun bind(rawPayload: String, deviceName: String): Result<AlayaCredentials>
}

sealed interface AlayaConnectionUiState {
    data object Disconnected : AlayaConnectionUiState
    data object Binding : AlayaConnectionUiState
    data class Connected(val deviceName: String) : AlayaConnectionUiState
    data class Error(val reason: AlayaConnectionError, val previousDeviceName: String?) : AlayaConnectionUiState
}

enum class AlayaConnectionError { INVALID_QR, NETWORK, REJECTED, STORAGE }
```

`AlayaPairingClient` implements the binder through a small adapter that selects `LOCAL_DEBUG` only from `BuildConfig.DEBUG`; controller serializes submits with `Mutex.tryLock()`, trims input, never stores raw payload in state, saves then reads back before publishing Connected, and preserves prior credentials on failure.

- [ ] **Step 4: Run GREEN and related pairing/store tests**

```powershell
./gradlew.bat testDebugUnitTest --tests 'com.smartview.glassai.alaya.AlayaConnectionControllerTest' --tests 'com.smartview.glassai.alaya.AlayaPairingTest' --tests 'com.smartview.glassai.alaya.AlayaCredentialStoreTest'
```

Expected: all tests pass with zero failures.

- [ ] **Step 5: Commit**

```powershell
git add android/app/src/main/java/com/smartview/glassai/alaya android/app/src/test/java/com/smartview/glassai/alaya
git commit -m "feat(android): add Alaya pairing controller"
```

---

### Task 2: Connection screen, local scanner, Settings entry, and navigation

**Files:**
- Modify: `android/gradle/libs.versions.toml`
- Modify: `android/app/build.gradle.kts`
- Modify: `android/app/src/main/AndroidManifest.xml`
- Create: `android/app/src/main/java/com/smartview/glassai/ui/screens/AlayaConnectionScreen.kt`
- Create: `android/app/src/main/java/com/smartview/glassai/viewmodels/AlayaConnectionViewModel.kt`
- Create: `android/app/src/main/java/com/smartview/glassai/ui/scanner/AlayaQrScannerActivity.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/ui/screens/SettingsScreen.kt`
- Modify: `android/app/src/main/java/com/smartview/glassai/ui/navigation/Navigation.kt`
- Modify: `android/app/src/main/res/values/strings.xml`
- Modify: `android/app/src/main/res/values-zh-rCN/strings.xml`
- Create: `android/app/src/test/java/com/smartview/glassai/ui/screens/AlayaConnectionPresentationTest.kt`

**Interfaces:**
- Consumes: Task 1 `AlayaConnectionController` and its redacted states.
- Produces: route `alaya_connection`, Settings callback `onAlayaConnectionClick`, and portrait QR scan result passed unchanged to ViewModel.

- [ ] **Step 1: Add failing presentation/navigation tests**

Test the redacted subtitle mapper and event contract using literal values. Add a navigation source contract only for route registration and Settings callback wiring; user-visible state mapping remains behavior-tested in pure Kotlin.

```kotlin
@Test fun `connected subtitle contains device name but no credential material`() {
    val text = alayaConnectionSubtitle(AlayaConnectionUiState.Connected("RayBan Meta"))
    assertEquals("已连接 · RayBan Meta", text)
    assertFalse(text.contains("token"))
    assertFalse(text.contains("192.168."))
}
```

- [ ] **Step 2: Run RED tests**

```powershell
./gradlew.bat testDebugUnitTest --tests 'com.smartview.glassai.ui.screens.AlayaConnectionPresentationTest'
```

Expected: compilation fails because the presentation mapper/screen do not exist.

- [ ] **Step 3: Add bundled scanner dependency**

In version catalog:

```toml
zxingEmbedded = "4.3.0"
zxing-android-embedded = { module = "com.journeyapps:zxing-android-embedded", version.ref = "zxingEmbedded" }
```

In app dependencies:

```kotlin
implementation(libs.zxing.android.embedded)
```

Create `AlayaQrScannerActivity : CaptureActivity()` and declare it portrait, non-exported. Use `ScanContract` with QR-only `ScanOptions`, beep disabled, image saving disabled, and prompt from resources.

- [ ] **Step 4: Implement ViewModel and Compose screen**

ViewModel constructs `EncryptedAlayaConnectionStore`, OkHttp client, parser-policy binder, and controller. It exposes StateFlow and methods `submitPayload(String)`, `clearConnection()`, and `refresh()`.

Screen contains connection status, “扫描二维码”, outlined payload input, “粘贴并连接”, progress indicator, redacted localized error, and confirmed disconnect dialog. It must never render the raw payload after submit; clear the input immediately when Binding begins.

- [ ] **Step 5: Wire Settings and Navigation**

Add `Screen.AlayaConnection("alaya_connection")`. Add an `Alaya 连接` Settings section above Data, showing redacted connected/disconnected summary, and navigate via callback. Register screen with back navigation and refresh Settings summary on resume.

- [ ] **Step 6: Run GREEN, compilation, and manifest checks**

```powershell
./gradlew.bat testDebugUnitTest --tests 'com.smartview.glassai.ui.screens.AlayaConnectionPresentationTest' assembleDebug assembleDebugAndroidTest processReleaseMainManifest
```

Expected: tests and builds pass; release merged manifest retains `usesCleartextTraffic=false`; scanner Activity is non-exported.

- [ ] **Step 7: Commit**

```powershell
git add android/gradle/libs.versions.toml android/app/build.gradle.kts android/app/src/main
git commit -m "feat(android): add Alaya QR pairing UI"
```

---

### Task 3: End-to-end persistence and device acceptance

**Files:**
- Create: `android/app/src/androidTest/java/com/smartview/glassai/alaya/AlayaPairingPersistenceInstrumentedTest.kt`
- Modify: `android/app/src/androidTest/java/com/smartview/glassai/services/voice/VoiceActionNavigationInstrumentedTest.kt` only if the new Settings route needs a unique marker helper.
- Modify: `README.md`
- Modify: `.superpowers/sdd/2026-08-30-alaya-pairing-ui/progress.md` through the execution workflow.

**Interfaces:**
- Consumes: completed UI/controller/store flow.
- Produces: device evidence that save survives recreation and the manual Alaya ASR flow works.

- [ ] **Step 1: Write persistence instrumentation test**

Use a dedicated encrypted preference name so production credentials are never touched. Save fixed test credentials, reconstruct the store, assert non-secret fields and gateway equality, clear, reconstruct, and assert null. Do not print the token.

```kotlin
@Test fun encryptedCredentialsSurviveStoreRecreationAndClear() {
    val first = EncryptedAlayaConnectionStore(context, TEST_PREFS)
    first.save(TEST_CREDENTIALS)
    assertEquals("test-device", EncryptedAlayaConnectionStore(context, TEST_PREFS).credentials()?.deviceName)
    first.clear()
    assertNull(EncryptedAlayaConnectionStore(context, TEST_PREFS).credentials())
}
```

- [ ] **Step 2: Run local verification**

```powershell
./gradlew.bat testDebugUnitTest assembleDebug assembleDebugAndroidTest --rerun-tasks
```

Expected: all JVM tests pass; both APKs build.

- [ ] **Step 3: Install and run connected instrumentation**

```powershell
./gradlew.bat installDebug
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e class com.smartview.glassai.alaya.AlayaPairingPersistenceInstrumentedTest com.smartview.glassai.test/androidx.test.runner.AndroidJUnitRunner
```

Expected: `OK (1 test)`.

- [ ] **Step 4: Manual device acceptance**

On OPPO PGBM10: open Settings → Alaya 连接; scan local Alaya QR; verify `已连接 · <device name>`; force-stop/reopen and verify status remains; say “小乐” then “今天有什么安排”; verify no “语言识别暂不可用”, hear Alaya response, and observe the task in Alaya task center. Repeat with “拍照识别” and verify local QuickVision route plus queued/replayed tracking.

- [ ] **Step 5: Update README and commit evidence-safe docs**

Document pairing steps, Debug-local HTTP limitation, Release HTTPS requirement, and troubleshooting by error category. Do not include actual QR payloads or credentials.

```powershell
git add android/app/src/androidTest README.md
git commit -m "test(android): verify Alaya pairing persistence"
```

- [ ] **Step 6: Final verification**

```powershell
./gradlew.bat testDebugUnitTest assembleDebug assembleDebugAndroidTest processReleaseMainManifest
git diff --check
git status --short
```

Expected: zero failures, successful builds, no whitespace errors, and a clean worktree.
