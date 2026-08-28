# Task 6 Report — Offline Multilingual Wake Word APK

Date: 2026-08-29

## Documentation

Updated `android/README.md` to remove the legacy credential/signup setup and document:

- the bundled, fully offline `Lake`, `小乐`, and `alaya` wake words;
- enabling the Settings toggle and granting microphone permission;
- the required persistent foreground notification and how to stop listening;
- foreground/background/lock-screen operation where Android permits it;
- local audio processing, the separate Quick Vision provider privacy boundary, continuous-microphone power use, and ColorOS/OPPO battery/background allowances; and
- Android 12 / API 31 as the minimum supported Android version; and
- the checked-in `gradlew` / `gradlew.bat` wrapper commands, with JDK 17 as a prerequisite rather than an author-specific Java or drive path.

Added `android/gradlew.bat` because this checkout previously included only the Unix wrapper. `gradlew.bat --version` was verified with JDK 17 and reported Gradle 8.7 / Eclipse Adoptium 17.0.20.1.

## Gradle wrapper exit-code verification

`gradlew.bat` now captures Gradle's `%ERRORLEVEL%` before `endlocal` and returns it with `exit /b`. Before this fix, an intentionally nonexistent Gradle task failed in Gradle but the wrapper returned `WRAPPER_EXIT=0`. After the fix, the following verification was run from `S:\android`:

```powershell
& '.\gradlew.bat' task6DeliberatelyMissing --no-daemon --no-configuration-cache
$invalidExit=$LASTEXITCODE
& '.\gradlew.bat' verifyWakeWordAssets --no-daemon --no-configuration-cache
$validExit=$LASTEXITCODE
"INVALID_EXIT=$invalidExit VALID_EXIT=$validExit"
if ($invalidExit -eq 0 -or $validExit -ne 0) { exit 1 }
```

Results: the deliberately missing task reported `BUILD FAILED` and `INVALID_EXIT=1`; `verifyWakeWordAssets` reported `BUILD SUCCESSFUL` and `VALID_EXIT=0`.

## Deterministic startup-log contract

`WakeWordService` now emits these three non-secret INFO messages in order for each successful startup:

```text
Wake word engine initialized
Wake word AudioRecord initialized and started
Wake word listener worker started
```

They are emitted only after the existing `if (listening)` duplicate-start guard, so a duplicate `ACTION_START` returns without another success sequence. `WakeWordServiceSourceContractTest` was added first and was observed RED (the three logs were absent); after the implementation it passed with the focused JDK 17 command below:

```powershell
Set-Location 'S:\android'
.\gradlew.bat testDebugUnitTest --tests 'com.smartview.glassai.services.wakeword.WakeWordServiceSourceContractTest' --no-daemon --no-configuration-cache --rerun-tasks
```

Result: `BUILD SUCCESSFUL`; 1 focused contract test passed. This provides local source-level evidence of the expected one-per-start sequence. Runtime logcat confirmation remains pending an authorized device.

## Commands and automated verification

The workspace was the existing linked worktree on branch `codex/sherpa-wake-word`. The specified Windows mapping was available at `S:` and JDK 17 was present at `C:\Program Files\Eclipse Adoptium\jdk-17.0.20.101-hotspot`.

Full required command rerun after the review changes:

```powershell
Set-Location 'S:\android'
.\gradlew.bat verifyWakeWordAssets testDebugUnitTest connectedDebugAndroidTest assembleDebug --no-daemon --no-configuration-cache
```

Result: `verifyWakeWordAssets` passed and `testDebugUnitTest` passed. Its seven JUnit XML suites report 19 tests, 0 failures, and 0 errors. `connectedDebugAndroidTest` failed after building the instrumentation APK with:

```text
Execution failed for task ':app:connectedDebugAndroidTest'.
> com.android.builder.testing.api.DeviceException: No connected devices!
```

Gradle stopped at that task, so the trailing `assembleDebug` was not reached by the combined invocation. A separate JDK 17 wrapper build was then run to create/verify the APK:

```powershell
Set-Location 'S:\android'
.\gradlew.bat assembleDebug --no-daemon --no-configuration-cache
```

Result: `BUILD SUCCESSFUL in 10s`; `verifyWakeWordAssets` and `assembleDebug` both passed.

## APK inspection

Primary inspection used the exact plan-required artifact: `S:\android\app\build\outputs\apk\debug\app-arm64-v8a-debug.apk` (121,138,212 bytes, produced 2026-08-29 00:03:49) with `jar tf`, `aapt2 dump resources`, and `aapt2 dump xmltree`.

- Present: `lib/arm64-v8a/libsherpa-onnx-jni.so`.
- Present model assets: `assets/kws-zh-en/encoder.int8.onnx`, `decoder.onnx`, `joiner.int8.onnx`, `tokens.txt`, and `keywords.txt`.
- `aapt2 dump badging` reports exactly `arm64-v8a`; the archive has no `x86` or `x86_64` entries.
- The archive has no Picovoice, Porcupine, or Jarvis paths; compiled resources have no matching user-facing strings.
- The compiled manifest registers `com.smartview.glassai.services.WakeWordService` and includes the microphone foreground-service permission/type; it has no Porcupine service component.
- Production Gradle, version-catalog, manifest, resources, and service sources have no legacy engine dependency/service/user-facing strings. `WakeWordSettingsState.kt` intentionally retains legacy `porcupine_prefs`/`porcupine_access_key` identifiers solely to delete old stored credentials during one-time preference migration; it does not load or use the legacy engine.

The exact inspection command/result was:

