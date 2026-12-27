package ru.fcensor.android.player.dsp

import org.junit.Assert.*
import org.junit.Test
import ru.fcensor.android.data.EQBand
import ru.fcensor.android.data.EQFilterType
import ru.fcensor.android.data.EQProcessingConfiguration
import kotlin.math.*

class EqualizerDspTest {
    private fun tone(frequency: Double, amplitude: Double = .1, rate: Int = 48000,
                     seconds: Double = 1.0, channels: Int = 1): FloatArray =
        FloatArray((rate * seconds).toInt() * channels) { index ->
            (amplitude * sin(2 * PI * frequency * (index / channels) / rate)).toFloat()
        }

    private fun rms(samples: FloatArray, start: Int = samples.size / 2, stride: Int = 1, channel: Int = 0): Double {
        var sum = 0.0; var count = 0
        var index = start - start % stride + channel
        while (index < samples.size) { sum += samples[index].toDouble().pow(2); count++; index += stride }
        return sqrt(sum / max(1, count))
    }

    private fun render(samples: FloatArray, bands: List<EQBand> = emptyList(), rate: Int = 48000,
                       channels: Int = 1, enabled: Boolean = true): Pair<FloatArray, EqualizerDsp> {
        val dsp = EqualizerDsp()
        dsp.setConfiguration(EQProcessingConfiguration(bands, 0.0, enabled))
        dsp.prepare(rate, channels)
        // Vary block boundaries to exercise control intervals across decoder packets.
        var offset = 0
        while (offset < samples.size) {
            val frames = minOf(127, (samples.size - offset) / channels)
            dsp.process(samples, frames, channels, offset)
            offset += frames * channels
        }
        return samples to dsp
    }

    @Test fun disabledEqIsTransparentAndMeterStillRuns() {
        val input = tone(90.0, channels = 2)
        val original = input.copyOf()
        val (output, dsp) = render(input, enabled = false, channels = 2)
        assertArrayEquals(original, output, 0f)
        assertTrue(dsp.levels.read().energy > .08f)
        assertTrue(dsp.levels.read().bass > .06f)
        assertEquals(48000L, dsp.processedFrames)
        assertTrue(dsp.processedBlocks > 100)
    }

    @Test fun enabledFlatBandsHaveUnityTransferWithTheirRealPoles() {
        val source = FloatArray(24000) { (sin(it * .173) * .3).toFloat() }
        val original = source.copyOf()
        val flat = listOf(60.0, 250.0, 1000.0, 5000.0, 10000.0, 12000.0)
            .map { EQBand(frequency = it, gain = 0.0) }
        val actual = render(source, flat).first
        assertArrayEquals(original, actual, 0f)
    }

    @Test fun bellCutMatchesTheSameResponseDrawnByGraph() {
        val band = EQBand(frequency = 1000.0, gain = -9.0, q = 2.0)
        for (rate in listOf(32000, 44100, 48000, 96000)) {
            for (frequency in listOf(250.0, 1000.0, 5000.0)) {
                val input = tone(frequency, rate = rate)
                val before = rms(input)
                val (output) = render(input, listOf(band), rate)
                val measured = 20 * log10(rms(output) / before)
                assertEquals("$rate Hz / $frequency Hz", EQResponse.decibels(frequency, listOf(band), rate.toDouble()), measured, .15)
            }
        }
    }

    @Test fun highAndLowPassRemoveOppositeEndsOfSpectrum() {
        val low = EQBand(type = EQFilterType.LOW_PASS, frequency = 1000.0, q = .707)
        val high = low.copy(type = EQFilterType.HIGH_PASS)
        for ((band, pass, stop) in listOf(Triple(low, 100.0, 8000.0), Triple(high, 8000.0, 100.0))) {
            val passed = render(tone(pass), listOf(band)).first
            val stopped = render(tone(stop), listOf(band)).first
            assertTrue("$band pass / stop", rms(passed) > rms(stopped) * 30)
        }
    }

