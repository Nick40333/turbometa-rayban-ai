package com.smartview.glassai.alaya

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlayaConnectionControllerTest {
    @Test fun `existing credentials produce a connected state`() {
        val controller = controller(RecordingStore(credentials = credentials(deviceName = "RayBan Meta")))

        assertEquals(AlayaConnectionUiState.Connected("RayBan Meta"), controller.state.value)
    }

    @Test fun `empty store produces a disconnected state`() {
        val controller = controller(RecordingStore())

        assertEquals(AlayaConnectionUiState.Disconnected, controller.state.value)
    }

    @Test fun `successful bind saves before exposing connected state`() = runBlocking {
        val store = RecordingStore()
        var receivedPayload: String? = null
        val controller = controller(store, binder = { rawPayload, _ ->
            receivedPayload = rawPayload
            Result.success(credentials(deviceName = "RayBan Meta"))
        })

        controller.submit("  pairing-content  ")

        assertEquals("pairing-content", receivedPayload)
        assertEquals(listOf("save"), store.events)
        assertEquals(AlayaConnectionUiState.Connected("RayBan Meta"), controller.state.value)
        assertFalse(controller.state.value.toString().contains("credential-material"))
    }

    @Test fun `invalid pairing input produces invalid QR error`() = runBlocking {
        var binderCalls = 0
        val controller = controller(RecordingStore(), binder = { _, _ ->
            binderCalls += 1
            Result.failure(PairingInputException(PairingInputFailure.MALFORMED))
        })

        controller.submit("invalid")

        assertEquals(1, binderCalls)
        assertEquals(
            AlayaConnectionUiState.Error(AlayaConnectionError.INVALID_QR, null),
            controller.state.value,
        )
    }

    @Test fun `transport rejection produces a redacted transport policy error`() = runBlocking {
        val controller = controller(RecordingStore(), binder = { _, _ ->
            Result.failure(PairingInputException(PairingInputFailure.TRANSPORT_POLICY))
        })

        controller.submit("pairing-content")

        assertEquals(
            AlayaConnectionUiState.Error(AlayaConnectionError.TRANSPORT_POLICY, null),
            controller.state.value,
        )
    }

    @Test fun `bind failure preserves old credentials`() = runBlocking {
        val oldCredentials = credentials(deviceName = "RayBan Meta")
        val store = RecordingStore(credentials = oldCredentials)
        val controller = controller(store, binder = { _, _ ->
            Result.failure(PairingException(PairingFailure.NETWORK))
        })

        controller.submit("pairing-content")

        assertEquals(oldCredentials, store.credentials())
        assertEquals(
            AlayaConnectionUiState.Error(AlayaConnectionError.NETWORK, "RayBan Meta"),
            controller.state.value,
        )
    }

    @Test fun `second submit during binding is ignored`() = runBlocking {
        val bindingResult = CompletableDeferred<Result<AlayaCredentials>>()
        var binderCalls = 0
        val controller = controller(RecordingStore(), binder = { _, _ ->
            binderCalls += 1
            bindingResult.await()
        })

        val first = async(start = CoroutineStart.UNDISPATCHED) { controller.submit("first") }
        assertEquals(AlayaConnectionUiState.Binding, controller.state.value)

        controller.submit("second")

        assertEquals(1, binderCalls)
        bindingResult.complete(Result.success(credentials(deviceName = "RayBan Meta")))
        first.await()
    }

    @Test fun `clear removes credentials and disconnects`() {
        val store = RecordingStore(credentials = credentials(deviceName = "RayBan Meta"))
        val controller = controller(store)

        controller.clear()

        assertNull(store.credentials())
        assertEquals(AlayaConnectionUiState.Disconnected, controller.state.value)
    }

    @Test fun `refresh reads the current stored connection`() {
        val store = RecordingStore()
        val controller = controller(store)
        store.save(credentials(deviceName = "RayBan Meta"))

        controller.refresh()

        assertEquals(AlayaConnectionUiState.Connected("RayBan Meta"), controller.state.value)
    }

    @Test fun `storage failure does not expose a connected state`() = runBlocking {
        val controller = controller(
            store = RecordingStore(throwOnSave = true),
            binder = { _, _ -> Result.success(credentials(deviceName = "RayBan Meta")) },
        )

        controller.submit("pairing-content")

        assertEquals(
            AlayaConnectionUiState.Error(AlayaConnectionError.STORAGE, null),
            controller.state.value,
        )
    }

    @Test fun `stale read-back does not expose a connected state`() = runBlocking {
        val staleCredentials = credentials(deviceName = "Existing Device")
        val controller = controller(
            store = RecordingStore(
                readBackAfterSave = staleCredentials,
                forceReadBackAfterSave = true,
            ),
            binder = { _, _ -> Result.success(credentials(deviceName = "New Device")) },
        )

        controller.submit("pairing-content")

        assertEquals(
            AlayaConnectionUiState.Error(AlayaConnectionError.STORAGE, null),
            controller.state.value,
        )
    }

    @Test fun `missing read-back does not expose a connected state`() = runBlocking {
        val controller = controller(
            store = RecordingStore(forceReadBackAfterSave = true),
            binder = { _, _ -> Result.success(credentials(deviceName = "New Device")) },
        )

        controller.submit("pairing-content")

        assertEquals(
            AlayaConnectionUiState.Error(AlayaConnectionError.STORAGE, null),
            controller.state.value,
        )
    }

    @Test fun `cancellation restores stored state and permits a later submit`() = runBlocking {
        val originalCredentials = credentials(deviceName = "Existing Device")
        var attempts = 0
        val controller = controller(
            store = RecordingStore(credentials = originalCredentials),
            binder = { _, _ ->
                attempts += 1
                if (attempts == 1) throw CancellationException()
                Result.success(credentials(deviceName = "New Device"))
            },
        )

        val cancellation = runCatching { controller.submit("first") }.exceptionOrNull()

        assertTrue(cancellation is CancellationException)
        assertEquals(AlayaConnectionUiState.Connected("Existing Device"), controller.state.value)
        controller.submit("second")
        assertEquals(2, attempts)
        assertEquals(AlayaConnectionUiState.Connected("New Device"), controller.state.value)
    }

    @Test fun `cancellation returned by binder restores state and permits a later submit`() = runBlocking {
        val originalCredentials = credentials(deviceName = "Existing Device")
        var attempts = 0
        val controller = controller(
            store = RecordingStore(credentials = originalCredentials),
            binder = { _, _ ->
                attempts += 1
                if (attempts == 1) {
                    Result.failure(CancellationException())
                } else {
                    Result.success(credentials(deviceName = "New Device"))
                }
            },
        )

        val cancellation = runCatching { controller.submit("first") }.exceptionOrNull()

        assertTrue(cancellation is CancellationException)
        assertEquals(AlayaConnectionUiState.Connected("Existing Device"), controller.state.value)
        controller.submit("second")
        assertEquals(2, attempts)
        assertEquals(AlayaConnectionUiState.Connected("New Device"), controller.state.value)
    }

    @Test fun `clear and refresh are ignored while binding`() = runBlocking {
        val originalCredentials = credentials(deviceName = "Existing Device")
        val bindingResult = CompletableDeferred<Result<AlayaCredentials>>()
        val store = RecordingStore(credentials = originalCredentials)
        val controller = controller(store, binder = { _, _ -> bindingResult.await() })

        val submit = async(start = CoroutineStart.UNDISPATCHED) { controller.submit("first") }
        controller.clear()
        controller.refresh()

        assertEquals(originalCredentials, store.credentials())
        assertEquals(AlayaConnectionUiState.Binding, controller.state.value)
        bindingResult.complete(Result.success(credentials(deviceName = "New Device")))
        submit.await()
    }

    private fun controller(
        store: AlayaConnectionStore,
        binder: AlayaPairingBinder = AlayaPairingBinder { _, _ -> Result.success(credentials("RayBan Meta")) },
    ) = AlayaConnectionController(
        store = store,
        binder = binder,
        deviceName = "TurboMeta Android",
    )

    private fun credentials(deviceName: String) = AlayaCredentials(
        deviceToken = "credential-material",
        instanceId = "instance-material",
        deviceName = deviceName,
        createdAt = 1L,
        gatewayHttpBase = "https://gateway.invalid/".toHttpUrl(),
    )

    private class RecordingStore(
        credentials: AlayaCredentials? = null,
        private val throwOnSave: Boolean = false,
        private val readBackAfterSave: AlayaCredentials? = null,
        private val forceReadBackAfterSave: Boolean = false,
    ) : AlayaConnectionStore {
        private var storedCredentials = credentials
        private var saved = false
        val events = mutableListOf<String>()

        override fun credentials(): AlayaCredentials? = if (saved && forceReadBackAfterSave) {
            readBackAfterSave
        } else {
            storedCredentials
        }

        override fun save(credentials: AlayaCredentials) {
            if (throwOnSave) throw IllegalStateException("storage unavailable")
            events += "save"
            storedCredentials = credentials
            saved = true
        }

        override fun clear() {
            storedCredentials = null
        }

        override fun mode(): AlayaVisionMode = AlayaVisionMode.AUTO

        override fun setMode(mode: AlayaVisionMode) = Unit

        override fun fallbackEnabled(): Boolean = true

        override fun setFallbackEnabled(enabled: Boolean) = Unit
    }
}
