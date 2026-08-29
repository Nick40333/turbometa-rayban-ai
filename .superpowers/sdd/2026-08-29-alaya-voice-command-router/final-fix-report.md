# Alaya Voice Command Router — Final Fix Wave Report

日期：2026-08-29

分支：`codex/alaya-glasses-mic-probe`

工作区：`T:\`

## 结论

最终审查列出的 C1、I1–I7、全部 minor 与 cleartext/device-risk 构建项均已实现，并按 RED→GREEN 增补 focused 单元测试。最终 Android 全量单元测试、唤醒词资产校验、Debug APK 和 AndroidTest APK 构建全部通过。当前 ADB 没有连接设备，因此未运行或伪造 connected instrumentation；真机风险见文末。

## 修复明细

### C1 — 跟踪失败分类、无限期暂态保留与 READY 补报

- `GatewayProtocolError` 与新增的 `GatewayValidationError` 是仅有的永久失败类型。
- `GatewayDisconnected`、`GatewayClosed`、请求超时、not-ready、网络异常以及其他非类型化运行时错误全部按暂态处理。
- 暂态事件不再耗尽；重试节奏为 1s、2s、4s、8s、16s，随后无限期保持 16s 封顶。
- Gateway 从非 READY 转为 READY 时会取消已有定时退避并立即按 FIFO replay。
- 永久协议/validation 失败在允许的五次计划重试后才跳过队首；跳过前把经过脱敏的事件和失败分类写入独立本地失败记录（最多 200 条）。
- 增加离线超过 31 秒、READY 后立即 FIFO 补报两条事件的回归测试。

### I1 — 受控解锁恢复与真实 pending 生命周期

- `VoiceActionDispatcher` 只在存在待解锁 action 时动态注册 `ACTION_USER_PRESENT` 系统广播观察器，完成、替换或过期后注销；未添加 manifest receiver。
- 解锁后以原 action + commandId 安全启动 host；后台 activity 启动失败时使用同 commandId 的通知 fallback。
- pending unlock 不再被 runtime 直接转换成 `TimeoutElapsed`；会话取消 30 秒计时并等待真实导航 ACK，或 dispatcher 的 60 秒 action expiry。
- action expiry 由主线程 Handler 独立调度，即使 Activity 不恢复也会产生 FAILED 并释放会话。

### I2 — 唯一 Alaya 重试所有者

- `AlayaConversationClient` adapter 继续只对类型化 `GatewayDisconnected` 执行一次 reconnect + resend。
- coordinator/runtime 收到类型化 Failed 后直接结束本轮，不再重新 connect 或整体重发。
- timeout 不 reconnect、不 resend。
- 组合回归测试验证断线场景 `send()` 入口 1 次、`chat.send` 最多 2 次、reconnect 1 次；timeout 场景 `chat.send` 1 次、reconnect 0 次。

### I3 — 独立 ASR unavailable 事件

- 新增 `PhoneCaptureEvent.AsrUnavailable` 与缺少凭证时的明确 ASR unavailable 异常。
- ASR 调用异常只产生 `AsrUnavailable`，不再落入外层手机麦克风错误分支，也不会触发 `stopSelf()`。
- runtime 播放“语音识别暂不可用”，待 TTS terminal 后结束 session、释放 gate、恢复 KWS。
- 手机 `AudioRecord` 自身异常仍保持 `PhoneMicrophoneUnavailable` 语义。

### I4 — commandId 结果通道与导航 phase

- 新增应用级、进程内、buffered `VoiceActionOutcomeBus`，所有结果包含 commandId、sessionId、action、phase、summary。
- dispatcher 为每个 action 生成 UUID commandId；REQUESTED、STARTED、SUCCEEDED、FAILED、CANCELLED 全部沿同一 commandId 进入 tracker。
- STARTED 只在导航 host 实际消费 pending action 的 ACK 点产生，紧接着写 SUCCEEDED；不是在 activity 启动请求时提前写。
- action 替换写 CANCELLED，action 过期写 FAILED。
- WordLearn 回归测试覆盖 REQUESTED → STARTED → SUCCEEDED 的完整 phase 与一致 commandId。
- `MainActivity` 外部 intent 和应用内广播都必须精确匹配当前 pending action + commandId；不匹配时既不创建 pending，也不写 tombstone。

### I5 — 前台通知流式展示

- 新增 `VoiceSessionNotificationPresenter`，把 Alaya delta 聚合到已有 foreground notification。
- 更新至少间隔 250ms，文本最多 120 字，展示最新尾部；长于 200 字的流不会冻结在旧内容。
- 复用 token、Bearer、JWT、API key、data URI、长 base64 脱敏规则。
- Done 后展示最终文本，TTS terminal、失败、session end/close 时清理并恢复 listening 文案。
- 未增加全屏 UI。

### I6 — Wake/LiveAI 应用级音频所有权

- 新增应用级 `VoiceAudioOwnershipController` 和串行 `LiveAiMicrophoneRoute`。
- Omni 与 Gemini 两个手机录音入口都必须先等待 wake `AudioRecord` 完整停止，再打开 provider recorder。
- LiveAI 接管前会结束残留 voice session 并取消正在播放的 voice TTS，避免 TTS 自触发和录音重叠。
- provider recorder 停止后才释放 ownership；唤醒开关仍 enabled 时异步恢复 KWS，否则保持 STOPPED。
- 新增 `PAUSED_FOR_LIVE_AI` 实际状态与中英文设置说明。
- 单元测试验证 Omni/Gemini 均遵循 `wake.pause → provider.start → provider.stop → wake.resume`，重复 start/stop 不产生第二个 recorder。

### I7 — QuickVision Alaya/OkHttp 资源释放

- `QuickVisionService` 显式持有创建 gateway 的 `OkHttpClient`。
- 新增并发安全、幂等的 `QuickVisionAlayaResources`，依次关闭 gateway、evict connection pool、shutdown dispatcher executor；单项失败不跳过后续释放。
- capture coroutine 的 `finally` 在 `NonCancellable + IO` 中关闭资源；`onDestroy` 先取消业务 scope，再等待同一个幂等 close。
- 并发/重复 close 测试确认每项资源只释放一次。

### Minor 与安全项

- 退出词复用 `normalizeVoicePhrase`，支持唤醒词前缀和中文/英文标点。
- 首次 NoSpeech 播放“没有听清”并恢复 command capture；第二次才结束会话。
- 更新中英文 strings 与 Android README：`小乐` 唤醒语音助手/指令路由，不再宣称直接触发快速识图。
- release manifest 使用 `usesCleartextTraffic=false` 和 release network security config；配对解析器默认策略也拒绝包括私网/loopback 在内的所有 HTTP。
- debug manifest 通过单独 `network_security_config_debug.xml` 明确允许本地开发 cleartext；解析器仍要求显式 `LOCAL_DEBUG` 且仅接受 loopback/RFC1918 IPv4，公开 HTTP 继续拒绝。
- 增加配对策略、manifest/config 与 Alaya 日志 source-contract 测试；生产日志不得插入 pairing code 或 device token。
- 实际合并产物核验：release manifest 为 `network_security_config` + `usesCleartextTraffic=false`；debug manifest 为 `network_security_config_debug` + `usesCleartextTraffic=true`。

## TDD 与验证证据

所有新增行为先由失败测试固定，再实现至通过。主要 RED 包括：不存在的永久失败记录/READY immediate replay、解锁结果总线、ASR unavailable、通知长流最新尾部、Omni/Gemini ownership、QuickVision 幂等资源 owner、release-secure 配对策略以及新版唤醒文案。

最终 fresh verification：

1. 相关 focused：18 个核心测试类组合运行，`BUILD SUCCESSFUL`。
2. `./gradlew.bat testDebugUnitTest`：41 suites，251 tests，0 failures，0 skipped，`BUILD SUCCESSFUL`。
3. `./gradlew.bat verifyWakeWordAssets --rerun-tasks`：校验实际执行，`BUILD SUCCESSFUL`。
4. `./gradlew.bat assembleDebug`：arm64-v8a、armeabi-v7a、universal Debug APK 均生成，`BUILD SUCCESSFUL`。
5. `./gradlew.bat assembleDebugAndroidTest`：AndroidTest APK 生成，`BUILD SUCCESSFUL`。
6. `./gradlew.bat processReleaseMainManifest`：release 合并清单生成，`BUILD SUCCESSFUL`；合并属性实测为 cleartext false。
7. `git diff --check`：无 whitespace error（仅 Windows 行尾转换提示）。
8. `adb devices -l`：设备列表为空；未运行 connected tests，也未声称通过真机验证。

生成物：

- `android/app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`
- `android/app/build/outputs/apk/debug/app-armeabi-v7a-debug.apk`
- `android/app/build/outputs/apk/debug/app-universal-debug.apk`
- `android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk`

## 仍需真机验证的风险

1. ColorOS/目标 Android 版本在锁屏与后台状态下对 `ACTION_USER_PRESENT`、background activity launch、通知 permission/fallback 的实际 OEM 行为。
2. 真实手机上 Wake KWS 与 Omni/Gemini Live 的 `AudioRecord` 释放/重建时序、蓝牙 SCO 切换、音频焦点及扬声器回声；代码和 JVM 测试已保证 ownership 顺序，但无法代替音频硬件验证。
3. 真机 TTS engine 初始化/terminal callback、ASR 网络中断与麦克风权限撤销后的语音提示、gate release、KWS 恢复。
4. Ray-Ban/Meta DAT 真机的 QuickVision 重复启动/销毁、相机 stream finally、Alaya socket/pool 线程回收。
5. 真实 Alaya Gateway 离线超过 31 秒再 READY 后的端到端 FIFO 补报，以及协议端真实 validation error 的永久失败记录。
6. release APK 在真实设备对私网 HTTP 的平台级拒绝，以及 debug 本地 LAN 配对；合并清单与 parser 单元测试已验证配置/策略，但当前无设备可执行网络栈验证。
