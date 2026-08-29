package com.smartview.glassai.services.wakeword

import java.io.File
import org.junit.Assert.assertEquals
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
