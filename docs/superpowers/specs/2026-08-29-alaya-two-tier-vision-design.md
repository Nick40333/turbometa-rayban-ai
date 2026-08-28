# Alaya Two-Tier Vision Integration Design

## Goal

Connect TurboMeta Android and Ray-Ban Meta glasses to Alaya through the existing Alaya device-pairing and Gateway protocols. Preserve a fast one-shot vision path while adding an Alaya Agent path for memory, tools, skills, OpenClaw, and multi-turn tasks.

## Scope

This design covers Android only. Ray-Ban Meta remains connected through the Meta DAT SDK; Alaya never pairs directly with the glasses. The existing local “小乐” sherpa model, foreground-service lifecycle, camera capture, result storage, and Android TTS remain the hardware and presentation layer; the foreground audio source changes to the confirmed glasses HFP/SCO input.

The first delivery includes:

- Alaya QR pairing and encrypted device-token storage.
- Gateway WebSocket v3 connection and reconnect behavior.
- Continuous Ray-Ban Meta microphone input through Android Bluetooth HFP/SCO: local sherpa-onnx wake detection and post-wake Alaya streaming ASR share the same glasses-origin audio stream.
- Three user-selectable routing modes: automatic, always fast, and always Alaya.
- Level 1 direct Alaya vision.
- Level 2 Alaya Agent processing with conversation continuity.
- Automatic fallback to the existing TurboMeta vision provider.
- Connection and pairing settings.
- Automated tests and device acceptance tests.

Realtime RTC voice, continuous video upload, Android Node reverse commands, and changes to glasses firmware are outside this delivery.

The phone microphone is not used by this feature. Both local “小乐” detection and the command following the wake word must originate from the confirmed Ray-Ban Meta HFP/SCO input.

## System Architecture

```text
Ray-Ban Meta
    │ Meta DAT SDK: camera, connection, audio output
    ▼
TurboMeta Android
    ├── glasses microphone: Bluetooth HFP/SCO continuous PCM input
    │    ├── local sherpa-onnx wake word (“小乐”)
    │    └── post-wake Alaya ASR command capture
    ├── QuickVisionService capture and TTS lifecycle
    ├── VisionTierRouter
    │    ├── Level 1: Alaya glasses.vision
    │    └── Level 2: glasses.vision → chat.send(channel=glasses)
    ├── AlayaGatewayClient
    └── existing VisionAPIService fallback
             │
             ▼
Alaya remote Gateway / tunnel
             │
             ▼
Local Alaya instance on the user's computer
```

Alaya integration is a separate client and routing subsystem. It must not be implemented as another `VisionAPIService` provider because Gateway streaming events, conversation IDs, pairing, reconnect behavior, and Agent approvals do not fit the existing stateless vision-provider abstraction.

## Component Boundaries

### AlayaPairingClient

Responsibilities:

- Parse an Alaya pairing QR URL.
- Accept only a valid pairing URL containing a non-empty one-time `code`.
- Derive and validate the public Gateway base URL from the pairing URL.
- Exchange the code through `POST /pair/bind`.
- Return `device_token`, `instance_id`, `device_name`, and `created_at`.
- Never log the pairing code or device token.

Pair request:

```json
{
  "code": "one-time-code",
  "device_name": "TurboMeta Android"
}
```

### AlayaCredentialStore

Responsibilities:

- Store the public Gateway base URL, device token, instance ID, device name, and pairing timestamp.
- Encrypt the device token with Android Keystore-backed storage.
- Clear credentials when the server rejects the token as revoked or invalid.
- Expose only redacted connection metadata to UI and logs.

### AlayaGatewayClient

Responsibilities:

- Connect to `/remote/ws/v3?device_token=<token>` using the paired public Gateway URL.
- Receive `connect.challenge` and send the v3 `connect` request.
- Include a persistent local UUID as `localDeviceId` and identify the client as `TurboMeta Android`.
- Correlate request and response frames by numeric request ID.
- Dispatch `chat` streaming events by conversation and request lifecycle.
- Reconnect with bounded exponential backoff.
- Reject pending operations deterministically on timeout or terminal disconnect.
- Prevent an operation from being automatically replayed after reconnect, because an Agent tool call may not be idempotent.

