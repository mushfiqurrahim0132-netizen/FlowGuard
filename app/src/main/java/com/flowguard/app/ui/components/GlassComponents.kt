package com.flowguard.app.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flowguard.app.ui.theme.FlowGuardColors
import java.util.Locale
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

@Composable
fun ObsidianAmbientBackdrop(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(FlowGuardColors.ObsidianBg)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(FlowGuardColors.TealGlow, Color.Transparent),
                    center = Offset(size.width * 0.15f, size.height * 0.12f),
                    radius = size.width * 0.85f
                ),
                radius = size.width * 0.85f,
                center = Offset(size.width * 0.15f, size.height * 0.12f)
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(FlowGuardColors.AmberGlow, Color.Transparent),
                    center = Offset(size.width * 0.88f, size.height * 0.78f),
                    radius = size.width * 0.95f
                ),
                radius = size.width * 0.95f,
                center = Offset(size.width * 0.88f, size.height * 0.78f)
            )
        }
        content()
    }
}

@Composable
fun SmokedGlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 26.dp,
    accentGlow: Color? = null,
    contentPadding: Dp = 18.dp,
    content: @Composable BoxScope.() -> Unit
) {
    val shape = RoundedCornerShape(cornerRadius)
    val glassFill = remember(accentGlow) {
        Brush.verticalGradient(
            colors = listOf(
                FlowGuardColors.SmokedGlassTop,
                FlowGuardColors.SmokedGlassBottom
            )
        )
    }
    val borderBrush = remember(accentGlow) {
        Brush.linearGradient(
            colors = listOf(
                accentGlow?.copy(alpha = 0.45f) ?: FlowGuardColors.GlassBorderBright,
                FlowGuardColors.GlassBorderDim,
                FlowGuardColors.GlassBorderBright.copy(alpha = 0.22f)
            )
        )
    }

    Box(
        modifier = modifier
            .clip(shape)
            .background(glassFill)
            .border(width = 1.dp, brush = borderBrush, shape = shape)
            .padding(contentPadding),
        content = content
    )
}

@Composable
fun GlassToggleSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    activeColor: Color = FlowGuardColors.AmberAccent
) {
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 24.dp else 4.dp,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "toggleThumbOffset"
    )
    val thumbColor by animateColorAsState(
        targetValue = if (checked) activeColor else Color(0xFF424856),
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "toggleThumbColor"
    )
    val trackBorder by animateColorAsState(
        targetValue = if (checked) activeColor.copy(alpha = 0.45f) else FlowGuardColors.GlassBorderBright,
        label = "toggleTrackBorder"
    )

    Box(
        modifier = modifier
            .width(54.dp)
            .height(32.dp)
            .clip(CircleShape)
            .background(FlowGuardColors.TrackDark)
            .border(1.dp, trackBorder, CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { onCheckedChange(!checked) },
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(24.dp)
                .clip(CircleShape)
                .background(thumbColor)
        )
    }
}

