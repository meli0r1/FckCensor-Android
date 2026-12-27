package ru.fcensor.android.test

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.*
import ru.fcensor.android.player.AudioLevelBus
import ru.fcensor.android.player.dsp.EqualizerAudioProcessor
import ru.fcensor.android.ui.PcmVisualFrame
import ru.fcensor.android.ui.WaveDrawProbe
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.ArrayDeque
import kotlin.math.PI
import kotlin.math.sin

/** Native Instrumentation runner; no JUnit runner, credentials, network or system volume changes. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
open class WaveVisualVerification : Instrumentation() {
    private lateinit var host: WaveTestActivity
    private lateinit var engine: ExoPlayer
    private lateinit var processor: EqualizerAudioProcessor
    private var publishing: CoroutineScope? = null
    private val draws = AtomicInteger()
    private val audibleDraws = AtomicInteger()
    private val lastFrame = AtomicReference(PcmVisualFrame())
    private val passed = mutableListOf<String>()
    private val failures = mutableListOf<String>()
    private val fixtures = mutableListOf<File>()
    private var directory: File? = null
    private var deadline = 0L
    private var startedAt = 0L
    private val nativeEvents = ArrayDeque<String>() // Main-thread only, bounded diagnostic history.

    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() { super.onStart(); Thread({ verify() }, "pcm-compose-verification").start() }

    private fun verify() {
        val started = SystemClock.elapsedRealtime()
        startedAt = started
        deadline = started + 90_000
        try {
            val root = File(targetContext.cacheDir, "wave-visual-$started").also { check(it.mkdir()) }
            directory = root
            val tone = writeFixture(root, "tone.wav", tone = true)
            val silence = writeFixture(root, "silence.wav", tone = false)
            WaveDrawProbe.onDraw = { frame ->
                draws.incrementAndGet(); lastFrame.set(frame)
                if (frame.energy > .01f || frame.bass > .01f) audibleDraws.incrementAndGet()
            }
            host = startActivitySync(Intent(targetContext, WaveTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as WaveTestActivity
            await("host RESUMED and initial actual Canvas draw", 6_000) {
                host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && draws.get() > 0
            }
            main {
                processor = EqualizerAudioProcessor()
                val renderers = object : DefaultRenderersFactory(targetContext) {
                    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
                        enableAudioTrackPlaybackParams: Boolean): AudioSink = DefaultAudioSink.Builder(context)
                        .setAudioProcessors(arrayOf(processor)).setEnableFloatOutput(false).build()
                }
                engine = ExoPlayer.Builder(targetContext, renderers).setLoadControl(DefaultLoadControl.Builder()
                    .setBufferDurationsMs(500, 1500, 100, 200).build()).build().apply {
                    volume = 0f
                    repeatMode = Player.REPEAT_MODE_ONE
                    setAudioAttributes(AudioAttributes.DEFAULT, false)
                    addListener(object : Player.Listener {
                        override fun onIsPlayingChanged(isPlaying: Boolean) { host.playing = isPlaying; trace("isPlaying=$isPlaying") }
                        override fun onPlaybackStateChanged(playbackState: Int) { trace("state=$playbackState") }
                        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { trace("PWR=$playWhenReady reason=$reason") }
                        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) { trace("suppression=$playbackSuppressionReason") }
                        override fun onPlayerError(error: PlaybackException) { trace("error=${error.errorCodeName}: ${describe(error)}") }
                    })
                }
                publishing = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scope ->
                    scope.launch {
                        while (isActive) {
                            // Measured samples from the real audio sink; never invent input levels.
                            AudioLevelBus.publish(processor.levels.read())
                            delay(50)
                        }
                    }
                }
            }

            runCase("actual ExoPlayer PCM drives real Compose Canvas without parent recomposition") {
                play(tone)
                awaitPositive()
                sleep(150)
                val before = main { draws.get() to host.parentCompositions.get() }
                val phase = lastFrame.get().phase
                sleep(350)
                main {
                    check(draws.get() >= before.first + 3) { "Canvas did not draw animation frames" }
                    check(host.parentCompositions.get() == before.second) { "PCM recomposed parent card/page" }
                    check(lastFrame.get().phase != phase) { "Measured audio did not move the actual drawing" }
                    check(processor.processedFrames > 0 && engine.volume == 0f) { "Real PCM processing or muted engine missing" }
                }
            }
            runCase("silent PCM does not invent a beat") {
                play(silence)
                await("real silent PCM reaches resting Canvas", 4_000) {
                    val sample = processor.levels.read()
                    engine.currentMediaItem?.localConfiguration?.uri == Uri.fromFile(silence) &&
                        sample.timestampMs > 0 && sample.energy == 0f && processor.processedFrames > 0 && rest()
                }
                stableDraws("silence")
            }
            runCase("pause decays and stops the artwork clock") {
                play(tone); awaitPositive()
                main { engine.pause() }
                await("paused drawing decayed", 2_000) { !host.playing && rest() }
                stableDraws("pause")
                main { engine.play() }; awaitPositive()
            }
            runCase("modal disables drawing and dismissal resumes real PCM") {
                main { host.artworkEnabled = false }
                stableDraws("covered by modal")
                main { host.artworkEnabled = true }; awaitPositive()
            }
            runCase("offscreen viewport stops drawing and revealing resumes PCM") {
                main { host.offscreen = true }
                stableDraws("outside clipped viewport")
                main { host.offscreen = false }; awaitPositive()
            }
            runCase("reduce motion stops animation without stopping audio") {
                main { host.reducedMotion = true }
                stableDraws("reduce motion")
                main { check(engine.isPlaying) { "Reduce motion stopped native playback" }; host.reducedMotion = false }
                awaitPositive()
            }
            runCase("real foreground lifecycle stops and resumes animation") {
                main { host.startActivity(Intent(host, WaveCoverActivity::class.java)) }
                await("host left RESUMED", 4_000) { !host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && WaveCoverActivity.current != null }
                stableDraws("activity background")
                main { WaveCoverActivity.current?.finish() }
                await("host returned RESUMED", 4_000) { host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
                awaitPositive()
            }
        } catch (error: Throwable) { failures += "setup: ${describe(error)}; ${main { diagnostics() }}" }
        finally {
            WaveDrawProbe.onDraw = null
            try {
                main {
                    publishing?.cancel()
                    if (::engine.isInitialized) engine.release()
                    WaveCoverActivity.current?.finish()
                    if (::host.isInitialized) host.finish()
                }
            } catch (error: Throwable) { failures += "cleanup: ${describe(error)}" }
            fixtures.forEach { if (it.exists() && !it.delete()) failures += "fixture cleanup failed" }
            directory?.let { if (it.exists() && !it.delete()) failures += "fixture directory cleanup failed" }
            val summary = "${passed.size} passed, ${failures.size} failed, ${SystemClock.elapsedRealtime() - started}ms; actual Compose Canvas + native ExoPlayer PCM, muted output"
            finish(if (failures.isEmpty()) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
                putInt("passed", passed.size); putInt("failed", failures.size)
                putInt("canvasDraws", draws.get()); putInt("pcmDraws", audibleDraws.get())
                putString("summary", summary); putString("failures", failures.joinToString("\n"))
                putString("stream", "\n$summary\n" + passed.joinToString("\n") { "PASS $it" } + failures.joinToString("\n", "\n") { "FAIL $it" })
            })
        }
    }

    private fun play(file: File) {
        val requestedAt = SystemClock.elapsedRealtime()
        main {
            trace("request fixture=${file.name} bytes=${file.length()}")
            engine.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            engine.prepare(); engine.play()
        }
        await("native fixture playback ${file.name}", 10_000) {
            engine.currentMediaItem?.localConfiguration?.uri == Uri.fromFile(file) && engine.isPlaying && host.playing
        }
        main { trace("fixture ready ${file.name} after ${SystemClock.elapsedRealtime() - requestedAt}ms") }
    }
    private fun awaitPositive() {
        val prior = audibleDraws.get()
        await("fresh measured PCM rendered by Canvas", 4_000) { audibleDraws.get() >= prior + 2 && lastFrame.get().energy > .01f }
    }
    private fun rest(): Boolean = lastFrame.get().let { it.energy == 0f && it.bass == 0f && it.onset == 0f }
    private fun stableDraws(label: String) {
        sleep(450) // Covers the 250ms visual decay and the settling layout after a state change.
        val baseline = draws.get()
        sleep(350)
        check(draws.get() - baseline <= 1) { "$label continued drawing: $baseline -> ${draws.get()}" }
    }
    private fun runCase(name: String, action: () -> Unit) {
        val began = SystemClock.elapsedRealtime()
        try {
            action()
            val result = "$name (${SystemClock.elapsedRealtime() - began}ms)"
            passed += result
            sendStatus(0, Bundle().apply { putString("stream", "PASS $result\n") })
        } catch (error: Throwable) {
            val result = "$name (${SystemClock.elapsedRealtime() - began}ms): ${describe(error)}; ${main { diagnostics() }}"
            failures += result
            sendStatus(0, Bundle().apply { putString("stream", "FAIL $result\n") })
        }
    }
    private fun await(label: String, milliseconds: Long, condition: () -> Boolean) {
        val until = minOf(deadline, SystemClock.elapsedRealtime() + milliseconds)
        while (SystemClock.elapsedRealtime() < until) {
            if (main {
                if (::engine.isInitialized) engine.playerError?.let { error("Native player error ${it.errorCodeName}: ${describe(it)}") }
                condition()
            }) return
            Thread.sleep(50)
        }
        error("Timeout: $label; ${main { diagnostics() }}")
    }
    private fun sleep(milliseconds: Long) { check(SystemClock.elapsedRealtime() + milliseconds < deadline) { "90-second verification budget exceeded" }; Thread.sleep(milliseconds) }
    private fun <T> main(action: () -> T): T {
        var result: Result<T>? = null
        runOnMainSync { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }
    private fun writeFixture(root: File, name: String, tone: Boolean): File {
        val rate = 48000; val samples = rate * 4; val dataBytes = samples * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1.toShort()).putShort(1.toShort()).putInt(rate).putInt(rate * 2).putShort(2.toShort()).putShort(16.toShort())
            .put("data".toByteArray()).putInt(dataBytes).array()
        return File(root, name).also { file ->
            fixtures += file
            FileOutputStream(file).use { output ->
                output.write(header)
                val block = ByteBuffer.allocate(rate * 2).order(ByteOrder.LITTLE_ENDIAN)
                repeat(4) { second ->
                    block.clear()
                    repeat(rate) { frame ->
                        val t = (second * rate + frame).toDouble() / rate
                        val sample = if (tone) .3 * sin(2 * PI * 90 * t) + .12 * sin(2 * PI * 1000 * t) else 0.0
                        block.putShort((sample * 32767).toInt().toShort())
                    }
                    output.write(block.array())
                }
            }
        }
    }
    private fun describe(error: Throwable) = "${error.javaClass.simpleName}: ${error.message}"

    private fun trace(event: String) {
        nativeEvents.addLast("+${SystemClock.elapsedRealtime() - startedAt}ms $event")
        while (nativeEvents.size > 24) nativeEvents.removeFirst()
    }

    /** Called on main: distinguishes slow source/sink startup from UI state or PCM failures. */
    private fun diagnostics(): String = buildString {
        append("elapsed=${SystemClock.elapsedRealtime() - startedAt}ms draws=${draws.get()} pcmDraws=${audibleDraws.get()} frame=${lastFrame.get()}")
        if (::host.isInitialized) append(" host=${host.lifecycle.currentState}/playing=${host.playing}/enabled=${host.artworkEnabled}/offscreen=${host.offscreen}/reduced=${host.reducedMotion}/compositions=${host.parentCompositions.get()}")
        if (::engine.isInitialized) {
            append(" native=state:${engine.playbackState},PWR:${engine.playWhenReady},isPlaying:${engine.isPlaying},suppression:${engine.playbackSuppressionReason},loading:${engine.isLoading}")
            append(",position:${engine.currentPosition},buffered:${engine.bufferedPosition},totalBuffered:${engine.totalBufferedDuration},duration:${engine.duration},volume:${engine.volume},fixture:${engine.currentMediaItem?.localConfiguration?.uri?.lastPathSegment}")
            val error = engine.playerError
            append(",error:${error?.errorCodeName}/${error?.errorCode}")
            var cause: Throwable? = error
            repeat(3) { if (cause != null) { append(" cause=${describe(cause!!)}"); cause = cause?.cause } }
        }
        if (::processor.isInitialized) {
            val sample = processor.levels.read()
            append(" processor=frames:${processor.processedFrames},blocks:${processor.processedBlocks},prepares:${processor.prepareCount},resets:${processor.resetCount},sourceErrors:${processor.sourceErrors},invalid:${processor.invalidSamples},stream:${processor.lastStreamId}")
            append(" pcm=$sample ageMs=${System.nanoTime() / 1_000_000L - sample.timestampMs}")
        }
        append(" events=[${nativeEvents.joinToString("; ")}]")
    }
}
