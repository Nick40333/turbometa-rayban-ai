package com.smartview.glassai.ui.navigation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Message
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.smartview.glassai.R
import com.smartview.glassai.services.voice.ACTION_EXECUTE_VOICE_ACTION
import com.smartview.glassai.services.voice.EXTRA_VOICE_ACTION_ID
import com.smartview.glassai.services.voice.EXTRA_VOICE_COMMAND_ID
import com.smartview.glassai.services.voice.VoiceActionDispatcher
import com.smartview.glassai.services.voice.parseVoiceActionId
import com.smartview.glassai.ui.screens.*
import com.smartview.glassai.ui.theme.Primary
import com.smartview.glassai.viewmodels.WearablesViewModel

sealed class Screen(val route: String) {
    object Home : Screen("home")
    object LiveAI : Screen("live_ai")
    object LeanEat : Screen("lean_eat")
    object Vision : Screen("vision")
    object QuickVision : Screen("quick_vision")
    object Settings : Screen("settings")
    object Records : Screen("records")
    object Gallery : Screen("gallery")
    object LiveStream : Screen("live_stream")
    object WordLearn : Screen("word_learn")
    object RTMPStream : Screen("rtmp_stream")
    object QuickVisionMode : Screen("quick_vision_mode")
    object LiveAIMode : Screen("live_ai_mode")
    object AlayaConnection : Screen("alaya_connection")
}

internal fun navigateToAlayaConnection(navigate: (String) -> Unit) {
    navigate(Screen.AlayaConnection.route)
}

