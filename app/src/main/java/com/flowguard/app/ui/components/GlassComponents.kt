package com.flowguard.app.ui.components

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.flowguard.app.ui.theme.FlowGuardColors
import java.util.Locale
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

// 20 MB/s = 20 * 1024 KB/s = 20 * 8192 Kbps = 163_840 Kbps
const val MAX_SLIDER_KBPS = 163_840

/**
 * Tactile spring scale + subtle specular glass flash when tapped.
 * Zero layout thrashing — runs purely on GPU graphicsLayer.
 */
fun Modifier.glassPressScale(onClick: () -> Unit): Modifier = composed {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.965f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "glassPressScale"
    )
    this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .clickable(
            interactionSource = interactionSource,
            indication = null,
            onClick = onClick
        )
}

/**
 * Static GPU-cached luminous aurora backdrop using drawWithCache.
 * Builds radial gradient shaders ONCE per size change — zero per-frame GPU overdraw,
 * guaranteeing locked 60/120fps scrolling on every screen.
 */
@Composable
fun ObsidianAmbientBackdrop(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(FlowGuardColors.ObsidianBg)
            .drawWithCache {
                val tealCenter = Offset(size.width * 0.16f, size.height * 0.11f)
                val tealRadius = (size.width * 0.88f).coerceAtLeast(1f)
                val tealBrush = Brush.radialGradient(
                    colors = listOf(FlowGuardColors.TealGlow, Color.Transparent),
                    center = tealCenter,
                    radius = tealRadius
                )

                val cyberCenter = Offset(size.width * 0.86f, size.height * 0.36f)
                val cyberRadius = (size.width * 0.84f).coerceAtLeast(1f)
                val cyberBrush = Brush.radialGradient(
                    colors = listOf(FlowGuardColors.CyberBlueGlow, Color.Transparent),
                    center = cyberCenter,
                    radius = cyberRadius
                )

                val amberCenter = Offset(size.width * 0.82f, size.height * 0.82f)
                val amberRadius = (size.width * 0.92f).coerceAtLeast(1f)
                val amberBrush = Brush.radialGradient(
                    colors = listOf(FlowGuardColors.AmberGlow, Color.Transparent),
                    center = amberCenter,
                    radius = amberRadius
                )

                onDrawBehind {
                    drawCircle(brush = tealBrush, radius = tealRadius, center = tealCenter)
                    drawCircle(brush = cyberBrush, radius = cyberRadius, center = cyberCenter)
                    drawCircle(brush = amberBrush, radius = amberRadius, center = amberCenter)
                }
            },
        content = content
    )
}

/**
 * Vivid Frosted Glass Card with GPU-cached specular rim, soft sheen, and liquid glass
 * light-wave sweep when toggled active. Zero per-frame brush allocations.
 */
