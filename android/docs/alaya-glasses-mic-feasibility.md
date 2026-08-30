# Alaya 眼镜麦克风可行性验收

## 目标设备

- 手机：OPPO Reno8 5G / ColorOS 14
- 眼镜：Ray-Ban Meta Gen 2
- 输入硬性要求：`AudioDeviceInfo.TYPE_BLUETOOTH_SCO`
- 禁止：任何手机麦克风回退

## 操作

1. 先在 TurboMeta 主页确认眼镜已通过 Meta DAT 注册并连接。
2. 用 ADB 启动调试页：
   `adb shell am start -n com.smartview.glassai/.diagnostics.GlassesMicProbeActivity`
3. 点击“启动眼镜麦克风探针”，确认 route 是 Bluetooth SCO；否则立即停止。
4. 每轮先点“开始一次小乐测试”，再对眼镜说“小乐”。若未识别，长按该按钮记录一次失败。
5. 点“执行一次眼镜相机测试”至少 10 次。
6. 熄屏后继续至少 10 分钟，期间完成至少 10 次唤醒和 10 次相机操作。

## 通过标准

- [ ] 持续 10 分钟，路由始终为 Bluetooth SCO
- [ ] 唤醒成功率至少 9/10
- [ ] 相机成功至少 10/10
- [ ] 严重流错误为 0，意外输入变化为 0
- [ ] 拍摄窗口无持续低于 10 fps 的崩塌

## 实测记录

| 项目 | 数值 |
|---|---|
| 时间 | 2026-08-29 10:24–10:26 CST |
| 固件 / App 构建 | 眼镜 279.1.0.23.164 / `codex/alaya-glasses-mic-probe` Debug |
| Android / 手机 | ColorOS 14 / OPPO Reno8 5G |
| 蓝牙配置 | A2DP `CONNECTED`，Headset/HFP `CONNECTED`，活动设备 `RB Meta 0121` |
| 现代路由请求 | `setCommunicationDevice(TYPE_BLUETOOTH_SCO)` 返回成功，但系统未应用 |
| ColorOS 兼容路由 | `startBluetoothSco()` + `isBluetoothScoOn=true` 仍未建立 SCO |
| 实测 route type | 活动输出仍为 `bt_a2dp`；期望的 `bt_sco` 未激活 |
| 系统证据 | `Computed Preferred communication device: null`; `Applied Preferred communication device: null`; `mScoAudioState: SCO_STATE_INACTIVE` |
| 持续时间 | 0（路由门禁失败后立即终止） |
| 唤醒成功 / 尝试 | 0/0（未允许打开手机麦克风回退） |
| 相机成功 / 尝试 | 0/0（无法进入眼镜麦克风并发阶段） |
| 严重流错误 | 0（未启动流） |
| 意外输入变化 | 0（路由初始门禁失败） |
| 手机电量变化 | 未测（门禁失败） |
| 眼镜电量变化 | 未测（门禁失败） |
| 结论 | **FAIL**：当前 OPPO/ColorOS + 眼镜固件组合不允许 TurboMeta 在非通话场景建立可验证的 HFP/SCO 麦克风链路 |

## 门禁决策

本轮不进入 Alaya Task 1。原因不是 DAT 配对失败：DAT 页面与 Bluetooth Headset Profile 都显示眼镜已连接；失败点是 Android 通信音频路由无法应用 SCO。为遵守“绝不使用手机麦克风”的要求，探针在创建 `AudioRecord` 之前终止。
