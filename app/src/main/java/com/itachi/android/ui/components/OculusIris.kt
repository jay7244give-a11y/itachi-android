package com.itachi.android.ui.components

import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.itachi.android.service.VoiceMode
import com.itachi.android.ui.theme.ItachiColors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val IRIS_AGSL = """
    uniform float2 uRes;
    uniform float uIrisR;
    uniform float uTime;
    uniform float uDeep;
    uniform float uVoice;
    half4 main(float2 fragCoord) {
        float2 p = (fragCoord - uRes * 0.5) / max(uIrisR, 1.0);
        float r = length(p);
        if (r > 1.0) return half4(0.0);
        float a = atan(p.y, p.x);
        float wave = 0.5 + 0.5 * sin(a * 18.0 + uTime * 2.0 + r * 6.0);
        float wave2 = 0.5 + 0.5 * cos(a * 36.0 - uTime);
        float fib = clamp(wave * 0.6 + wave2 * 0.4, 0.0, 1.0);
        float3 cyan = float3(0.06, 0.48, 0.98);
        float3 gold = float3(1.0, 0.64, 0.15);
        float3 baseCol = mix(cyan, gold, uDeep);
        float pupil = mix(0.32, 0.24, uDeep) + uVoice * 0.08;
        float ring = exp(-pow((r - pupil) / 0.045, 2.0));
        float irisMask = smoothstep(pupil - 0.02, pupil + 0.04, r) * smoothstep(1.0, 0.86, r);
        float3 col = baseCol * (0.18 + 0.72 * fib) * irisMask;
        col += mix(baseCol, float3(0.95, 0.98, 1.0), 0.5) * ring * (0.75 + uVoice * 0.6);
        float core = exp(-r * r / (0.015 + uVoice * 0.03));
        col += mix(float3(0.55, 0.88, 1.0), float3(1.0, 0.82, 0.45), uDeep) * core * 0.9;
        float rim = exp(-pow((r - 0.95) / 0.03, 2.0)) * 0.65;
        col += baseCol * rim;
        float alpha = smoothstep(1.0, 0.96, r) * 0.94;
        return half4(col, alpha);
    }
"""

/**
 * Port of Itachi.Spatial/Oculus.cs + MIT-licensed Deep Focus 12-point golden lattice (Fx.hlsl:139).
 * Uses AGSL RuntimeShader on Android 13+ (API 33+) with crisp Compose Canvas fallback on Android 8-12.
 */
