package com.adhdcompanion.focus.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.adhdcompanion.focus.ui.theme.AmoledBlack
import com.adhdcompanion.focus.ui.theme.AmoledOutline
import com.adhdcompanion.focus.ui.theme.AmoledOutlineSubtle
import com.adhdcompanion.focus.ui.theme.AmoledSurface
import com.adhdcompanion.focus.ui.theme.AmoledSurfaceElevated
import com.adhdcompanion.focus.ui.theme.AmoledSurfaceHigh
import com.adhdcompanion.focus.ui.theme.FocusAmber
import com.adhdcompanion.focus.ui.theme.FocusCoral
import com.adhdcompanion.focus.ui.theme.FocusCyan
import com.adhdcompanion.focus.ui.theme.FocusEmerald
import com.adhdcompanion.focus.ui.theme.FocusIndigo
import com.adhdcompanion.focus.ui.theme.OnAmoled
import com.adhdcompanion.focus.ui.theme.OnAmoledMuted
import com.adhdcompanion.focus.ui.theme.OnAmoledSubtle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Green glowing Focus Companion mascot avatar + rounded speech bubble.
 */
@Composable
fun FocusMascotSpeechHeader(
    promptText: String,
    accent: Color = FocusEmerald,
    modifier: Modifier = Modifier
) {
    val pulse by rememberInfiniteTransition(label = "mascot_blink").animateFloat(
        initialValue = 0.85f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1800, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "mascot_pulse"
    )

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            shape = CircleShape,
            color = AmoledSurface,
            border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
            modifier = Modifier.size(52.dp)
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cx = size.width / 2f
                val cy = size.height / 2f
                val r = size.minDimension * 0.36f
                // Ambient aura
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(accent.copy(alpha = 0.25f * pulse), Color.Transparent)
                    ),
                    radius = size.minDimension * 0.48f,
                    center = Offset(cx, cy)
                )
                // Friendly cup/bot silhouette
                drawRoundRect(
                    brush = Brush.verticalGradient(listOf(accent, FocusCyan)),
                    topLeft = Offset(cx - r, cy - r * 0.72f),
                    size = Size(r * 2f, r * 1.55f),
                    cornerRadius = CornerRadius(r * 0.8f, r * 0.8f)
                )
                // Eyes
                val eyeOffsetX = r * 0.36f
                val eyeY = cy - r * 0.05f
                drawCircle(color = OnAmoled, radius = r * 0.22f, center = Offset(cx - eyeOffsetX, eyeY))
                drawCircle(color = OnAmoled, radius = r * 0.22f, center = Offset(cx + eyeOffsetX, eyeY))
                drawCircle(color = AmoledBlack, radius = r * 0.11f, center = Offset(cx - eyeOffsetX, eyeY))
                drawCircle(color = AmoledBlack, radius = r * 0.11f, center = Offset(cx + eyeOffsetX, eyeY))
                // Gentle smile
                drawArc(
                    color = AmoledBlack,
                    startAngle = 20f,
                    sweepAngle = 140f,
                    useCenter = false,
                    topLeft = Offset(cx - r * 0.25f, cy + r * 0.12f),
                    size = Size(r * 0.5f, r * 0.28f),
                    style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }

        Spacer(Modifier.width(10.dp))

        Surface(
            shape = RoundedCornerShape(
                topStart = 18.dp,
                topEnd = 18.dp,
                bottomEnd = 18.dp,
                bottomStart = 6.dp
            ),
            color = AmoledSurfaceElevated,
            border = BorderStroke(0.75.dp, AmoledOutlineSubtle),
            modifier = Modifier.weight(1f)
        ) {
            Text(
                text = promptText,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = OnAmoled,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
            )
        }
    }
}

/**
 * Animated Dream Mountain dot-matrix particle canvas with red/amber distraction glow and summit climb path.
 */
