package com.smartview.glassai.alaya

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

fun interface AlayaPairingBinder {
    suspend fun bind(rawPayload: String, deviceName: String): Result<AlayaCredentials>
}

sealed interface AlayaConnectionUiState {
    data object Disconnected : AlayaConnectionUiState
    data object Binding : AlayaConnectionUiState
    data class Connected(val deviceName: String) : AlayaConnectionUiState
    data class Error(
        val reason: AlayaConnectionError,
        val previousDeviceName: String?,
    ) : AlayaConnectionUiState
}

enum class AlayaConnectionError { INVALID_QR, NETWORK, REJECTED, STORAGE }

class AlayaConnectionController(
    private val store: AlayaConnectionStore,
    private val binder: AlayaPairingBinder,
    private val deviceName: String,
) {
    private val submitMutex = Mutex()
    private val _state = MutableStateFlow(stateFromStore())

    val state: StateFlow<AlayaConnectionUiState> = _state.asStateFlow()

    suspend fun submit(rawPayload: String) {
        if (!submitMutex.tryLock()) return

        val previousDeviceName = storedDeviceName()
        try {
            val trimmedPayload = rawPayload.trim()
            if (trimmedPayload.isEmpty()) {
                _state.value = AlayaConnectionUiState.Error(
                    reason = AlayaConnectionError.INVALID_QR,
                    previousDeviceName = previousDeviceName,
                )
                return
            }

            _state.value = AlayaConnectionUiState.Binding
            val result = bind(trimmedPayload)
            val credentials = result.getOrElse { error ->
                _state.value = AlayaConnectionUiState.Error(
                    reason = error.toConnectionError(),
                    previousDeviceName = previousDeviceName,
                )
                return
            }

            try {
                store.save(credentials)
                val savedCredentials = checkNotNull(store.credentials())
                _state.value = AlayaConnectionUiState.Connected(savedCredentials.deviceName)
            } catch (_: Exception) {
                _state.value = AlayaConnectionUiState.Error(
                    reason = AlayaConnectionError.STORAGE,
                    previousDeviceName = previousDeviceName,
                )
            }
        } finally {
            submitMutex.unlock()
        }
    }

    fun clear() {
        val previousDeviceName = storedDeviceName()
        try {
            store.clear()
            _state.value = AlayaConnectionUiState.Disconnected
        } catch (_: Exception) {
            _state.value = AlayaConnectionUiState.Error(
                reason = AlayaConnectionError.STORAGE,
                previousDeviceName = previousDeviceName,
            )
        }
    }

    fun refresh() {
        _state.value = stateFromStore()
    }

    private suspend fun bind(rawPayload: String): Result<AlayaCredentials> = try {
        binder.bind(rawPayload, deviceName)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Result.failure(error)
    }

    private fun stateFromStore(): AlayaConnectionUiState = try {
        store.credentials()?.let { AlayaConnectionUiState.Connected(it.deviceName) }
            ?: AlayaConnectionUiState.Disconnected
    } catch (_: Exception) {
        AlayaConnectionUiState.Error(AlayaConnectionError.STORAGE, null)
    }

    private fun storedDeviceName(): String? = try {
        store.credentials()?.deviceName
    } catch (_: Exception) {
        null
    }

    private fun Throwable.toConnectionError(): AlayaConnectionError = when (this) {
        is IllegalArgumentException -> AlayaConnectionError.INVALID_QR
        is PairingException -> when (reason) {
            PairingFailure.EXPIRED,
            PairingFailure.REJECTED,
            -> AlayaConnectionError.REJECTED
            PairingFailure.NETWORK,
            PairingFailure.MALFORMED_RESPONSE,
            PairingFailure.SERVER,
            -> AlayaConnectionError.NETWORK
        }
        else -> AlayaConnectionError.NETWORK
    }
}
