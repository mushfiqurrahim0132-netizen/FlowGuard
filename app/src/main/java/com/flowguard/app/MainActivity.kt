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
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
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
import com.flowguard.app.network.LiveSpeedService
import com.flowguard.app.network.NetworkMonitor
import com.flowguard.app.ui.components.ObsidianAmbientBackdrop
import com.flowguard.app.ui.screens.AppListScreen
import com.flowguard.app.ui.screens.DashboardScreen
import com.flowguard.app.ui.theme.FlowGuardColors
import com.flowguard.app.ui.theme.FlowGuardTheme
import com.flowguard.app.vpn.SpeedControlVpnService
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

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
                    },
                    onDispatchLiveSpeedAction = { action ->
                        dispatchLiveSpeedAction(action)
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
        try {
            if (enabled || action == SpeedControlVpnService.ACTION_RECONNECT_ENCRYPTION) {
                ContextCompat.startForegroundService(this, intent)
            } else {
                startService(intent)
            }
        } catch (_: Throwable) {
            if (enabled || action == SpeedControlVpnService.ACTION_RECONNECT_ENCRYPTION) {
                try {
                    ContextCompat.startForegroundService(this, intent)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun dispatchLiveSpeedAction(action: String) {
        val intent = Intent(this, LiveSpeedService::class.java).apply {
            this.action = action
        }
        try {
            if (action == LiveSpeedService.ACTION_START) {
                ContextCompat.startForegroundService(this, intent)
            } else {
                startService(intent)
            }
        } catch (_: Throwable) {
            if (action == LiveSpeedService.ACTION_START) {
                try {
                    ContextCompat.startForegroundService(this, intent)
                } catch (_: Throwable) {
                }
            }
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
    onDispatchServiceAction: (action: String, enabled: Boolean) -> Unit,
    onDispatchLiveSpeedAction: (action: String) -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: FlowGuardRoute.DASHBOARD.route

    var pendingVpnAction by remember { mutableStateOf<String?>(null) }
    var pendingLiveSpeedStart by remember { mutableStateOf(false) }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val actionToRun = pendingVpnAction
        pendingVpnAction = null
        if (result.resultCode == android.app.Activity.RESULT_OK && actionToRun != null) {
            onDispatchServiceAction(actionToRun, true)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (pendingLiveSpeedStart) {
            pendingLiveSpeedStart = false
            if (granted) {
                scope.launch {
                    rulesRepository.setStandaloneSpeedMeterEnabled(true)
                }
                if (!networkMonitor.speedStats.value.isServiceRunning) {
                    onDispatchLiveSpeedAction(LiveSpeedService.ACTION_START)
                }
            } else {
                scope.launch {
                    rulesRepository.setStandaloneSpeedMeterEnabled(false)
                }
            }
            return@rememberLauncherForActivityResult
        }

        val actionToRun = pendingVpnAction ?: return@rememberLauncherForActivityResult
        val prepareIntent = try {
            VpnService.prepare(context)
        } catch (_: Throwable) {
            null
        }
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            pendingVpnAction = null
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
                pendingVpnAction = action
                pendingLiveSpeedStart = false
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                val prepareIntent = try {
                    VpnService.prepare(context)
                } catch (_: Throwable) {
                    null
                }
                if (prepareIntent != null) {
                    pendingVpnAction = action
                    vpnPermissionLauncher.launch(prepareIntent)
                } else {
                    onDispatchServiceAction(action, true)
                }
            }
        }
    }

    val toggleStandaloneSpeedMeter: (Boolean) -> Unit = { enable ->
        if (!enable) {
            scope.launch {
                rulesRepository.setStandaloneSpeedMeterEnabled(false)
            }
            onDispatchLiveSpeedAction(LiveSpeedService.ACTION_STOP)
        } else {
            val needsNotifPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED

            if (needsNotifPermission) {
                pendingVpnAction = null
                pendingLiveSpeedStart = true
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                scope.launch {
                    rulesRepository.setStandaloneSpeedMeterEnabled(true)
                }
                // Only start LiveSpeedService immediately if FlowGuard VPN/Shaper is OFF
                // (otherwise it enters Standby and takes over automatically when VPN/Shaper turn off)
                if (!networkMonitor.speedStats.value.isServiceRunning) {
                    onDispatchLiveSpeedAction(LiveSpeedService.ACTION_START)
                }
            }
        }
    }

    val toggleHideWhenOffline: (Boolean) -> Unit = { hide ->
        scope.launch {
            rulesRepository.setHideSpeedMeterWhenOffline(hide)
        }
        if (networkMonitor.speedStats.value.isSpeedMeterRunning) {
            onDispatchLiveSpeedAction(LiveSpeedService.ACTION_UPDATE_SETTINGS)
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
                            animationSpec = tween(240, easing = FastOutSlowInEasing)
                        ) + fadeIn(tween(200))
                    },
                    exitTransition = {
                        slideOutOfContainer(
                            towards = AnimatedContentTransitionScope.SlideDirection.Left,
                            animationSpec = tween(240, easing = FastOutSlowInEasing)
                        ) + fadeOut(tween(180))
                    },
                    popEnterTransition = {
                        slideIntoContainer(
                            towards = AnimatedContentTransitionScope.SlideDirection.Right,
                            animationSpec = tween(240, easing = FastOutSlowInEasing)
                        ) + fadeIn(tween(200))
                    },
                    popExitTransition = {
                        slideOutOfContainer(
                            towards = AnimatedContentTransitionScope.SlideDirection.Right,
                            animationSpec = tween(240, easing = FastOutSlowInEasing)
                        ) + fadeOut(tween(180))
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
                            },
                            onToggleStandaloneSpeedMeter = toggleStandaloneSpeedMeter,
                            onToggleHideWhenOffline = toggleHideWhenOffline
                        )
                    }
                    composable(FlowGuardRoute.APPS.route) {
                        AppListScreen(
                            rulesRepository = rulesRepository
                        )
                    }
                }

                FloatingLiquidGlassNavBar(
                    currentRoute = currentRoute,
                    onNavigate = { target ->
                        if (currentRoute != target.route) {
                            navController.navigate(target.route) {
                                popUpTo(navController.graph.findStartDestination().id) {
                                    saveState = true
                                }
                                launchSingleTop = true
                                restoreState = true
                            }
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
private fun FloatingLiquidGlassNavBar(
    currentRoute: String,
    onNavigate: (FlowGuardRoute) -> Unit,
    modifier: Modifier = Modifier
) {
    val selectedIndex = if (currentRoute == FlowGuardRoute.APPS.route) 1 else 0
    val slideFraction by animateFloatAsState(
        targetValue = selectedIndex.toFloat(),
        animationSpec = spring(
            dampingRatio = 0.72f,
            stiffness = 380f
        ),
        label = "navLiquidSlide"
    )
    val clamped = slideFraction.coerceIn(0f, 1f)
    val liquidStretch = sin(clamped * PI.toFloat()).coerceIn(0f, 1f)
    val pillAccent = lerp(FlowGuardColors.AmberAccent, FlowGuardColors.TealAccent, clamped)

    val barOuterWidth = 252.dp
    val barHeight = 54.dp
    val innerPadding = 6.dp
    val innerWidth = barOuterWidth - (innerPadding * 2)
    val baseLensWidth = innerWidth / 2f
    val stretchDp = (liquidStretch * 16f).dp
    val lensWidth = (baseLensWidth + stretchDp).coerceAtMost(innerWidth)
    val lensOffsetX = (innerWidth - lensWidth).coerceAtLeast(0.dp) * clamped

    val dockBrush = remember {
        Brush.verticalGradient(
            colors = listOf(Color(0xEB222838), Color(0xF50E121B))
        )
    }
    val dockBorder = remember {
        Brush.linearGradient(
            colors = listOf(FlowGuardColors.GlassBorderBright, FlowGuardColors.GlassBorderDim)
        )
    }

    Box(
        modifier = modifier
            .width(barOuterWidth)
            .height(barHeight)
            .clip(CircleShape)
            .background(dockBrush)
            .drawWithCache {
                val rimBrush = Brush.horizontalGradient(
                    listOf(Color.Transparent, Color.White.copy(alpha = 0.34f), Color.Transparent)
                )
                onDrawBehind {
                    drawLine(
                        brush = rimBrush,
                        start = Offset(size.width * 0.14f, 1.dp.toPx()),
                        end = Offset(size.width * 0.86f, 1.dp.toPx()),
                        strokeWidth = 1.1.dp.toPx()
                    )
                }
            }
            .border(1.dp, dockBorder, CircleShape)
            .padding(innerPadding)
    ) {
        Box(
            modifier = Modifier
                .offset(x = lensOffsetX)
                .width(lensWidth)
                .fillMaxHeight()
                .clip(CircleShape)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            pillAccent.copy(alpha = 0.38f),
                            pillAccent.copy(alpha = 0.18f)
                        )
                    )
                )
                .drawWithCache {
                    val lensRim = Brush.horizontalGradient(
                        listOf(Color.Transparent, Color.White.copy(alpha = 0.52f), Color.Transparent)
                    )
                    onDrawBehind {
                        drawLine(
                            brush = lensRim,
                            start = Offset(size.width * 0.16f, 1.2.dp.toPx()),
                            end = Offset(size.width * 0.84f, 1.2.dp.toPx()),
                            strokeWidth = 1.3.dp.toPx()
                        )
                    }
                }
                .border(
                    width = 1.dp,
                    brush = Brush.verticalGradient(
                        listOf(
                            pillAccent.copy(alpha = 0.78f),
                            pillAccent.copy(alpha = 0.25f)
                        )
                    ),
                    shape = CircleShape
                )
        )

        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FlowGuardRoute.entries.forEachIndexed { index, destination ->
                val selected = selectedIndex == index
                val activeTint = if (index == 0) FlowGuardColors.AmberSoft else FlowGuardColors.TealSoft
                val iconTint by animateColorAsState(
                    targetValue = if (selected) activeTint else FlowGuardColors.TextSecondary,
                    animationSpec = tween(200),
                    label = "navIconTint"
                )
                val labelColor by animateColorAsState(
                    targetValue = if (selected) FlowGuardColors.TextPrimary else FlowGuardColors.TextSecondary,
                    animationSpec = tween(200),
                    label = "navLabelColor"
                )

                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { onNavigate(destination) }
                        ),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = destination.icon,
                        contentDescription = destination.label,
                        tint = iconTint,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = destination.label,
                        style = TextStyle(
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = labelColor
                        )
                    )
                }
            }
        }
    }
}