@Composable
fun DreamMountainParticleCanvas(
    dreamTitle: String,
    screenTimeHours: Int,
    dailyGoalHours: Int,
    modifier: Modifier = Modifier
) {
    var started by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { started = true }
    val climbProgress by animateFloatAsState(
        targetValue = if (started) 1f else 0.05f,
        animationSpec = tween(durationMillis = 1200),
        label = "mountain_climb"
    )
    val drift by rememberInfiniteTransition(label = "particle_drift").animateFloat(
        initialValue = 0f,
        targetValue = (2f * PI).toFloat(),
        animationSpec = infiniteRepeatable(animation = tween(durationMillis = 4200, easing = LinearEasing)),
        label = "drift_angle"
    )

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = AmoledSurface,
        border = BorderStroke(0.75.dp, FocusCoral.copy(alpha = 0.4f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(240.dp)
                .background(
                    Brush.radialGradient(
                        colors = listOf(FocusCoral.copy(alpha = 0.22f), AmoledBlack),
                        radius = 520f
                    )
                )
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height

                // Dot-matrix mountain terrain
                val cols = 28
                val rows = 16
                val cellW = w / cols
                val cellH = h / rows
                val peakX = 0.56f
                for (r in 0 until rows) {
                    val ny = r.toFloat() / (rows - 1)
                    for (c in 0 until cols) {
                        val nx = c.toFloat() / (cols - 1)
                        val distPeak = kotlin.math.abs(nx - peakX)
                        val ridgeHeight = 0.22f + distPeak * 1.15f
                        if (ny >= ridgeHeight) {
                            val depth = (ny - ridgeHeight) / (1f - ridgeHeight).coerceAtLeast(0.1f)
                            val dotColor = if (ny < 0.52f) {
                                FocusAmber.copy(alpha = (0.35f + 0.45f * (1f - distPeak)).coerceIn(0.12f, 0.85f))
                            } else {
                                FocusCoral.copy(alpha = (0.20f + 0.45f * (1f - depth)).coerceIn(0.1f, 0.65f))
                            }
                            val jitter = sin(drift + c * 0.5f + r * 0.3f) * 1.4.dp.toPx()
                            drawCircle(
                                color = dotColor,
                                radius = 2.0.dp.toPx(),
                                center = Offset(c * cellW + cellW / 2f, r * cellH + cellH / 2f + jitter)
                            )
                        }
                    }
                }

                // Climbing path towards summit
                val startPt = Offset(w * 0.22f, h * 0.88f)
                val mid1 = Offset(w * 0.44f, h * 0.68f)
                val mid2 = Offset(w * 0.38f, h * 0.46f)
                val summit = Offset(w * peakX, h * 0.22f)
                val path = Path().apply {
                    moveTo(startPt.x, startPt.y)
                    cubicTo(mid1.x, mid1.y, mid2.x, mid2.y, summit.x, summit.y)
                }
                drawPath(
                    path = path,
                    color = FocusEmerald.copy(alpha = 0.7f * climbProgress),
                    style = Stroke(
                        width = 2.5.dp.toPx(),
                        cap = StrokeCap.Round,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 10f), 0f)
                    )
                )

                // Summit flag
                drawLine(
                    color = OnAmoled,
                    start = summit,
                    end = Offset(summit.x, summit.y - 22.dp.toPx()),
                    strokeWidth = 2.dp.toPx()
                )
                val flag = Path().apply {
                    moveTo(summit.x, summit.y - 22.dp.toPx())
                    lineTo(summit.x + 16.dp.toPx(), summit.y - 16.dp.toPx())
                    lineTo(summit.x, summit.y - 10.dp.toPx())
                    close()
                }
                drawPath(flag, color = FocusEmerald)

                // Climber glow dot partway up
                val climberPos = Offset(
                    x = startPt.x + (summit.x - startPt.x) * (0.45f * climbProgress),
                    y = startPt.y + (summit.y - startPt.y) * (0.45f * climbProgress)
                )
                drawCircle(
                    color = FocusCoral.copy(alpha = 0.35f),
                    radius = 12.dp.toPx(),
                    center = climberPos
                )
                drawCircle(
                    color = FocusCoral,
                    radius = 5.dp.toPx(),
                    center = climberPos
                )
            }

            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(16.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = AmoledBlack.copy(alpha = 0.72f),
                    border = BorderStroke(0.75.dp, FocusEmerald.copy(alpha = 0.5f))
                ) {
                    Text(
                        text = "Summit: $dreamTitle",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = FocusEmerald,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(16.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = AmoledBlack.copy(alpha = 0.8f),
                    border = BorderStroke(0.75.dp, FocusCoral.copy(alpha = 0.45f))
                ) {
                    Text(
                        text = "${screenTimeHours}h/day screen drift vs ${dailyGoalHours}h/day climb",
                        style = MaterialTheme.typography.labelSmall,
                        color = OnAmoled,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
        }
    }
}

/**
 * Animated Emerald Hourglass + staircase + floating padlock particle illustration for reclaimed focus time.
 */
@Composable
fun ReclaimedHourglassParticleCanvas(
    reclaimedMonthsPerYear: String,
    dailyGoalHours: Int,
    modifier: Modifier = Modifier
) {
    val twinkle by rememberInfiniteTransition(label = "hourglass_twinkle").animateFloat(
        initialValue = 0f,
        targetValue = (2f * PI).toFloat(),
        animationSpec = infiniteRepeatable(animation = tween(durationMillis = 3600, easing = LinearEasing)),
        label = "twinkle"
    )

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = AmoledSurface,
        border = BorderStroke(0.75.dp, FocusEmerald.copy(alpha = 0.45f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp)
                .background(
                    Brush.radialGradient(
                        colors = listOf(FocusEmerald.copy(alpha = 0.22f), AmoledBlack),
                        radius = 520f
                    )
                )
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cx = size.width / 2f
                val cy = size.height * 0.48f
                val halfW = 36.dp.toPx()
                val halfH = 44.dp.toPx()

                // Particle ring around hourglass
                val particleCount = 24
                for (i in 0 until particleCount) {
                    val angle = (i.toFloat() / particleCount) * 2f * PI.toFloat() + twinkle * 0.25f
                    val dist = 62.dp.toPx() + (i % 3) * 14.dp.toPx()
                    val px = cx + cos(angle) * dist * 1.45f
                    val py = cy + sin(angle) * dist * 0.72f
                    val alpha = (0.3f + 0.55f * ((sin(twinkle + i) + 1f) / 2f)).coerceIn(0.15f, 0.9f)
                    drawCircle(
                        color = FocusEmerald.copy(alpha = alpha),
                        radius = if (i % 2 == 0) 2.2.dp.toPx() else 1.5.dp.toPx(),
                        center = Offset(px, py)
                    )
                }

                // Hourglass dot-matrix shape
                val hgPath = Path().apply {
                    moveTo(cx - halfW, cy - halfH)
                    lineTo(cx + halfW, cy - halfH)
                    lineTo(cx + 8.dp.toPx(), cy)
                    lineTo(cx + halfW, cy + halfH)
                    lineTo(cx - halfW, cy + halfH)
                    lineTo(cx - 8.dp.toPx(), cy)
                    close()
                }
                drawPath(
                    path = hgPath,
                    color = FocusEmerald.copy(alpha = 0.24f)
                )
                drawPath(
                    path = hgPath,
                    color = FocusEmerald,
                    style = Stroke(width = 2.dp.toPx())
                )

                // Ascending steps beneath the hourglass
                val stepWidth = 22.dp.toPx()
                val stepHeight = 8.dp.toPx()
                for (s in 0 until 5) {
                    val sx = cx - (2.5f - s) * stepWidth
                    val sy = size.height - 20.dp.toPx() - s * stepHeight
                    drawRoundRect(
                        color = FocusEmerald.copy(alpha = 0.35f + s * 0.13f),
                        topLeft = Offset(sx, sy),
                        size = Size(stepWidth - 2.dp.toPx(), stepHeight - 1.dp.toPx()),
                        cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx())
                    )
                }
            }

            // Floating lock shields on left & right
            Surface(
                shape = CircleShape,
                color = AmoledSurfaceElevated,
                border = BorderStroke(0.75.dp, FocusEmerald.copy(alpha = 0.5f)),
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 24.dp)
                    .size(34.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Lock, contentDescription = null, tint = FocusEmerald, modifier = Modifier.size(16.dp))
                }
            }
            Surface(
                shape = CircleShape,
                color = AmoledSurfaceElevated,
                border = BorderStroke(0.75.dp, FocusCyan.copy(alpha = 0.5f)),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 24.dp, end = 24.dp)
                    .size(34.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Lock, contentDescription = null, tint = FocusCyan, modifier = Modifier.size(16.dp))
                }
            }

            Surface(
                shape = RoundedCornerShape(999.dp),
                color = AmoledBlack.copy(alpha = 0.78f),
                border = BorderStroke(0.75.dp, FocusEmerald.copy(alpha = 0.5f)),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(14.dp)
            ) {
                Text(
                    text = "+$reclaimedMonthsPerYear / year reclaimed · ${dailyGoalHours * 30}h in 30 days",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = FocusEmerald,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }
    }
}

