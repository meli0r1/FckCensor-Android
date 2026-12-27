package ru.fcensor.android.ui

import org.junit.Assert.*
import org.junit.Test

class WavePcmVisualTest {
    @Test fun silenceDoesNotInventAnimationOrBeats() {
        var frame = PcmVisualFrame(phase = .75f)
        repeat(120) { frame = nextPcmVisual(frame, 0f, 0f, 0f, 0, .033f) }
        assertEquals(PcmVisualFrame(phase = .75f), frame)
    }
    @Test fun actualPcmMovesTheWaveButAStalledSampleDecaysToRest() {
        var frame = nextPcmVisual(PcmVisualFrame(), .8f, .9f, .6f, 0, .033f)
        assertTrue(frame.energy > 0f && frame.phase > 0f)
        repeat(8) { frame = nextPcmVisual(frame, 1f, 1f, 1f, 251, .033f) }
        assertEquals(0f, frame.energy, 0f)
        assertEquals(0f, frame.bass, 0f)
        val phaseAtRest = frame.phase
        repeat(10) { frame = nextPcmVisual(frame, 1f, 1f, 1f, 900, .033f) }
        assertEquals(phaseAtRest, frame.phase, 0f)
    }
    @Test fun invalidLevelsAndFutureTimestampsCannotAnimateTheCard() {
        assertEquals(PcmVisualFrame(), nextPcmVisual(PcmVisualFrame(), Float.NaN, Float.POSITIVE_INFINITY, -2f, 0, .033f))
        assertEquals(PcmVisualFrame(), nextPcmVisual(PcmVisualFrame(), 1f, 1f, 1f, -1, .033f))
    }
}
