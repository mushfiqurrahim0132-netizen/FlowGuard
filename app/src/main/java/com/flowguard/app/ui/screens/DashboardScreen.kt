package com.flowguard.app.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.CellTower
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flowguard.app.data.CustomWireGuardConfig
import com.flowguard.app.data.DailyUsageStats
import com.flowguard.app.data.EncryptionMode
import com.flowguard.app.data.FlowGuardConfig
import com.flowguard.app.data.GlobalLimits
import com.flowguard.app.data.NetworkType
import com.flowguard.app.data.RulesRepository
import com.flowguard.app.network.EncryptionState
import com.flowguard.app.network.EncryptionStatus
import com.flowguard.app.network.NetworkMonitor
import com.flowguard.app.ui.components.DeveloperFooterBadge
import com.flowguard.app.ui.components.FastGlassToggleSwitch
import com.flowguard.app.ui.components.GlassTickSlider
import com.flowguard.app.ui.components.GlassToggleSwitch
import com.flowguard.app.ui.components.LiquidGlassSegmentedControl
import com.flowguard.app.ui.components.LiveSpeedGaugeAndSparkline
import com.flowguard.app.ui.components.MAX_SLIDER_KBPS
import com.flowguard.app.ui.components.SmokedGlassCard
import com.flowguard.app.ui.components.formatBytesTotal
import com.flowguard.app.ui.components.glassPressScale
import com.flowguard.app.ui.theme.FlowGuardColors
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
fun DashboardScreen(
    rulesRepository: RulesRepository,
    networkMonitor: NetworkMonitor,
    onToggleShaper: (Boolean) -> Unit,
    onToggleEncryption: (Boolean) -> Unit,
    onReconnectEncryption: () -> Unit,
    onToggleStandaloneSpeedMeter: (Boolean) -> Unit,
    onToggleHideWhenOffline: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val config by rulesRepository.configFlow.collectAsStateWithLifecycle(initialValue = FlowGuardConfig())
    val usage by rulesRepository.dailyUsageFlow.collectAsStateWithLifecycle(initialValue = DailyUsageStats())
    val monthlyHistory by rulesRepository.monthlyUsageHistoryFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val networkType by networkMonitor.networkType.collectAsStateWithLifecycle()
    val encryptionStatus by networkMonitor.encryptionStatus.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var selectedProfile by remember { mutableStateOf(NetworkType.WIFI) }
    LaunchedEffect(networkType) {
        if (networkType == NetworkType.WIFI || networkType == NetworkType.MOBILE) {
            selectedProfile = networkType
        }
    }

    val activeRuleCount by remember(config.appRules) {
        derivedStateOf { config.appRules.size }
    }

    var showCustomWgDialog by remember { mutableStateOf(false) }

    val isEncryptionOn = encryptionStatus.state == EncryptionState.CONNECTED ||
        encryptionStatus.state == EncryptionState.HANDSHAKING ||
        encryptionStatus.state == EncryptionState.REGISTERING

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 108.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "header") {
            DashboardHeaderSection(
                networkType = networkType,
                networkMonitor = networkMonitor
            )
        }

        // Switch 1: Independent Speed Control (Traffic Shaper)
        item(key = "shaper_card") {
            MasterShaperCardSection(
                networkMonitor = networkMonitor,
                isEncryptionAlsoOn = encryptionStatus.state == EncryptionState.CONNECTED,
                networkType = networkType,
                activeAppRulesCount = activeRuleCount,
                onToggle = onToggleShaper
            )
        }

        // Switch 2: Independent 1.1.1.1 WARP / Custom WireGuard VPN Encryption Switch
        item(key = "encryption_card") {
            IndependentEncryptionCard(
                isEnabled = isEncryptionOn,
                encryptionStatus = encryptionStatus,
                selectedMode = config.encryptionMode,
                customConfig = config.customWireGuard,
                hasWarpKeys = config.warpCredentials.isValid,
                onToggle = { wantOn ->
                    if (wantOn && config.encryptionMode == EncryptionMode.CUSTOM_WIREGUARD && !config.customWireGuard.isValid) {
                        showCustomWgDialog = true
                    } else {
                        onToggleEncryption(wantOn)
                    }
                },
                onSelectMode = { mode ->
                    scope.launch {
                        rulesRepository.setEncryptionMode(mode)
                        if (isEncryptionOn) {
                            if (mode == EncryptionMode.CUSTOM_WIREGUARD && !config.customWireGuard.isValid) {
                                showCustomWgDialog = true
                            } else {
                                onReconnectEncryption()
                            }
                        }
                    }
                },
                onOpenCustomConfig = { showCustomWgDialog = true },
                onRegenerateWarpKeys = {
                    scope.launch {
                        rulesRepository.clearWarpCredentials()
                        if (isEncryptionOn && config.encryptionMode == EncryptionMode.WARP_AUTO) {
                            onReconnectEncryption()
                        }
                    }
                }
            )
        }

        // Switch 3: Standalone Status-Bar Live Speed Meter (No VPN Icon + Offline Auto-Hide)
        item(key = "standalone_speed_meter_card") {
            StandaloneSpeedMeterCard(
                networkMonitor = networkMonitor,
                networkType = networkType,
                prefEnabled = config.standaloneSpeedMeterEnabled,
                hideWhenOffline = config.hideSpeedMeterWhenOffline,
                onToggleMeter = onToggleStandaloneSpeedMeter,
                onToggleHideWhenOffline = onToggleHideWhenOffline
            )
        }

        // Isolated Live Speed Gauge — ticks ONLY recompose this card, keeping scrolling 120fps!
        item(key = "live_gauge") {
            LiveSpeedGaugeCard(networkMonitor = networkMonitor)
        }

        item(key = "global_limits") {
            GlobalLimitsControlCard(
                limits = config.globalLimits,
                selectedProfile = selectedProfile,
                activeNetwork = networkType,
                onSelectProfile = { selectedProfile = it },
                onCommitLimits = { updated ->
                    scope.launch {
                        rulesRepository.updateGlobalLimits(updated)
                    }
                }
            )
        }

        item(key = "usage_summary") {
            DailyUsageSummaryCard(
                usage = usage,
                monthlyHistory = monthlyHistory,
                networkMonitor = networkMonitor,
                onResetUsage = {
                    scope.launch { rulesRepository.resetDailyUsage() }
                }
            )
        }

        item(key = "dev_footer") {
            DeveloperFooterBadge()
        }
    }

    if (showCustomWgDialog) {
        CustomWireGuardConfigDialog(
            initial = config.customWireGuard,
            onDismiss = { showCustomWgDialog = false },
            onSave = { updatedCfg ->
                showCustomWgDialog = false
                scope.launch {
                    rulesRepository.saveCustomWireGuardConfig(updatedCfg)
                    rulesRepository.setEncryptionMode(EncryptionMode.CUSTOM_WIREGUARD)
                    if (isEncryptionOn) {
                        onReconnectEncryption()
                    }
                }
            }
        )
    }
}

