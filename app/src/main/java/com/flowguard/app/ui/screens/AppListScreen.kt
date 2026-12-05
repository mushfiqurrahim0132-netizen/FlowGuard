package com.flowguard.app.ui.screens

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.CellTower
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flowguard.app.data.AppRule
import com.flowguard.app.data.FlowGuardConfig
import com.flowguard.app.data.RulesRepository
import com.flowguard.app.ui.components.DeveloperFooterBadge
import com.flowguard.app.ui.components.FastGlassListRowCard
import com.flowguard.app.ui.components.FastGlassToggleSwitch
import com.flowguard.app.ui.components.GlassTickSlider
import com.flowguard.app.ui.components.MAX_SLIDER_KBPS
import com.flowguard.app.ui.components.formatSpeedCapLabel
import com.flowguard.app.ui.components.glassPressScale
import com.flowguard.app.ui.theme.FlowGuardColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private object AppIconCache {
    private val cache = LruCache<String, ImageBitmap>(300)

    fun get(pkg: String): ImageBitmap? = synchronized(cache) { cache.get(pkg) }

    fun getOrLoad(pm: PackageManager, pkg: String): ImageBitmap? {
        get(pkg)?.let { return it }
        return try {
            val bmp = pm.getApplicationIcon(pkg)
                .toBitmap(width = 72, height = 72)
                .asImageBitmap()
            synchronized(cache) { cache.put(pkg, bmp) }
            bmp
        } catch (_: Throwable) {
            null
        }
    }
}

@Immutable
private data class InstalledAppItem(
    val packageName: String,
    val appName: String
)

@Composable
fun AppListScreen(
    rulesRepository: RulesRepository,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val packageManager = remember(context) { context.packageManager }
    val config by rulesRepository.configFlow.collectAsStateWithLifecycle(initialValue = FlowGuardConfig())
    val scope = rememberCoroutineScope()

    var installedApps by remember { mutableStateOf<List<InstalledAppItem>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var searchQuery by remember { mutableStateOf("") }
    var expandedPkg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(packageManager) {
        val loaded = withContext(Dispatchers.IO) {
            loadUserApps(packageManager, context.packageName)
        }
        installedApps = loaded
        isLoading = false
        // Warm up AppIconCache gently in background so fast flings hit RAM immediately with zero stutter
        withContext(Dispatchers.IO) {
            for (item in loaded) {
                if (AppIconCache.get(item.packageName) == null) {
                    AppIconCache.getOrLoad(packageManager, item.packageName)
                }
            }
        }
    }

    val ruleKeys by remember(config.appRules) {
        derivedStateOf { config.appRules.keys }
    }

    val filteredApps by remember(installedApps, searchQuery, ruleKeys) {
        derivedStateOf {
            val q = searchQuery.trim().lowercase()
            val list = if (q.isEmpty()) {
                installedApps
            } else {
                installedApps.filter {
                    it.appName.lowercase().contains(q) || it.packageName.lowercase().contains(q)
                }
            }
            list.sortedWith(
                compareByDescending<InstalledAppItem> { ruleKeys.contains(it.packageName) }
                    .thenBy { it.appName.lowercase() }
            )
        }
    }

    val onUpdateRuleStable = remember(rulesRepository, scope) {
        { updated: AppRule ->
            scope.launch {
                rulesRepository.setAppRule(updated)
            }
            Unit
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 18.dp)
    ) {
        Spacer(modifier = Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "PER-APP CONTROL",
                    style = TextStyle(
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.6.sp,
                        color = FlowGuardColors.TealAccent
                    )
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "App Rules",
                    style = TextStyle(
                        fontSize = 26.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.5).sp,
                        color = FlowGuardColors.TextPrimary
                    )
                )
            }

            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Color(0xB3161B26))
                    .border(1.dp, FlowGuardColors.GlassBorderMid, CircleShape)
                    .padding(horizontal = 12.dp, vertical = 7.dp)
            ) {
                Text(
                    text = "${config.appRules.size} rules",
                    style = TextStyle(
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = FlowGuardColors.AmberSoft,
                        fontFeatureSettings = "tnum"
                    )
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        AppSearchBar(
            query = searchQuery,
            onQueryChange = { searchQuery = it }
        )

        Spacer(modifier = Modifier.height(12.dp))

        if (isLoading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    color = FlowGuardColors.AmberAccent,
                    strokeWidth = 2.5.dp,
                    modifier = Modifier.size(34.dp)
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 108.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(
                    items = filteredApps,
                    key = { it.packageName },
                    contentType = { "app_rule_card" }
                ) { app ->
                    val rule = config.appRules[app.packageName]
                        ?: AppRule(packageName = app.packageName)

                    AppRuleRowCard(
                        app = app,
                        rule = rule,
                        expanded = expandedPkg == app.packageName,
                        onExpandToggle = {
                            expandedPkg = if (expandedPkg == app.packageName) null else app.packageName
                        },
                        onUpdateRule = onUpdateRuleStable
                    )
                }

                item(key = "apps_dev_footer") {
                    DeveloperFooterBadge()
                }
            }
        }
    }
}

