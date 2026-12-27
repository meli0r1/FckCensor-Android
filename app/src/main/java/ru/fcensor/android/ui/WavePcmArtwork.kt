package ru.fcensor.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import ru.fcensor.android.player.AudioLevelBus
import kotlin.math.*

internal val LocalReducedMotion = staticCompositionLocalOf { false }
internal data class PcmVisualFrame(val energy: Float = 0f, val bass: Float = 0f, val onset: Float = 0f, val phase: Float = 0f)

/** Optional instrumentation hook; assigning it never schedules a draw or a composition. */
internal object WaveDrawProbe {
    @Volatile var onDraw: ((PcmVisualFrame) -> Unit)? = null
}

/** Animation state is read only in draw. The rest of the page never recomposes at the audio rate. */
@Composable
internal fun WavePcmArtwork(playing: Boolean, enabled: Boolean, modifier: Modifier = Modifier) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view = LocalView.current
    val reduced = LocalReducedMotion.current
    var foreground by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var visible by remember { mutableStateOf(false) }
    val visual = remember { mutableStateOf(PcmVisualFrame()) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ -> foreground = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val sampling = enabled && foreground && visible && !reduced
    DisposableEffect(sampling) {
        if (sampling) AudioLevelBus.acquire()
        onDispose { if (sampling) AudioLevelBus.release() }
    }
    LaunchedEffect(sampling, playing) {
        if (!sampling) { visual.value = PcmVisualFrame(phase = visual.value.phase); return@LaunchedEffect }
        var previousTick = withFrameNanos { it }
        val releaseStart = previousTick
        val releaseFrame = visual.value
        while (true) {
            val now = withFrameNanos { it }
            if (now - previousTick < 30_000_000L) continue
            val delta = ((now - previousTick) / 1_000_000_000f).coerceIn(.001f, .08f)
            previousTick = now
            val old = visual.value
            if (!playing) {
                val fraction = (1 - (now - releaseStart) / 250_000_000f).coerceIn(0f, 1f)
                visual.value = releaseFrame.copy(energy = releaseFrame.energy * fraction, bass = releaseFrame.bass * fraction, onset = releaseFrame.onset * fraction)
                if (fraction == 0f) break
            } else {
                val pcm = AudioLevelBus.frame.value
                val age = if (pcm.timestampMs > 0) now / 1_000_000L - pcm.timestampMs else Long.MAX_VALUE
                visual.value = nextPcmVisual(old, pcm.energy.toFloat(), pcm.bass.toFloat(), pcm.onset.toFloat(), age, delta)
            }
        }
    }
    Canvas(modifier.onGloballyPositioned {
        val bounds = it.boundsInWindow()
        visible = bounds.width > 0 && bounds.height > 8 && bounds.bottom > 0 && bounds.top < view.height
    }) {
        val frame = visual.value
        WaveDrawProbe.onDraw?.invoke(frame)
        val centre = Offset(size.width * .5f, size.height * .45f)
        drawCircle(Brush.radialGradient(listOf(Color(0xFFE8459D).copy(alpha = .08f + frame.bass * .14f + frame.onset * .08f), Color.Transparent), centre, size.width * .6f), size.width * .6f, centre)
        val brush = Brush.linearGradient(listOf(Color(0x776E3DB0), Color(0xFFE8459D), Accent, Color(0x99FF983E)))
        for (line in 0..6) {
            val path = Path()
            for (step in 0..84) {
                val p = step / 84f
                val amplitude = size.height * (.10f + line * .022f + frame.energy * .04f + frame.bass * .045f + frame.onset * .025f)
                val y = size.height * .45f + sin(p * PI.toFloat() * 2 + line * .36f + frame.phase) * amplitude
                if (step == 0) path.moveTo(0f, y) else path.lineTo(size.width * p, y)
            }
            drawPath(path, brush, alpha = if (line == 3) 1f else .5f + frame.onset * .15f,
                style = Stroke((if (line == 3) 4f + frame.bass * 1.8f else 1.5f).dp.toPx()))
        }
    }
}

internal fun pcmApproach(previous: Float, target: Float, deltaSeconds: Float): Float {
    val safeTarget = if (target.isFinite()) target.coerceIn(0f, 1f) else 0f
    val time = if (safeTarget > previous) .025f else .032f
    val next = previous + (safeTarget - previous) * (1 - exp(-deltaSeconds.coerceIn(0f, .08f) / time))
    return if (next < .0005f) 0f else next.coerceIn(0f, 1f)
}

internal fun nextPcmVisual(previous: PcmVisualFrame, energy: Float, bass: Float, onset: Float, ageMs: Long, deltaSeconds: Float): PcmVisualFrame {
    val fresh = ageMs in 0L..250L
    val e = pcmApproach(previous.energy, if (fresh) energy else 0f, deltaSeconds)
    val b = pcmApproach(previous.bass, if (fresh) bass else 0f, deltaSeconds)
    val o = pcmApproach(previous.onset, if (fresh) onset else 0f, deltaSeconds)
    val phase = (previous.phase + deltaSeconds.coerceIn(0f, .08f) * (e * .9f + b * .35f + o * .15f)) % (PI.toFloat() * 2)
    return PcmVisualFrame(e, b, o, phase)
}