@Composable
fun SmokedGlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 24.dp,
    accentGlow: Color? = null,
    shimmerTrigger: Boolean = false,
    contentPadding: Dp = 18.dp,
    content: @Composable BoxScope.() -> Unit
) {
    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }

    val animatedBorderTop by animateColorAsState(
        targetValue = accentGlow?.copy(alpha = 0.62f) ?: FlowGuardColors.GlassBorderBright,
        animationSpec = tween(260),
        label = "glassBorderTop"
    )
    val animatedGlowTint by animateColorAsState(
        targetValue = accentGlow?.copy(alpha = 0.15f) ?: Color.Transparent,
        animationSpec = tween(280),
        label = "glassInnerGlow"
    )

    val shimmerProgress = remember { Animatable(-0.5f) }
    var previousTrigger by remember { mutableStateOf(shimmerTrigger) }
    LaunchedEffect(shimmerTrigger) {
        if (shimmerTrigger != previousTrigger && shimmerTrigger) {
            shimmerProgress.snapTo(-0.45f)
            shimmerProgress.animateTo(
                targetValue = 1.45f,
                animationSpec = tween(durationMillis = 620, easing = FastOutSlowInEasing)
            )
        }
        previousTrigger = shimmerTrigger
    }

    val glassFill = remember {
        Brush.verticalGradient(
            colors = listOf(
                FlowGuardColors.SmokedGlassTop,
                FlowGuardColors.SmokedGlassMid,
                FlowGuardColors.SmokedGlassBottom
            )
        )
    }
    val borderBrush = remember(animatedBorderTop) {
        Brush.linearGradient(
            colors = listOf(
                animatedBorderTop,
                FlowGuardColors.GlassBorderDim,
                FlowGuardColors.GlassBorderMid
            )
        )
    }

    Box(
        modifier = modifier
            .clip(shape)
            .background(glassFill)
            .drawWithCache {
                val sheenBrush = Brush.linearGradient(
                    colors = listOf(
                        FlowGuardColors.GlassSheen,
                        Color.Transparent,
                        Color(0x0AFFFFFF)
                    ),
                    start = Offset(0f, 0f),
                    end = Offset(size.width * 0.72f, size.height)
                )
                val topRimBrush = Brush.horizontalGradient(
                    colors = listOf(
                        Color.Transparent,
                        FlowGuardColors.GlassSpecularHighlight,
                        Color.Transparent
                    )
                )
                val glowBrush = if (animatedGlowTint.alpha > 0.005f) {
                    Brush.radialGradient(
                        colors = listOf(animatedGlowTint, Color.Transparent),
                        center = Offset(size.width * 0.16f, size.height * 0.14f),
                        radius = (size.maxDimension * 0.90f).coerceAtLeast(1f)
                    )
                } else {
                    null
                }
                val rimStrokePx = 1.15.dp.toPx()
                val rimY = 1.dp.toPx()

                onDrawBehind {
                    drawRect(brush = sheenBrush)
                    if (glowBrush != null) {
                        drawRect(brush = glowBrush)
                    }
                    drawLine(
                        brush = topRimBrush,
                        start = Offset(size.width * 0.08f, rimY),
                        end = Offset(size.width * 0.92f, rimY),
                        strokeWidth = rimStrokePx
                    )
                }
            }
            .drawWithContent {
                drawContent()
                val s = shimmerProgress.value
                if (s > -0.4f && s < 1.4f) {
                    val bandWidth = size.width * 0.44f
                    val startX = s * size.width - bandWidth * 0.5f
                    val shimmerColor = accentGlow?.copy(alpha = 0.24f) ?: Color.White.copy(alpha = 0.18f)
                    drawRect(
                        brush = Brush.linearGradient(
                            colors = listOf(Color.Transparent, shimmerColor, Color.Transparent),
                            start = Offset(startX, 0f),
                            end = Offset(startX + bandWidth, size.height)
                        )
                    )
                }
            }
            .border(width = 1.dp, brush = borderBrush, shape = shape)
            .padding(contentPadding),
        content = content
    )
}

/**
 * Liquid Glass Power Toggle Switch:
 * - Fluid glass droplet thumb glides smoothly and stretches horizontally mid-flight (liquid physics).
 * - Translucent liquid light-fill flows across the glass tube behind the droplet.
 * - Explicit On/Off icon inside the glossy droplet + I/O track indicators so it never looks blank.
 */
