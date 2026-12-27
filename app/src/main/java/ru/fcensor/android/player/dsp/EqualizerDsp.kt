package ru.fcensor.android.player.dsp

import ru.fcensor.android.data.EQBand
import ru.fcensor.android.data.EQProcessingConfiguration
import ru.fcensor.android.data.eqClamp
import ru.fcensor.android.data.immutableList
import kotlin.math.*

private const val MAX_BANDS = 14
private const val MAX_CHANNELS = 8
private const val CONTROL_INTERVAL = 32

private class PreparedBand(val settings: EQBand, rate: Double) {
    val coefficient = BiquadCoefficients().apply { set(settings.type, settings.frequency, settings.gain, settings.q, rate) }
    val detector = BiquadCoefficients().apply { setDetector(settings.frequency, settings.q, rate) }
    val attack = 1 - exp(-1 / (settings.attack * .001 * rate))
    val release = 1 - exp(-1 / (settings.release * .001 * rate))
}

private class DspPlan(configuration: EQProcessingConfiguration, val rate: Double) {
    val bands = Array(configuration.bands.size) { PreparedBand(configuration.bands[it], rate) }
    val wet = if (configuration.enabled) 1.0 else 0.0
    val gain = 10.0.pow(if (configuration.enabled) {
        min(eqClamp(configuration.preampDB, -120.0, 0.0, 0.0), EQResponse.headroomDB(configuration.bands, rate)) / 20
    } else 0.0)
}

private class DelayState {
    private val z1 = DoubleArray(MAX_CHANNELS)
    private val z2 = DoubleArray(MAX_CHANNELS)
    fun clear() { z1.fill(0.0); z2.fill(0.0) }
    fun filter(c: BiquadCoefficients, channel: Int, x: Double): Double {
        val y = c.b0 * x + z1[channel]
        val first = c.b1 * x - c.a1 * y + z2[channel]
        val second = c.b2 * x - c.a2 * y
        if (!y.isFinite() || !first.isFinite() || !second.isFinite() || abs(y) > 1e12) {
            z1[channel] = 0.0; z2[channel] = 0.0; return 0.0
        }
        z1[channel] = if (abs(first) < 1e-25) 0.0 else first
        z2[channel] = if (abs(second) < 1e-25) 0.0 else second
        return y
    }
}

private class RuntimeBand {
    var prepared: PreparedBand? = null
    val current = BiquadCoefficients()
    val target = BiquadCoefficients()
    val step = BiquadCoefficients().apply { b0 = 0.0 }
    val filterState = DelayState()
    val detectorState = DelayState()
    var envelope = 0.0
    fun clear() { filterState.clear(); detectorState.clear(); envelope = 0.0 }
}

/**
 * Stateful PCM DSP, one instance per audio sink. Only prepare/configuration build targets;
 * beginBlock/processFrame/endBlock allocate nothing, perform no IO and acquire no lock.
 * Coefficients and headroom settle over 20 ms; dynamic detection is linked across channels.
 */
class EqualizerDsp {
    val levels = AudioLevelMeter()
    @Volatile var processedFrames = 0L
        private set
    @Volatile var processedBlocks = 0L
        private set
    @Volatile var prepareCount = 0L
        private set
    @Volatile var resetCount = 0L
        private set
    @Volatile var invalidSamples = 0L
        private set
    @Volatile private var sampleRate = 48000.0
    @Volatile private var configuration = EQProcessingConfiguration()
    @Volatile private var pendingPlan = DspPlan(configuration, sampleRate)
    @Volatile private var resetRequested = 0L
    private var seenReset = 0L
    private var seenPlan: DspPlan? = null
    private val bands = Array(MAX_BANDS) { RuntimeBand() }
    private var count = 0
    private var channels = 2
    private var controlRemaining = 0
    private val dry = DoubleArray(MAX_CHANNELS)
    private val values = DoubleArray(MAX_CHANNELS)
    private var wet = 0.0
    private var gain = 1.0
    private var targetWet = 0.0
    private var targetGain = 1.0
    private var smoothing = 0.0
    private var controlBlend = 0.0

    private val highInput = DoubleArray(MAX_CHANNELS)
    private val highOutput = DoubleArray(MAX_CHANNELS)
    private val lowFirst = DoubleArray(MAX_CHANNELS)
    private val lowSecond = DoubleArray(MAX_CHANNELS)
    private var highCoefficient = 0.0; private var lowCoefficient = 0.0
    private var powerAttack = 0.0; private var powerRelease = 0.0
    private var bassAttack = 0.0; private var bassRelease = 0.0
    private var baselineCoefficient = 0.0; private var onsetDecay = 0.0
    private var power = 0.0; private var bassPower = 0.0; private var baseline = 0.0
    private var onset = 0.0; private var sinceOnset = 1.0; private var onsetArmed = true

