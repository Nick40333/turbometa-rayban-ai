package com.smartview.glassai.viewmodels

import android.app.Application
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.smartview.glassai.alaya.AlayaConnectionController
import com.smartview.glassai.alaya.AlayaConnectionUiState
import com.smartview.glassai.alaya.AlayaOwnedHttpClient
import com.smartview.glassai.alaya.AlayaPairingClient
import com.smartview.glassai.alaya.EncryptedAlayaConnectionStore
import com.smartview.glassai.alaya.asPairingBinder
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class AlayaConnectionViewModel(application: Application) : AndroidViewModel(application) {
    private val httpClient = AlayaOwnedHttpClient()
    private val controller = AlayaConnectionController(
        store = EncryptedAlayaConnectionStore(application),
        binder = AlayaPairingClient(httpClient.client).asPairingBinder(),
        deviceName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android device",
    )

    val state: StateFlow<AlayaConnectionUiState> = controller.state

    fun submitPayload(rawPayload: String) {
        viewModelScope.launch { controller.submit(rawPayload) }
    }

    fun clearConnection() {
        controller.clear()
    }

    fun refresh() {
        controller.refresh()
    }

    override fun onCleared() {
        httpClient.clear()
        super.onCleared()
    }
}
