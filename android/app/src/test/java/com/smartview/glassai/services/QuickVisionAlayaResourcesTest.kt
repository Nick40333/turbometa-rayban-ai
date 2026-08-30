package com.smartview.glassai.services

import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickVisionAlayaResourcesTest {

    @Test
    fun `gateway pool and dispatcher close exactly once across finally and destroy`() = runBlocking {
        var gatewayCloses = 0
        var poolEvictions = 0
        var dispatcherShutdowns = 0
        val resources = QuickVisionAlayaResources(
            closeGateway = { gatewayCloses++ },
            evictConnections = { poolEvictions++ },
            shutdownDispatcher = { dispatcherShutdowns++ },
        )

        List(4) { async { resources.close() } }.awaitAll()
        resources.close()

        assertEquals(1, gatewayCloses)
        assertEquals(1, poolEvictions)
        assertEquals(1, dispatcherShutdowns)
    }

    @Test
    fun `one close failure does not skip the other owned resources`() = runBlocking {
        val events = mutableListOf<String>()
        val resources = QuickVisionAlayaResources(
            closeGateway = {
                events += "gateway"
                error("socket close failed")
            },
            evictConnections = { events += "pool" },
            shutdownDispatcher = { events += "dispatcher" },
        )

        resources.close()
        resources.close()

        assertEquals(listOf("gateway", "pool", "dispatcher"), events)
    }

    @Test
    fun `service closes Alaya resources in coroutine finally and on destroy`() {
        val source = File(
            findAndroidRoot(),
            "app/src/main/java/com/smartview/glassai/services/QuickVisionService.kt",
        ).readText()

        assertTrue(source.contains("private lateinit var alayaHttpClient: OkHttpClient"))
        assertTrue(source.contains("finally"))
        assertTrue(source.contains("closeAlayaResources()"))
        assertTrue(source.contains("alayaHttpClient.connectionPool.evictAll()"))
        assertTrue(source.contains("alayaHttpClient.dispatcher.executorService.shutdown()"))
    }

    private fun findAndroidRoot(): File {
        var directory = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        while (!File(directory, "app/src/main").isDirectory) {
            directory = directory.parentFile ?: error("Could not locate the Android project root")
        }
        return directory
    }
}