@Composable
fun GlassTickSlider(
    kbps: Int,
    onKbpsPreview: (Int) -> Unit,
    onKbpsCommit: (Int) -> Unit,
    accentColor: Color,
    label: String,
    modifier: Modifier = Modifier,
    maxKbps: Int = 50_000
) {
    val currentKbps by rememberUpdatedState(kbps)
    val currentOnPreview by rememberUpdatedState(onKbpsPreview)
    val currentOnCommit by rememberUpdatedState(onKbpsCommit)

    val currentFraction = remember(kbps, maxKbps) { kbpsToFraction(kbps, maxKbps) }
    val animatedFraction by animateFloatAsState(
        targetValue = currentFraction,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "sliderFraction"
    )
    var widthPx by remember { mutableFloatStateOf(1f) }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = TextStyle(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = FlowGuardColors.TextSecondary
                )
            )
            Text(
                text = formatKbpsLabel(kbps),
                style = TextStyle(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (kbps == 0) FlowGuardColors.TealSoft else accentColor,
                    fontFeatureSettings = "tnum"
                )
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(32.dp)
                .onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }
                .pointerInput(maxKbps) {
                    detectTapGestures { offset ->
                        val frac = (offset.x / widthPx).coerceIn(0f, 1f)
                        val nextKbps = fractionToKbps(frac, maxKbps)
                        currentOnPreview(nextKbps)
                        currentOnCommit(nextKbps)
                    }
                }
                .pointerInput(maxKbps) {
                    var lastDraggedKbps = currentKbps
                    detectHorizontalDragGestures(
                        onDragStart = { lastDraggedKbps = currentKbps },
                        onDragEnd = { currentOnCommit(lastDraggedKbps) },
                        onDragCancel = { currentOnCommit(lastDraggedKbps) }
                    ) { change, _ ->
                        change.consume()
                        val frac = (change.position.x / widthPx).coerceIn(0f, 1f)
                        lastDraggedKbps = fractionToKbps(frac, maxKbps)
                        currentOnPreview(lastDraggedKbps)
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val trackHeight = 14.dp.toPx()
                val trackTop = (size.height - trackHeight) / 2f
                val corner = CornerRadius(trackHeight / 2f, trackHeight / 2f)

                drawRoundRect(
                    color = Color(0xFF171A22),
                    topLeft = Offset(0f, trackTop),
                    size = Size(size.width, trackHeight),
                    cornerRadius = corner
                )

                val fillWidth = (size.width * animatedFraction).coerceIn(0f, size.width)
                if (fillWidth > 2f) {
                    drawRoundRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(accentColor.copy(alpha = 0.25f), accentColor.copy(alpha = 0.85f))
                        ),
                        topLeft = Offset(0f, trackTop),
                        size = Size(fillWidth, trackHeight),
                        cornerRadius = corner
                    )
                }

                val tickCount = 24
                val tickYTop = trackTop + trackHeight + 4.dp.toPx()
                val tickYBottom = tickYTop + 4.dp.toPx()
                for (i in 0..tickCount) {
                    val x = (size.width / tickCount) * i
                    val isMajor = i % 6 == 0
                    drawLine(
                        color = if (i / tickCount.toFloat() <= animatedFraction) {
                            accentColor.copy(alpha = 0.7f)
                        } else {
                            FlowGuardColors.TextMuted.copy(alpha = 0.45f)
                        },
                        start = Offset(x, tickYTop),
                        end = Offset(x, if (isMajor) tickYBottom + 2.dp.toPx() else tickYBottom),
                        strokeWidth = if (isMajor) 1.5.dp.toPx() else 1.dp.toPx()
                    )
                }

                val markerX = fillWidth.coerceIn(3.dp.toPx(), size.width - 3.dp.toPx())
                drawRoundRect(
                    color = Color.White,
                    topLeft = Offset(markerX - 2.dp.toPx(), trackTop - 2.dp.toPx()),
                    size = Size(4.dp.toPx(), trackHeight + 4.dp.toPx()),
                    cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                )
            }
        }
    }
}

