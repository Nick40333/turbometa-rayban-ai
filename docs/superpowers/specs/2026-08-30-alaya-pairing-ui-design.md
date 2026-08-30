# Alaya 配对入口设计

## 目标

为 TurboMeta Android 设置页增加可操作的 Alaya 配对入口，使用户可以扫描本地 Alaya 页面生成的二维码，或粘贴二维码原始内容，完成设备绑定并加密保存凭据。绑定成功后，“小乐”后续指令使用现有 `AlayaStreamingAsrClient`，不再因凭据为空播报“语言识别暂不可用”。

## 约束

- 面向中国网络环境，二维码解析不得依赖 Google Play 在线服务。
- 不在日志、UI 或测试输出中展示 device token。
- 复用现有 `AlayaPairingParser`、`AlayaPairingClient` 与 `EncryptedAlayaConnectionStore`，不复制协议逻辑。
- Debug 构建允许 RFC1918/loopback HTTP 本地网关；Release 继续拒绝明文 HTTP。
- 配对成功必须同步持久化；进程立即终止后凭据仍可读取。
- WakeWordService 每次 ASR 请求动态读取 store，因此配对后无需重启应用。

## 用户流程

设置页新增“Alaya 连接”分区和入口，副标题显示：

- `未连接`：没有完整凭据。
- `已连接 · <设备名>`：凭据完整。不得显示 token、instance ID 或完整网关 URL。

点击入口进入 Alaya 连接页：

1. 首选“扫描二维码”：打开应用内扫码页，识别 Alaya 配对二维码后立即校验内容。
2. 备用“粘贴配对内容”：从剪贴板或输入框读取二维码原始文本。
3. 解析成功后调用 `AlayaPairingClient.bind()`；显示连接中状态并禁止重复提交。
4. 成功后通过 `EncryptedAlayaConnectionStore.save()` 同步保存，返回“已连接”。
5. 失败时保留输入，显示可操作错误：二维码无效、网络不可达、配对码被拒绝、传输策略不允许。
6. 已连接状态提供“解除连接”，二次确认后清空凭据。

## 二维码实现

使用随 APK 打包的 ZXing 解码能力和应用内扫描 Activity，不调用 Google Code Scanner。扫码 Activity 只返回原始字符串，不解析、不联网；业务页面统一调用现有 parser/client，确保扫描与粘贴走同一安全路径。

相机权限按需申请；拒绝后仍可使用粘贴方式。扫码取消不改变现有连接状态。

## 组件

- `AlayaConnectionViewModel`：读取连接摘要、管理扫描/粘贴输入、执行 bind/clear、公开有限状态机。
- `AlayaConnectionScreen`：Compose UI，仅渲染状态与触发事件。
- `AlayaQrScannerActivity`：最小扫码边界，只返回原始 payload。
- `Navigation.kt`：注册 `alaya_connection` 路由。
- `SettingsScreen.kt`：增加入口和连接摘要。
- 现有 pairing/store：保持协议与加密存储唯一所有者。

状态机：`Disconnected`、`Binding`、`Connected(deviceName)`、`Error(message)`。`Binding` 期间忽略重复提交；页面重建时从 store 恢复真实状态。

## 错误处理

- parser 拒绝：不发网络请求。
- bind HTTP/协议失败：不覆盖已有有效凭据。
- save 失败：不得显示已连接。
- camera/扫码失败：回到连接页并保留原连接状态。
- 凭据不存在时 WakeWordService 保持当前可恢复提示；UI 明确引导先绑定 Alaya。

## 测试

- JVM：状态恢复、粘贴成功、无效 payload、bind 失败不覆盖旧凭据、成功同步保存、解绑、重复提交。
- JVM：扫描与粘贴 payload 进入同一 parser/bind 路径；敏感字段不进入展示状态。
- Android 编译/清单：扫码 Activity、相机权限、导航路由与设置入口。
- 真机：扫描本地二维码、确认加密凭据条目存在但不读取明文、唤醒“小乐”并完成一次 ASR、验证 Alaya 对话及任务记录。

## 不在本次范围

- 修改 Alaya `/remote/ws/glasses-asr` 服务端协议。
- 将 Google SpeechRecognizer 作为后备 ASR。
- 云端账号体系或跨设备同步凭据。
- 在 UI 显示或导出 device token。