    @Test fun shelvingFiltersAndBoostHeadroomAreAudibleAndBounded() {
        for (type in listOf(EQFilterType.LOW_SHELF, EQFilterType.HIGH_SHELF)) {
            val band = EQBand(type = type, frequency = 1500.0, gain = 9.0, q = .707)
            val lower = render(tone(100.0), listOf(band)).first
            val upper = render(tone(10000.0), listOf(band)).first
            if (type == EQFilterType.LOW_SHELF) assertTrue(rms(lower) > rms(upper) * 2)
            else assertTrue(rms(upper) > rms(lower) * 2)
            val loud = render(tone(1000.0, .95), listOf(band)).first
            assertTrue(loud.all { it.isFinite() && abs(it) <= 1f })
        }
    }

    @Test fun dynamicBellCompressesLoudCentreButNotQuietCentreOrDistantTone() {
        val static = EQBand(frequency = 1000.0, gain = 0.0, q = 2.0)
        val dynamic = static.copy(dynamic = true, threshold = -25.0, ratio = 6.0, attack = 2.0, release = 80.0)
        val loud = tone(1000.0, .5)
        val plain = render(loud.copyOf(), listOf(static)).first
        val reduced = render(loud.copyOf(), listOf(dynamic)).first
        assertTrue(rms(reduced) < rms(plain) * .3)
        val quiet = tone(1000.0, .005)
        val quietPlain = render(quiet.copyOf(), listOf(static)).first
        val quietDynamic = render(quiet.copyOf(), listOf(dynamic)).first
        assertEquals(rms(quietPlain), rms(quietDynamic), .00005)
        val distant = tone(80.0, .3)
        val distantPlain = render(distant.copyOf(), listOf(static)).first
        val distantDynamic = render(distant.copyOf(), listOf(dynamic)).first
        assertTrue(rms(distantDynamic) > rms(distantPlain) * .95)
    }

    @Test fun dynamicDetectionIsLinkedAcrossStereoAndPreservesBalance() {
        val band = EQBand(frequency = 1000.0, dynamic = true, threshold = -30.0, ratio = 4.0, attack = 3.0)
        val input = tone(1000.0, .5, channels = 2)
        for (index in 1 until input.size step 2) input[index] *= .1f
        val output = render(input, listOf(band), channels = 2).first
        assertEquals(.1, rms(output, stride = 2, channel = 1) / rms(output, stride = 2), .0001)
    }

    @Test fun oppositeStereoPhaseDoesNotCancelMeterEnergyOrBass() {
        val normal = render(tone(90.0, .2, channels = 2), channels = 2, enabled = false).second.levels.read()
        val inverted = tone(90.0, .2, channels = 2)
        for (index in 1 until inverted.size step 2) inverted[index] *= -1f
        val actual = render(inverted, channels = 2, enabled = false).second.levels.read()
        assertEquals(normal.energy, actual.energy, .000001f)
        assertEquals(normal.bass, actual.bass, .000001f)
    }

    @Test fun analyserSeparatesBassFromHighToneAndDecaysToSilence() {
        val low = render(tone(80.0, .2), enabled = false).second.levels.read()
        val high = render(tone(8000.0, .2), enabled = false).second.levels.read()
        assertTrue(low.bass > high.bass * 20)
        assertTrue(abs(low.energy - high.energy) < .02f)
        val dsp = EqualizerDsp().apply { prepare(48000, 1) }
        val attack = tone(80.0, .5, seconds = .02)
        dsp.process(attack, attack.size, 1)
        assertTrue(dsp.levels.read().onset > .2f)
        val silence = FloatArray(48000 * 3)
        dsp.process(silence, silence.size, 1)
        val silent = dsp.levels.read()
        assertTrue(silent.energy < .00001f && silent.bass < .00001f && silent.onset < .00001f)
    }

