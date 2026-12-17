package com.ridervoice.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.launch
import androidx.navigation.navArgument
import com.google.firebase.auth.FirebaseAuth
import com.ridervoice.ui.components.RvBottomNavigationBar
import com.ridervoice.ui.components.shouldShowBottomBar
import com.ridervoice.ui.screens.*
import com.ridervoice.ui.screens.expenses.ExpensesScreen
import com.ridervoice.ui.screens.map.ConvoyRoomWithMapHost
import com.ridervoice.ui.theme.Paper
import com.ridervoice.ui.theme.RvMotion
import com.ridervoice.utils.OEMBatteryWarning
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import com.ridervoice.ui.components.LocalRvFeedback
import com.ridervoice.ui.components.RvFeedbackController
import com.ridervoice.ui.components.RvSnackbarHost
import com.ridervoice.ui.components.rememberRvFeedbackController

internal fun shouldConsumePendingDeepLink(
    pendingToken: String?,
    currentRoute: String?,
    hasUser: Boolean
): Boolean {
    if (pendingToken.isNullOrBlank() || !hasUser) return false
    if (currentRoute == null) return false
    return currentRoute != Routes.SPLASH &&
        currentRoute != Routes.LOGIN &&
        currentRoute != Routes.REGISTER
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NavGraph(
    navController: NavHostController = rememberNavController(),
    startRoute: String? = null,
    feedbackController: RvFeedbackController = rememberRvFeedbackController()
) {
    
    LaunchedEffect(Unit) {
        if (OEMBatteryWarning.isAggressiveOEM()) {
            android.util.Log.w(
                "NavGraph",
                "⚠️ Aggressive OEM detected: ${OEMBatteryWarning.getBatteryOptimizationWarningText()}"
            )
        }
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route

    val pendingDeepLink by DeepLinkHolder.pendingToken.collectAsStateWithLifecycle()
    LaunchedEffect(pendingDeepLink, currentRoute) {
        val token = pendingDeepLink
        val hasUser = try {
            FirebaseAuth.getInstance().currentUser != null
        } catch (_: Exception) { false }
        if (shouldConsumePendingDeepLink(token, currentRoute, hasUser)) {
            val consumed = DeepLinkHolder.consume()
            if (!consumed.isNullOrBlank()) {
                navController.navigate(Routes.joinViaTokenPath(consumed)) {
                    launchSingleTop = true
                }
            }
        }
    }

    val pendingNavRoute by DeepLinkHolder.pendingNavRoute.collectAsStateWithLifecycle()
    LaunchedEffect(pendingNavRoute, currentRoute) {
        val targetRoute = pendingNavRoute
        if (DeepLinkHolder.isAllowedNavRoute(targetRoute) && targetRoute != null &&
            currentRoute != null && currentRoute != Routes.SPLASH && currentRoute != Routes.LOGIN && currentRoute != Routes.REGISTER
        ) {
            val hasUser = try {
                FirebaseAuth.getInstance().currentUser != null
            } catch (_: Exception) { false }
            if (hasUser) {
                val consumed = DeepLinkHolder.consumeNavRoute()
                if (!consumed.isNullOrBlank()) {
                    runCatching { navController.navigate(consumed) { launchSingleTop = true } }
                }
            }
        }
    }

    val isImeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val showBottomBar = shouldShowBottomBar(currentRoute, isImeVisible)

    CompositionLocalProvider(LocalRvFeedback provides feedbackController) {
    Scaffold(
        containerColor = Paper,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (showBottomBar) {
                RvBottomNavigationBar(
                    currentRoute = currentRoute,
                    onHomeClick = {
                        if (currentRoute != Routes.HOME) {
                            navController.navigate(Routes.HOME) {
                                popUpTo(Routes.HOME) { inclusive = false }
                                launchSingleTop = true
                            }
                        }
                    },
                    onHistoryClick = {
                        if (currentRoute != Routes.RIDE_STATS) {
                            navController.navigate(Routes.RIDE_STATS) {
                                popUpTo(Routes.HOME) { inclusive = false }
                                launchSingleTop = true
                            }
                        }
                    },
                    onSquadClick = {
                        if (currentRoute != Routes.SQUAD) {
                            navController.navigate(Routes.SQUAD) {
                                popUpTo(Routes.HOME) { inclusive = false }
                                launchSingleTop = true
                            }
                        }
                    },
                    onSettingsClick = {
                        if (currentRoute != Routes.SETTINGS) {
                            navController.navigate(Routes.SETTINGS) {
                                popUpTo(Routes.HOME) { inclusive = false }
                                launchSingleTop = true
                            }
                        }
                    }
                )
            }
        }
    ) { shellPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = shellPadding.calculateBottomPadding())
        ) {
    val navContext = LocalContext.current
    NavHost(
        navController = navController,
        startDestination = Routes.SPLASH,
        enterTransition = {
            RvMotion.enterTransition(
                initialRoute = initialState.destination.route,
                targetRoute = targetState.destination.route,
                reduceMotion = RvMotion.isReduceMotionEnabled(navContext)
            )
        },
        exitTransition = {
            RvMotion.exitTransition(
                initialRoute = initialState.destination.route,
                targetRoute = targetState.destination.route,
                reduceMotion = RvMotion.isReduceMotionEnabled(navContext)
            )
        },
        popEnterTransition = {
            RvMotion.popEnterTransition(
                initialRoute = initialState.destination.route,
                targetRoute = targetState.destination.route,
                reduceMotion = RvMotion.isReduceMotionEnabled(navContext)
            )
        },
        popExitTransition = {
            RvMotion.popExitTransition(
                initialRoute = initialState.destination.route,
                targetRoute = targetState.destination.route,
                reduceMotion = RvMotion.isReduceMotionEnabled(navContext)
            )
        }
    ) {

        composable(Routes.SPLASH) {
            val splashCtx = LocalContext.current
            val launchCtx = remember(startRoute) {
                SplashSkipPolicy.detectLaunchContext(splashCtx, startRoute = startRoute)
            }
            SplashScreen(
                launchContext = launchCtx,
                onSplashFinished = {
                val hasUser = try {
                    FirebaseAuth.getInstance().currentUser != null
                } catch (e: Exception) {
                    android.util.Log.e("NavGraph", "FirebaseAuth currentUser check failed: ${e.message}")
                    false
                }
                if (hasUser) {
                    navController.navigate(Routes.HOME) {
                        popUpTo(Routes.SPLASH) { inclusive = true }
                    }
                    if (!startRoute.isNullOrBlank() && startRoute != Routes.HOME) {
                        runCatching {
                            navController.navigate(startRoute) {
                                launchSingleTop = true
                            }
                        }
                    }
                } else {
                    navController.navigate(Routes.LOGIN) {
                        popUpTo(Routes.SPLASH) { inclusive = true }
                    }
                }
            })
        }

        composable(Routes.LOGIN) {
            LoginScreen(
                onGoogleSignInClick = {},
                onPhoneOtpClick = null,
                onLoginSuccess = {
                    navController.navigate(Routes.HOME) {
                        popUpTo(Routes.LOGIN) { inclusive = true }
                    }
                },
                onRegisterClick = {
                    navController.navigate(Routes.REGISTER)
                }
            )
        }

        composable(Routes.REGISTER) {
            RegisterScreen(
                onBackClick = { navController.popBackStack() },
                onRegisterSuccess = {
                    navController.navigate(Routes.HOME) {
                        popUpTo(0) { inclusive = true }
                    }
                }
            )
        }

        composable(Routes.HOME) {
            val authVm: com.ridervoice.ui.viewmodels.AuthViewModel = androidx.hilt.navigation.compose.hiltViewModel()
            val homeVm: com.ridervoice.ui.viewmodels.HomeViewModel = androidx.hilt.navigation.compose.hiltViewModel()
            val meshSettingsVm: com.ridervoice.mesh.ui.MeshSettingsViewModel = androidx.hilt.navigation.compose.hiltViewModel()
            HomeScreen(
                viewModel = homeVm,
                onHostRideClick      = { navController.navigate(Routes.HOST_SETUP) },
                onJoinRideClick      = { navController.navigate(Routes.JOIN_ROOM) },
                onInvitesInboxClick  = { navController.navigate(Routes.INVITES_INBOX) },
                onSosClick           = {
                    val activeRoom = homeVm.uiState.value.activeRideRoomId.ifBlank {
                        homeVm.uiState.value.activeRideName.ifBlank { "GLOBAL" }
                    }
                    navController.navigate(Routes.sosPath(activeRoom))
                },
                onSquadClick         = { navController.navigate(Routes.SQUAD) },
                onSettingsClick      = { navController.navigate(Routes.SETTINGS) },
                onRideHistoryClick   = { navController.navigate(Routes.RIDE_STATS) },
                onExpensesClick      = { navController.navigate(Routes.expensesPath()) { launchSingleTop = true } },
                onDeviceSetupClick   = { navController.navigate(Routes.deviceSetupPath("GLOBAL", isHost = false)) },
                onAccountClick       = { navController.navigate(Routes.ACCOUNT) },

                onStartRideClick     = { _ ->
                    homeVm.rejoinConvoy(
                        onNavigateToLobby = { roomId ->
                            navController.navigate(Routes.lobbyPath(roomId))
                        },
                        onNavigateToRide = { rideName, isHost ->
                            navController.navigate(Routes.deviceSetupPath(rideName, isHost = isHost))
                        },
                        onUnavailable = { reason ->
                            feedbackController.showInfo(reason)
                        }
                    )
                },
                onLogoutSuccess      = {
                    meshSettingsVm.clearAllOnSignOut()
                    authVm.signOut(
                        onSignOutComplete = {
                            navController.navigate(Routes.LOGIN) {
                                popUpTo(0) { inclusive = true }
                            }
                        }
                    )
                }
            )
        }

        composable(Routes.EXPENSES, arguments = listOf(navArgument("rideId") {
            type = NavType.StringType
            nullable = true
            defaultValue = null
        })) {
            ExpensesScreen(onBack = { navController.popBackStack() },
                onReplay = { navController.navigate(Routes.rideReplayPath(it)) })
        }
        composable(Routes.HOST_SETUP) {
            HostSetupScreen(
                onConvoyCreated = { convoyName ->
                    navController.navigate(Routes.lobbyPath(convoyName)) {
                        popUpTo(Routes.HOST_SETUP) { inclusive = true }
                    }
                },
                onBackClick = { navController.popBackStack() }
            )
        }

        composable(
            route = Routes.INVITE_FRIENDS,
            arguments = listOf(navArgument("convoyName") { type = NavType.StringType })
        ) { back ->
            val convoyName = back.arguments?.getString("convoyName") ?: ""
            InviteFriendsScreen(
                convoyName   = convoyName,
                onInvitesSent = { navController.navigate(Routes.lobbyPath(convoyName)) },
                onBackClick  = { navController.popBackStack() }
            )
        }

        composable(
            route = Routes.LOBBY,
            arguments = listOf(
                navArgument("convoyName") { type = NavType.StringType },
                navArgument("name") { type = NavType.StringType; defaultValue = ""; nullable = true }
            )
        ) { back ->
            // Navigation-Compose already decodes path/query arguments; do NOT double Uri.decode().
            val convoyName = back.arguments?.getString("convoyName") ?: ""
            val callsign = back.arguments?.getString("name")?.takeIf { it.isNotBlank() }
            LobbyScreen(
                convoyName   = convoyName,
                onStartRide  = { isHost ->
                    navController.navigate(Routes.deviceSetupPath(convoyName, isHost = isHost, callsign = callsign)) {
                        popUpTo(Routes.LOBBY) { inclusive = true }
                    }
                },
                onBackClick  = { navController.popBackStack() }
            )
        }

        composable(Routes.INVITES_INBOX) {
            InvitesInboxScreen(
                onInviteAccepted = { convoyName ->
                    navController.navigate(Routes.lobbyPath(convoyName))
                },
                onBackClick = { navController.popBackStack() },
                onHostRideClick = { navController.navigate(Routes.HOST_SETUP) }
            )
        }

        composable(
            route = Routes.DEVICE_SETUP,
            arguments = listOf(
                navArgument("convoyName") { type = NavType.StringType },
                navArgument("isHost") { type = NavType.BoolType },
                navArgument("callsign") { type = NavType.StringType; defaultValue = ""; nullable = true }
            )
        ) { back ->
            val convoyName = back.arguments?.getString("convoyName") ?: ""
            val isHost     = back.arguments?.getBoolean("isHost") ?: false
            val callsign   = back.arguments?.getString("callsign")?.takeIf { it.isNotBlank() }
            DeviceSetupScreen(
                convoyName  = convoyName,
                isHost      = isHost,
                onReady     = {
                    if (convoyName == "GLOBAL") {
                        navController.popBackStack()
                    } else {
                        val rawName = FirebaseAuth.getInstance().currentUser?.displayName
                        val userName = callsign ?: rawName?.takeIf { it.isNotBlank() } ?: "Rider"
                        val safeConvoy = if (convoyName.isNotBlank()) convoyName else "Convoy"
                        navController.popBackStack(Routes.HOME, inclusive = false)
                        navController.navigate(Routes.activeRideHudPath(safeConvoy, userName))
                    }
                },
                onBackClick = { navController.popBackStack() }
            )
        }

        composable(
            route = Routes.ACTIVE_RIDE_HUD,
            arguments = listOf(
                navArgument("roomName") { type = NavType.StringType },
                navArgument("userName") { type = NavType.StringType }
            )
        ) { back ->
            com.ridervoice.ui.theme.KeepRideScreenOnEffect()
            val roomName = back.arguments?.getString("roomName") ?: ""
            val userName = back.arguments?.getString("userName") ?: ""
            val meshSettings by com.ridervoice.mesh.OfflineMeshGate.settingsFlow.collectAsStateWithLifecycle()
            val showOfflineOverlay = com.ridervoice.mesh.selectRoomHost(
                com.ridervoice.mesh.OfflineMeshGate.decision(offlineMeshEnabled = meshSettings.offlineMeshEnabled)
            ) == com.ridervoice.mesh.RoomHostSelection.OFFLINE_AWARE
            ConvoyRoomWithMapHost(roomName = roomName) {
                androidx.compose.foundation.layout.Box(modifier = androidx.compose.ui.Modifier.fillMaxSize()) {
                    // Keep RoomScreen at a single stable composition slot so toggling offlineMeshEnabled
                    // never unmounts/recreates RoomScreen or resets its UI state.
                    RoomScreen(
                        roomName = roomName,
                        userName = userName,
                        onLeave = {
                            navController.navigate(Routes.POST_RIDE_SUMMARY) {
                                popUpTo(Routes.HOME) { inclusive = false }
                            }
                        },
                        onSosClick = {
                            navController.navigate(Routes.sosPath(roomName))
                        }
                    )
                    if (showOfflineOverlay) {
                        com.ridervoice.mesh.ui.OfflineAwareRoomOverlay(
                            onPairBackupClick = {
                                navController.navigate(Routes.OFFLINE_MESH_LOBBY)
                            }
                        )
                    }
                }
            }
        }

        composable(
            route = Routes.SOS,
            arguments = listOf(navArgument("roomName") { type = NavType.StringType })
        ) { back ->
            val roomName = back.arguments?.getString("roomName") ?: ""
            val vm: com.ridervoice.ui.viewmodels.SosViewModel = androidx.hilt.navigation.compose.hiltViewModel()
            val state by vm.state.collectAsStateWithLifecycle()

            SosScreen(
                state = state,
                onCancelClick = {
                    if (state is com.ridervoice.ui.viewmodels.SosState.Sent) {
                        vm.cancelAlert(roomName)
                    }
                    navController.popBackStack()
                },
                onSend = { vm.sendAlert(roomName) }
            )
        }

        composable(Routes.POST_RIDE_SUMMARY) {
            val vm: com.ridervoice.ui.viewmodels.PostRideSummaryViewModel = androidx.hilt.navigation.compose.hiltViewModel()
            val summary by vm.summary.collectAsStateWithLifecycle()
            val isFinalizing by vm.isFinalizing.collectAsStateWithLifecycle()
            val sawSummary = remember { androidx.compose.runtime.mutableStateOf(false) }

            val current = summary
            if (current != null) {
                sawSummary.value = true
                PostRideSummaryScreen(
                    durationMinutes = current.durationMinutes,
                    distanceKm      = current.distanceKm,
                    topSpeed        = current.topSpeedKmh,
                    convoyName      = vm.convoyName,
                    testNumber      = vm.testNumber,
                    sampleCount     = vm.sampleCount,
                    lastMetric      = vm.latestMetric,
                    onSaveWithNotes = { rideTitle, privacy, notes ->
                        vm.save(rideTitle = rideTitle, privacy = privacy, notes = notes)
                    },
                    onDiscard = {
                        vm.discard()
                        navController.navigate(Routes.HOME) { popUpTo(0) { inclusive = true } }
                    }
                )
            } else {
                // WP-25: Wait for RideRecorder.stopRecording() to flush summary instead of
                // immediately bouncing to HOME before Room finishes writing.
                LaunchedEffect(isFinalizing, sawSummary.value) {
                    if (sawSummary.value) {
                        navController.navigate(Routes.HOME) { popUpTo(0) { inclusive = true } }
                    } else if (!isFinalizing) {
                        kotlinx.coroutines.delay(1_200L)
                        if (vm.summary.value == null && !vm.isFinalizing.value) {
                            navController.navigate(Routes.HOME) { popUpTo(0) { inclusive = true } }
                        }
                    }
                }
                androidx.compose.foundation.layout.Box(
                    modifier = androidx.compose.ui.Modifier.fillMaxSize(),
                    contentAlignment = androidx.compose.ui.Alignment.Center
                ) {
                    androidx.compose.material3.CircularProgressIndicator()
                }
            }
        }

        composable(Routes.SQUAD) {
            SquadScreen(
                onBackClick = { navController.popBackStack() },
                onJoinRoom = { roomName ->
                    navController.navigate(Routes.deviceSetupPath(roomName, isHost = false))
                },
                onOpenRequests = {
                    navController.navigate(Routes.SQUAD_REQUESTS)
                }
            )
        }
        composable(Routes.SQUAD_REQUESTS) {
            SquadRequestsScreen(
                onBackClick = { navController.popBackStack() }
            )
        }
        composable(Routes.ACCOUNT) {
            AccountScreen(
                onBackClick = { navController.popBackStack() },
                onNavigateToSettings = { navController.navigate(Routes.SETTINGS) },
                onCheckForUpdates = { navController.navigate(Routes.SETTINGS) },
                onAccountDeleted = {
                    navController.navigate(Routes.LOGIN) {
                        popUpTo(0) { inclusive = true }
                    }
                }
            )
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(
                onBackClick = { navController.navigateUp() },
                onNavigateToAccount = { navController.navigate(Routes.ACCOUNT) },
                onDeviceSetupClick = { navController.navigate(Routes.deviceSetupPath("GLOBAL", isHost = false)) },
                onSignOutSuccess = {
                    navController.navigate(Routes.LOGIN) { popUpTo(0) { inclusive = true } }
                },
                onNavigateToOfflineMeshLobby = {
                    navController.navigate(Routes.OFFLINE_MESH_LOBBY)
                }
            )
        }
        composable(Routes.RIDE_STATS) {
            RideStatsScreen(
                onBackClick = { navController.popBackStack() },
                onReplayRide = { rideId ->
                    navController.navigate(Routes.rideReplayPath(rideId))
                }
            )
        }
        composable(Routes.JOIN_ROOM) {
            JoinRoomScreen(
                onJoin = { roomCode, callsign ->
                    navController.navigate(Routes.lobbyPath(roomCode, name = callsign.takeIf { it.isNotBlank() }))
                },
                onBackClick = { navController.popBackStack() }
            )
        }
        composable(
            route = Routes.JOIN_VIA_TOKEN,
            arguments = listOf(navArgument("token") { type = NavType.StringType })
        ) { backStackEntry ->
            val token = backStackEntry.arguments?.getString("token") ?: ""
            JoinRoomScreen(
                initialToken = token,
                onJoin = { roomCode, callsign ->
                    navController.navigate(Routes.lobbyPath(roomCode, name = callsign.takeIf { it.isNotBlank() }))
                },
                onBackClick = { navController.popBackStack() }
            )
        }
        composable(
            route = Routes.RIDE_REPLAY,
            arguments = listOf(navArgument("rideId") { type = NavType.StringType; defaultValue = "latest" })
        ) { backStackEntry ->
            val rideId = backStackEntry.arguments?.getString("rideId") ?: "latest"
            val statsVm: com.ridervoice.ui.viewmodels.RideStatsViewModel = androidx.hilt.navigation.compose.hiltViewModel()
            val replay by statsVm.replayData.collectAsStateWithLifecycle()
            LaunchedEffect(rideId) {
                statsVm.loadReplay(rideId)
            }
            RideReplayScreen(
                rideId = replay?.sessionId ?: rideId,
                session = replay?.session,
                waypoints = replay?.waypoints ?: emptyList(),
                events = replay?.events ?: emptyList(),
                errorMessage = replay?.errorMessage,
                isLoading = replay == null,
                onRetry = { statsVm.loadReplay(rideId) },
                onSplit = { id ->
                    if (navController.previousBackStackEntry?.destination?.route == Routes.EXPENSES) {
                        navController.popBackStack()
                    } else {
                        navController.navigate(Routes.expensesPath(id)) { launchSingleTop = true }
                    }
                },
                onTrack = statsVm::transferTrack,
                trackStatus = replay?.trackStatus,
                onBack = { navController.popBackStack() }
            )
        }
        composable(Routes.OFFLINE_MESH_LOBBY) {
            if (!com.ridervoice.mesh.OfflineMeshGate.isStandaloneOfflineAllowed()) {
                LaunchedEffect(Unit) {
                    navController.popBackStack()
                }
                return@composable
            }
            com.ridervoice.mesh.ui.OfflineMeshLobbyScreen(
                onBackClick = { navController.popBackStack() },
                onEnterSession = { navController.navigate(Routes.OFFLINE_MESH_HUD) }
            )
        }
        @OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
        composable(
            route = Routes.OFFLINE_MESH_HUD
        ) {
            if (!com.ridervoice.mesh.OfflineMeshGate.isStandaloneOfflineAllowed()) {
                LaunchedEffect(Unit) {
                    navController.popBackStack()
                }
                return@composable
            }
            com.ridervoice.ui.theme.KeepRideScreenOnEffect()
            val viewModel: com.ridervoice.mesh.ui.OfflineMeshViewModel = androidx.hilt.navigation.compose.hiltViewModel()
            val session by viewModel.activeSession.collectAsStateWithLifecycle()
            val s = session ?: run {
                LaunchedEffect(Unit) {
                    navController.popBackStack()
                }
                return@composable
            }
            val context = LocalContext.current
            val transport = viewModel.transport
            val liveKitConflict by viewModel.liveKitConflictError.collectAsStateWithLifecycle()

            LaunchedEffect(s.sessionId) {
                viewModel.startSession(s)
            }

            LaunchedEffect(transport, s) {
                transport.state.collect { state ->
                    when (state) {
                        com.ridervoice.mesh.transport.VoiceTransportState.CONNECTED -> {
                            com.ridervoice.services.MeshForegroundService.start(context)
                        }
                        com.ridervoice.mesh.transport.VoiceTransportState.FAILED,
                        com.ridervoice.mesh.transport.VoiceTransportState.STOPPED -> {
                            com.ridervoice.services.MeshForegroundService.stop(context)
                        }
                        else -> {}
                    }
                }
            }

            if (liveKitConflict) {
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = {
                        viewModel.clearConflictError()
                        navController.popBackStack()
                    },
                    title = { androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(com.ridervoice.R.string.mesh_title)) },
                    text = { androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(com.ridervoice.R.string.mesh_mic_busy_livekit)) },
                    confirmButton = {
                        androidx.compose.material3.TextButton(onClick = {
                            viewModel.clearConflictError()
                            navController.popBackStack()
                        }) {
                            androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(android.R.string.ok))
                        }
                    }
                )
            }

            com.ridervoice.mesh.ui.OfflineRoomScreen(
                sessionCode = s.pairingCode,
                transport = transport,
                onLeave = {
                    viewModel.leave()
                    navController.popBackStack()
                }
            )
        }
    }
            RvSnackbarHost(
                controller = feedbackController,
                suppressed = currentRoute == Routes.SOS,
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }
    }
    }
}
