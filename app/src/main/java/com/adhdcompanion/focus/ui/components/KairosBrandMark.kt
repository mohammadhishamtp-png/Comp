package com.adhdcompanion.focus.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.adhdcompanion.focus.R
import com.adhdcompanion.focus.ui.theme.FocusCyan
import com.adhdcompanion.focus.ui.theme.FocusEmerald
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val KairosObsidianBg = Color(0xFF060A0D)

/**
 * Hero brand emblem pairing Kairos's sculpted obsidian optical-prism mark
 * with an animated architectural dial halo and precision cardinal ticks.
 */
@Composable
fun KairosLogoBadge(
    modifier: Modifier = Modifier,
    size: Dp = 128.dp,
    animated: Boolean = true,
    contentDescription: String? = "Kairos logo"
) {
    val pulse = if (animated) {
        val transition = rememberInfiniteTransition(label = "kairos_hero_halo")
        val p by transition.animateFloat(
            initialValue = 0.86f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2800, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "halo_pulse"
        )
        p
    } else {
        0.95f
    }

    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(this.size.width / 2f, this.size.height / 2f)
            val maxR = this.size.minDimension / 2f

            // Ambient emerald/cyan studio glow
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        FocusEmerald.copy(alpha = 0.22f * pulse),
                        FocusCyan.copy(alpha = 0.08f * pulse),
                        Color.Transparent
                    ),
                    center = center,
                    radius = maxR
                ),
                radius = maxR,
                center = center
            )

            // Architectural micro-dial tick ring around the emblem
            val tickOuterR = maxR * 0.91f
            val cardinalLen = maxR * 0.115f
            val minorMajorLen = maxR * 0.068f
            val microLen = maxR * 0.042f
            for (i in 0 until 36) {
                val isCardinal = i % 9 == 0
                val isMinorMajor = i % 3 == 0
                val angleRad = (i * 10.0 - 90.0) * (PI / 180.0)
                val innerR = when {
                    isCardinal -> tickOuterR - cardinalLen
                    isMinorMajor -> tickOuterR - minorMajorLen
                    else -> tickOuterR - microLen
                }
                val start = Offset(
                    x = center.x + (innerR * cos(angleRad)).toFloat(),
                    y = center.y + (innerR * sin(angleRad)).toFloat()
                )
                val end = Offset(
                    x = center.x + (tickOuterR * cos(angleRad)).toFloat(),
                    y = center.y + (tickOuterR * sin(angleRad)).toFloat()
                )
                drawLine(
                    color = when {
                        isCardinal -> FocusEmerald.copy(alpha = 0.88f)
                        isMinorMajor -> FocusCyan.copy(alpha = 0.38f)
                        else -> Color.White.copy(alpha = 0.14f)
                    },
                    start = start,
                    end = end,
                    strokeWidth = if (isCardinal) (maxR * 0.028f).coerceAtLeast(1.1f) else (maxR * 0.016f).coerceAtLeast(0.75f),
                    cap = StrokeCap.Round
                )
            }

            // Precision hairline swept orbital arc
            val ringPad = maxR * 0.17f
            drawArc(
                brush = Brush.sweepGradient(
                    listOf(
                        FocusEmerald.copy(alpha = 0.85f),
                        FocusCyan.copy(alpha = 0.90f),
                        FocusEmerald.copy(alpha = 0.18f),
                        FocusEmerald.copy(alpha = 0.85f)
                    )
                ),
                startAngle = -75f,
                sweepAngle = 290f,
                useCenter = false,
                topLeft = Offset(ringPad, ringPad),
                size = androidx.compose.ui.geometry.Size(
                    width = this.size.width - ringPad * 2f,
                    height = this.size.height - ringPad * 2f
                ),
                style = Stroke(width = (maxR * 0.024f).coerceAtLeast(1.1f), cap = StrokeCap.Round)
            )
        }

        Surface(
            shape = CircleShape,
            color = KairosObsidianBg,
            border = BorderStroke(
                width = 0.75.dp,
                brush = Brush.linearGradient(
                    listOf(FocusEmerald.copy(alpha = 0.45f), FocusCyan.copy(alpha = 0.35f))
                )
            ),
            modifier = Modifier
                .size(size * 0.64f)
                .clip(CircleShape)
        ) {
            Image(
                painter = painterResource(id = R.drawable.ic_kairos_logo),
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .background(KairosObsidianBg)
                    .padding(if (size >= 80.dp) 2.dp else 1.dp)
                    .clip(CircleShape)
            )
        }
    }
}

/**
 * Compact rounded-square app icon badge for settings cards, inline headers, and permission diagrams.
 */
@Composable
fun KairosCompactMark(
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    cornerRadius: Dp = 12.dp,
    contentDescription: String? = "Kairos logo"
) {
    Surface(
        shape = RoundedCornerShape(cornerRadius),
        color = KairosObsidianBg,
        border = BorderStroke(
            width = 0.85.dp,
            brush = Brush.linearGradient(
                listOf(FocusEmerald.copy(alpha = 0.55f), FocusCyan.copy(alpha = 0.40f))
            )
        ),
        modifier = modifier.size(size)
    ) {
        Image(
            painter = painterResource(id = R.drawable.ic_kairos_logo),
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(cornerRadius))
        )
    }
}