sealed class BottomNavItem(
    val route: String,
    val icon: ImageVector,
    val labelResId: Int
) {
    object Home : BottomNavItem("home", Icons.Default.Home, R.string.home)
    object Records : BottomNavItem("records", Icons.AutoMirrored.Filled.Message, R.string.records)
    object Gallery : BottomNavItem("gallery", Icons.Default.Photo, R.string.gallery)
    object Settings : BottomNavItem("settings", Icons.Default.Person, R.string.settings)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TurboMetaNavigation(
    wearablesViewModel: WearablesViewModel,
    onRequestWearablesPermission: suspend (Permission) -> PermissionStatus
) {
    val navController = rememberNavController()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val voiceActionDispatcher = remember(context) {
        VoiceActionDispatcher.getInstance(context.applicationContext)
    }
    val wakeWordNavigationController = remember(navController, voiceActionDispatcher) {
        WakeWordNavigationController(voiceActionDispatcher) { route ->
            navController.navigate(route) {
                launchSingleTop = true
            }
        }
    }
    var voiceActionReceiverReady by remember { mutableStateOf(false) }

    DisposableEffect(context, lifecycleOwner, wakeWordNavigationController) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != ACTION_EXECUTE_VOICE_ACTION) return
                val action = parseVoiceActionId(intent.getStringExtra(EXTRA_VOICE_ACTION_ID)) ?: return
                val commandId = intent.getStringExtra(EXTRA_VOICE_COMMAND_ID) ?: return
                if (voiceActionDispatcher.acceptApplicationScopedBroadcast(action, commandId) ==
                    com.smartview.glassai.services.voice.DispatchResult.DeliveryPending
                ) {
                    wakeWordNavigationController.onPendingAction()
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(ACTION_EXECUTE_VOICE_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        wakeWordNavigationController.activate()
        voiceActionReceiverReady = true
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> wakeWordNavigationController.onResume()
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP,
                -> wakeWordNavigationController.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        onDispose {
            wakeWordNavigationController.dispose()
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            context.unregisterReceiver(receiver)
        }
    }

    val bottomNavItems = listOf(
        BottomNavItem.Home,
        BottomNavItem.Records,
        BottomNavItem.Gallery,
        BottomNavItem.Settings
    )

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route

    // Determine if we should show bottom nav
    val showBottomNav = currentRoute in bottomNavItems.map { it.route }

    Scaffold(
        bottomBar = {
            if (showBottomNav) {
                NavigationBar {
                    bottomNavItems.forEach { item ->
                        NavigationBarItem(
                            icon = {
                                Icon(
                                    imageVector = item.icon,
                                    contentDescription = stringResource(item.labelResId)
                                )
                            },
                            label = { Text(stringResource(item.labelResId)) },
                            selected = currentRoute == item.route,
                            onClick = {
                                navController.navigate(item.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = Primary,
                                selectedTextColor = Primary,
                                indicatorColor = Primary.copy(alpha = 0.1f)
                            )
                        )
                    }
                }
            }
        }
    ) { paddingValues ->
        NavHost(
            navController = navController,
            startDestination = Screen.Home.route,
            modifier = Modifier
                .padding(paddingValues)
                .then(
                    if (voiceActionReceiverReady) {
                        Modifier.voiceActionRouteTestTag(VoiceActionRouteTestTags.RECEIVER_READY)
                    } else {
                        Modifier
                    },
                )
        ) {
            composable(Screen.Home.route) {
                HomeScreen(
                    wearablesViewModel = wearablesViewModel,
                    onRequestWearablesPermission = onRequestWearablesPermission,
                    onNavigateToLiveAI = {
                        navController.navigate(Screen.LiveAI.route)
                    },
                    onNavigateToLeanEat = {
                        navController.navigate(Screen.LeanEat.route)
                    },
                    onNavigateToVision = {
                        navController.navigate(Screen.QuickVision.route)
                    },
                    onNavigateToSettings = {
                        navController.navigate(Screen.Settings.route)
                    },
                    onNavigateToLiveStream = {
                        navController.navigate(Screen.LiveStream.route)
                    },
                    onNavigateToRTMPStream = {
                        navController.navigate(Screen.RTMPStream.route)
                    }
                )
            }

            composable(Screen.LiveAI.route) {
                LiveAIScreen(
                    wearablesViewModel = wearablesViewModel,
                    onRequestWearablesPermission = onRequestWearablesPermission,
                    onBackClick = {
                        navController.popBackStack()
                    }
                )
            }

            composable(Screen.LeanEat.route) {
                val currentFrame by wearablesViewModel.currentFrame.collectAsState()
                LeanEatScreen(
                    currentFrame = currentFrame,
                    onBackClick = {
                        navController.popBackStack()
                    },
                    onTakePhoto = {
                        wearablesViewModel.takePhoto()
                    }
                )
            }

            composable(Screen.Vision.route) {
                val currentFrame by wearablesViewModel.currentFrame.collectAsState()
                VisionScreen(
                    currentFrame = currentFrame,
                    onBackClick = {
                        navController.popBackStack()
                    },
                    onTakePhoto = {
                        wearablesViewModel.takePhoto()
                    }
                )
            }

            composable(Screen.QuickVision.route) {
                QuickVisionScreen(
                    wearablesViewModel = wearablesViewModel,
                    onBackClick = {
                        navController.popBackStack()
                    }
                )
            }

            composable(Screen.Settings.route) {
                SettingsScreen(
                    onBackClick = {
                        navController.popBackStack()
                    },
                    onNavigateToRecords = {
                        navController.navigate(Screen.Records.route)
                    },
                    onNavigateToQuickVisionMode = {
                        navController.navigate(Screen.QuickVisionMode.route)
                    },
                    onNavigateToLiveAIMode = {
                        navController.navigate(Screen.LiveAIMode.route)
                    },
                    onNavigateToAlayaConnection = {
                        navigateToAlayaConnection(navController::navigate)
                    }
                )
            }

            composable(Screen.Records.route) {
                RecordsScreen(
                    onBackClick = {
                        navController.popBackStack()
                    }
                )
            }

            composable(Screen.Gallery.route) {
                GalleryScreen(
                    onBackClick = {
                        navController.popBackStack()
                    }
                )
            }

            composable(Screen.LiveStream.route) {
                SimpleLiveStreamScreen(
                    wearablesViewModel = wearablesViewModel,
                    onBackClick = {
                        navController.popBackStack()
                    }
                )
            }

            composable(Screen.WordLearn.route) {
                WordLearnComingSoonScreen(
                    onBackClick = {
                        navController.popBackStack()
                    }
                )
            }

            composable(Screen.RTMPStream.route) {
                RTMPStreamingScreen(
                    onBackClick = {
                        navController.popBackStack()
                    }
                )
            }

            composable(Screen.QuickVisionMode.route) {
                QuickVisionModeScreen(
                    onBackClick = {
                        navController.popBackStack()
                    }
                )
            }

            composable(Screen.LiveAIMode.route) {
                LiveAIModeScreen(
                    onBackClick = {
                        navController.popBackStack()
                    }
                )
            }

            composable(Screen.AlayaConnection.route) {
                AlayaConnectionScreen(
                    onBackClick = { navController.popBackStack() },
                )
            }
        }
    }
}