@Composable
fun OculusIris(
    mode: VoiceMode,
    deepFocus: Boolean,
    halted: Boolean,
    voiceLevel: Float,
    size: Dp = 152.dp,
    onClick: () -> Unit = {}
) {
    val infinite = rememberInfiniteTransition(label = "oculus")
    val spin by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (mode == VoiceMode.THINKING) 5000 else 18000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "spin"
    )
    val pulse by infinite.animateFloat(
        initialValue = 0.85f,
        targetValue = 1.15f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse"
    )

    val deepAnim by animateFloatAsState(
        targetValue = if (deepFocus) 1f else 0f,
        animationSpec = spring(stiffness = 180f, dampingRatio = 0.82f),
        label = "deepAnim"
    )
    val levelAnim by animateFloatAsState(
        targetValue = voiceLevel.coerceIn(0f, 1f),
        animationSpec = tween(70),
        label = "levelAnim"
    )
    val accent by animateColorAsState(
        targetValue = when {
            halted -> ItachiColors.AlertRed
            deepFocus -> ItachiColors.DeepGold
            else -> ItachiColors.Cyan
        },
        animationSpec = tween(360),
        label = "accent"
    )
    val shader = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { RuntimeShader(IRIS_AGSL) }.getOrNull()
        } else null
    }

    Box(
        modifier = Modifier
            .size(size)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(size)) {
            val cx = this.size.width / 2f
            val cy = this.size.height / 2f
            val center = Offset(cx, cy)
            val baseR = minOf(cx, cy) * 0.78f
            val irisR = baseR * 0.60f

            // Ambient outer halo (kept strictly inside Canvas bounds to avoid square edge clipping)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(accent.copy(alpha = 0.28f + levelAnim * 0.2f), Color.Transparent),
                    center = center,
                    radius = (baseR * 1.18f * pulse).coerceAtMost(minOf(cx, cy))
                ),
                radius = minOf(cx, cy),
                center = center
            )

            // Outer 3 unequal cage arcs (ported from Oculus.cs Parts)
            val segs = listOf(-20f to 102f, 100f to 68f, 184f to 138f)
            segs.forEachIndexed { idx, (startDeg, sweepDeg) ->
                val rot = spin * (if (idx == 1) -0.8f else 0.6f)
                val r = baseR * (0.86f + deepAnim * 0.04f)
                drawArc(
                    color = accent.copy(alpha = 0.82f),
                    startAngle = startDeg + rot,
                    sweepAngle = sweepDeg,
                    useCenter = false,
                    topLeft = Offset(cx - r, cy - r),
                    size = Size(r * 2f, r * 2f),
                    style = Stroke(width = 3.2.dp.toPx(), cap = StrokeCap.Round)
                )
            }

            // Hairline precision dial ring with 36 ticks
            val dialR = baseR * 0.74f
            drawCircle(
                color = ItachiColors.IceText.copy(alpha = 0.35f),
                radius = dialR,
                center = center,
                style = Stroke(width = 1.dp.toPx())
            )
            for (k in 0 until 36) {
                val rad = Math.toRadians((k * 10.0) + spin * 0.25)
                val inner = dialR - if (k % 3 == 0) 5.dp.toPx() else 2.5.dp.toPx()
                drawLine(
                    color = accent.copy(alpha = if (k % 3 == 0) 0.7f else 0.3f),
                    start = Offset(cx + (cos(rad) * inner).toFloat(), cy + (sin(rad) * inner).toFloat()),
                    end = Offset(cx + (cos(rad) * dialR).toFloat(), cy + (sin(rad) * dialR).toFloat()),
                    strokeWidth = 1.dp.toPx()
                )
            }

            // Iris dome (AGSL RuntimeShader on Android 13+, radial Canvas fallback on Android 8-12 or incompatible GPU)
            drawCircle(color = Color(0xFF030B18), radius = irisR, center = center)
            val drawnWithShader = if (shader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runCatching {
                    shader.setFloatUniform("uRes", this.size.width, this.size.height)
                    shader.setFloatUniform("uIrisR", irisR)
                    shader.setFloatUniform("uTime", Math.toRadians(spin.toDouble()).toFloat())
                    shader.setFloatUniform("uDeep", deepAnim)
                    shader.setFloatUniform("uVoice", levelAnim)
                    drawCircle(
                        brush = ShaderBrush(shader),
                        radius = irisR,
                        center = center
                    )
                    true
                }.getOrDefault(false)
            } else false
            if (!drawnWithShader) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xFF020812),
                            accent.copy(alpha = 0.65f),
                            accent.copy(alpha = 0.22f),
                            Color(0xFF020812)
                        ),
                        center = center,
                        radius = irisR
                    ),
                    radius = irisR,
                    center = center
                )
            }

            // MIT-licensed Deep Focus 12-point golden star lattice (Fx.hlsl:139 `lattice`)
            if (deepAnim > 0.05f) {
                val latR = irisR * 0.76f
                val rotRad = Math.toRadians(spin.toDouble() * 0.6)
                val pts = List(12) { j ->
                    val th = rotRad + j * (2.0 * PI / 12.0)
                    Offset(cx + (cos(th) * latR).toFloat(), cy + (sin(th) * latR).toFloat())
                }
                for (j in 0 until 12) {
                    val dst = pts[(j + 5) % 12]
                    drawLine(
                        color = ItachiColors.GoldSoft.copy(alpha = 0.72f * deepAnim),
                        start = pts[j],
                        end = dst,
                        strokeWidth = 1.2.dp.toPx()
                    )
                    drawCircle(
                        color = ItachiColors.DeepGold.copy(alpha = 0.9f * deepAnim),
                        radius = 2.2.dp.toPx(),
                        center = pts[j]
                    )
                }
                drawCircle(
                    color = ItachiColors.DeepGold.copy(alpha = 0.85f * deepAnim),
                    radius = latR,
                    center = center,
                    style = Stroke(width = 1.5.dp.toPx())
                )
            }

            // Pupil + glint
            val pupilR = irisR * (0.30f + levelAnim * 0.08f)
            drawCircle(color = Color(0xFF020710), radius = pupilR, center = center)
            drawCircle(
                color = accent.copy(alpha = 0.8f),
                radius = pupilR,
                center = center,
                style = Stroke(width = 1.5.dp.toPx())
            )
            drawCircle(
                color = Color.White.copy(alpha = 0.85f),
                radius = 3.dp.toPx(),
                center = Offset(cx - irisR * 0.26f, cy - irisR * 0.28f)
            )

            // Thinking runner arc
            if (mode == VoiceMode.THINKING) {
                val runR = baseR * 0.95f
                drawArc(
                    color = ItachiColors.IceText,
                    startAngle = spin * 2.4f,
                    sweepAngle = 72f,
                    useCenter = false,
                    topLeft = Offset(cx - runR, cy - runR),
                    size = Size(runR * 2f, runR * 2f),
                    style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
                )
            }

            // Radial live voice visualizer bars (ported from Fx.hlsl ps_voice)
            if (mode == VoiceMode.LISTENING || mode == VoiceMode.SPEAKING || levelAnim > 0.04f) {
                val bars = 36
                val innerR = baseR * 0.96f
                for (b in 0 until bars) {
                    val ang = Math.toRadians(b * (360.0 / bars))
                    val wave = 0.35f + 0.65f * kotlin.math.abs(sin(b * 0.7 + spin * 0.08)).toFloat()
                    val len = (3f + levelAnim * 16f * wave).dp.toPx()
                    drawLine(
                        color = (if (mode == VoiceMode.SPEAKING) ItachiColors.IceText else accent).copy(alpha = 0.85f),
                        start = Offset(cx + (cos(ang) * innerR).toFloat(), cy + (sin(ang) * innerR).toFloat()),
                        end = Offset(cx + (cos(ang) * (innerR + len)).toFloat(), cy + (sin(ang) * (innerR + len)).toFloat()),
                        strokeWidth = 2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }
        }
    }
}