/**
 * Miniature HyperOS / Android Usage Access Risk confirmation diagram (rebranded cleanly to Focus Companion).
 */
@Composable
fun UsageAccessRiskDiagramCard(modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = AmoledSurfaceElevated,
        border = BorderStroke(0.75.dp, AmoledOutline),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = FocusCoral, modifier = Modifier.size(18.dp))
                Text(
                    text = "If Android shows a Risk Warning dialog:",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = OnAmoled
                )
            }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = AmoledBlack,
                border = BorderStroke(0.75.dp, AmoledOutlineSubtle),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(FocusEmerald),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("✓", color = AmoledBlack, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                        Text(
                            text = "I'm aware of the possible risks...",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = OnAmoled,
                            modifier = Modifier.weight(1f)
                        )
                        Icon(
                            Icons.Filled.TouchApp,
                            contentDescription = null,
                            tint = FocusAmber,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = AmoledSurfaceHigh,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                "Cancel",
                                style = MaterialTheme.typography.labelSmall,
                                color = OnAmoledMuted,
                                modifier = Modifier.padding(vertical = 6.dp, horizontal = 10.dp)
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = FocusEmerald.copy(alpha = 0.22f),
                            border = BorderStroke(0.75.dp, FocusEmerald),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                "OK (after 5s)",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = FocusEmerald,
                                modifier = Modifier.padding(vertical = 6.dp, horizontal = 10.dp)
                            )
                        }
                    }
                }
            }
            Text(
                text = "1. Select Focus Companion -> Allow Usage Access\n2. Tick 'I'm aware of the possible risks' if prompted -> Tap OK",
                style = MaterialTheme.typography.bodySmall,
                color = OnAmoledMuted
            )
        }
    }
}