```powershell
$apk='S:\android\app\build\outputs\apk\debug\app-arm64-v8a-debug.apk'
$entries=& 'C:\Program Files\Eclipse Adoptium\jdk-17.0.20.101-hotspot\bin\jar.exe' tf $apk
# Required entries: sherpa JNI plus all five assets listed above
# Forbidden archive entries matching picovoice|porcupine|jarvis|x86|x86_64: none
& "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0\aapt2.exe" dump badging $apk
# native-code: 'arm64-v8a'
```

The universal APK was also inspected in the original Task 6 run; it contained both supported ABIs and no x86/x86_64 or legacy archive entries. Generated APKs after the review changes include:

```text
app-arm64-v8a-debug.apk    121,138,212 bytes
```

## Device/install/smoke-test evidence

ADB diagnostic command:

```powershell
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& $adb version
& $adb devices -l
& $adb get-state
```

Result:

```text
Android Debug Bridge version 1.0.41
Version 37.0.1-15733141
List of devices attached

error: no devices/emulators found
```

The expected OPPO serial `9PFYVCTC4TRONBSS` was not present or authorized. Therefore no APK was installed, app data was not modified or cleared, `SherpaWakeWordEngineTest` was not run on device, wake-word listening was not toggled, and no runtime logcat evidence exists. The three success logs are now contract-verified locally, but their one-engine/one-`AudioRecord`/one-worker runtime sequence remains pending device logcat verification. This is an external device-availability blocker, not a product-test result.

## Device validation resumed — 2026-08-29

ADB subsequently reported the requested device as authorized and connected:

```text
9PFYVCTC4TRONBSS       device product:PGBM10 model:PGBM10 device:OP5287
```

`RECORD_AUDIO` was already granted (`USER_SET`), so no permission was changed. The exact arm64 artifact was installed without clearing user data:

```powershell
$adb="$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& $adb -s 9PFYVCTC4TRONBSS install -r 'S:\android\app\build\outputs\apk\debug\app-arm64-v8a-debug.apk'
```

Result: `Performing Streamed Install`, `Success`, `INSTALL_EXIT=0`.

The connected instrumentation command was run with `ANDROID_SERIAL=9PFYVCTC4TRONBSS`:

```powershell
.\gradlew.bat connectedDebugAndroidTest --no-daemon --no-configuration-cache
```

It built both APKs but executed zero tests because ColorOS cancelled installation of the separate test package `com.smartview.glassai.test`:

```text
Finished 0 tests on PGBM10 - 14
Failed to install split APK(s): [S:\android\app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk]
Error: -99
OPLUS_ADB_INSTALL_CANCEL ... packageName=com.smartview.glassai.test
```

Direct `adb install -r -t` of that test APK produced the same `Failure [-99]`. This requires an on-device ColorOS install approval/policy change; no workaround, uninstall, data clear, or permission bypass was attempted.

For runtime logging, the normal service component is non-exported. The least-invasive shell start attempt was correctly rejected by Android:

```powershell
& $adb -s 9PFYVCTC4TRONBSS shell am start-foreground-service `
  -n com.smartview.glassai/.services.WakeWordService `
  -a com.smartview.glassai.START_WAKE_WORD
```

Result: `Error: Requires permission not exported from uid 10335` and exit `255`. `dumpsys activity services` showed `app=null` and `startForegroundCount=0`; no engine/AudioRecord/worker startup sequence was emitted. A duplicate shell start was likewise rejected, so it did not create a second sequence, but this is not a successful duplicate-start runtime test. Enabling the Wake word detection setting inside the app is the remaining valid path for a human/device owner to start the non-exported service; it was not simulated or changed.

### Valid application-UID runtime smoke

The installed debug APK is debuggable, so a subsequent smoke used `run-as com.smartview.glassai` to invoke the normal service action as the application's own UID. This did not alter app data, grant a permission, or make the non-exported component externally accessible; it preserved the service's normal export and permission boundary while exercising its valid caller identity.

```powershell
adb shell run-as com.smartview.glassai am start-foreground-service --user 0 `
  -n com.smartview.glassai/.services.WakeWordService `
  -a com.smartview.glassai.START_WAKE_WORD
```

At `00:18:39`, filtered `WakeWordService` INFO logs contained exactly one each, in this order:

```text
Wake word engine initialized
Wake word AudioRecord initialized and started
Wake word listener worker started
```

The identical `START_WAKE_WORD` command was repeated, then observed for two seconds. Counts remained exactly `1 / 1 / 1`, proving the duplicate-start guard did not create a second engine, `AudioRecord`, or worker sequence.

The service was then stopped with the normal stop action under the same application UID:

```powershell
adb shell run-as com.smartview.glassai am start-service --user 0 `
  -n com.smartview.glassai/.services.WakeWordService `
  -a com.smartview.glassai.STOP_WAKE_WORD
```

After two seconds, `dumpsys activity services com.smartview.glassai | Select-String WakeWordService` returned no match, evidence that the service stopped and released its foreground microphone resources. This is a runtime lifecycle smoke only; it does not include spoken wake-word acceptance or threshold tuning.

## Commit and concerns

Documentation baseline commit: `43b1b93d7b25f8c7d3236ed6893bcda2cef004c1` (`docs: explain offline multilingual wake words`). Review-fix commit: `6bdd12684cbd29e61a91786217e39bd50dee8cdd` (`fix: instrument wake word listener startup`). Wrapper exit-code commit: `6859f24fc331f4eae062b067482cf88fa5b52ae3` (`fix: preserve Gradle wrapper exit codes`).

Remaining concern: approve ColorOS installation of `com.smartview.glassai.test` and rerun the filtered Task 3 `SherpaWakeWordEngineTest`. The valid runtime smoke now confirms one engine/AudioRecord/worker startup sequence, duplicate-start suppression, and stop cleanup; spoken-word acceptance and threshold tuning remain explicitly out of scope for Task 6.