@Composable
fun LiveSpeedGaugeAndSparkline(
    dlBytesPerSec: Long,
    ulBytesPerSec: Long,
    dlHistory: List<Long>,
    ulHistory: List<Long>,
    isActive: Boolean,
    modifier: Modifier = Modifier
) {
    val peakReference = remember(dlHistory, ulHistory, dlBytesPerSec, ulBytesPerSec) {
        val maxVal = maxOf(
            dlHistory.maxOrNull() ?: 0L,
            ulHistory.maxOrNull() ?: 0L,
            dlBytesPerSec,
            ulBytesPerSec,
            1024L * 256L
        )
        maxVal.toFloat()
    }

    val dlRatio by animateFloatAsState(
        targetValue = if (isActive) (dlBytesPerSec / peakReference).coerceIn(0f, 1f) else 0f,
        animationSpec = spring(stiffness = Spring.StiffnessLow),
        label = "dlGaugeRatio"
    )
    val ulRatio by animateFloatAsState(
        targetValue = if (isActive) (ulBytesPerSec / peakReference).coerceIn(0f, 1f) else 0f,
        animationSpec = spring(stiffness = Spring.StiffnessLow),
        label = "ulGaugeRatio"
    )

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Box(
                modifier = Modifier.size(116.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val strokeOuter = 8.dp.toPx()
                    val strokeInner = 6.dp.toPx()
                    val insetOuter = strokeOuter / 2f
                    val insetInner = strokeOuter + 9.dp.toPx()

                    drawArc(
                        color = Color(0xFF1D212B),
                        startAngle = 135f,
                        sweepAngle = 270f,
                        useCenter = false,
                        topLeft = Offset(insetOuter, insetOuter),
                        size = Size(size.width - insetOuter * 2, size.height - insetOuter * 2),
                        style = Stroke(width = strokeOuter, cap = StrokeCap.Round)
                    )
                    if (dlRatio > 0.005f) {
                        drawArc(
                            brush = Brush.sweepGradient(
                                colors = listOf(FlowGuardColors.TealAccent, FlowGuardColors.TealSoft)
                            ),
                            startAngle = 135f,
                            sweepAngle = 270f * dlRatio,
                            useCenter = false,
                            topLeft = Offset(insetOuter, insetOuter),
                            size = Size(size.width - insetOuter * 2, size.height - insetOuter * 2),
                            style = Stroke(width = strokeOuter, cap = StrokeCap.Round)
                        )
                    }

                    drawArc(
                        color = Color(0xFF1D212B),
                        startAngle = 135f,
                        sweepAngle = 270f,
                        useCenter = false,
                        topLeft = Offset(insetInner, insetInner),
                        size = Size(size.width - insetInner * 2, size.height - insetInner * 2),
                        style = Stroke(width = strokeInner, cap = StrokeCap.Round)
                    )
                    if (ulRatio > 0.005f) {
                        drawArc(
                            brush = Brush.sweepGradient(
                                colors = listOf(FlowGuardColors.AmberAccent, FlowGuardColors.AmberSoft)
                            ),
                            startAngle = 135f,
                            sweepAngle = 270f * ulRatio,
                            useCenter = false,
                            topLeft = Offset(insetInner, insetInner),
                            size = Size(size.width - insetInner * 2, size.height - insetInner * 2),
                            style = Stroke(width = strokeInner, cap = StrokeCap.Round)
                        )
                    }
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = if (isActive) "LIVE" else "IDLE",
                        style = TextStyle(
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 1.2.sp,
                            color = if (isActive) FlowGuardColors.TealSoft else FlowGuardColors.TextMuted
                        )
                    )
                    Text(
                        text = formatRateShort(dlBytesPerSec + ulBytesPerSec),
                        style = TextStyle(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = FlowGuardColors.TextPrimary,
                            fontFeatureSettings = "tnum"
                        )
                    )
                }
            }

            Spacer(modifier = Modifier.width(16.dp))

            Column(modifier = Modifier.weight(1f)) {
                SpeedStatLine(
                    label = "DOWNLOAD",
                    value = formatRate(dlBytesPerSec),
                    dotColor = FlowGuardColors.TealAccent
                )
                Spacer(modifier = Modifier.height(10.dp))
                SpeedStatLine(
                    label = "UPLOAD",
                    value = formatRate(ulBytesPerSec),
                    dotColor = FlowGuardColors.AmberAccent
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
        ) {
            val count = dlHistory.size.coerceAtLeast(2)
            val stepX = size.width / (count - 1).coerceAtLeast(1)

            drawSparkline(
                samples = dlHistory,
                peak = peakReference,
                stepX = stepX,
                lineColor = FlowGuardColors.TealAccent
            )
            drawSparkline(
                samples = ulHistory,
                peak = peakReference,
                stepX = stepX,
                lineColor = FlowGuardColors.AmberAccent
            )
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSparkline(
    samples: List<Long>,
    peak: Float,
    stepX: Float,
    lineColor: Color
) {
    if (samples.size < 2) return
    val path = Path()
    val fillPath = Path()

    samples.forEachIndexed { index, sample ->
        val x = index * stepX
        val norm = (sample.toFloat() / peak).coerceIn(0f, 1f)
        val y = size.height - (norm * (size.height - 6.dp.toPx())) - 3.dp.toPx()
        if (index == 0) {
            path.moveTo(x, y)
            fillPath.moveTo(x, size.height)
            fillPath.lineTo(x, y)
        } else {
            path.lineTo(x, y)
            fillPath.lineTo(x, y)
        }
    }
    fillPath.lineTo((samples.size - 1) * stepX, size.height)
    fillPath.close()

    drawPath(
        path = fillPath,
        brush = Brush.verticalGradient(
            colors = listOf(lineColor.copy(alpha = 0.24f), Color.Transparent)
        )
    )
    drawPath(
        path = path,
        color = lineColor,
        style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
    )
}

@Composable
private fun SpeedStatLine(
    label: String,
    value: String,
    dotColor: Color
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = label,
                style = TextStyle(
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.8.sp,
                    color = FlowGuardColors.TextMuted
                )
            )
        }
        Text(
            text = value,
            style = TextStyle(
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = FlowGuardColors.TextPrimary,
                fontFeatureSettings = "tnum"
            )
        )
    }
}