@Composable
private fun AppSearchBar(
    query: String,
    onQueryChange: (String) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xBF151A25))
            .border(1.dp, FlowGuardColors.GlassBorderBright.copy(alpha = 0.30f), RoundedCornerShape(18.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Rounded.Search,
            contentDescription = "Search apps",
            tint = FlowGuardColors.TextMuted,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Box(modifier = Modifier.weight(1f)) {
            if (query.isEmpty()) {
                Text(
                    text = "Search installed apps or packages...",
                    style = TextStyle(fontSize = 14.sp, color = FlowGuardColors.TextMuted)
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                cursorBrush = SolidColor(FlowGuardColors.AmberAccent),
                textStyle = TextStyle(
                    fontSize = 14.sp,
                    color = FlowGuardColors.TextPrimary
                ),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (query.isNotEmpty()) {
            IconButton(
                onClick = { onQueryChange("") },
                modifier = Modifier.size(20.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Clear search",
                    tint = FlowGuardColors.TextSecondary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun AppRuleRowCard(
    app: InstalledAppItem,
    rule: AppRule,
    expanded: Boolean,
    onExpandToggle: () -> Unit,
    onUpdateRule: (AppRule) -> Unit
) {
    val context = LocalContext.current
    val cachedIcon = remember(app.packageName) { AppIconCache.get(app.packageName) }
    val iconBitmap by produceState<ImageBitmap?>(initialValue = cachedIcon, app.packageName) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                AppIconCache.getOrLoad(context.packageManager, app.packageName)
            }
        }
    }

    val statusText = remember(rule) {
        when {
            rule.isBlocked -> "Blocked on all networks"
            rule.blockWifi && rule.blockMobile -> "Wi-Fi & Mobile blocked"
            rule.blockWifi -> "Mobile only (Wi-Fi off)"
            rule.blockMobile -> "Wi-Fi only (Mobile off)"
            rule.downloadLimitKbps > 0 || rule.uploadLimitKbps > 0 -> {
                val dl = if (rule.downloadLimitKbps > 0) "↓ ${formatSpeedCapLabel(rule.downloadLimitKbps)}" else "↓ Global"
                val ul = if (rule.uploadLimitKbps > 0) "↑ ${formatSpeedCapLabel(rule.uploadLimitKbps)}" else "↑ Global"
                "Override • $dl  $ul"
            }
            else -> "Using global limits"
        }
    }

    val glowColor = when {
        rule.isBlocked || (rule.blockWifi && rule.blockMobile) -> FlowGuardColors.DangerRed
        rule.blockWifi || rule.blockMobile -> FlowGuardColors.AmberAccent
        rule.downloadLimitKbps > 0 || rule.uploadLimitKbps > 0 -> FlowGuardColors.TealAccent
        else -> null
    }

    FastGlassListRowCard(
        accentGlow = glowColor,
        contentPadding = 14.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onExpandToggle
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF1A1F2C))
                        .border(1.dp, FlowGuardColors.GlassBorderDim, RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = iconBitmap
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = app.appName,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Apps,
                            contentDescription = app.appName,
                            tint = FlowGuardColors.TextMuted,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = app.appName,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = FlowGuardColors.TextPrimary
                        )
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = statusText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(
                            fontSize = 12.sp,
                            color = when {
                                rule.isBlocked -> FlowGuardColors.DangerRed
                                rule.blockWifi || rule.blockMobile -> FlowGuardColors.AmberSoft
                                rule.downloadLimitKbps > 0 || rule.uploadLimitKbps > 0 -> FlowGuardColors.TealSoft
                                else -> FlowGuardColors.TextMuted
                            },
                            fontFeatureSettings = "tnum"
                        )
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    FastGlassToggleSwitch(
                        checked = rule.isBlocked,
                        onCheckedChange = { blocked ->
                            onUpdateRule(rule.copy(isBlocked = blocked))
                        },
                        activeColor = FlowGuardColors.DangerRed,
                        checkedIcon = Icons.Rounded.Block,
                        uncheckedIcon = Icons.Rounded.Check
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Block,
                            contentDescription = null,
                            tint = if (rule.isBlocked) FlowGuardColors.DangerRed else FlowGuardColors.TextMuted,
                            modifier = Modifier.size(10.dp)
                        )
                        Spacer(modifier = Modifier.width(2.dp))
                        Text(
                            text = if (rule.isBlocked) "Blocked" else "Allow",
                            style = TextStyle(
                                fontSize = 10.sp,
                                color = if (rule.isBlocked) FlowGuardColors.DangerRed else FlowGuardColors.TextMuted
                            )
                        )
                    }
                }
            }

            if (expanded && !rule.isBlocked) {
                ExpandedAppRuleControls(
                    rule = rule,
                    onUpdateRule = onUpdateRule
                )
            }
        }
    }
}