    init { prepare(48000, 2) }

    /** Call on the control thread, not once per PCM buffer. */
    @Synchronized fun setConfiguration(input: EQProcessingConfiguration) {
        if (input == configuration) return
        val safe = input.copy(bands = immutableList(input.bands.take(MAX_BANDS).map { it.normalized() }),
            preampDB = eqClamp(input.preampDB, -120.0, 0.0, 0.0))
        configuration = safe
        pendingPlan = DspPlan(safe, sampleRate)
    }

    /** Format boundaries may prepare coefficients; no configuration work occurs per sample. */
    @Synchronized fun prepare(sampleRate: Int, channels: Int) {
        require(sampleRate in 8000..384000 && channels in 1..MAX_CHANNELS)
        this.sampleRate = sampleRate.toDouble(); this.channels = channels
        smoothing = 1 - exp(-1 / (.02 * sampleRate))
        controlBlend = 1 - exp(-CONTROL_INTERVAL / (.02 * sampleRate))
        highCoefficient = exp(-2 * PI * 30 / sampleRate)
        lowCoefficient = 1 - exp(-2 * PI * 180 / sampleRate)
        powerAttack = 1 - exp(-1 / (.012 * sampleRate)); powerRelease = 1 - exp(-1 / (.09 * sampleRate))
        bassAttack = 1 - exp(-1 / (.008 * sampleRate)); bassRelease = 1 - exp(-1 / (.07 * sampleRate))
        baselineCoefficient = 1 - exp(-1 / (.25 * sampleRate)); onsetDecay = exp(-1 / (.14 * sampleRate))
        pendingPlan = DspPlan(configuration, this.sampleRate)
        seenPlan = null; count = 0; wet = 0.0; gain = 1.0
        for (band in bands) { band.current.identity(); band.prepared = null }
        clearState()
        prepareCount++
    }

    fun requestReset() { resetRequested++ }

    fun process(samples: FloatArray, frames: Int, channels: Int, offset: Int = 0) {
        require(channels == this.channels && frames >= 0 && offset >= 0 && frames.toLong() * channels + offset <= samples.size)
        beginBlock()
        var index = offset
        repeat(frames) {
            for (channel in 0 until channels) values[channel] = samples[index + channel].toDouble()
            processValues()
            for (channel in 0 until channels) samples[index + channel] = values[channel].toFloat()
            index += channels
        }
        endBlock(frames)
    }

    internal fun beginBlock() {
        val reset = resetRequested
        if (seenReset != reset) { seenReset = reset; clearState() }
        val plan = pendingPlan
        if (plan !== seenPlan && plan.rate == sampleRate) {
            seenPlan = plan; targetWet = plan.wet; targetGain = plan.gain
            val active = max(count, plan.bands.size)
            for (index in 0 until active) {
                val band = bands[index]
                val next = plan.bands.getOrNull(index)
                val previous = band.prepared
                if (index >= count && next != null) band.current.neutralFor(next.coefficient)
                if (previous?.settings?.id != next?.settings?.id || previous?.settings?.frequency != next?.settings?.frequency ||
                    previous?.settings?.q != next?.settings?.q || previous?.settings?.dynamic != next?.settings?.dynamic) {
                    band.detectorState.clear(); band.envelope = 0.0
                }
                band.prepared = next
            }
            count = active; controlRemaining = 0
        }
    }

    internal fun processFrame(frame: FloatArray) {
        for (channel in 0 until channels) values[channel] = frame[channel].toDouble()
        processValues()
        for (channel in 0 until channels) frame[channel] = values[channel].toFloat()
    }

    private fun advanceControls() {
        for (index in 0 until count) {
            val band = bands[index]; val prepared = band.prepared
            if (prepared == null) band.target.identity()
            else if (!prepared.settings.dynamic) band.target.copyFrom(prepared.coefficient)
            else {
                val settings = prepared.settings
                val reduction = if (band.envelope > 1e-12)
                    min(24.0, max(0.0, 20 * log10(band.envelope) - settings.threshold) * (1 - 1 / settings.ratio)) else 0.0
                band.target.set(settings.type, settings.frequency, settings.gain - reduction, settings.q, sampleRate)
            }
            band.step.b0 = (band.target.b0 - band.current.b0) * controlBlend / CONTROL_INTERVAL
            band.step.b1 = (band.target.b1 - band.current.b1) * controlBlend / CONTROL_INTERVAL
            band.step.b2 = (band.target.b2 - band.current.b2) * controlBlend / CONTROL_INTERVAL
            band.step.a1 = (band.target.a1 - band.current.a1) * controlBlend / CONTROL_INTERVAL
            band.step.a2 = (band.target.a2 - band.current.a2) * controlBlend / CONTROL_INTERVAL
        }
        controlRemaining = CONTROL_INTERVAL
    }

