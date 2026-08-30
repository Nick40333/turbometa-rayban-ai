# Changelog

## [Unreleased]

### Alaya voice command routing
- Added verification coverage for package-scoped safe voice-action navigation across Quick Vision, Live AI, LeanEat, WordLearn, and Live Stream. The instrumentation path grants runtime permissions before launch and waits on unique Compose route-root tags; Live Stream is explicitly kept separate from the RTMP root.
- Added an OPPO Reno8 5G acceptance matrix covering foreground/background routing, lock deferral, session lifecycle, offline replay, provider fallback, and wake-word measurements.

### Known limitation
- Tracking uses `chat.send` Agent instructions and cannot guarantee task-center persistence until Alaya exposes a formal task API.

## [1.0.0] - 2024-12-27

### 新功能
- **Live AI**: 实时语音对话，支持阿里云百炼 Omni Realtime API
- **LeanEat**: 食物拍照营养分析
- **直播预览**: 眼镜摄像头实时画面
- **对话记录**: 自动保存对话历史
- **中文本地化**: 完整的中文界面支持

### 技术特性
- 集成 Meta Wearables DAT SDK v0.3.0
- 基于 Jetpack Compose + Material 3 构建
- 支持 Android 8.0+ (API 26+)
- 相机权限检查（匹配 SDK 示例流程）
- 正确的 Session 生命周期管理

### 已知问题
- 直播推流功能尚未完成
- 实时翻译功能开发中
- WordLearn 功能开发中
