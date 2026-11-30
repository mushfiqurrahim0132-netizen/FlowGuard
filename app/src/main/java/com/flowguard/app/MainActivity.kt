package com.flowguard.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.flowguard.app.data.RulesRepository
import com.flowguard.app.network.NetworkMonitor
import com.flowguard.app.ui.components.ObsidianAmbientBackdrop
import com.flowguard.app.ui.components.glassPressScale
import com.flowguard.app.ui.screens.AppListScreen
import com.flowguard.app.ui.screens.DashboardScreen
import com.flowguard.app.ui.theme.FlowGuardColors
import com.flowguard.app.ui.theme.FlowGuardTheme
import com.flowguard.app.vpn.SpeedControlVpnService

class MainActivity : ComponentActivity() {

    private lateinit var rulesRepository: RulesRepository
    private lateinit var networkMonitor: NetworkMonitor

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )

        rulesRepository = RulesRepository.getInstance(applicationContext)
        networkMonitor = NetworkMonitor.getInstance(applicationContext)
        networkMonitor.startMonitoring()

        setContent {
            FlowGuardTheme {
                FlowGuardRootApp(
                    rulesRepository = rulesRepository,
                    networkMonitor = networkMonitor,
                    onDispatchServiceAction = { action, enabled ->
                        dispatchVpnAction(action, enabled)
                    }
                )
            }
        }
    }

    private fun dispatchVpnAction(action: String, enabled: Boolean) {
        val intent = Intent(this, SpeedControlVpnService::class.java).apply {
            this.action = action
            putExtra(SpeedControlVpnService.EXTRA_ENABLED, enabled)
        }
        if (enabled || action == SpeedControlVpnService.ACTION_RECONNECT_ENCRYPTION) {
            ContextCompat.startForegroundService(this, intent)
        } else {
            startService(intent)
        }
    }
}

private enum class FlowGuardRoute(val route: String, val label: String, val icon: ImageVector) {
    DASHBOARD("dashboard", "Monitor", Icons.Rounded.Speed),
    APPS("apps", "Apps", Icons.Rounded.Apps)
}

