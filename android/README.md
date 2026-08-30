# TurboMeta Ray-Ban AI - Android

**Version 1.4.0**

Ray-Ban Meta 智能眼镜 AI 助手 Android 版本。

> **🎬 NEW: RTMP Live Streaming (Experimental) | RTMP 直播推流（实验性）**
>
> Push live video from Ray-Ban Meta glasses to **any RTMP-compatible platform** - YouTube Live, Twitch, Bilibili, Douyin, TikTok, Facebook Live, and more!
>
> 将 Ray-Ban Meta 眼镜的实时视频推送到**任意支持 RTMP 的直播平台** - YouTube Live、Twitch、B站、抖音、TikTok、Facebook Live 等！

## Features | 功能

### Live AI | 实时 AI 对话
- Real-time voice conversation with AI through Ray-Ban Meta glasses
- Supports Alibaba Qwen Omni and Google Gemini Live
- 通过 Ray-Ban Meta 眼镜与 AI 进行实时语音对话
- 支持阿里云通义千问 Omni 和 Google Gemini Live

### Quick Vision | 快速识图
- Take photos with glasses and get AI analysis
- Voice routing: **小乐 wakes the voice assistant**; ask it to analyze what you see to route into Quick Vision
- 用眼镜拍照并获取 AI 分析
- 语音路由：**小乐会唤醒语音助手**；再说“看看这是什么”等指令即可进入快速识图

### Multi-Provider Support | 多提供商支持
- **Vision API**: Alibaba Dashscope / OpenRouter (Gemini, Claude, etc.)
- **Live AI**: Alibaba Qwen Omni / Google Gemini Live
- **视觉 API**: 阿里云 Dashscope / OpenRouter (Gemini, Claude 等)
- **实时 AI**: 阿里云通义千问 Omni / Google Gemini Live

### 🎬 RTMP Live Streaming (Experimental) | RTMP 直播推流（实验性）
- Stream first-person view from glasses to any RTMP server
- Compatible with all major platforms: YouTube, Twitch, Bilibili, Douyin, TikTok, Facebook Live, etc.
- H.264 hardware encoding for smooth streaming
- Adjustable bitrate (1-4 Mbps)
- Real-time preview on phone
- 将眼镜的第一人称视角推流到任意 RTMP 服务器
- 兼容所有主流直播平台：YouTube、Twitch、B站、抖音、TikTok、Facebook Live 等
- H.264 硬件编码，流畅推流
- 可调节码率（1-4 Mbps）
- 手机实时预览

---

## ⚠️ Important Notes | 重要说明

### Offline Wake Word Detection | 离线唤醒词检测

The Android voice assistant includes the **小乐** wake word in the APK. Recognition runs entirely on the phone with the bundled bilingual model: it does not need an account, access key, custom model file, or network connection.

Android 语音助手内置 **小乐** 唤醒词。识别使用随应用发布的中英双语模型，完全在手机本地运行；不需要账号、Access Key、自定义模型文件或网络连接。

#### Enable and use | 启用与使用

1. In **Settings → Quick Vision**, turn on **Wake word detection**. / 在**设置 → 快速识图**中打开**唤醒词检测**。
2. Grant the microphone permission when Android asks. The service cannot listen without it. / Android 请求时授予麦克风权限；没有该权限服务无法监听。
3. Keep the foreground notification visible while listening. Say **小乐** to start the voice assistant, then speak a command such as “看看这是什么”. / 监听期间请保留前台服务通知；说出 **小乐** 唤醒语音助手，再说“看看这是什么”等指令。
4. Turn the switch off, or use the notification action, to stop microphone listening. / 关闭开关或使用通知操作即可停止麦克风监听。

#### Background, privacy, and power | 后台、隐私与功耗

- Listening uses the **phone microphone**, not the glasses microphone. It remains a foreground microphone service while the app is foregrounded, backgrounded, or the screen is locked, as long as Android permits it. / 监听使用**手机麦克风**，不是眼镜麦克风。在 Android 允许时，即使应用在后台或屏幕锁定，前台麦克风服务也会保持运行。
- Android displays a persistent foreground notification while the microphone is active. This is intentional and makes ongoing microphone use visible. / 麦克风启用时 Android 会持续显示前台服务通知；这是为了明确提示持续的麦克风使用。
- Offline recognition means audio is processed locally by the wake-word model. When a spoken command is routed to Quick Vision, the configured vision provider may process or receive the captured image according to its settings. / 离线识别意味着唤醒词音频仅由本地模型处理；语音指令被路由到快速识图后，仍会按应用中配置的视觉服务商设置处理或发送拍摄的图像。
- Continuous microphone use consumes battery. On ColorOS/OPPO devices, allow the app to run in the background and exclude it from battery optimization if the system stops listening; firmware policy can still limit background operation. / 持续使用麦克风会消耗电量。ColorOS/OPPO 设备如停止监听，请允许应用后台运行并将其排除在电池优化之外；系统固件策略仍可能限制后台运行。

### Google Gemini Live | Google Gemini Live

⚠️ **Not Fully Tested | 未完全测试**

- Google Gemini Live has not been fully tested due to limited access
- If you encounter issues, please provide feedback
- Google Gemini Live 由于条件限制未能完全测试
- 如遇问题，请反馈

---

## Release Notes | 更新日志

### v1.4.0 (2024-12-31)

#### New Features | 新功能

