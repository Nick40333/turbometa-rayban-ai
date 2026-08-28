package com.smartview.glassai.ui.navigation

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordNavigationSourceContractTest {

    @Test
    fun `foreground wake-word broadcasts navigate once without stacking Quick Vision`() {
        val source = File(
            findAndroidRoot(),
            "app/src/main/java/com/smartview/glassai/ui/navigation/Navigation.kt",
        ).readText()

        assertTrue(source.contains("WakeWordService.ACTION_WAKE_WORD_DETECTED"))
        assertTrue(source.contains("ContextCompat.registerReceiver("))
        assertTrue(source.contains("ContextCompat.RECEIVER_NOT_EXPORTED"))
        assertTrue(source.contains("onDispose { context.unregisterReceiver(receiver) }"))
        assertTrue(source.contains("Lifecycle.State.RESUMED"))
        assertTrue(source.contains("navController.currentDestination?.route == Screen.QuickVision.route"))
        assertTrue(source.contains("launchSingleTop = true"))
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
