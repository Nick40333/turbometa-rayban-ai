# Alaya Voice Command Acceptance

## Scope and evidence rules

This record covers the five safe voice actions (`QUICK_VISION`, `LIVE_AI`,
`LEAN_EAT`, `WORD_LEARN`, and `LIVE_STREAM`) and the Alaya voice-session
requirements in `docs/superpowers/specs/2026-08-29-alaya-voice-command-router-design.md`.

Only commands with captured successful output are marked **automatic PASS**.
Phone-only checks remain **pending device** until they have an OPPO Reno8 5G
result and a real execution time. A blank time/result is intentional evidence
that the check has not been performed.

## Automated verification

| Check | Command / artifact | Status | Evidence |
| --- | --- | --- | --- |
| Wake-word asset integrity | `gradlew.bat verifyWakeWordAssets` | **Automatic PASS** | Included in the final clean Gradle run; task completed successfully. |
| JVM regression suite | `gradlew.bat testDebugUnitTest` | **Automatic PASS** | Included in the final clean Gradle run; task completed successfully. |
| Debug APK | `gradlew.bat assembleDebug` | **Automatic PASS** | Included in the final clean Gradle run; task completed successfully. |
| AndroidTest APK compilation | `gradlew.bat :app:assembleDebugAndroidTest` | **Automatic PASS** | The instrumentation APK, including `VoiceActionNavigationInstrumentedTest`, assembled successfully after unique route-root tag coverage was added. |
| Safe-action navigation instrumentation | Before every fresh Activity launch, the test grants required runtime permissions, then waits for the Home and non-exported receiver-ready tags. It broadcasts each safe enum action and waits for that action's unique root tag. | Pending device | Run through `connectedDebugAndroidTest`; `LIVE_STREAM` must expose its own tag while the unique RTMP root tag remains absent. |

## Device gate

| Gate | Status | Evidence / next action |
| --- | --- | --- |
| OPPO Reno8 5G is connected, authorized, and listed as `device` by `adb devices` | **BLOCKED_DEVICE** | A final check using `C:\\Users\\dell\\AppData\\Local\\Android\\Sdk\\platform-tools\\adb.exe devices` returned an empty device list. When it appears run `installDebug installDebugAndroidTest` followed by `connectedDebugAndroidTest`. |

## Manual OPPO Reno8 5G acceptance matrix

| Scenario | Procedure and expected result | Status | Execution time / result |
| --- | --- | --- | --- |
| Foreground, unlocked | Say “小乐，拍照识别”; it opens Quick Vision. | Pending device | — |
| Background, unlocked | With the app backgrounded, say “小乐，拍照识别”; the pending action opens Quick Vision or remains recoverable through the fallback path. | Pending device | — |
| Locked device deferral | Lock the phone, invoke a shortcut, unlock within 60 seconds; it runs only after unlock. Repeat after 60 seconds and confirm it is discarded. | Pending device | — |
| Five shortcuts | Verify Quick Vision, Live AI, LeanEat, WordLearn coming-soon, and Live Stream. Confirm Live Stream is not RTMP Stream. | Pending device | — |
| Normal Alaya two-turn conversation | Ask a non-shortcut question, hear the reply, then speak a second turn in the same session. | Pending device | — |
| Exit words | During a conversation say “退出” and “结束”; each ends the session and restores KWS. | Pending device | — |
| Inactivity timeout | After a valid turn and after a completed reply, verify that the 30-second timer resets; then verify silence ends the session. | Pending device | — |
| TTS self-trigger prevention | During reply playback, verify KWS and ASR do not treat TTS output as a user command. | Pending device | — |
| Alaya offline shortcut execution | Disconnect Alaya after ASR can return text; each local shortcut still executes and its tracking event is queued. | Pending device | — |
| Reconnect FIFO replay | Restore Alaya and verify queued tracking events replay once, in creation order. | Pending device | — |
| Quick Vision fallback | With Alaya Vision unavailable, run Quick Vision and confirm the configured provider fallback is used. | Pending device | — |
| Near-field “小乐” trials | Perform 20 near-field wake-word trials using the Task 8 baseline (`keywordsScore=2.0`, `keywordsThreshold=0.15`, `maxActivePaths=8`); record hit count and false triggers. | Pending device | — |
| Ambient false-trigger observation | Observe normal ambient audio for 10 minutes; record false-trigger count and conditions. | Pending device | — |

## Known limitation

Tracking currently sends structured `chat.send` Agent instructions. Therefore it
cannot guarantee persistence in the Alaya task center until Alaya exposes a
formal task API. Tracking success must never be treated as a prerequisite for
local shortcut execution.

## Device-run commands

```powershell
cd android
adb devices
./gradlew.bat installDebug installDebugAndroidTest
./gradlew.bat connectedDebugAndroidTest
```
