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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.CellTower
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Wifi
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flowguard.app.data.DailyUsageStats
import com.flowguard.app.data.FlowGuardConfig
import com.flowguard.app.data.GlobalLimits
import com.flowguard.app.data.NetworkType
import com.flowguard.app.data.RulesRepository
import com.flowguard.app.network.NetworkMonitor
import com.flowguard.app.network.SpeedStats
import com.flowguard.app.ui.components.GlassTickSlider
import com.flowguard.app.ui.components.GlassToggleSwitch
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
    onToggleVpn: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val config by rulesRepository.configFlow.collectAsStateWithLifecycle(initialValue = FlowGuardConfig())
    val usage by rulesRepository.dailyUsageFlow.collectAsStateWithLifecycle(initialValue = DailyUsageStats())
    val monthlyHistory by rulesRepository.monthlyUsageHistoryFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val networkType by networkMonitor.networkType.collectAsStateWithLifecycle()
    val speedStats by networkMonitor.speedStats.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    val dlHistory = remember { mutableStateListOf<Long>().apply { repeat(28) { add(0L) } } }
    val ulHistory = remember { mutableStateListOf<Long>().apply { repeat(28) { add(0L) } } }

    LaunchedEffect(speedStats) {
        dlHistory.removeAt(0)
        dlHistory.add(if (speedStats.isVpnRunning) speedStats.downloadBytesPerSec else 0L)
        ulHistory.removeAt(0)
        ulHistory.add(if (speedStats.isVpnRunning) speedStats.uploadBytesPerSec else 0L)
    }

    var selectedProfile by remember { mutableStateOf(NetworkType.WIFI) }
    LaunchedEffect(networkType) {
        if (networkType == NetworkType.WIFI || networkType == NetworkType.MOBILE) {
            selectedProfile = networkType
        }
    }

    val activeRuleCount by remember(config.appRules) {
        derivedStateOf { config.appRules.size }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 108.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            DashboardHeader(
                networkType = networkType,
                isVpnRunning = speedStats.isVpnRunning
            )
        }

        item {
            MasterVpnCard(
                isRunning = speedStats.isVpnRunning,
                networkType = networkType,
                droppedIpv6Packets = speedStats.droppedIpv6Packets,
                activeAppRulesCount = activeRuleCount,
                onToggle = onToggleVpn
            )
        }

        item {
            SmokedGlassCard(
                accentGlow = if (speedStats.isVpnRunning) FlowGuardColors.TealAccent else null
            ) {
                LiveSpeedGaugeAndSparkline(
                    dlBytesPerSec = speedStats.downloadBytesPerSec,
                    ulBytesPerSec = speedStats.uploadBytesPerSec,
                    dlHistory = dlHistory,
                    ulHistory = ulHistory,
                    isActive = speedStats.isVpnRunning
                )
            }
        }

        item {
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

        item {
            DailyUsageSummaryCard(
                usage = usage,
                monthlyHistory = monthlyHistory,
                speedStats = speedStats,
                onResetUsage = {
                    scope.launch { rulesRepository.resetDailyUsage() }
                }
            )
        }
    }
}