/**
 * Miniature Background Autostart diagram (rebranded cleanly to Focus Companion).
 */
@Composable
fun BackgroundAutostartDiagramCard(modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = AmoledSurfaceElevated,
        border = BorderStroke(0.75.dp, AmoledOutline),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, tint = OnAmoledMuted, modifier = Modifier.size(16.dp))
                Text(
                    text = "Background autostart guide",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = OnAmoled
                )
            }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = AmoledBlack,
                border = BorderStroke(0.75.dp, AmoledOutlineSubtle),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(FocusEmerald.copy(alpha = 0.2f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(FocusEmerald)
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = "Focus Companion",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = OnAmoled
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Filled.TouchApp, contentDescription = null, tint = FocusAmber, modifier = Modifier.size(18.dp))
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = FocusEmerald,
                            modifier = Modifier.size(width = 36.dp, height = 20.dp)
                        ) {
                            Box(contentAlignment = Alignment.CenterEnd, modifier = Modifier.padding(2.dp)) {
                                Box(Modifier.size(16.dp).clip(CircleShape).background(AmoledBlack))
                            }
                        }
                    }
                }
            }
            Text(
                text = "1. Turn ON Autostart / Unrestricted Battery for Focus Companion\n2. Return here so Study Mode & Alarms never get killed by MIUI/HyperOS",
                style = MaterialTheme.typography.bodySmall,
                color = OnAmoledMuted
            )
        }
    }
}
