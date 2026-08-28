package com.smartview.glassai.services.wakeword

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordRuntimeObservabilitySourceContractTest {

    @Test
    fun `wake-word runtime logs canonical result gate decision dispatch and terminal release`() {
        val androidRoot = findAndroidRoot()
        val engineSource = File(
            androidRoot,
            "app/src/main/java/com/smartview/glassai/services/wakeword/SherpaWakeWordEngine.kt",
        ).readText()
        val serviceSource = File(
            androidRoot,
            "app/src/main/java/com/smartview/glassai/services/WakeWordService.kt",
        ).readText()

        assertTrue(engineSource.contains("Wake word detected label="))
        assertTrue(serviceSource.contains("Wake word gate accepted label="))
        assertTrue(serviceSource.contains("Wake word gate rejected label="))
        assertTrue(serviceSource.contains("Wake word Quick Vision dispatch succeeded label="))
        assertTrue(serviceSource.contains("Wake word Quick Vision dispatch failed label="))
        assertTrue(serviceSource.contains("Wake word gate released after Quick Vision status="))
    }

    private fun findAndroidRoot(): File {
        val workingDirectory = requireNotNull(System.getProperty("user.dir"))
        var directory = File(workingDirectory).absoluteFile
        while (!File(directory, "app/src/main").isDirectory) {
            directory = directory.parentFile ?: error("Could not locate the Android project root")
        }
        return directory
    }
}