@Composable
fun GlassToggleSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    activeColor: Color = FlowGuardColors.AmberAccent,
    checkedIcon: ImageVector = Icons.Rounded.Check,
    uncheckedIcon: ImageVector = Icons.Rounded.Close
) {
    // 0f = OFF, 1f = ON with silky spring physics
    val progress by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = spring(
            dampingRatio = 0.72f,
            stiffness = 420f
        ),
        label = "liquidToggleProgress"
    )
    val clampedProgress = progress.coerceIn(0f, 1f)

    // Liquid squash-and-stretch factor peaks at progress = 0.5 (mid-glide)
    val stretchFactor = sin(clampedProgress * PI.toFloat()).coerceIn(0f, 1f)

    val trackBorder by animateColorAsState(
        targetValue = if (checked) activeColor.copy(alpha = 0.80f) else FlowGuardColors.GlassBorderBright,
        animationSpec = tween(220),
        label = "toggleTrackBorder"
    )

    val trackWidthDp = 62.dp
    val trackHeightDp = 34.dp
    val baseThumbSizeDp = 26.dp
    val extraStretchDp = (stretchFactor * 8f).dp
    val thumbWidthDp = baseThumbSizeDp + extraStretchDp
    val travelSpanDp = trackWidthDp - thumbWidthDp - 8.dp
    val thumbOffsetX = 4.dp + (travelSpanDp * clampedProgress)

    val thumbFill = lerp(Color(0xFF2C3445), activeColor, clampedProgress)

    Box(
        modifier = modifier
            .width(trackWidthDp)
            .height(trackHeightDp)
            .clip(CircleShape)
            .background(Color(0xFF121722))
            .drawWithContent {
                // Liquid light wave filling the glass tube from left to right
                if (clampedProgress > 0.01f) {
                    val fillW = (size.width * (0.34f + 0.66f * clampedProgress)).coerceAtLeast(1f)
                    drawRoundRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(
                                activeColor.copy(alpha = 0.16f * clampedProgress),
                                activeColor.copy(alpha = 0.42f * clampedProgress),
                                Color.White.copy(alpha = 0.22f * clampedProgress)
                            ),
                            startX = 0f,
                            endX = fillW
                        ),
                        size = Size(fillW, size.height),
                        cornerRadius = CornerRadius(size.height / 2f, size.height / 2f)
                    )
                }
                // Top glass specular highlight across the switch capsule
                drawLine(
                    brush = Brush.horizontalGradient(
                        listOf(Color.Transparent, Color.White.copy(alpha = 0.26f), Color.Transparent)
                    ),
                    start = Offset(size.width * 0.15f, 1.2.dp.toPx()),
                    end = Offset(size.width * 0.85f, 1.2.dp.toPx()),
                    strokeWidth = 1.dp.toPx()
                )
                drawContent()
            }
            .border(1.dp, trackBorder, CircleShape)
            .glassPressScale { onCheckedChange(!checked) },
        contentAlignment = Alignment.CenterStart
    ) {
        // Explicit I / O track markers
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .width(2.2.dp)
                    .height(9.dp)
                    .clip(CircleShape)
                    .background(activeColor.copy(alpha = 0.90f * clampedProgress))
            )
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .border(
                        width = 1.4.dp,
                        color = FlowGuardColors.TextMuted.copy(alpha = 0.72f * (1f - clampedProgress)),
                        shape = CircleShape
                    )
            )
        }

        // Gliding Liquid Glass Droplet Thumb with top sheen & On/Off Icon
        Box(
            modifier = Modifier
                .offset(x = thumbOffsetX)
                .width(thumbWidthDp)
                .height(baseThumbSizeDp)
                .clip(CircleShape)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            lerp(thumbFill, Color.White, 0.22f),
                            thumbFill,
                            lerp(thumbFill, Color.Black, 0.15f)
                        )
                    )
                )
                .border(
                    width = 1.dp,
                    brush = Brush.verticalGradient(
                        listOf(
                            Color.White.copy(alpha = 0.58f),
                            Color.White.copy(alpha = 0.12f)
                        )
                    ),
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            Crossfade(
                targetState = checked,
                animationSpec = tween(160),
                label = "toggleIconFade"
            ) { isOn ->
                Icon(
                    imageVector = if (isOn) checkedIcon else uncheckedIcon,
                    contentDescription = if (isOn) "On" else "Off",
                    tint = if (isOn) Color.White else FlowGuardColors.TextSecondary,
                    modifier = Modifier.size(14.dp)
                )
            }
        }
    }
}

/**
 * Liquid Glass Sliding Segmented Control (2-way fluid capsule switcher):
 * Used for Wi-Fi <-> Mobile Data and 1.1.1.1 WARP <-> WireGuard.
 * Features a real gliding translucent glass droplet pill that stretches mid-transition
 * with specular refraction highlight and glowing color interpolation.
 */