fun kbpsToFraction(kbps: Int, maxKbps: Int): Float {
    if (kbps <= 0) return 0f
    val minLog = log10(64f)
    val maxLog = log10(maxKbps.toFloat())
    val curLog = log10(kbps.coerceIn(64, maxKbps).toFloat())
    return ((curLog - minLog) / (maxLog - minLog)).coerceIn(0.03f, 1f)
}

fun fractionToKbps(fraction: Float, maxKbps: Int): Int {
    if (fraction <= 0.02f) return 0
    val minLog = log10(64f)
    val maxLog = log10(maxKbps.toFloat())
    val raw = 10f.pow(minLog + fraction.coerceIn(0f, 1f) * (maxLog - minLog)).roundToInt()
    return when {
        raw < 100 -> 64
        raw < 1000 -> ((raw + 32) / 64) * 64
        raw < 10_000 -> ((raw + 128) / 256) * 256
        else -> ((raw + 512) / 1024) * 1024
    }.coerceAtMost(maxKbps)
}

fun formatKbpsLabel(kbps: Int): String {
    return when {
        kbps <= 0 -> "Unlimited"
        kbps < 1000 -> "$kbps Kbps"
        else -> String.format(Locale.US, "%.1f Mbps", kbps / 1000.0)
    }
}

fun formatRate(bytesPerSec: Long): String {
    return when {
        bytesPerSec < 1024L -> "$bytesPerSec B/s"
        bytesPerSec < 1024L * 1024L -> String.format(Locale.US, "%.1f KB/s", bytesPerSec / 1024.0)
        else -> String.format(Locale.US, "%.2f MB/s", bytesPerSec / (1024.0 * 1024.0))
    }
}

fun formatRateShort(bytesPerSec: Long): String {
    return when {
        bytesPerSec < 1024L -> "${bytesPerSec}B/s"
        bytesPerSec < 1024L * 1024L -> String.format(Locale.US, "%.0fK/s", bytesPerSec / 1024.0)
        else -> String.format(Locale.US, "%.1fM/s", bytesPerSec / (1024.0 * 1024.0))
    }
}

fun formatBytesTotal(bytes: Long): String {
    return when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }
}