@Composable
private fun StandaloneSpeedMeterCard(
    networkMonitor: NetworkMonitor,
    networkType: NetworkType,
    prefEnabled: Boolean,
    hideWhenOffline: Boolean,
    onToggleMeter: (Boolean) -> Unit,
    onToggleHideWhenOffline: (Boolean) -> Unit
) {
    val speedStats by networkMonitor.speedStats.collectAsStateWithLifecycle()
    val isVpnActive = speedStats.isServiceRunning
    val isMeterRunning = speedStats.isSpeedMeterRunning
    val isChecked = isMeterRunning || (prefEnabled && isVpnActive)
    val isOfflineHidden = isMeterRunning && networkType == NetworkType.NONE && hideWhenOffline

    val accent = FlowGuardColors.WarpCyan
    val badgeBg by animateColorAsState(
        targetValue = if (isChecked) accent.copy(alpha = 0.22f) else Color(0xFF1A202D),
        label = "meterBadgeBg"
    )

    SmokedGlassCard(
        accentGlow = if (isMeterRunning && !isOfflineHidden) accent else null,
        shimmerTrigger = isMeterRunning,
        modifier = Modifier.animateContentSize(animationSpec = spring())
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(badgeBg)
                            .border(
                                1.dp,
                                if (isChecked) accent.copy(alpha = 0.55f) else FlowGuardColors.GlassBorderMid,
                                CircleShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Speed,
                            contentDescription = "Status Bar Speed Meter",
                            tint = if (isChecked) accent else FlowGuardColors.TextSecondary,
                            modifier = Modifier.size(21.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(14.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "Live Speed Meter",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = FlowGuardColors.TextPrimary
                                )
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(
                                        when {
                                            isOfflineHidden -> Color(0x55222938)
                                            isMeterRunning -> accent.copy(alpha = 0.22f)
                                            isChecked && isVpnActive -> FlowGuardColors.TealAccent.copy(alpha = 0.20f)
                                            else -> Color(0x55222938)
                                        }
                                    )
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = when {
                                        isOfflineHidden -> "HIDDEN"
                                        isMeterRunning -> "NO VPN"
                                        isChecked && isVpnActive -> "STANDBY"
                                        else -> "NO VPN"
                                    },
                                    maxLines = 1,
                                    softWrap = false,
                                    style = TextStyle(
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.6.sp,
                                        color = when {
                                            isOfflineHidden -> FlowGuardColors.TextMuted
                                            isMeterRunning -> accent
                                            isChecked && isVpnActive -> FlowGuardColors.TealSoft
                                            else -> FlowGuardColors.TextMuted
                                        }
                                    )
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = when {
                                isOfflineHidden -> "Hidden while offline • Auto-shows on reconnect"
                                isMeterRunning -> "Status bar speed active • Works with other VPNs"
                                isChecked && isVpnActive -> "Auto-takes over when Speed Control & VPN turn off"
                                else -> "Show real-time speed without VPN icon"
                            },
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(
                                fontSize = 12.sp,
                                color = FlowGuardColors.TextSecondary
                            )
                        )
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                GlassToggleSwitch(
                    checked = isChecked,
                    onCheckedChange = onToggleMeter,
                    activeColor = accent,
                    checkedIcon = Icons.Rounded.Speed,
                    uncheckedIcon = Icons.Rounded.PowerSettingsNew
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0x551B2230))
                    .border(1.dp, FlowGuardColors.GlassBorderDim, RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WifiOff,
                        contentDescription = "Hide when offline",
                        tint = if (hideWhenOffline) FlowGuardColors.TealSoft else FlowGuardColors.TextMuted,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        Text(
                            text = "Hide When Offline",
                            style = TextStyle(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = FlowGuardColors.TextPrimary
                            )
                        )
                        Text(
                            text = "Only display speed when internet is connected",
                            style = TextStyle(
                                fontSize = 10.sp,
                                color = FlowGuardColors.TextMuted
                            )
                        )
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                FastGlassToggleSwitch(
                    checked = hideWhenOffline,
                    onCheckedChange = onToggleHideWhenOffline,
                    activeColor = FlowGuardColors.TealAccent,
                    checkedIcon = Icons.Rounded.Check,
                    uncheckedIcon = Icons.Rounded.Close
                )
            }
        }
    }
}

