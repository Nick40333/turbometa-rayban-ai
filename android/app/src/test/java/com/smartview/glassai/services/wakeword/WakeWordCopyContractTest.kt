package com.smartview.glassai.services.wakeword

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordCopyContractTest {

    @Test
    fun `offline multilingual wake word copy has no legacy credential requirement`() {
        val androidRoot = findAndroidRoot()
        val englishStrings = File(androidRoot, "app/src/main/res/values/strings.xml").readText()
        val chineseStrings = File(androidRoot, "app/src/main/res/values-zh-rCN/strings.xml").readText()

        listOf(englishStrings, chineseStrings).forEach { strings ->
            val enabledDescription = Regex(
                """<string name="wakeword_enabled_desc">([^<]+)</string>""",
            ).find(strings)?.groupValues?.get(1).orEmpty()

            assertTrue(enabledDescription.contains("Lake"))
            assertTrue(enabledDescription.contains("小乐"))
            assertTrue(enabledDescription.contains("alaya"))
            assertFalse(strings.contains("Jarvis"))
        }

        val productionSources = File(androidRoot, "app/src/main")
            .walkTopDown()
            .filter(File::isFile)
            .joinToString(separator = "\n") { it.readText() }

        assertFalse(productionSources.contains("PorcupineWakeWordService"))
        assertFalse(productionSources.contains("Picovoice Access Key"))
        assertFalse(productionSources.contains("porcupine_access_key"))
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
