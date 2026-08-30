package com.smartview.glassai

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.smartview.glassai.managers.LanguageManager
import com.smartview.glassai.services.voice.VoiceActionDispatcher
import com.smartview.glassai.services.voice.EXTRA_VOICE_ACTION_ID
import com.smartview.glassai.services.voice.EXTRA_VOICE_COMMAND_ID
import com.smartview.glassai.services.voice.SharedPreferencesVoiceCommandTombstoneStore
import com.smartview.glassai.services.voice.VoiceActionIntentIngestor
import com.smartview.glassai.ui.navigation.TurboMetaNavigation
import com.smartview.glassai.ui.theme.TurboMetaTheme
import com.smartview.glassai.viewmodels.WearablesViewModel
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun shouldRequestPostNotificationsPermission(
    apiLevel: Int,
    isGranted: Boolean,
): Boolean = apiLevel >= 33 && !isGranted

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"

        // Required Android permissions for the DAT SDK
        val PERMISSIONS: Array<String> = arrayOf(
            Manifest.permission.BLUETOOTH,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.INTERNET,
            Manifest.permission.RECORD_AUDIO
        )
    }

    val wearablesViewModel: WearablesViewModel by viewModels()

    private var permissionContinuation: CancellableContinuation<PermissionStatus>? = null
    private val permissionMutex = Mutex()
    private var sdkInitialized = false
    private val voiceActionDispatcher by lazy {
        VoiceActionDispatcher.getInstance(applicationContext)
    }
    private val voiceActionIntentIngestor by lazy {
        VoiceActionIntentIngestor(
            tombstones = SharedPreferencesVoiceCommandTombstoneStore(applicationContext),
            matchesPending = voiceActionDispatcher::matchesPendingCommand,
            accept = { action, commandId ->
                voiceActionDispatcher.acceptActionIntent(action, commandId)
            },
        )
    }

    // Android permissions launcher - must be registered at creation time
    private val androidPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissionsResult ->
        val granted = permissionsResult.entries.all { it.value }
        if (granted) {
            initializeSDK()
        } else {
            wearablesViewModel.setError(getString(R.string.permission_all_required))
        }
        requestOptionalNotificationPermission()
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Log.w(
                TAG,
                "Notification permission denied; voice action fallback remains pending until app resume",
            )
            Toast.makeText(
                this,
                getString(R.string.voice_action_notification_permission_denied),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    // Requesting wearable device permissions via the Meta AI app
    private val wearablesPermissionLauncher = registerForActivityResult(
        Wearables.RequestPermissionContract()
    ) { result ->
        val permissionStatus = result.getOrDefault(PermissionStatus.Denied)
        permissionContinuation?.resume(permissionStatus)
        permissionContinuation = null
    }

    // Request wearables permission in a sequential manner
    suspend fun requestWearablesPermission(permission: Permission): PermissionStatus {
        return permissionMutex.withLock {
            suspendCancellableCoroutine { continuation ->
                permissionContinuation = continuation
                continuation.invokeOnCancellation { permissionContinuation = null }
                wearablesPermissionLauncher.launch(permission)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        acceptVoiceActionIntent(intent)
        enableEdgeToEdge()

        // Initialize Language Manager (for app language switching)
        LanguageManager.init(this)

        // Check and request permissions
        checkAndRequestPermissions()

        setContent {
            TurboMetaTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    TurboMetaNavigation(
                        wearablesViewModel = wearablesViewModel,
                        onRequestWearablesPermission = ::requestWearablesPermission
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        voiceActionDispatcher.resumePendingAfterUnlock()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptVoiceActionIntent(intent)
    }

    private fun acceptVoiceActionIntent(intent: Intent?) {
        if (intent == null) return
        voiceActionIntentIngestor.ingest(
            intentAction = intent.action,
            actionIdValue = intent.getStringExtra(EXTRA_VOICE_ACTION_ID),
            commandIdValue = intent.getStringExtra(EXTRA_VOICE_COMMAND_ID),
            markConsumed = {
                intent.action = null
                intent.removeExtra(EXTRA_VOICE_ACTION_ID)
                intent.removeExtra(EXTRA_VOICE_COMMAND_ID)
            },
        )
    }

    private fun checkAndRequestPermissions() {
        val permissionsToRequest = PERMISSIONS.filter { permission ->
            ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()

        if (permissionsToRequest.isEmpty()) {
            // All permissions already granted
            initializeSDK()
            requestOptionalNotificationPermission()
        } else {
            // Request missing permissions
            androidPermissionsLauncher.launch(permissionsToRequest)
        }
    }

    private fun requestOptionalNotificationPermission() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (shouldRequestPostNotificationsPermission(Build.VERSION.SDK_INT, granted)) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun initializeSDK() {
        if (sdkInitialized) return
        sdkInitialized = true

        // Initialize the DAT SDK - REQUIRED before using any Wearables APIs
        Wearables.initialize(this)

        // Start observing Wearables state after SDK is initialized
        wearablesViewModel.startMonitoring()
    }
}