Successful connection is not merely an open socket. The client must receive `hello-ok` and verify that the advertised method list contains both `glasses.vision` and `chat.send`.

### VisionTierRouter

Inputs:

- User routing preference: `AUTO`, `FAST`, or `ALAYA_AGENT`.
- Recognized user utterance.
- Pairing and Gateway availability.

Rules:

- `FAST` always selects Level 1.
- `ALAYA_AGENT` always selects Level 2.
- `AUTO` selects Level 2 for expressions requiring memory, search, comparison, planning, reminders, execution, continued analysis, or prior context.
- `AUTO` selects Level 1 for one-shot description, OCR, color, object, environment, and food-identification requests.
- Ambiguous requests default to Level 1 for latency and reliability.
- If Alaya is unavailable, routing returns the existing provider fallback rather than blocking capture.

The initial routing rules are deterministic and locally testable. Server-side `glasses.intent` may be introduced later as an optional refinement, but it must not add a required network round trip before every quick recognition.

### GlassesWakeAndCommandCapture

Responsibilities:

- Reuse the existing `BluetoothAudioManager`, select the Ray-Ban Meta HFP/SCO communication device, and confirm that Android reports the Bluetooth communication device before opening `AudioRecord`.
- Keep a foreground-service-owned mono PCM16 stream from the confirmed glasses input while wake detection is enabled.
- Feed that stream to sherpa-onnx locally until “小乐” is detected.
- Preserve a short pre-roll/ring buffer and, after detection, route subsequent glasses audio to Alaya ASR without switching microphone devices.
- Capture mono PCM16 from `AudioRecord` with `MediaRecorder.AudioSource.VOICE_COMMUNICATION` at 16 kHz.
- Stream binary PCM frames to `/remote/ws/glasses-asr?device_token=<token>` after sending the JSON configuration frame.
- Stop on the first final ASR result, explicit cancellation, 1.2 seconds of trailing silence after speech, or an 8-second overall deadline.
- Pause capture during TTS to prevent self-wake. After TTS, re-confirm or reacquire the glasses HFP/SCO route and resume local wake detection.

The Meta DAT camera SDK 0.4.0 does not supply this audio stream. “Glasses microphone” means Android routes `AudioRecord` through the paired Ray-Ban HFP/SCO input. If the route cannot be confirmed, the service reports “眼镜麦克风不可用” and does not start wake detection. It must not silently capture from the phone microphone.

This approximates Meta's interaction state machine but not Meta's private low-power implementation. Meta's native wake detector can run inside the glasses audio DSP; DAT does not expose custom DSP wake-model deployment. TurboMeta therefore incurs continuous Bluetooth and Android foreground-service cost.

ASR configuration frame:

```json
{
  "language": "zh",
  "sample_rate": 16000,
  "session_id": "local-operation-id"
}
```

After the configuration frame, the client sends PCM as binary WebSocket frames and sends `{"action":"stop"}` when local end-of-speech is reached. Partial text may be shown for diagnostics, but routing uses only the final ASR text.

### AlayaVisionService

Level 1 request:

```json
{
  "type": "req",
  "id": 10,
  "method": "glasses.vision",
  "params": {
    "text": "请描述我眼前看到的内容",
    "image": "JPEG_BASE64_WITHOUT_DATA_URI_PREFIX",
    "format": "jpeg",
    "mode": "general"
  }
}
```

Level 1 returns the direct vision text. TurboMeta stores the recognition record and reads it with Android TTS.

Level 2 first performs the same vision request, then sends a grounded Agent message:

```json
{
  "type": "req",
  "id": 11,
  "method": "chat.send",
  "params": {
    "text": "用户问题：记住这是我的药盒\n视觉上下文：桌上有一个白色药盒，标签写着……\n请基于视觉上下文处理用户请求，不要声称看到了上下文之外的内容。",
    "channel": "glasses",
    "sessionId": ""
  }
}
```