@Composable
private fun LiveSpeedGaugeCard(networkMonitor: NetworkMonitor) {
    val speedStats by networkMonitor.speedStats.collectAsStateWithLifecycle()
    val isActive = speedStats.isAnyMonitorActive
    val dlHistory = remember { mutableStateListOf<Long>().apply { repeat(36) { add(0L) } } }
    val ulHistory = remember { mutableStateListOf<Long>().apply { repeat(36) { add(0L) } } }

    LaunchedEffect(speedStats) {
        dlHistory.removeAt(0)
        dlHistory.add(if (speedStats.isAnyMonitorActive) speedStats.downloadBytesPerSec else 0L)
        ulHistory.removeAt(0)
        ulHistory.add(if (speedStats.isAnyMonitorActive) speedStats.uploadBytesPerSec else 0L)
    }

    SmokedGlassCard(
        accentGlow = if (isActive) FlowGuardColors.TealAccent else null,
        shimmerTrigger = isActive
    ) {
        LiveSpeedGaugeAndSparkline(
            dlBytesPerSec = speedStats.downloadBytesPerSec,
            ulBytesPerSec = speedStats.uploadBytesPerSec,
            dlHistory = dlHistory,
            ulHistory = ulHistory,
            isActive = isActive
        )
    }
}

@Composable
private fun DashboardHeaderSection(
    networkType: NetworkType,
    networkMonitor: NetworkMonitor
) {
    val speedStats by networkMonitor.speedStats.collectAsStateWithLifecycle()
    val isAnyActive = speedStats.isAnyMonitorActive

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column {
            Text(
                text = "FLOWGUARD",
                style = TextStyle(
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.6.sp,
                    color = FlowGuardColors.TealAccent
                )
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Traffic Shaper",
                style = TextStyle(
                    fontSize = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.5).sp,
                    color = FlowGuardColors.TextPrimary
                )
            )
        }

        val (netText, netIcon, netTint) = when (networkType) {
            NetworkType.WIFI -> Triple("Wi-Fi", Icons.Rounded.Wifi, FlowGuardColors.TealSoft)
            NetworkType.MOBILE -> Triple("Mobile", Icons.Rounded.CellTower, FlowGuardColors.AmberSoft)
            NetworkType.NONE -> Triple("Offline", Icons.Rounded.Wifi, FlowGuardColors.TextMuted)
        }

        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(Color(0xB3161B26))
                .border(
                    width = 1.dp,
                    color = if (isAnyActive) netTint.copy(alpha = 0.55f) else FlowGuardColors.GlassBorderMid,
                    shape = CircleShape
                )
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = netIcon,
                contentDescription = netText,
                tint = netTint,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = netText,
                style = TextStyle(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = FlowGuardColors.TextPrimary
                )
            )
        }
    }
}