@Composable
private fun DashboardHeader(
    networkType: NetworkType,
    isVpnRunning: Boolean
) {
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
                .background(Color(0xB3161920))
                .border(
                    width = 1.dp,
                    color = if (isVpnRunning) netTint.copy(alpha = 0.45f) else FlowGuardColors.GlassBorderDim,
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
private fun MasterVpnCard(
    isRunning: Boolean,
    networkType: NetworkType,
    droppedIpv6Packets: Long,
    activeAppRulesCount: Int,
    onToggle: (Boolean) -> Unit
) {
    val badgeBg by animateColorAsState(
        targetValue = if (isRunning) FlowGuardColors.AmberGlow else Color(0xFF1D212B),
        label = "vpnBadgeBg"
    )
    val iconTint by animateColorAsState(
        targetValue = if (isRunning) FlowGuardColors.AmberAccent else FlowGuardColors.TextSecondary,
        label = "vpnIconTint"
    )

    SmokedGlassCard(
        accentGlow = if (isRunning) FlowGuardColors.AmberAccent else null,
        modifier = Modifier.animateContentSize(animationSpec = spring())
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(badgeBg)
                            .border(
                                1.dp,
                                if (isRunning) FlowGuardColors.AmberAccent.copy(alpha = 0.45f) else FlowGuardColors.GlassBorderDim,
                                CircleShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Shield,
                            contentDescription = "VPN Shield",
                            tint = iconTint,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                    Column {
                        AnimatedContent(targetState = isRunning, label = "vpnTitleAnim") { active ->
                            Text(
                                text = if (active) "Tunnel Guard Active" else "Tunnel Guard Paused",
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
                                "$netName profile • IPv6 leak shield on"
                            } else {
                                "Tap to enforce zero-bypass rate limits"
                            },
                            style = TextStyle(
                                fontSize = 12.sp,
                                color = FlowGuardColors.TextSecondary
                            )
                        )
                    }
                }

                GlassToggleSwitch(
                    checked = isRunning,
                    onCheckedChange = onToggle,
                    activeColor = FlowGuardColors.AmberAccent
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
                        label = "IPv6 Blocked",
                        value = "$droppedIpv6Packets pkts",
                        modifier = Modifier.weight(1f)
                    )
                }
            }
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
            .background(Color(0x661E222B))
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
                text = "Separate speed caps for Wi-Fi & Mobile Data",
                style = TextStyle(fontSize = 12.sp, color = FlowGuardColors.TextMuted)
            )

            Spacer(modifier = Modifier.height(12.dp))

            // Clean full-width segmented switcher (fixes circular clipping glitch)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(FlowGuardColors.TrackDark)
                    .border(1.dp, FlowGuardColors.GlassBorderDim, RoundedCornerShape(16.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                ProfileSegmentChip(
                    label = "Wi-Fi",
                    icon = Icons.Rounded.Wifi,
                    selected = isWifi,
                    isLiveNetwork = activeNetwork == NetworkType.WIFI,
                    activeColor = FlowGuardColors.TealAccent,
                    onClick = { onSelectProfile(NetworkType.WIFI) },
                    modifier = Modifier.weight(1f)
                )
                ProfileSegmentChip(
                    label = "Mobile Data",
                    icon = Icons.Rounded.CellTower,
                    selected = !isWifi,
                    isLiveNetwork = activeNetwork == NetworkType.MOBILE,
                    activeColor = FlowGuardColors.AmberAccent,
                    onClick = { onSelectProfile(NetworkType.MOBILE) },
                    modifier = Modifier.weight(1f)
                )
            }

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

            // Quick presets in KB/s & MB/s: Max, 256 KB/s, 1 MB/s, 5 MB/s, 10 MB/s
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
                                if (isSelected) FlowGuardColors.AmberGlow else Color(0x551E222B)
                            )
                            .border(
                                width = 1.dp,
                                color = if (isSelected) FlowGuardColors.AmberAccent.copy(alpha = 0.6f)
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
private fun ProfileSegmentChip(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    isLiveNetwork: Boolean,
    activeColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) activeColor.copy(alpha = 0.22f) else Color.Transparent)
            .border(
                width = 1.dp,
                color = if (selected) activeColor.copy(alpha = 0.45f) else Color.Transparent,
                shape = RoundedCornerShape(12.dp)
            )
            .glassPressScale(onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (selected) activeColor else FlowGuardColors.TextMuted,
            modifier = Modifier.size(15.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = if (isLiveNetwork) "$label •" else label,
            style = TextStyle(
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) FlowGuardColors.TextPrimary else FlowGuardColors.TextMuted
            )
        )
    }
}

@Composable
private fun DailyUsageSummaryCard(
    usage: DailyUsageStats,
    monthlyHistory: List<DailyUsageStats>,
    speedStats: SpeedStats,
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
                        .background(Color(0x551E222B))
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

            if (speedStats.isVpnRunning) {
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

            Spacer(modifier = Modifier.height(12.dp))

            // Compact expandable Monthly History bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0x661E222B))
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
                                    .background(Color(0x44161920))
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
            .background(Color(0x661B1E27))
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
