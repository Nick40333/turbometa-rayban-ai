package com.smartview.glassai.services.wakeword

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordServiceSourceContractTest {

    @Test
    fun `successful start logs engine and single microphone pipeline after duplicate start guard`() {
        val serviceSource = File(findAndroidRoot(), "app/src/main/java/com/smartview/glassai/services/WakeWordService.kt")
            .readText()
        val duplicateStartGuard = serviceSource.indexOf("if (listening)")
        val duplicateStartReturn = serviceSource.indexOf("return@synchronized true", duplicateStartGuard)
        val engineLog = "Log.i(TAG, \"Wake word engine initialized\")"
        val pipelineLog = "Log.i(TAG, \"Single phone microphone wake/command pipeline started\")"

        assertTrue(duplicateStartGuard >= 0)
        assertTrue(duplicateStartReturn > duplicateStartGuard)
        assertEquals(1, serviceSource.countOccurrences(engineLog))
        assertEquals(1, serviceSource.countOccurrences(pipelineLog))
        assertTrue(serviceSource.indexOf(engineLog) > duplicateStartReturn)
        assertTrue(serviceSource.indexOf(pipelineLog) > serviceSource.indexOf(engineLog))
    }

    @Test
    fun `service forwards capture events to the shared voice session runtime`() {
        val serviceSource = serviceSource()

        assertTrue(serviceSource.contains("VoiceSessionRuntime("))
        assertTrue(serviceSource.contains("voiceRuntime.onWake("))
        assertTrue(serviceSource.contains("voiceRuntime.onCommand(event.text)"))
        assertTrue(serviceSource.contains("voiceRuntime.onNoSpeech()"))
        assertTrue(serviceSource.contains("DataStoreVoiceShortcutStore(this)"))
        assertTrue(serviceSource.contains("VoiceActionDispatcher.getInstance(applicationContext)"))
    }

    @Test
    fun `service lifecycle no longer depends on Quick Vision terminal broadcasts`() {
        val serviceSource = serviceSource()

        assertFalse(serviceSource.contains("quickVisionStatusReceiver"))
        assertFalse(serviceSource.contains("dispatchQuickVision("))
        assertFalse(serviceSource.contains("registerQuickVisionStatusReceiver"))
        assertFalse(serviceSource.contains("shouldPauseWakeAudioForQuickVisionStatus"))
        assertFalse(serviceSource.contains("releaseWakeWordGateForTerminalStatus"))
        assertFalse(serviceSource.contains("isTerminalQuickVisionStatus"))
        assertTrue(serviceSource.contains("voiceRuntime.close()"))
    }

    @Test
    fun `foreground promotion precedes every heavyweight initialization on sticky start`() {
        val serviceSource = serviceSource()
        val onStart = serviceSource.indexOf("override fun onStartCommand")
        val foreground = serviceSource.indexOf("startForeground(NOTIFICATION_ID, createNotification())", onStart)
        val runtimeInitialization = serviceSource.indexOf("initializeVoiceRuntime()", onStart)
        val sherpaInitialization = serviceSource.indexOf("SherpaWakeWordEngine(assets)", onStart)
        val onCreate = serviceSource.substring(
            serviceSource.indexOf("override fun onCreate()"),
            onStart,
        )

        assertTrue(foreground > onStart)
        assertTrue(runtimeInitialization > foreground)
        assertTrue(sherpaInitialization > runtimeInitialization)
        assertFalse(onCreate.contains("initializeVoiceRuntime()"))
        assertTrue(serviceSource.contains("return if (started) START_STICKY else START_NOT_STICKY"))
    }

    @Test
    fun `destroy joins detached jobs before isolated resource cleanup and always calls super`() {
        val serviceSource = serviceSource()
        val onDestroy = serviceSource.substring(
            serviceSource.indexOf("override fun onDestroy()"),
            serviceSource.indexOf("private fun initializeVoiceRuntime()"),
        )

        assertTrue(onDestroy.contains("pipelineLifecycle.stop"))
        assertTrue(onDestroy.contains("serviceJob"))
        assertTrue(onDestroy.contains("runCatching"))
        assertTrue(onDestroy.contains("finally"))
        assertTrue(onDestroy.contains("super.onDestroy()"))
    }

    @Test
    fun `asr and gateway obtain credentials at operation time`() {
        val serviceSource = serviceSource()

        assertFalse(serviceSource.contains("commandAsrClient"))
        assertTrue(serviceSource.contains("CredentialRefreshingPhoneCommandAsr"))
        assertTrue(serviceSource.contains("CredentialRefreshingVoiceSessionGateway"))
        assertTrue(serviceSource.contains("connectionStore::credentials"))
    }

    private fun serviceSource(): String = File(
        findAndroidRoot(),
        "app/src/main/java/com/smartview/glassai/services/WakeWordService.kt",
    ).readText()

    private fun findAndroidRoot(): File {
        val workingDirectory = requireNotNull(System.getProperty("user.dir"))
        var directory = File(workingDirectory).absoluteFile
        while (!File(directory, "app/src/main").isDirectory) {
            directory = directory.parentFile ?: error("Could not locate the Android project root")
        }
        return directory
    }

    private fun String.countOccurrences(needle: String): Int =
        Regex(Regex.escape(needle)).findAll(this).count()
}