@Composable
private fun MasterShaperCardSection(
    networkMonitor: NetworkMonitor,
    isEncryptionAlsoOn: Boolean,
    networkType: NetworkType,
    activeAppRulesCount: Int,
    onToggle: (Boolean) -> Unit
) {
    val speedStats by networkMonitor.speedStats.collectAsStateWithLifecycle()
    val isRunning = speedStats.isShaperActive
    val droppedIpv6Packets = speedStats.droppedIpv6Packets

    val badgeBg by animateColorAsState(
        targetValue = if (isRunning) FlowGuardColors.AmberGlow else Color(0xFF1A202D),
        label = "shaperBadgeBg"
    )
    val iconTint by animateColorAsState(
        targetValue = if (isRunning) FlowGuardColors.AmberAccent else FlowGuardColors.TextSecondary,
        label = "shaperIconTint"
    )

    SmokedGlassCard(
        accentGlow = if (isRunning) FlowGuardColors.AmberAccent else null,
        shimmerTrigger = isRunning,
        modifier = Modifier.animateContentSize(animationSpec = spring())
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(badgeBg)
                            .border(
                                1.dp,
                                if (isRunning) FlowGuardColors.AmberAccent.copy(alpha = 0.55f) else FlowGuardColors.GlassBorderMid,
                                CircleShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Shield,
                            contentDescription = "Traffic Shaper",
                            tint = iconTint,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                    Column {
                        AnimatedContent(targetState = isRunning, label = "shaperTitleAnim") { active ->
                            Text(
                                text = if (active) "Speed Control Active" else "Speed Control Off",
                                style = TextStyle(
                                    fontSize = 17.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = FlowGuardColors.TextPrimary
                                )
                            )
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = if (isRunning) {
                                val netName = if (networkType == NetworkType.MOBILE) "Mobile" else "Wi-Fi"
                                val exitPath = if (isEncryptionAlsoOn) "Encrypted" else "Direct ISP"
                                "$netName • $exitPath • Per-app override on"
                            } else {
                                "Bandwidth caps & app rules (no VPN required)"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(
                                fontSize = 12.sp,
                                color = FlowGuardColors.TextSecondary
                            )
                        )
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                GlassToggleSwitch(
                    checked = isRunning,
                    onCheckedChange = onToggle,
                    activeColor = FlowGuardColors.AmberAccent,
                    checkedIcon = Icons.Rounded.Bolt,
                    uncheckedIcon = Icons.Rounded.PowerSettingsNew
                )
            }

            if (isRunning) {
                Spacer(modifier = Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MiniInfoPill(
                        label = "App Rules",
                        value = "$activeAppRulesCount active",
                        modifier = Modifier.weight(1f)
                    )
                    MiniInfoPill(
                        label = "IPv6 Shield",
                        value = "$droppedIpv6Packets pkts",
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun IndependentEncryptionCard(
    isEnabled: Boolean,
    encryptionStatus: EncryptionStatus,
    selectedMode: EncryptionMode,
    customConfig: CustomWireGuardConfig,
    hasWarpKeys: Boolean,
    onToggle: (Boolean) -> Unit,
    onSelectMode: (EncryptionMode) -> Unit,
    onOpenCustomConfig: () -> Unit,
    onRegenerateWarpKeys: () -> Unit
) {
    val isConnected = encryptionStatus.state == EncryptionState.CONNECTED
    val isBusy = encryptionStatus.state == EncryptionState.REGISTERING ||
        encryptionStatus.state == EncryptionState.HANDSHAKING
    val isError = encryptionStatus.state == EncryptionState.ERROR

    val accent = when {
        isError -> FlowGuardColors.DangerRed
        isConnected -> FlowGuardColors.TealAccent
        isBusy -> FlowGuardColors.WarpCyan
        else -> FlowGuardColors.TealAccent
    }

    val badgeBg by animateColorAsState(
        targetValue = when {
            isError -> FlowGuardColors.DangerRed.copy(alpha = 0.22f)
            isEnabled -> accent.copy(alpha = 0.24f)
            else -> Color(0xFF1A202D)
        },
        label = "encBadgeBg"
    )

    SmokedGlassCard(
        accentGlow = if (isEnabled || isError) accent else null,
        shimmerTrigger = isConnected,
        modifier = Modifier.animateContentSize(animationSpec = spring())
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(badgeBg)
                            .border(
                                1.dp,
                                if (isEnabled || isError) accent.copy(alpha = 0.55f) else FlowGuardColors.GlassBorderMid,
                                CircleShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isBusy) {
                            CircularProgressIndicator(
                                color = accent,
                                trackColor = accent.copy(alpha = 0.22f),
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(22.dp)
                            )
                        } else {
                            Icon(
                                imageVector = if (isConnected) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                                contentDescription = "VPN Encryption",
                                tint = if (isEnabled || isError) accent else FlowGuardColors.TextSecondary,
                                modifier = Modifier.size(21.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(14.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "1.1.1.1 WARP / VPN",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = FlowGuardColors.TextPrimary
                            )
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(
                                    when {
                                        isConnected -> FlowGuardColors.TealAccent.copy(alpha = 0.22f)
                                        isBusy -> FlowGuardColors.WarpCyan.copy(alpha = 0.22f)
                                        isError -> FlowGuardColors.DangerRed.copy(alpha = 0.22f)
                                        else -> Color(0x55222938)
                                    }
                                )
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = when (encryptionStatus.state) {
                                    EncryptionState.CONNECTED -> "ENCRYPTED"
                                    EncryptionState.REGISTERING -> "REGISTERING"
                                    EncryptionState.HANDSHAKING -> "CONNECTING"
                                    EncryptionState.ERROR -> "ERROR"
                                    EncryptionState.OFF -> "SEPARATE"
                                },
                                maxLines = 1,
                                softWrap = false,
                                style = TextStyle(
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 0.7.sp,
                                    color = when {
                                        isConnected -> FlowGuardColors.TealSoft
                                        isBusy -> FlowGuardColors.WarpCyan
                                        isError -> FlowGuardColors.DangerRed
                                        else -> FlowGuardColors.TextMuted
                                    }
                                )
                            )
                        }

                        Spacer(modifier = Modifier.height(4.dp))

                        Text(
                            text = when (encryptionStatus.state) {
                                EncryptionState.CONNECTED -> {
                                    val ep = encryptionStatus.endpointLabel.ifBlank { "WireGuard Tunnel" }
                                    val detail = encryptionStatus.detailMessage
                                    if (detail.contains("ms")) "$detail • $ep" else "ISP encrypted • $ep"
                                }
                                EncryptionState.REGISTERING, EncryptionState.HANDSHAKING -> {
                                    encryptionStatus.detailMessage.ifBlank { "Establishing WireGuard handshake..." }
                                }
                                EncryptionState.ERROR -> {
                                    encryptionStatus.detailMessage.ifBlank { "Connection failed — tap switch to retry" }
                                }
                                EncryptionState.OFF -> {
                                    "Independent ISP encryption • OFF by default"
                                }
                            },
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(
                                fontSize = 12.sp,
                                color = if (isError) FlowGuardColors.DangerRed else FlowGuardColors.TextSecondary
                            )
                        )
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                GlassToggleSwitch(
                    checked = isEnabled,
                    onCheckedChange = onToggle,
                    activeColor = FlowGuardColors.TealAccent,
                    checkedIcon = Icons.Rounded.Lock,
                    uncheckedIcon = Icons.Rounded.LockOpen
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            LiquidGlassSegmentedControl(
                selectedIndex = if (selectedMode == EncryptionMode.WARP_AUTO) 0 else 1,
                leftLabel = if (isConnected && selectedMode == EncryptionMode.WARP_AUTO) "1.1.1.1 WARP •" else "1.1.1.1 WARP",
                leftIcon = Icons.Rounded.AutoFixHigh,
                leftColor = FlowGuardColors.TealAccent,
                rightLabel = if (isConnected && selectedMode == EncryptionMode.CUSTOM_WIREGUARD) "WireGuard •" else "WireGuard",
                rightIcon = Icons.Rounded.VpnKey,
                rightColor = FlowGuardColors.WarpCyan,
                onSelect = { idx ->
                    onSelectMode(if (idx == 0) EncryptionMode.WARP_AUTO else EncryptionMode.CUSTOM_WIREGUARD)
                }
            )

            Spacer(modifier = Modifier.height(10.dp))

            if (selectedMode == EncryptionMode.WARP_AUTO) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0x551B2230))
                        .border(1.dp, FlowGuardColors.GlassBorderDim, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (hasWarpKeys) {
                            "Auto-registered WARP key ready (ChaCha20)"
                        } else {
                            "One-tap auto registration on connect"
                        },
                        style = TextStyle(fontSize = 11.sp, color = FlowGuardColors.TextSecondary),
                        modifier = Modifier.weight(1f)
                    )
                    if (hasWarpKeys) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0x66222B3C))
                                .glassPressScale(onRegenerateWarpKeys)
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Refresh WARP keys",
                                tint = FlowGuardColors.TealSoft,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "New Key",
                                style = TextStyle(
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = FlowGuardColors.TealSoft
                                )
                            )
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0x551B2230))
                        .border(1.dp, FlowGuardColors.GlassBorderDim, RoundedCornerShape(12.dp))
                        .glassPressScale(onOpenCustomConfig)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (customConfig.isValid) {
                                "Endpoint: ${customConfig.endpoint}"
                            } else {
                                "No custom WireGuard profile set"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = FlowGuardColors.TextPrimary
                            )
                        )
                        Text(
                            text = "Tap to paste .conf or enter PrivateKey & Peer",
                            style = TextStyle(fontSize = 10.sp, color = FlowGuardColors.TextMuted)
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = "Configure WireGuard",
                        tint = FlowGuardColors.WarpCyan,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun CustomWireGuardConfigDialog(
    initial: CustomWireGuardConfig,
    onDismiss: () -> Unit,
    onSave: (CustomWireGuardConfig) -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var privateKey by remember { mutableStateOf(initial.privateKeyBase64) }
    var peerPublicKey by remember { mutableStateOf(initial.peerPublicKeyBase64) }
    var presharedKey by remember { mutableStateOf(initial.presharedKeyBase64) }
    var endpoint by remember { mutableStateOf(initial.endpoint) }
    var localIp by remember { mutableStateOf(initial.localIpv4.ifBlank { "10.0.0.2" }) }
    var mtuText by remember { mutableStateOf(initial.mtu.toString()) }
    var pasteFeedback by remember { mutableStateOf("") }

    Dialog(onDismissRequest = onDismiss) {
        SmokedGlassCard(
            cornerRadius = 24.dp,
            accentGlow = FlowGuardColors.WarpCyan,
            contentPadding = 20.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "Custom WireGuard",
                            style = TextStyle(
                                fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = FlowGuardColors.TextPrimary
                            )
                        )
                        Text(
                            text = "Paste .conf or enter keys manually",
                            style = TextStyle(fontSize = 11.sp, color = FlowGuardColors.TextMuted)
                        )
                    }

                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(FlowGuardColors.WarpGlow)
                            .border(1.dp, FlowGuardColors.WarpCyan.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                            .glassPressScale {
                                val clipText = clipboard.getText()?.text.orEmpty()
                                if (clipText.contains("=")) {
                                    val parsed = RulesRepository.parseWireGuardConfText(clipText)
                                    if (parsed.privateKeyBase64.isNotBlank()) privateKey = parsed.privateKeyBase64
                                    if (parsed.peerPublicKeyBase64.isNotBlank()) peerPublicKey = parsed.peerPublicKeyBase64
                                    if (parsed.presharedKeyBase64.isNotBlank()) presharedKey = parsed.presharedKeyBase64
                                    if (parsed.endpoint.isNotBlank()) endpoint = parsed.endpoint
                                    if (parsed.localIpv4.isNotBlank()) localIp = parsed.localIpv4
                                    mtuText = parsed.mtu.toString()
                                    pasteFeedback = "Imported from clipboard!"
                                } else {
                                    pasteFeedback = "Copy a WireGuard .conf first"
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentPaste,
                            contentDescription = "Paste .conf",
                            tint = FlowGuardColors.WarpCyan,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = "Paste .conf",
                            style = TextStyle(
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = FlowGuardColors.TextPrimary
                            )
                        )
                    }
                }

                if (pasteFeedback.isNotEmpty()) {
                    Text(
                        text = pasteFeedback,
                        style = TextStyle(fontSize = 11.sp, color = FlowGuardColors.TealSoft)
                    )
                }

                GlassTextFieldRow("Private Key (Base64)", privateKey, { privateKey = it }, "e.g. yAnz5TF+...")
                GlassTextFieldRow("Peer Public Key (Base64)", peerPublicKey, { peerPublicKey = it }, "e.g. bmXOC+F1...")
                GlassTextFieldRow("Endpoint (host:port)", endpoint, { endpoint = it }, "e.g. 162.159.192.1:2408")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassTextFieldRow("Local IPv4", localIp, { localIp = it }, "172.16.0.2", Modifier.weight(1.4f))
                    GlassTextFieldRow("MTU", mtuText, { mtuText = it.filter(Char::isDigit) }, "1280", Modifier.weight(0.8f))
                }
                GlassTextFieldRow("Preshared Key (Optional)", presharedKey, { presharedKey = it }, "Leave empty if none")

                Spacer(modifier = Modifier.height(6.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x551E222B))
                            .glassPressScale(onDismiss)
                            .padding(horizontal = 16.dp, vertical = 9.dp)
                    ) {
                        Text(
                            text = "Cancel",
                            style = TextStyle(fontSize = 13.sp, color = FlowGuardColors.TextSecondary)
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(FlowGuardColors.TealAccent)
                            .glassPressScale {
                                onSave(
                                    CustomWireGuardConfig(
                                        privateKeyBase64 = privateKey.trim(),
                                        peerPublicKeyBase64 = peerPublicKey.trim(),
                                        presharedKeyBase64 = presharedKey.trim(),
                                        endpoint = endpoint.trim(),
                                        localIpv4 = localIp.trim().ifBlank { "10.0.0.2" },
                                        dnsServer = "1.1.1.1",
                                        mtu = mtuText.toIntOrNull()?.coerceIn(1200, 1280) ?: 1280
                                    )
                                )
                            }
                            .padding(horizontal = 18.dp, vertical = 9.dp)
                    ) {
                        Text(
                            text = "Save Profile",
                            style = TextStyle(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF061513)
                            )
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GlassTextFieldRow(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = TextStyle(fontSize = 11.sp, color = FlowGuardColors.TextSecondary)
        )
        Spacer(modifier = Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF121621))
                .border(1.dp, FlowGuardColors.GlassBorderMid, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = TextStyle(fontSize = 13.sp, color = FlowGuardColors.TextMuted)
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                cursorBrush = SolidColor(FlowGuardColors.TealAccent),
                textStyle = TextStyle(
                    fontSize = 13.sp,
                    color = FlowGuardColors.TextPrimary
                ),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun MiniInfoPill(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x661C2230))
            .border(1.dp, FlowGuardColors.GlassBorderDim, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = TextStyle(fontSize = 11.sp, color = FlowGuardColors.TextMuted)
        )
        Text(
            text = value,
            style = TextStyle(
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = FlowGuardColors.TextPrimary,
                fontFeatureSettings = "tnum"
            )
        )
    }
}

@Composable
private fun GlobalLimitsControlCard(
    limits: GlobalLimits,
    selectedProfile: NetworkType,
    activeNetwork: NetworkType,
    onSelectProfile: (NetworkType) -> Unit,
    onCommitLimits: (GlobalLimits) -> Unit
) {
    val isWifi = selectedProfile != NetworkType.MOBILE
    val persistedDl = if (isWifi) limits.wifiDownloadKbps else limits.mobileDownloadKbps
    val persistedUl = if (isWifi) limits.wifiUploadKbps else limits.mobileUploadKbps

    var draftDl by remember(selectedProfile, persistedDl) { mutableIntStateOf(persistedDl) }
    var draftUl by remember(selectedProfile, persistedUl) { mutableIntStateOf(persistedUl) }

    val commitCurrent: (Int, Int) -> Unit = { dl, ul ->
        val updated = if (isWifi) {
            limits.copy(wifiDownloadKbps = dl, wifiUploadKbps = ul)
        } else {
            limits.copy(mobileDownloadKbps = dl, mobileUploadKbps = ul)
        }
        onCommitLimits(updated)
    }

    SmokedGlassCard {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Global Bandwidth",
                style = TextStyle(
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = FlowGuardColors.TextPrimary
                )
            )
            Text(
                text = "Separate Wi-Fi & Mobile caps • Per-app limits override global",
                style = TextStyle(fontSize = 11.sp, color = FlowGuardColors.TextMuted)
            )

            Spacer(modifier = Modifier.height(12.dp))

            LiquidGlassSegmentedControl(
                selectedIndex = if (isWifi) 0 else 1,
                leftLabel = if (activeNetwork == NetworkType.WIFI) "Wi-Fi •" else "Wi-Fi",
                leftIcon = Icons.Rounded.Wifi,
                leftColor = FlowGuardColors.TealAccent,
                rightLabel = if (activeNetwork == NetworkType.MOBILE) "Mobile Data •" else "Mobile Data",
                rightIcon = Icons.Rounded.CellTower,
                rightColor = FlowGuardColors.AmberAccent,
                onSelect = { idx ->
                    onSelectProfile(if (idx == 0) NetworkType.WIFI else NetworkType.MOBILE)
                }
            )

            Spacer(modifier = Modifier.height(18.dp))

            GlassTickSlider(
                kbps = draftDl,
                onKbpsPreview = { draftDl = it },
                onKbpsCommit = { finalDl -> commitCurrent(finalDl, draftUl) },
                accentColor = FlowGuardColors.TealAccent,
                label = "Download Cap",
                maxKbps = MAX_SLIDER_KBPS,
                showManualInput = true
            )

            Spacer(modifier = Modifier.height(14.dp))

            GlassTickSlider(
                kbps = draftUl,
                onKbpsPreview = { draftUl = it },
                onKbpsCommit = { finalUl -> commitCurrent(draftDl, finalUl) },
                accentColor = FlowGuardColors.AmberAccent,
                label = "Upload Cap",
                maxKbps = MAX_SLIDER_KBPS,
                showManualInput = true
            )

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val presets = remember {
                    listOf(
                        0 to "Max",
                        2048 to "256K",
                        8192 to "1 MB/s",
                        40960 to "5 MB/s",
                        81920 to "10 MB/s"
                    )
                }
                presets.forEach { (presetKbps, labelText) ->
                    val isSelected = draftDl == presetKbps && draftUl == presetKbps
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (isSelected) FlowGuardColors.AmberGlow else Color(0x551C2230)
                            )
                            .border(
                                width = 1.dp,
                                color = if (isSelected) FlowGuardColors.AmberAccent.copy(alpha = 0.65f)
                                else FlowGuardColors.GlassBorderDim,
                                shape = RoundedCornerShape(12.dp)
                            )
                            .glassPressScale {
                                draftDl = presetKbps
                                draftUl = presetKbps
                                commitCurrent(presetKbps, presetKbps)
                            }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = labelText,
                            style = TextStyle(
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isSelected) Color.White else FlowGuardColors.TextSecondary
                            )
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DailyUsageSummaryCard(
    usage: DailyUsageStats,
    monthlyHistory: List<DailyUsageStats>,
    networkMonitor: NetworkMonitor,
    onResetUsage: () -> Unit
) {
    var showMonthlyHistory by remember { mutableStateOf(false) }
    val monthlyTotalBytes = remember(monthlyHistory) {
        monthlyHistory.sumOf { it.totalBytes }
    }
    val dateFormatter = remember { DateTimeFormatter.ofPattern("dd MMM", Locale.US) }
    val todayEpoch = remember { LocalDate.now().toEpochDay() }

    SmokedGlassCard(
        modifier = Modifier.animateContentSize(animationSpec = spring())
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "Today's Usage",
                        style = TextStyle(
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = FlowGuardColors.TextPrimary
                        )
                    )
                    Text(
                        text = "Total ${formatBytesTotal(usage.totalBytes)}",
                        style = TextStyle(
                            fontSize = 12.sp,
                            color = FlowGuardColors.TextSecondary,
                            fontFeatureSettings = "tnum"
                        )
                    )
                }

                IconButton(
                    onClick = onResetUsage,
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color(0x551C2230))
                        .border(1.dp, FlowGuardColors.GlassBorderDim, CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.RestartAlt,
                        contentDescription = "Reset today's stats",
                        tint = FlowGuardColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                UsageMetricBox(
                    title = "Wi-Fi",
                    totalText = formatBytesTotal(usage.totalWifiBytes),
                    subText = "↓ ${formatBytesTotal(usage.wifiRxBytes)}  ↑ ${formatBytesTotal(usage.wifiTxBytes)}",
                    accent = FlowGuardColors.TealSoft,
                    modifier = Modifier.weight(1f)
                )
                UsageMetricBox(
                    title = "Mobile Data",
                    totalText = formatBytesTotal(usage.totalMobileBytes),
                    subText = "↓ ${formatBytesTotal(usage.mobileRxBytes)}  ↑ ${formatBytesTotal(usage.mobileTxBytes)}",
                    accent = FlowGuardColors.AmberSoft,
                    modifier = Modifier.weight(1f)
                )
            }

            SessionUsageCaption(networkMonitor = networkMonitor)

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0x661C2230))
                    .border(1.dp, FlowGuardColors.GlassBorderDim, RoundedCornerShape(14.dp))
                    .glassPressScale { showMonthlyHistory = !showMonthlyHistory }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.CalendarMonth,
                        contentDescription = "Monthly History",
                        tint = FlowGuardColors.TealAccent,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Monthly History (30 Days)",
                        style = TextStyle(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = FlowGuardColors.TextPrimary
                        )
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = formatBytesTotal(monthlyTotalBytes),
                        style = TextStyle(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = FlowGuardColors.AmberSoft,
                            fontFeatureSettings = "tnum"
                        )
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        imageVector = if (showMonthlyHistory) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = "Toggle history",
                        tint = FlowGuardColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            AnimatedVisibility(
                visible = showMonthlyHistory,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (monthlyHistory.isEmpty()) {
                        Text(
                            text = "No usage recorded yet this month.",
                            style = TextStyle(fontSize = 12.sp, color = FlowGuardColors.TextMuted),
                            modifier = Modifier.padding(vertical = 6.dp)
                        )
                    } else {
                        monthlyHistory.forEach { dayStats ->
                            val dateLabel = if (dayStats.dateEpochDay == todayEpoch) {
                                "Today"
                            } else {
                                LocalDate.ofEpochDay(dayStats.dateEpochDay).format(dateFormatter)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color(0x4D151A25))
                                    .border(1.dp, FlowGuardColors.GlassBorderDim, RoundedCornerShape(12.dp))
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(
                                        text = dateLabel,
                                        style = TextStyle(
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = FlowGuardColors.TextPrimary
                                        )
                                    )
                                    Text(
                                        text = "Wi-Fi ${formatBytesTotal(dayStats.totalWifiBytes)}  •  Mobile ${formatBytesTotal(dayStats.totalMobileBytes)}",
                                        style = TextStyle(
                                            fontSize = 10.sp,
                                            color = FlowGuardColors.TextMuted,
                                            fontFeatureSettings = "tnum"
                                        )
                                    )
                                }
                                Text(
                                    text = formatBytesTotal(dayStats.totalBytes),
                                    style = TextStyle(
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = FlowGuardColors.TealSoft,
                                        fontFeatureSettings = "tnum"
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionUsageCaption(networkMonitor: NetworkMonitor) {
    val speedStats by networkMonitor.speedStats.collectAsStateWithLifecycle()
    if (speedStats.isAnyMonitorActive) {
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = "Current session: ↓ ${formatBytesTotal(speedStats.totalSessionRxBytes)}  ↑ ${formatBytesTotal(speedStats.totalSessionTxBytes)}",
            style = TextStyle(
                fontSize = 11.sp,
                color = FlowGuardColors.TextMuted,
                fontFeatureSettings = "tnum"
            )
        )
    }
}

@Composable
private fun UsageMetricBox(
    title: String,
    totalText: String,
    subText: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0x661B2130))
            .border(1.dp, FlowGuardColors.GlassBorderDim, RoundedCornerShape(18.dp))
            .padding(12.dp)
    ) {
        Text(
            text = title,
            style = TextStyle(
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = accent
            )
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = totalText,
            style = TextStyle(
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                color = FlowGuardColors.TextPrimary,
                fontFeatureSettings = "tnum"
            )
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = subText,
            style = TextStyle(
                fontSize = 10.sp,
                color = FlowGuardColors.TextMuted,
                fontFeatureSettings = "tnum"
            )
        )
    }
}
