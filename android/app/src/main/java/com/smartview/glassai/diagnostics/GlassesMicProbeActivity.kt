package com.smartview.glassai.diagnostics

import android.Manifest
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.meta.wearable.dat.camera.startStreamSession
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.smartview.glassai.BuildConfig
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class GlassesMicProbeActivity : ComponentActivity() {
    private lateinit var status: TextView
    private var probe: GlassesMicProbe? = null
    private val deviceSelector = AutoDeviceSelector()

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.values.all { it }) startProbe() else status.text = "需要录音和蓝牙连接权限；不会回退到手机麦克风。"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.DEBUG) {
            finish()
            return
        }
        Wearables.initialize(this)
        status = TextView(this).apply { textSize = 16f }
        val start = Button(this).apply {
            text = "启动眼镜麦克风探针"
            setOnClickListener {
                permissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT))
            }
        }
        val wakeAttempt = Button(this).apply {
            text = "开始一次小乐测试"
            setOnClickListener { probe?.beginWakeAttempt() }
            setOnLongClickListener { probe?.finishPendingWakeAttemptAsMiss(); true }
        }
        val camera = Button(this).apply {
            text = "执行一次眼镜相机测试"
            setOnClickListener { runCameraAttempt() }
        }
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(32, 64, 32, 32)
                addView(status)
                addView(start)
                addView(wakeAttempt)
                addView(camera)
            },
        )
        render(null, "尚未启动")
    }

    private fun startProbe() {
        probe?.close()
        probe = GlassesMicProbe(this) { report -> runOnUiThread { render(report) } }
        probe?.start()?.onFailure { render(null, it.message ?: "启动失败") }
    }

    private fun runCameraAttempt() {
        val activeProbe = probe ?: return
        lifecycleScope.launch {
            var critical = false
            val success = runCatching {
                check(deviceSelector.activeDevice(Wearables.devices).first() != null) { "没有已连接眼镜" }
                val session = Wearables.startStreamSession(
                    this@GlassesMicProbeActivity,
                    deviceSelector,
                    StreamConfiguration(videoQuality = VideoQuality.MEDIUM, 24),
                )
                try {
                    var frames = 0
                    var firstFrameAt = 0L
                    var lastFrameAt = 0L
                    withTimeout(8_000) {
                        session.videoStream.take(FRAMES_PER_CAMERA_ATTEMPT).collect {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (frames == 0) firstFrameAt = now
                            lastFrameAt = now
                            frames++
                        }
                    }
                    check(frames == FRAMES_PER_CAMERA_ATTEMPT) { "相机帧数不足: $frames" }
                    val durationSeconds = (lastFrameAt - firstFrameAt).coerceAtLeast(1) / 1_000.0
                    val fps = (frames - 1) / durationSeconds
                    check(fps >= MIN_CAMERA_FPS) { "相机帧率低于 10fps: $fps" }
                } finally {
                    session.close()
                }
            }.onFailure { critical = true }.isSuccess
            activeProbe.recordCameraAttempt(success, critical)
        }
    }

    private fun render(report: ProbeReport?, message: String? = null) {
        status.text = message ?: report?.let {
            "route=${it.routeType}\n" +
                "唤醒=${it.wakeSuccesses}/${it.wakeAttempts}  相机=${it.cameraSuccesses}/${it.cameraAttempts}\n" +
                "严重流错误=${it.criticalStreamFailures}  路由变化=${it.unexpectedInputChanges}\n" +
                "时长=${it.elapsedMillis / 1000}s  结果=${if (it.passed) "PASS" else "NOT PASSED"}"
        } ?: "无数据"
    }

    override fun onDestroy() {
        probe?.close()
        probe = null
        super.onDestroy()
    }

    private companion object {
        const val FRAMES_PER_CAMERA_ATTEMPT = 24
        const val MIN_CAMERA_FPS = 10.0
    }
}