@Composable
fun LiquidGlassSegmentedControl(
    selectedIndex: Int,
    leftLabel: String,
    leftIcon: ImageVector,
    leftColor: Color,
    rightLabel: String,
    rightIcon: ImageVector,
    rightColor: Color,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val targetFraction = if (selectedIndex == 0) 0f else 1f
    val slideFraction by animateFloatAsState(
        targetValue = targetFraction,
        animationSpec = spring(
            dampingRatio = 0.74f,
            stiffness = 380f
        ),
        label = "liquidSegmentSlide"
    )
    val clamped = slideFraction.coerceIn(0f, 1f)
    val liquidStretch = sin(clamped * PI.toFloat()).coerceIn(0f, 1f)
    val activeAccent = lerp(leftColor, rightColor, clamped)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(FlowGuardColors.TrackDark)
            .border(1.dp, FlowGuardColors.GlassBorderMid, RoundedCornerShape(16.dp))
            .padding(4.dp)
    ) {
        val innerWidth = maxWidth
        val basePillWidth = innerWidth / 2f
        val extraStretch = (liquidStretch * 14f).dp
        val pillWidth = (basePillWidth + extraStretch).coerceAtMost(innerWidth)
        val maxOffset = (innerWidth - pillWidth).coerceAtLeast(0.dp)
        val pillOffsetX = maxOffset * clamped

        // Sliding Liquid Glass Lens Capsule
        Box(
            modifier = Modifier
                .offset(x = pillOffsetX)
                .width(pillWidth)
                .fillMaxHeight()
                .clip(RoundedCornerShape(12.dp))
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            activeAccent.copy(alpha = 0.34f),
                            activeAccent.copy(alpha = 0.18f)
                        )
                    )
                )
                .drawWithCache {
                    val topSpecular = Brush.horizontalGradient(
                        listOf(Color.Transparent, Color.White.copy(alpha = 0.45f), Color.Transparent)
                    )
                    onDrawBehind {
                        drawLine(
                            brush = topSpecular,
                            start = Offset(size.width * 0.14f, 1.dp.toPx()),
                            end = Offset(size.width * 0.86f, 1.dp.toPx()),
                            strokeWidth = 1.2.dp.toPx()
                        )
                    }
                }
                .border(
                    width = 1.dp,
                    brush = Brush.verticalGradient(
                        listOf(
                            activeAccent.copy(alpha = 0.75f),
                            activeAccent.copy(alpha = 0.28f)
                        )
                    ),
                    shape = RoundedCornerShape(12.dp)
                )
        )

        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LiquidSegmentLabelItem(
                label = leftLabel,
                icon = leftIcon,
                selected = selectedIndex == 0,
                activeColor = leftColor,
                onClick = { onSelect(0) },
                modifier = Modifier.weight(1f)
            )
            LiquidSegmentLabelItem(
                label = rightLabel,
                icon = rightIcon,
                selected = selectedIndex == 1,
                activeColor = rightColor,
                onClick = { onSelect(1) },
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun LiquidSegmentLabelItem(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    activeColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tint by animateColorAsState(
        targetValue = if (selected) activeColor else FlowGuardColors.TextMuted,
        animationSpec = tween(200),
        label = "segIconTint"
    )
    val textColor by animateColorAsState(
        targetValue = if (selected) FlowGuardColors.TextPrimary else FlowGuardColors.TextMuted,
        animationSpec = tween(200),
        label = "segTextColor"
    )

    Row(
        modifier = modifier
            .fillMaxHeight()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(15.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = textColor
            )
        )
    }
}

private val SharedListCardGlassFill = Brush.verticalGradient(
    colors = listOf(
        FlowGuardColors.SmokedGlassTop,
        FlowGuardColors.SmokedGlassMid,
        FlowGuardColors.SmokedGlassBottom
    )
)

private val SharedListCardDefaultBorder = Brush.linearGradient(
    colors = listOf(
        FlowGuardColors.GlassBorderBright,
        FlowGuardColors.GlassBorderDim,
        FlowGuardColors.GlassBorderMid
    )
)

private val SharedListCardShape = RoundedCornerShape(22.dp)