The service accumulates `chat` events whose payload type is `text_delta`, and completes on `done`. It returns and persists the server conversation ID. Follow-up Agent operations reuse that conversation ID.

The Base64 image is not sent again through `chat.send`. Only the visual description and original utterance are sent to the Agent, reducing payload size and preventing conflicting double analysis.

### VisionFallbackService

Responsibilities:

- Invoke the existing `VisionAPIService` with the current quick-vision prompt.
- Preserve existing Alibaba Cloud or OpenRouter configuration.
- Mark the result as a fallback result for UI and diagnostics.
- Never attach the Alaya device token to provider requests.

## End-to-End Flows

### Pairing

1. The user opens Alaya's “配对设备” page on the computer.
2. TurboMeta scans the QR code.
3. TurboMeta extracts the pairing URL and one-time code.
4. TurboMeta calls `POST /pair/bind` with device name `TurboMeta Android`.
5. Credentials are written to encrypted storage.
6. TurboMeta connects to `/remote/ws/v3`, completes the challenge handshake, and verifies required methods.
7. The settings screen shows the bound instance and connected state.

The one-time pairing code is not retained after the bind request.

### Level 1: Fast Vision

1. The glasses HFP/SCO audio stream feeds local sherpa-onnx, which detects “小乐”.
2. The same glasses-origin stream continues into Alaya streaming ASR for the spoken command. No speech defaults to “看看这是什么”.
3. TurboMeta captures one JPEG frame through Meta DAT.
4. The router selects Level 1.
5. `glasses.vision` receives the user's question and compressed image.
6. TurboMeta stores the response and reads it through Android TTS.
7. Capture pauses during TTS; glasses-microphone wake listening resumes only after TTS completion and route confirmation.

### Level 2: Alaya Agent

1. Local sherpa-onnx detects “小乐” from the continuous glasses HFP/SCO stream.
2. The same stream supplies the command to Alaya streaming ASR.
3. TurboMeta captures one JPEG frame.
4. The router selects Level 2.
5. `glasses.vision` produces a grounded visual description.
6. TurboMeta combines the original utterance and description and sends `chat.send` with `channel="glasses"`.
7. TurboMeta receives streaming `text_delta` events and a terminal `done` event.
8. The conversation ID is retained for follow-up requests.
9. The final answer is stored and read through Android TTS, after which glasses-microphone wake detection resumes.

### Degradation

- Not paired, offline, handshake failure, or Level 1 timeout: call the existing vision provider and announce that Alaya is unavailable and quick vision was used.
- Glasses HFP/SCO input unavailable: report “眼镜麦克风不可用”, do not substitute the phone microphone, and keep wake detection disabled until the glasses route is restored.
- ASR returns no final speech before the deadline: use “看看这是什么” and continue through Level 1.
- Level 2 vision succeeds but Agent processing fails: read the Level 1 visual description instead of failing the whole request.
- Invalid or revoked token: disconnect, erase the invalid credentials, retain normal quick vision, and request pairing again.
- Partial Agent text followed by failure: do not present partial text as a completed tool result. If a complete Level 1 description exists, read that description.

## Timeouts and Reconnect

- Level 1 vision request timeout: 15 seconds.
- Glasses audio-route timeout: 5 seconds.
- Post-wake command capture deadline: 8 seconds.
- Level 2 first event timeout: 20 seconds.
- Level 2 overall timeout: 60 seconds.
- Pairing and connection tests must use explicit bounded timeouts.
- WebSocket reconnect uses bounded exponential backoff with jitter.
- Non-idempotent Agent requests are never replayed automatically after reconnect.
- Every request has one unique monotonically increasing ID within the client process.

## Image Handling

- Capture only on demand in this delivery; do not continuously upload frames.
- Encode JPEG at quality 70–85.
- Limit the longest edge to 1080 pixels before Base64 encoding.
- Strip any `data:image/...;base64,` prefix before sending `glasses.vision`.
- Follow the existing TurboMeta gallery preference for local storage.
- Do not persist images in Alaya specifically for this feature.