@Composable
private fun FlowGuardRootApp(
    rulesRepository: RulesRepository,
    networkMonitor: NetworkMonitor,
    onDispatchServiceAction: (action: String, enabled: Boolean) -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: FlowGuardRoute.DASHBOARD.route

    var pendingAction by remember { mutableStateOf<String?>(null) }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val actionToRun = pendingAction
        pendingAction = null
        if (result.resultCode == android.app.Activity.RESULT_OK && actionToRun != null) {
            onDispatchServiceAction(actionToRun, true)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        val actionToRun = pendingAction ?: return@rememberLauncherForActivityResult
        val prepareIntent = VpnService.prepare(context)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            pendingAction = null
            onDispatchServiceAction(actionToRun, true)
        }
    }

    val requestEnableFeature: (String, Boolean) -> Unit = { action, enable ->
        if (!enable) {
            onDispatchServiceAction(action, false)
        } else {
            val needsNotifPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED

            if (needsNotifPermission) {
                pendingAction = action
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                val prepareIntent = VpnService.prepare(context)
                if (prepareIntent != null) {
                    pendingAction = action
                    vpnPermissionLauncher.launch(prepareIntent)
                } else {
                    onDispatchServiceAction(action, true)
                }
            }
        }
    }

    ObsidianAmbientBackdrop {
        Scaffold(
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets(0, 0, 0, 0)
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .statusBarsPadding()
            ) {
                NavHost(
                    navController = navController,
                    startDestination = FlowGuardRoute.DASHBOARD.route,
                    enterTransition = {
                        slideIntoContainer(
                            towards = AnimatedContentTransitionScope.SlideDirection.Left,
                            animationSpec = tween(290, easing = FastOutSlowInEasing)
                        ) + fadeIn(tween(240)) + scaleIn(initialScale = 0.96f, animationSpec = tween(280))
                    },
                    exitTransition = {
                        slideOutOfContainer(
                            towards = AnimatedContentTransitionScope.SlideDirection.Left,
                            animationSpec = tween(290, easing = FastOutSlowInEasing)
                        ) + fadeOut(tween(190)) + scaleOut(targetScale = 0.96f, animationSpec = tween(260))
                    },
                    popEnterTransition = {
                        slideIntoContainer(
                            towards = AnimatedContentTransitionScope.SlideDirection.Right,
                            animationSpec = tween(290, easing = FastOutSlowInEasing)
                        ) + fadeIn(tween(240)) + scaleIn(initialScale = 0.96f, animationSpec = tween(280))
                    },
                    popExitTransition = {
                        slideOutOfContainer(
                            towards = AnimatedContentTransitionScope.SlideDirection.Right,
                            animationSpec = tween(290, easing = FastOutSlowInEasing)
                        ) + fadeOut(tween(190)) + scaleOut(targetScale = 0.96f, animationSpec = tween(260))
                    },
                    modifier = Modifier.fillMaxSize()
                ) {
                    composable(FlowGuardRoute.DASHBOARD.route) {
                        DashboardScreen(
                            rulesRepository = rulesRepository,
                            networkMonitor = networkMonitor,
                            onToggleShaper = { enable ->
                                requestEnableFeature(SpeedControlVpnService.ACTION_SET_SHAPER, enable)
                            },
                            onToggleEncryption = { enable ->
                                requestEnableFeature(SpeedControlVpnService.ACTION_SET_ENCRYPTION, enable)
                            },
                            onReconnectEncryption = {
                                onDispatchServiceAction(SpeedControlVpnService.ACTION_RECONNECT_ENCRYPTION, true)
                            }
                        )
                    }
                    composable(FlowGuardRoute.APPS.route) {
                        AppListScreen(
                            rulesRepository = rulesRepository
                        )
                    }
                }

                FloatingGlassNavBar(
                    currentRoute = currentRoute,
                    onNavigate = { target ->
                        navController.navigate(target.route) {
                            popUpTo(navController.graph.findStartDestination().id) {
                                saveState = true
                            }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 16.dp)
                )
            }
        }
    }
}

@Composable
private fun FloatingGlassNavBar(
    currentRoute: String,
    onNavigate: (FlowGuardRoute) -> Unit,
    modifier: Modifier = Modifier
) {
    val pillBrush = remember {
        Brush.verticalGradient(
            colors = listOf(Color(0xE6222838), Color(0xF210141D))
        )
    }
    val borderBrush = remember {
        Brush.linearGradient(
            colors = listOf(FlowGuardColors.GlassBorderBright, FlowGuardColors.GlassBorderDim)
        )
    }

    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(pillBrush)
            .border(1.dp, borderBrush, CircleShape)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FlowGuardRoute.entries.forEach { destination ->
            val selected = currentRoute == destination.route
            val pillBg by animateColorAsState(
                targetValue = if (selected) FlowGuardColors.AmberGlow else Color.Transparent,
                animationSpec = tween(220),
                label = "navPillBg"
            )
            val tint by animateColorAsState(
                targetValue = if (selected) FlowGuardColors.AmberSoft else FlowGuardColors.TextSecondary,
                animationSpec = tween(220),
                label = "navPillTint"
            )

            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(pillBg)
                    .then(
                        if (selected) {
                            Modifier.border(
                                1.dp,
                                FlowGuardColors.AmberAccent.copy(alpha = 0.55f),
                                CircleShape
                            )
                        } else {
                            Modifier
                        }
                    )
                    .glassPressScale { onNavigate(destination) }
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = destination.icon,
                    contentDescription = destination.label,
                    tint = tint,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = destination.label,
                    style = TextStyle(
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (selected) FlowGuardColors.TextPrimary else FlowGuardColors.TextSecondary
                    )
                )
            }
        }
    }
}