/**
 * Ultra-lightweight Vivid Glass Card built specifically for high-velocity LazyColumn scrolling.
 * Zero per-row Animatable / LaunchedEffect / animateColorAsState allocations during fling,
 * preventing frame drops and flickering items at 60/120Hz.
 */
@Composable
fun FastGlassListRowCard(
    modifier: Modifier = Modifier,
    accentGlow: Color? = null,
    contentPadding: Dp = 14.dp,
    content: @Composable BoxScope.() -> Unit
) {
    val borderBrush = remember(accentGlow) {
        if (accentGlow == null) {
            SharedListCardDefaultBorder
        } else {
            Brush.linearGradient(
                colors = listOf(
                    accentGlow.copy(alpha = 0.62f),
                    FlowGuardColors.GlassBorderDim,
                    FlowGuardColors.GlassBorderMid
                )
            )
        }
    }

    Box(
        modifier = modifier
            .clip(SharedListCardShape)
            .background(SharedListCardGlassFill)
            .border(width = 1.dp, brush = borderBrush, shape = SharedListCardShape)
            .padding(contentPadding),
        content = content
    )
}

/**
 * Zero-jank Liquid Glass Toggle Switch optimized for LazyColumn rows.
 * Eliminates Modifier.composed & Crossfade overhead during fast scrolling while preserving
 * the fluid sliding glass droplet + crisp On/Off icons when tapped.
 */
@Composable
fun FastGlassToggleSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    activeColor: Color = FlowGuardColors.DangerRed,
    checkedIcon: ImageVector = Icons.Rounded.Check,
    uncheckedIcon: ImageVector = Icons.Rounded.Close
) {
    val progress by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = spring(
            dampingRatio = 0.78f,
            stiffness = 480f
        ),
        label = "fastToggleProgress"
    )
    val clamped = progress.coerceIn(0f, 1f)
    val stretch = sin(clamped * PI.toFloat()).coerceIn(0f, 1f)

    val trackWidthDp = 58.dp
    val trackHeightDp = 32.dp
    val baseThumbDp = 24.dp
    val thumbWidthDp = baseThumbDp + (stretch * 6f).dp
    val thumbOffsetX = 4.dp + ((trackWidthDp - thumbWidthDp - 8.dp) * clamped)
    val thumbFill = lerp(Color(0xFF2C3445), activeColor, clamped)
    val trackBorderColor = lerp(FlowGuardColors.GlassBorderBright, activeColor.copy(alpha = 0.78f), clamped)
    val trackBgColor = lerp(Color(0xFF121722), activeColor.copy(alpha = 0.24f), clamped)

    Box(
        modifier = modifier
            .width(trackWidthDp)
            .height(trackHeightDp)
            .clip(CircleShape)
            .background(trackBgColor)
            .border(1.dp, trackBorderColor, CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { onCheckedChange(!checked) }
            ),
        contentAlignment = Alignment.CenterStart
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 9.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .width(2.dp)
                    .height(8.dp)
                    .clip(CircleShape)
                    .background(activeColor.copy(alpha = 0.90f * clamped))
            )
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .border(
                        width = 1.3.dp,
                        color = FlowGuardColors.TextMuted.copy(alpha = 0.72f * (1f - clamped)),
                        shape = CircleShape
                    )
            )
        }

        Box(
            modifier = Modifier
                .offset(x = thumbOffsetX)
                .width(thumbWidthDp)
                .height(baseThumbDp)
                .clip(CircleShape)
                .background(thumbFill)
                .border(
                    width = 0.9.dp,
                    color = Color.White.copy(alpha = if (checked) 0.48f else 0.20f),
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (checked) checkedIcon else uncheckedIcon,
                contentDescription = if (checked) "On" else "Off",
                tint = if (checked) Color.White else FlowGuardColors.TextSecondary,
                modifier = Modifier.size(13.dp)
            )
        }
    }
}