- **🎬 RTMP Live Streaming (Experimental) | RTMP 直播推流（实验性）**
  - Stream first-person view from Ray-Ban Meta glasses to any RTMP server
  - Works with all major live streaming platforms worldwide
  - H.264 hardware encoding with adjustable bitrate
  - Real-time preview on phone while streaming
  - Timestamp smoothing for stable frame rate
  - 将 Ray-Ban Meta 眼镜的第一人称视角推流到任意 RTMP 服务器
  - 兼容全球所有主流直播平台
  - H.264 硬件编码，支持码率调节
  - 推流时手机可实时预览
  - 时间戳平滑处理，帧率稳定

#### Supported Platforms | 支持的平台

- YouTube Live
- Twitch
- Bilibili (B站)
- Douyin (抖音)
- TikTok
- Facebook Live
- Any RTMP-compatible server (MediaMTX, nginx-rtmp, etc.)
- 任意支持 RTMP 的服务器（MediaMTX、nginx-rtmp 等）

---

### v1.3.0 (2024-12-31)

#### New Features | 新功能

- **Wake Word Detection | 唤醒词检测**
  - Offline wake-word entry for the voice assistant and command router
  - 支持通过离线唤醒词进入语音助手与指令路由

- **Vision Model Selection | 视觉模型选择**
  - Choose from multiple vision models
  - Alibaba: Qwen VL Flash/Plus/Max, Qwen 2.5 VL 72B
  - OpenRouter: Search and select from all available models
  - Filter by vision-capable models
  - 支持选择多种视觉模型
  - 阿里云: Qwen VL Flash/Plus/Max, Qwen 2.5 VL 72B
  - OpenRouter: 搜索并选择所有可用模型
  - 可筛选仅显示视觉模型

- **App Language | 应用语言**
  - Switch app interface language (System/Chinese/English)
  - Auto-syncs output language when switching
  - 切换应用界面语言（跟随系统/中文/英文）
  - 切换时自动同步输出语言

#### Improvements | 改进

- **Quick Vision Flow | 快速识图流程**
  - Optimized capture flow: TTS → Start stream → Capture → Stop stream → Analyze → TTS result
  - Added debounce for wake word (prevents multiple triggers)
  - 优化拍照流程：TTS → 启动流 → 拍照 → 停止流 → 分析 → TTS 结果
  - 添加唤醒词防抖（防止多次触发）

- **Bilingual Support | 双语支持**
  - Full English/Chinese translation for all UI elements
  - AI prompts follow output language setting
  - 所有界面元素支持中英文
  - AI 提示词跟随输出语言设置

- **Default Models | 默认模型**
  - Alibaba: qwen-vl-flash (fast response)
  - OpenRouter: google/gemini-2.0-flash-001
  - 阿里云: qwen-vl-flash（快速响应）
  - OpenRouter: google/gemini-2.0-flash-001

#### Bug Fixes | 修复

- Fixed language switching not taking effect
- Fixed hardcoded Chinese strings in various screens
- Fixed Live AI reconnection issues
- 修复语言切换不生效的问题
- 修复多处界面硬编码中文
- 修复 Live AI 重连问题

---

## Setup | 配置

### API Keys | API 密钥

1. **Alibaba Dashscope** (for Vision & Live AI)
   - Get API Key: https://help.aliyun.com/zh/model-studio/get-api-key

2. **OpenRouter** (for Vision with various models)
   - Get API Key: https://openrouter.ai/keys

3. **Google AI Studio** (for Gemini Live)
   - Get API Key: https://aistudio.google.com/apikey

---

## Requirements | 要求

- Android 12 (API 31) or higher
- Ray-Ban Meta glasses paired via Meta View app
- Android 12（API 31）或更高版本
- 通过 Meta View 应用配对的 Ray-Ban Meta 眼镜

---

## Build | 构建

Run commands from `android/` with JDK 17 installed and `JAVA_HOME` pointing to that JDK. / 请在 `android/` 目录中执行命令，并安装 JDK 17、将 `JAVA_HOME` 指向该 JDK。

```bash
# macOS/Linux: debug build
./gradlew assembleDebug

# macOS/Linux: release build
./gradlew assembleRelease
```

```powershell
# Windows: debug build
.\gradlew.bat assembleDebug

# Windows: release build
.\gradlew.bat assembleRelease
```

### Offline wake-word verification | 离线唤醒词验证

From `android/`, use the checked-in Gradle wrapper to run the complete wake-word verification before distributing a debug APK:

```powershell
.\gradlew.bat verifyWakeWordAssets testDebugUnitTest connectedDebugAndroidTest assembleDebug --no-daemon --no-configuration-cache
```

```bash
./gradlew verifyWakeWordAssets testDebugUnitTest connectedDebugAndroidTest assembleDebug --no-daemon --no-configuration-cache
```

`connectedDebugAndroidTest` requires an authorized Android device. The universal debug APK is produced at `app/build/outputs/apk/debug/app-universal-debug.apk`; the arm64 build is `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`.

---

## Feedback | 反馈

If you encounter any issues, especially with:
- Google Gemini Live (not fully tested)
- Wake word detection
- Language switching

Please report issues or provide feedback.

如遇到任何问题，特别是：
- Google Gemini Live（未完全测试）
- 唤醒词检测
- 语言切换

请反馈问题或提供建议。

---

## License

MIT License
