package com.smartview.glassai.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.smartview.glassai.R
import com.smartview.glassai.alaya.AlayaConnectionError
import com.smartview.glassai.alaya.AlayaConnectionUiState
import com.smartview.glassai.ui.scanner.AlayaQrScannerActivity
import com.smartview.glassai.viewmodels.AlayaConnectionViewModel

fun alayaConnectionSubtitle(
    state: AlayaConnectionUiState,
    connectedLabel: String = "已连接",
    disconnectedLabel: String = "未连接",
): String = when (state) {
    is AlayaConnectionUiState.Connected -> "$connectedLabel · ${state.deviceName}"
    is AlayaConnectionUiState.Error -> state.previousDeviceName?.let { "$connectedLabel · $it" }
        ?: disconnectedLabel
    AlayaConnectionUiState.Binding,
    AlayaConnectionUiState.Disconnected,
    -> disconnectedLabel
}

fun alayaConnectionErrorRes(error: AlayaConnectionError): Int = when (error) {
    AlayaConnectionError.INVALID_QR -> R.string.alaya_error_invalid_qr
    AlayaConnectionError.TRANSPORT_POLICY -> R.string.alaya_error_transport_policy
    AlayaConnectionError.NETWORK -> R.string.alaya_error_network
    AlayaConnectionError.REJECTED -> R.string.alaya_error_rejected
    AlayaConnectionError.STORAGE -> R.string.alaya_error_storage
}

internal class AlayaConnectionSubmitCoordinator(
    private val onSubmit: (String) -> Unit,
) {
    var input: String = ""

    fun submitManual() {
        val submittedInput = input
        input = ""
        onSubmit(submittedInput)
    }

    fun submitScan(scannedInput: String?) {
        scannedInput ?: return
        input = ""
        onSubmit(scannedInput)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlayaConnectionScreen(
    onBackClick: () -> Unit,
    viewModel: AlayaConnectionViewModel = viewModel(),
) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    var rawPayload by remember { mutableStateOf("") }
    var showDisconnectConfirmation by remember { mutableStateOf(false) }
    val submitCoordinator = remember(viewModel) {
        AlayaConnectionSubmitCoordinator(viewModel::submitPayload)
    }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        submitCoordinator.input = rawPayload
        submitCoordinator.submitScan(result.contents)
        rawPayload = submitCoordinator.input
    }

    LaunchedEffect(state) {
        if (state == AlayaConnectionUiState.Binding) rawPayload = ""
    }

    val isBinding = state == AlayaConnectionUiState.Binding
    val subtitle = alayaConnectionSubtitle(
        state = state,
        connectedLabel = stringResource(R.string.connected),
        disconnectedLabel = stringResource(R.string.alaya_disconnected),
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.alaya_connection_title)) },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(subtitle)

            Button(
                onClick = {
                    scanner.launch(
                        ScanOptions().apply {
                            setDesiredBarcodeFormats(BarcodeFormat.QR_CODE.name)
                            setBeepEnabled(false)
                            setBarcodeImageEnabled(false)
                            setPrompt(context.getString(R.string.alaya_scan_prompt))
                            setCaptureActivity(AlayaQrScannerActivity::class.java)
                        },
                    )
                },
                enabled = !isBinding,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.alaya_scan_qr))
            }

            OutlinedTextField(
                value = rawPayload,
                onValueChange = { rawPayload = it },
                enabled = !isBinding,
                label = { Text(stringResource(R.string.alaya_payload_label)) },
                placeholder = { Text(stringResource(R.string.alaya_payload_hint)) },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 4,
            )

            Button(
                onClick = {
                    submitCoordinator.input = rawPayload
                    submitCoordinator.submitManual()
                    rawPayload = submitCoordinator.input
                },
                enabled = !isBinding && rawPayload.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.alaya_paste_and_connect))
            }

            if (isBinding) {
                CircularProgressIndicator()
                Text(
                    text = stringResource(R.string.alaya_binding),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }

            (state as? AlayaConnectionUiState.Error)?.let { error ->
                Text(
                    text = stringResource(alayaConnectionErrorRes(error.reason)),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }

            if (state is AlayaConnectionUiState.Connected ||
                (state as? AlayaConnectionUiState.Error)?.previousDeviceName != null
            ) {
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(onClick = { showDisconnectConfirmation = true }) {
                    Text(stringResource(R.string.alaya_disconnect))
                }
            }
        }
    }

    if (showDisconnectConfirmation) {
        AlertDialog(
            onDismissRequest = { showDisconnectConfirmation = false },
            title = { Text(stringResource(R.string.alaya_disconnect_confirm_title)) },
            text = { Text(stringResource(R.string.alaya_disconnect_confirm_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showDisconnectConfirmation = false
                    viewModel.clearConnection()
                }) {
                    Text(stringResource(R.string.alaya_disconnect))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDisconnectConfirmation = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}
