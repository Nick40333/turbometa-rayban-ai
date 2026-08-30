package com.smartview.glassai.alaya

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class AlayaCredentialBackupContractTest {
    @Test
    fun `manifest excludes credential preferences from legacy and modern backup paths`() {
        val root = findAndroidRoot()
        val manifest = parseXml(File(root, "app/src/main/AndroidManifest.xml"))
        val application = manifest.getElementsByTagName("application").item(0) as Element

        assertEquals(
            "@xml/backup_rules",
            application.getAttributeNS(ANDROID_NAMESPACE, "fullBackupContent"),
        )
        assertEquals(
            "@xml/data_extraction_rules",
            application.getAttributeNS(ANDROID_NAMESPACE, "dataExtractionRules"),
        )

        val legacyRules = parseXml(File(root, "app/src/main/res/xml/backup_rules.xml"))
        assertTrue(
            legacyRules.documentElement.hasCredentialPreferenceExclusion(),
        )

        val modernRules = parseXml(File(root, "app/src/main/res/xml/data_extraction_rules.xml"))
        val cloudBackup = modernRules.getElementsByTagName("cloud-backup").item(0) as Element
        val deviceTransfer = modernRules.getElementsByTagName("device-transfer").item(0) as Element
        assertTrue(cloudBackup.hasCredentialPreferenceExclusion())
        assertTrue(deviceTransfer.hasCredentialPreferenceExclusion())
    }

    private fun Element.hasCredentialPreferenceExclusion(): Boolean =
        getElementsByTagName("exclude").let { exclusions ->
            (0 until exclusions.length)
                .map { exclusions.item(it) as Element }
                .any { exclusion ->
                    exclusion.getAttribute("domain") == "sharedpref" &&
                        exclusion.getAttribute("path") == "alaya_credentials.xml"
                }
        }

    private fun parseXml(file: File) = DocumentBuilderFactory.newInstance()
        .apply { isNamespaceAware = true }
        .newDocumentBuilder()
        .parse(file)

    private fun findAndroidRoot(): File {
        var directory = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        while (!File(directory, "app/src/main").isDirectory) {
            directory = directory.parentFile ?: error("Could not locate the Android project root")
        }
        return directory
    }

    private companion object {
        const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
    }
}
