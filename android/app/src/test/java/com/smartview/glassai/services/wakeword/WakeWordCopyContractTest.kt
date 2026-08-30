package com.smartview.glassai.services.wakeword

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordCopyContractTest {

    @Test
    fun `offline Xiao Le wake word copy has no stale alternatives or legacy credential requirement`() {
        val androidRoot = findAndroidRoot()
        val englishStrings = File(androidRoot, "app/src/main/res/values/strings.xml").readText()
        val chineseStrings = File(androidRoot, "app/src/main/res/values-zh-rCN/strings.xml").readText()
        val readme = File(androidRoot, "README.md").readText()
        val keywords = File(androidRoot, "app/src/main/assets/kws-zh-en/keywords.txt").readLines()
        val wakeWordService = File(
            androidRoot,
            "app/src/main/java/com/smartview/glassai/services/WakeWordService.kt",
        ).readText()
        val englishEnabledDescription = enabledDescription(englishStrings)
        val chineseEnabledDescription = enabledDescription(chineseStrings)

        listOf(englishStrings, chineseStrings).forEach { strings ->
            val enabledDescription = enabledDescription(strings)

            assertTrue(enabledDescription.contains("小乐"))
            assertFalse(enabledDescription.contains("Lake"))
            assertFalse(enabledDescription.contains("alaya"))
            assertFalse(strings.contains("Jarvis"))
        }

        assertEquals(
            """Say \"小乐\" to start the voice assistant""",
            englishEnabledDescription,
        )
        assertEquals("说“小乐”唤醒语音助手", chineseEnabledDescription)
        assertFalse(chineseStrings.contains("说“小乐”触发快速识图"))
        assertFalse(readme.contains("说出 **小乐** 即可启动快速识图"))
        assertTrue(readme.contains("小乐 wakes the voice assistant"))
        assertTrue(readme.contains("小乐会唤醒语音助手"))
        assertEquals(listOf("x iǎo l è @XIAO_LE"), keywords)
        assertTrue(readme.contains("小乐"))
        assertFalse(readme.contains("Lake"))
        assertFalse(readme.contains("alaya"))
        assertTrue(wakeWordService.contains("Listening for 小乐"))
        assertFalse(wakeWordService.contains("Lake"))
        // Alaya is now a downstream command/vision service; it is not an alternate wake phrase.

        val migrationSource = File(
            androidRoot,
            "app/src/main/java/com/smartview/glassai/services/wakeword/WakeWordSettingsState.kt",
        ).readText()
        val applicationSource = File(
            androidRoot,
            "app/src/main/java/com/smartview/glassai/TurboMetaApplication.kt",
        ).readText()
        val settingsSource = File(
            androidRoot,
            "app/src/main/java/com/smartview/glassai/ui/screens/SettingsScreen.kt",
        ).readText()
        val productionSources = File(androidRoot, "app/src/main")
            .walkTopDown()
            .filter(File::isFile)
            .filterNot { it.name == "WakeWordSettingsState.kt" }
            .joinToString(separator = "\n") { it.readText() }

        assertFalse(productionSources.contains("PorcupineWakeWordService"))
        assertFalse(productionSources.contains("Picovoice Access Key"))
        assertFalse(productionSources.contains("porcupine_access_key"))
        assertTrue(migrationSource.contains("porcupine_prefs"))
        assertTrue(migrationSource.contains("porcupine_access_key"))
        assertTrue(applicationSource.contains("migrateLegacyWakeWordPreferences(this)"))
        assertTrue(applicationSource.contains("reconcileWakeWordStatusForProcessStart(this)"))

        val receiverRegistration = settingsSource.indexOf("context.registerReceiver(receiver, filter)")
        val refreshAfterRegistration = settingsSource.indexOf(
            "wakeWordSettingsState = readWakeWordSettingsState()",
            startIndex = receiverRegistration,
        )
        assertTrue(receiverRegistration >= 0)
        assertTrue(refreshAfterRegistration > receiverRegistration)
        assertTrue(settingsSource.contains("onDispose { context.unregisterReceiver(receiver) }"))
    }

    private fun findAndroidRoot(): File {
        val workingDirectory = requireNotNull(System.getProperty("user.dir"))
        var directory = File(workingDirectory).absoluteFile
        while (!File(directory, "app/src/main").isDirectory) {
            directory = directory.parentFile ?: error("Could not locate the Android project root")
        }
        return directory
    }

    private fun enabledDescription(strings: String): String = Regex(
        """<string name="wakeword_enabled_desc">([^<]+)</string>""",
    ).find(strings)?.groupValues?.get(1).orEmpty()
}
