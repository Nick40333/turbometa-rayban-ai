package com.smartview.glassai.alaya

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlayaNetworkSecurityContractTest {

    @Test
    fun `release manifest and config reject cleartext while debug explicitly enables local development`() {
        val root = findAndroidRoot()
        val mainManifest = File(root, "app/src/main/AndroidManifest.xml").readText()
        val debugManifest = File(root, "app/src/debug/AndroidManifest.xml").readText()
        val releaseConfig = File(root, "app/src/main/res/xml/network_security_config.xml").readText()
        val debugConfig = File(root, "app/src/debug/res/xml/network_security_config_debug.xml").readText()

        assertTrue(mainManifest.contains("android:usesCleartextTraffic=\"false\""))
        assertTrue(mainManifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""))
        assertTrue(releaseConfig.contains("cleartextTrafficPermitted=\"false\""))
        assertTrue(debugManifest.contains("android:usesCleartextTraffic=\"true\""))
        assertTrue(debugManifest.contains("@xml/network_security_config_debug"))
        assertTrue(debugConfig.contains("cleartextTrafficPermitted=\"true\""))
    }

    @Test
    fun `Alaya production logging never interpolates pairing codes or device tokens`() {
        val sourceDirectory = File(findAndroidRoot(), "app/src/main/java/com/smartview/glassai/alaya")
        val sources = sourceDirectory.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .joinToString("\n") { it.readText() }
        val logCalls = Regex("Log\\.[diwe]\\([^\\n]*", RegexOption.IGNORE_CASE)
            .findAll(sources)
            .map { it.value }
            .toList()

        assertFalse(logCalls.any { it.contains("deviceToken", ignoreCase = true) })
        assertFalse(logCalls.any { it.contains("target.code", ignoreCase = true) })
        assertFalse(logCalls.any { it.contains("pairing code", ignoreCase = true) })
    }

    private fun findAndroidRoot(): File {
        var directory = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        while (!File(directory, "app/src/main").isDirectory) {
            directory = directory.parentFile ?: error("Could not locate the Android project root")
        }
        return directory
    }
}