## Settings UX

Add an “Alaya连接” section containing:

- Pair new device.
- Bound instance name and connection state.
- Last successful connection time.
- Test connection.
- Re-pair and remove local binding.
- Work mode: automatic, fast vision, or Alaya intelligent.
- Automatic fallback toggle, enabled by default.

The connection test must report separately:

- Gateway network reachability.
- Authentication success.
- Protocol handshake success.
- Availability of `glasses.vision` and `chat.send`.

## Security

- Device tokens, pairing codes, and complete pairing URLs must never be logged.
- Device tokens must not be stored in ordinary SharedPreferences.
- Remote hosts require HTTPS/WSS. Cleartext HTTP/WS is allowed only for explicit private or loopback IP ranges during local development.
- The Alaya token must never be forwarded to Alibaba Cloud, OpenRouter, or other model providers.
- A server-side token revocation invalidates the local pairing state.
- Agent approval events for sensitive operations must be surfaced to the user. TurboMeta must never automatically approve sending messages, deleting data, purchases, payments, or other externally consequential actions.

## Testing Strategy

### Unit Tests

- Pairing URL parsing accepts valid Alaya URLs and rejects missing codes, unsupported schemes, and untrusted cleartext remote hosts.
- Credential storage never exposes raw tokens through display models or diagnostics.
- The router selects Level 1, Level 2, or fallback for every routing mode and representative utterance.
- Gateway frame parsing handles challenge, hello, success, error, `text_delta`, and `done` frames.
- Request IDs correlate concurrent responses correctly.
- Level 2 prompt composition preserves the original question and labels visual context as untrusted observed content.
- Each degradation branch returns the specified user-visible result.

### Integration Tests

- A fake WebSocket Gateway exercises challenge/connect and required-method verification.
- Level 1 completes from a simulated `glasses.vision` response.
- Level 2 accumulates streamed deltas and retains the conversation ID.
- Disconnect and timeout fail pending operations without replaying them.
- Invalid-token response clears pairing state.
- Alaya failure invokes the existing vision service exactly once.
- Wake detection receives PCM only after the glasses HFP/SCO input is confirmed.
- An unavailable glasses input never opens a phone-microphone wake or command recorder.
- Streaming ASR sends the 16 kHz configuration before binary PCM and returns final text for routing.

### Device Acceptance

1. “小乐，看看这是什么” returns a Level 1 answer and reads it aloud.
2. “小乐，记住这是我的药盒” enters Level 2 and produces an Alaya conversation result.
3. A follow-up uses the same conversation ID.
4. With Alaya offline, existing provider vision still works and the fallback is announced.
5. Revoking the phone from Alaya forces re-pairing without breaking ordinary quick vision.
6. A sensitive Agent action presents an approval UI and does not run without explicit approval.
7. Wake-word listening does not retrigger while capture, Agent processing, or TTS is active.
8. Covering or moving the phone during wake and command speech does not change recognition input; disconnecting HFP reports “眼镜麦克风不可用” instead of recording from the phone.

Before full feature integration, the target OPPO Reno8 and Ray-Ban Meta Gen 2 must pass a feasibility gate: 10 minutes of screen-off glasses-microphone wake listening, repeated wake/command capture, and at least 10 concurrent DAT camera operations without audio-route fallback, critical stream failure, or unacceptable frame collapse. The gate records phone/glasses battery change and the selected Android communication-device type. Failure stops the implementation before Agent integration and is reported as a hardware/firmware limitation.

## Definition of Done

- All automated tests described above pass.
- Debug and release Android builds complete.
- A real Ray-Ban Meta device passes the eight acceptance cases.
- No raw Alaya token appears in Logcat during pairing, connection, requests, failures, or unpairing.
- Existing direct vision, glasses connection, wake-word detection, recognition history, and TTS behavior remain functional.
