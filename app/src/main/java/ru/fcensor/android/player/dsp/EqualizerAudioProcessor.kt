package ru.fcensor.android.player.dsp

import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.util.UnstableApi
import ru.fcensor.android.data.EQProcessingConfiguration
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Fixed-capacity output is drained in chunks, so a larger decoder buffer never allocates in queueInput. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class EqualizerAudioProcessor : AudioProcessor {
    private val dsp = EqualizerDsp()
    val levels: AudioLevelMeter get() = dsp.levels
    val processedFrames: Long get() = dsp.processedFrames
    val processedBlocks: Long get() = dsp.processedBlocks
    val prepareCount: Long get() = dsp.prepareCount
    val resetCount: Long get() = dsp.resetCount
    val invalidSamples: Long get() = dsp.invalidSamples
    @Volatile var sourceErrors: Long = 0
        private set
    @Volatile var lastStreamId: String? = null
        private set
    @Volatile private var resolver: ((String) -> EQProcessingConfiguration?)? = null
    @Volatile private var fallback = EQProcessingConfiguration()
    private val period = Timeline.Period()
    private val window = Timeline.Window()
    private var pendingFormat = AudioFormat.NOT_SET
    private var format = AudioFormat.NOT_SET
    private val output = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.nativeOrder()).apply { limit(0) }
    private val frame = FloatArray(8)
    private var outputReady = false
    private var inputEnded = false

    /** Resolver must be a nonblocking lookup into a control-thread prepared immutable map. */
    fun setStreamConfigurationResolver(value: ((String) -> EQProcessingConfiguration?)?) {
        resolver = value
        setConfiguration(fallback)
    }

    fun setConfiguration(configuration: EQProcessingConfiguration) {
        fallback = configuration
        // The metadata of the rendered stream wins over a delayed player current-item event.
        dsp.setConfiguration(resolve(lastStreamId) ?: configuration)
    }

    fun requestReset() { dsp.requestReset() }

    override fun configure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT ||
            inputAudioFormat.channelCount !in 1..8 || inputAudioFormat.sampleRate !in 8000..384000) {
            sourceErrors++
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        pendingFormat = inputAudioFormat
        return inputAudioFormat
    }

    // Always active: metering must continue when all EQ bands are disabled.
    override fun isActive(): Boolean = pendingFormat != AudioFormat.NOT_SET

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (format == AudioFormat.NOT_SET || output.hasRemaining()) return
        val bytesPerFrame = format.bytesPerFrame
        val frames = minOf(inputBuffer.remaining() / bytesPerFrame, output.capacity() / bytesPerFrame)
        if (frames == 0) {
            if (inputBuffer.hasRemaining()) { sourceErrors++; inputBuffer.position(inputBuffer.limit()) }
            return
        }
        inputBuffer.order(ByteOrder.nativeOrder())
        output.clear()
        dsp.beginBlock()
        if (format.encoding == C.ENCODING_PCM_FLOAT) {
            repeat(frames) {
                for (channel in 0 until format.channelCount) frame[channel] = inputBuffer.float
                dsp.processFrame(frame)
                for (channel in 0 until format.channelCount) output.putFloat(frame[channel])
            }
        } else {
            repeat(frames) {
                for (channel in 0 until format.channelCount) frame[channel] = inputBuffer.short / 32768f
                dsp.processFrame(frame)
                for (channel in 0 until format.channelCount)
                    output.putShort((frame[channel] * 32768f).roundToInt().coerceIn(-32768, 32767).toShort())
            }
        }
        dsp.endBlock(frames)
        output.flip(); outputReady = true
    }

    override fun queueEndOfStream() { inputEnded = true }
    override fun getOutput(): ByteBuffer {
        if (!outputReady) return AudioProcessor.EMPTY_BUFFER
        outputReady = false
        return output
    }
    override fun isEnded(): Boolean = inputEnded && !outputReady && !output.hasRemaining()

    override fun flush() = flush(StreamMetadata.DEFAULT)

    override fun flush(streamMetadata: StreamMetadata) {
        val timeline = streamMetadata.timeline
        val uid = streamMetadata.periodUid
        if (timeline != null && uid != null) {
            val index = timeline.getIndexOfPeriod(uid)
            if (index != C.INDEX_UNSET) {
                timeline.getPeriod(index, period)
                if (period.windowIndex in 0 until timeline.windowCount) {
                    lastStreamId = timeline.getWindow(period.windowIndex, window).mediaItem.mediaId
                }
            }
        }
        format = pendingFormat
        if (format != AudioFormat.NOT_SET) {
            dsp.setConfiguration(resolve(lastStreamId) ?: fallback)
            dsp.prepare(format.sampleRate, format.channelCount)
        }
        frame.fill(0f); output.clear(); output.limit(0); outputReady = false; inputEnded = false
    }

    override fun reset() {
        pendingFormat = AudioFormat.NOT_SET; format = AudioFormat.NOT_SET
        output.clear(); output.limit(0); outputReady = false; inputEnded = false; lastStreamId = null
        dsp.requestReset()
    }

    private fun resolve(id: String?): EQProcessingConfiguration? {
        if (id == null) return null
        return try { resolver?.invoke(id) } catch (_: Exception) { sourceErrors++; null }
    }
}