@Composable
fun DeveloperFooterBadge(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 14.dp, bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .width(72.dp)
                .height(2.dp)
                .clip(CircleShape)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            Color.Transparent,
                            FlowGuardColors.TealAccent.copy(alpha = 0.75f),
                            FlowGuardColors.AmberAccent.copy(alpha = 0.75f),
                            Color.Transparent
                        )
                    )
                )
        )
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xB31E2433), Color(0xCC11151E))
                    )
                )
                .border(
                    width = 1.dp,
                    brush = Brush.linearGradient(
                        listOf(FlowGuardColors.GlassBorderBright, FlowGuardColors.GlassBorderDim)
                    ),
                    shape = CircleShape
                )
                .padding(horizontal = 16.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(FlowGuardColors.TealAccent)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Developed by Hriddhi",
                style = TextStyle(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.4.sp,
                    color = FlowGuardColors.TextPrimary
                )
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "FlowGuard • NetPulse v1.6",
            style = TextStyle(fontSize = 10.sp, color = FlowGuardColors.TextMuted)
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
    maxKbps: Int = MAX_SLIDER_KBPS,
    showManualInput: Boolean = true
) {
    val currentKbps by rememberUpdatedState(kbps)
    val currentOnPreview by rememberUpdatedState(onKbpsPreview)
    val currentOnCommit by rememberUpdatedState(onKbpsCommit)

    var showInputDialog by remember { mutableStateOf(false) }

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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = if (showManualInput) {
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x661C2230))
                        .border(1.dp, FlowGuardColors.GlassBorderMid, RoundedCornerShape(10.dp))
                        .glassPressScale { showInputDialog = true }
                        .padding(horizontal = 9.dp, vertical = 4.dp)
                } else {
                    Modifier
                }
            ) {
                Text(
                    text = formatSpeedCapLabel(kbps),
                    style = TextStyle(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (kbps == 0) FlowGuardColors.TealSoft else accentColor,
                        fontFeatureSettings = "tnum"
                    )
                )
                if (showManualInput) {
                    Spacer(modifier = Modifier.width(5.dp))
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = "Type custom speed",
                        tint = FlowGuardColors.TextMuted,
                        modifier = Modifier.size(12.dp)
                    )
                }
            }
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
                    color = Color(0xFF151924),
                    topLeft = Offset(0f, trackTop),
                    size = Size(size.width, trackHeight),
                    cornerRadius = corner
                )
                drawRoundRect(
                    color = FlowGuardColors.GlassBorderDim,
                    topLeft = Offset(0f, trackTop),
                    size = Size(size.width, trackHeight),
                    cornerRadius = corner,
                    style = Stroke(width = 0.8.dp.toPx())
                )

                val fillWidth = (size.width * animatedFraction).coerceIn(0f, size.width)
                if (fillWidth > 2f) {
                    drawRoundRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(accentColor.copy(alpha = 0.30f), accentColor.copy(alpha = 0.92f))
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
                            accentColor.copy(alpha = 0.78f)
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
                    topLeft = Offset(markerX - 2.2.dp.toPx(), trackTop - 2.dp.toPx()),
                    size = Size(4.4.dp.toPx(), trackHeight + 4.dp.toPx()),
                    cornerRadius = CornerRadius(2.2.dp.toPx(), 2.2.dp.toPx())
                )
            }
        }
    }

    if (showInputDialog) {
        CustomSpeedInputDialog(
            title = label,
            initialKbps = kbps,
            accentColor = accentColor,
            onDismiss = { showInputDialog = false },
            onConfirm = { newKbps ->
                showInputDialog = false
                currentOnPreview(newKbps)
                currentOnCommit(newKbps)
            }
        )
    }
}