    private fun processValues() {
        if (controlRemaining == 0) advanceControls()
        controlRemaining--
        wet += (targetWet - wet) * smoothing; gain += (targetGain - gain) * smoothing
        if (targetWet == 0.0 && wet < 1e-6) wet = 0.0
        for (channel in 0 until channels) {
            val sample = values[channel]
            if (!sample.isFinite()) invalidSamples++
            values[channel] = if (sample.isFinite()) sample.coerceIn(-16.0, 16.0) else 0.0
            dry[channel] = values[channel]
        }
        for (index in 0 until count) {
            val band = bands[index]; val coefficient = band.current; val step = band.step
            coefficient.b0 += step.b0; coefficient.b1 += step.b1; coefficient.b2 += step.b2
            coefficient.a1 += step.a1; coefficient.a2 += step.a2
            var peak = 0.0
            val prepared = band.prepared
            for (channel in 0 until channels) {
                if (prepared?.settings?.dynamic == true)
                    peak = max(peak, abs(band.detectorState.filter(prepared.detector, channel, values[channel])))
                values[channel] = band.filterState.filter(coefficient, channel, values[channel])
            }
            if (prepared != null) band.envelope += (peak - band.envelope) *
                if (peak > band.envelope) prepared.attack else prepared.release
        }
        for (channel in 0 until channels) {
            val output = dry[channel] + wet * (values[channel] * gain - dry[channel])
            values[channel] = if (output.isFinite()) output.coerceIn(-1.0, 1.0) else 0.0
        }
        meterFrame()
    }

    private fun meterFrame() {
        var framePower = 0.0; var frameBass = 0.0
        for (channel in 0 until channels) {
            val sample = values[channel]
            val high = highCoefficient * (highOutput[channel] + sample - highInput[channel])
            highInput[channel] = sample; highOutput[channel] = if (abs(high) < 1e-25) 0.0 else high
            lowFirst[channel] += (high - lowFirst[channel]) * lowCoefficient
            lowSecond[channel] += (lowFirst[channel] - lowSecond[channel]) * lowCoefficient
            if (abs(lowFirst[channel]) < 1e-25) lowFirst[channel] = 0.0
            if (abs(lowSecond[channel]) < 1e-25) lowSecond[channel] = 0.0
            framePower += sample * sample; frameBass += lowSecond[channel] * lowSecond[channel]
        }
        framePower /= channels; frameBass /= channels
        power += (framePower - power) * if (framePower > power) powerAttack else powerRelease
        bassPower += (frameBass - bassPower) * if (frameBass > bassPower) bassAttack else bassRelease
        baseline += (bassPower - baseline) * baselineCoefficient
        if (power < 1e-20) power = 0.0
        if (bassPower < 1e-20) bassPower = 0.0
        if (baseline < 1e-20) baseline = 0.0
        val novelty = ((bassPower - 1.5 * baseline) / (baseline + 1e-5)).coerceIn(0.0, 1.0)
        onset *= onsetDecay
        if (onset < 1e-6) onset = 0.0
        sinceOnset = min(1.0, sinceOnset + 1 / sampleRate)
        if (novelty < .12) onsetArmed = true
        if (onsetArmed && sinceOnset > .1 && bassPower > 1e-5 && novelty > .35) {
            onset = (sqrt(bassPower) * 4 + novelty * .65).coerceIn(.25, 1.0)
            sinceOnset = 0.0; onsetArmed = false
        }
    }

    internal fun endBlock(frames: Int) {
        if (frames == 0) return
        processedFrames += frames; processedBlocks++
        levels.publish((sqrt(max(0.0, power)) * 2).coerceIn(0.0, 1.0).toFloat(),
            (sqrt(max(0.0, bassPower)) * 3).coerceIn(0.0, 1.0).toFloat(),
            onset.coerceIn(0.0, 1.0).toFloat(), System.nanoTime() / 1_000_000)
    }

    private fun clearState() {
        for (band in bands) band.clear()
        controlRemaining = 0
        highInput.fill(0.0); highOutput.fill(0.0); lowFirst.fill(0.0); lowSecond.fill(0.0)
        power = 0.0; bassPower = 0.0; baseline = 0.0; onset = 0.0; sinceOnset = 1.0; onsetArmed = true
        levels.publish(0f, 0f, 0f, 0L)
        resetCount++
    }
}