@Composable
private fun ExpandedAppRuleControls(
    rule: AppRule,
    onUpdateRule: (AppRule) -> Unit
) {
    var draftDl by remember(rule.packageName, rule.downloadLimitKbps) {
        mutableIntStateOf(rule.downloadLimitKbps)
    }
    var draftUl by remember(rule.packageName, rule.uploadLimitKbps) {
        mutableIntStateOf(rule.uploadLimitKbps)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            NetworkAccessChip(
                label = if (rule.blockWifi) "Wi-Fi Blocked" else "Wi-Fi Allowed",
                icon = Icons.Rounded.Wifi,
                allowed = !rule.blockWifi,
                activeColor = FlowGuardColors.TealAccent,
                onClick = { onUpdateRule(rule.copy(blockWifi = !rule.blockWifi)) },
                modifier = Modifier.weight(1f)
            )
            NetworkAccessChip(
                label = if (rule.blockMobile) "Mobile Blocked" else "Mobile Allowed",
                icon = Icons.Rounded.CellTower,
                allowed = !rule.blockMobile,
                activeColor = FlowGuardColors.AmberAccent,
                onClick = { onUpdateRule(rule.copy(blockMobile = !rule.blockMobile)) },
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(14.dp))

        GlassTickSlider(
            kbps = draftDl,
            onKbpsPreview = { draftDl = it },
            onKbpsCommit = { dl ->
                onUpdateRule(rule.copy(downloadLimitKbps = dl, uploadLimitKbps = draftUl))
            },
            accentColor = FlowGuardColors.TealAccent,
            label = "App Download Override",
            maxKbps = MAX_SLIDER_KBPS,
            showManualInput = true
        )

        Spacer(modifier = Modifier.height(10.dp))

        GlassTickSlider(
            kbps = draftUl,
            onKbpsPreview = { draftUl = it },
            onKbpsCommit = { ul ->
                onUpdateRule(rule.copy(downloadLimitKbps = draftDl, uploadLimitKbps = ul))
            },
            accentColor = FlowGuardColors.AmberAccent,
            label = "App Upload Override",
            maxKbps = MAX_SLIDER_KBPS,
            showManualInput = true
        )

        if (draftDl > 0 || draftUl > 0 || rule.blockWifi || rule.blockMobile) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Text(
                    text = "Reset to Global",
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x551C2230))
                        .border(1.dp, FlowGuardColors.GlassBorderDim, RoundedCornerShape(10.dp))
                        .glassPressScale {
                            draftDl = 0
                            draftUl = 0
                            onUpdateRule(
                                rule.copy(
                                    blockWifi = false,
                                    blockMobile = false,
                                    downloadLimitKbps = 0,
                                    uploadLimitKbps = 0
                                )
                            )
                        }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    style = TextStyle(
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = FlowGuardColors.TextSecondary
                    )
                )
            }
        }
    }
}

@Composable
private fun NetworkAccessChip(
    label: String,
    icon: ImageVector,
    allowed: Boolean,
    activeColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bgColor = if (allowed) activeColor.copy(alpha = 0.18f) else FlowGuardColors.DangerRed.copy(alpha = 0.18f)
    val borderColor = if (allowed) activeColor.copy(alpha = 0.50f) else FlowGuardColors.DangerRed.copy(alpha = 0.50f)
    val tint = if (allowed) activeColor else FlowGuardColors.DangerRed

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bgColor)
            .border(1.dp, borderColor, RoundedCornerShape(12.dp))
            .glassPressScale(onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(14.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (allowed) FlowGuardColors.TextPrimary else FlowGuardColors.DangerRed
            )
        )
    }
}

private fun loadUserApps(
    pm: PackageManager,
    selfPackage: String
): List<InstalledAppItem> {
    val byPackage = LinkedHashMap<String, InstalledAppItem>()

    // Primary query using standard <queries> ACTION_MAIN/CATEGORY_LAUNCHER (standard manifest launcher query)
    val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val activities = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(launcherIntent, 0)
        }
    } catch (_: Throwable) {
        emptyList()
    }

    for (resolveInfo in activities) {
        val pkg = resolveInfo.activityInfo?.packageName ?: continue
        if (pkg == selfPackage || byPackage.containsKey(pkg)) continue
        val label = try {
            resolveInfo.loadLabel(pm).toString().ifBlank { pkg }
        } catch (_: Throwable) {
            pkg
        }
        byPackage[pkg] = InstalledAppItem(packageName = pkg, appName = label)
    }

    // Merge any visible user apps returned by PackageManager without duplicating
    val visibleApps = try {
        pm.getInstalledApplications(PackageManager.GET_META_DATA)
    } catch (_: Throwable) {
        emptyList()
    }
    for (info in visibleApps) {
        if (info.packageName == selfPackage || byPackage.containsKey(info.packageName)) continue
        val isUserApp = (info.flags and ApplicationInfo.FLAG_SYSTEM) == 0
        val hasLauncher = pm.getLaunchIntentForPackage(info.packageName) != null
        if (!isUserApp && !hasLauncher) continue
        val label = try {
            pm.getApplicationLabel(info).toString().ifBlank { info.packageName }
        } catch (_: Throwable) {
            info.packageName
        }
        byPackage[info.packageName] = InstalledAppItem(packageName = info.packageName, appName = label)
    }

    return byPackage.values.sortedBy { it.appName.lowercase() }
}