@Composable
fun CustomSpeedInputDialog(
    title: String,
    initialKbps: Int,
    accentColor: Color,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit
) {
    val initialKBps = initialKbps / 8.0
    var useMB by remember { mutableStateOf(initialKBps >= 1024.0 || initialKbps == 0) }
    var textValue by remember {
        mutableStateOf(
            when {
                initialKbps <= 0 -> ""
                initialKBps >= 1024.0 -> String.format(Locale.US, "%.2f", initialKBps / 1024.0)
                else -> String.format(Locale.US, "%.0f", initialKBps)
            }
        )
    }

    Dialog(onDismissRequest = onDismiss) {
        SmokedGlassCard(
            cornerRadius = 24.dp,
            accentGlow = accentColor,
            contentPadding = 20.dp
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Set $title",
                    style = TextStyle(
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = FlowGuardColors.TextPrimary
                    )
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Enter 0 or leave empty for Unlimited",
                    style = TextStyle(fontSize = 12.sp, color = FlowGuardColors.TextMuted)
                )

                Spacer(modifier = Modifier.height(14.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xFF131722))
                            .border(1.dp, accentColor.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        if (textValue.isEmpty()) {
                            Text(
                                text = if (useMB) "e.g. 8.0" else "e.g. 512",
                                style = TextStyle(fontSize = 15.sp, color = FlowGuardColors.TextMuted)
                            )
                        }
                        BasicTextField(
                            value = textValue,
                            onValueChange = { raw ->
                                if (raw.length <= 8 && raw.all { it.isDigit() || it == '.' }) {
                                    textValue = raw
                                }
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            cursorBrush = SolidColor(accentColor),
                            textStyle = TextStyle(
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = FlowGuardColors.TextPrimary
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(FlowGuardColors.TrackDark)
                            .border(1.dp, FlowGuardColors.GlassBorderDim, RoundedCornerShape(14.dp))
                            .padding(3.dp)
                    ) {
                        listOf(false to "KB/s", true to "MB/s").forEach { (isMbOption, unitLabel) ->
                            val selected = useMB == isMbOption
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(11.dp))
                                    .background(if (selected) accentColor.copy(alpha = 0.28f) else Color.Transparent)
                                    .clickable { useMB = isMbOption }
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    text = unitLabel,
                                    style = TextStyle(
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (selected) FlowGuardColors.TextPrimary else FlowGuardColors.TextMuted
                                    )
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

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
                            .background(accentColor)
                            .glassPressScale {
                                val parsed = textValue.toDoubleOrNull() ?: 0.0
                                val kbpsResult = if (parsed <= 0.0) {
                                    0
                                } else if (useMB) {
                                    (parsed * 8192.0).roundToInt().coerceIn(8, 819_200)
                                } else {
                                    (parsed * 8.0).roundToInt().coerceIn(8, 819_200)
                                }
                                onConfirm(kbpsResult)
                            }
                            .padding(horizontal = 18.dp, vertical = 9.dp)
                    ) {
                        Text(
                            text = "Apply",
                            style = TextStyle(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White
                            )
                        )
                    }
                }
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
        animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing),
        label = "dlGaugeRatio"
    )
    val ulRatio by animateFloatAsState(
        targetValue = if (isActive) (ulBytesPerSec / peakReference).coerceIn(0f, 1f) else 0f,
        animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing),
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
                        color = Color(0xFF1A1F2C),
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
                        color = Color(0xFF1A1F2C),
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
                                colors = listOf(FlowGuardColors.AmberDeep, FlowGuardColors.AmberAccent)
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
                            fontSize = 13.sp,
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
            colors = listOf(lineColor.copy(alpha = 0.26f), Color.Transparent)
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
    val rawKbps = 10f.pow(minLog + fraction.coerceIn(0f, 1f) * (maxLog - minLog)).roundToInt()
    val rawKBps = rawKbps / 8
    val snappedKBps = when {
        rawKBps < 16 -> 8
        rawKBps < 128 -> ((rawKBps + 8) / 16) * 16
        rawKBps < 1024 -> ((rawKBps + 32) / 64) * 64
        else -> ((rawKBps + 128) / 256) * 256
    }
    return (snappedKBps * 8).coerceAtMost(maxKbps)
}

fun formatSpeedCapLabel(kbps: Int): String {
    if (kbps <= 0) return "Unlimited"
    val kBps = kbps / 8.0
    return if (kBps < 1024.0) {
        String.format(Locale.US, "%.0f KB/s", kBps)
    } else {
        String.format(Locale.US, "%.1f MB/s", kBps / 1024.0)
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
        bytesPerSec < 1024L -> "$bytesPerSec B/s"
        bytesPerSec < 1024L * 1024L -> String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
        else -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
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