    @Test fun nanInfinityExtremeSettingsAndEightChannelsRemainFinite() {
        val bands = List(8) { index -> EQBand(frequency = if (index % 2 == 0) Double.NaN else 20000.0,
            gain = Double.POSITIVE_INFINITY, q = .1, dynamic = true, threshold = -60.0, ratio = 12.0) }
        val samples = FloatArray(32000 * 8) { index -> when (index % 73) {
            0 -> Float.NaN; 1 -> Float.POSITIVE_INFINITY; else -> sin(index * .2).toFloat() } }
        val (output, dsp) = render(samples, bands, 32000, 8)
        assertTrue(output.all { it.isFinite() && abs(it) <= 1f })
        assertTrue(dsp.invalidSamples > 0)
    }

    @Test fun removingBandAndDisablingEqSettlesBackToUnmodifiedSound() {
        val dsp = EqualizerDsp().apply { prepare(48000, 1) }
        dsp.setConfiguration(EQProcessingConfiguration(listOf(EQBand(frequency = 1000.0, gain = -12.0)), enabled = true))
        val first = tone(1000.0); dsp.process(first, first.size, 1)
        dsp.setConfiguration(EQProcessingConfiguration())
        val next = tone(1000.0); val original = next.copyOf()
        dsp.process(next, next.size, 1)
        assertEquals(rms(original), rms(next), .000001)
        dsp.requestReset()
        val silence = FloatArray(100)
        dsp.process(silence, silence.size, 1)
        assertEquals(0f, dsp.levels.read().energy, .000001f)
    }

    @Test fun changingParametersUsesARampInsteadOfAnInstantJump() {
        val dsp = EqualizerDsp().apply { prepare(48000, 1) }
        val warm = FloatArray(48000) { .1f }; dsp.process(warm, warm.size, 1)
        dsp.setConfiguration(EQProcessingConfiguration(listOf(EQBand(type = EQFilterType.LOW_SHELF,
            frequency = 1000.0, gain = -12.0)), enabled = true))
        val changed = FloatArray(48000) { .1f }; dsp.process(changed, changed.size, 1)
        assertEquals(.1f, changed.first(), .0001f)
        assertTrue(changed.last() < .04f)
        for (index in 1 until changed.size) assertTrue(abs(changed[index] - changed[index - 1]) < .005f)
    }

    @Test fun dynamicAttackAndReleaseControlsChangeTheActualEnvelope() {
        val fast = EQBand(frequency = 1000.0, dynamic = true, threshold = -25.0, ratio = 6.0,
            attack = 1.0, release = 20.0)
        val loud = tone(1000.0, .5, seconds = .1)
        val quickAttack = render(loud.copyOf(), listOf(fast)).first
        val slowAttack = render(loud.copyOf(), listOf(fast.copy(attack = 200.0))).first
        fun windowRms(samples: FloatArray, start: Int, end: Int): Double =
            sqrt((start until end).sumOf { samples[it].toDouble().pow(2) } / (end - start))
        assertTrue(windowRms(quickAttack, 960, 2880) < windowRms(slowAttack, 960, 2880) * .8)

        val burst = tone(1000.0, .5)
        for (index in 14400 until burst.size) burst[index] *= .02f
        val quickRelease = render(burst.copyOf(), listOf(fast)).first
        val slowRelease = render(burst.copyOf(), listOf(fast.copy(release = 1500.0))).first
        assertTrue(windowRms(quickRelease, 33600, 43200) > windowRms(slowRelease, 33600, 43200) * 2)
    }

    @Test fun extremeSupportedSampleRatesKeepHighFrequencyFiltersFinite() {
        for (rate in listOf(8000, 192000, 384000)) {
            val settings = EQFilterType.entries.mapIndexed { index, type ->
                EQBand(id = "$index", type = type, frequency = 20000.0, q = 12.0, gain = 12.0)
            }
            val output = render(tone(1000.0, .2, rate, .1), settings, rate).first
            assertTrue("$rate Hz", output.all { it.isFinite() && abs(it) <= 1f })
        }
    }
}
