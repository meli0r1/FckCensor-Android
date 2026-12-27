package ru.fcensor.android.ui

import org.junit.Assert.*
import org.junit.Test

class EqualizerCoordinatesTest {
    @Test fun frequencyDragUsesLogarithmicPitchSpaceAndRoundTrips() {
        listOf(20.0, 60.0, 250.0, 1000.0, 5000.0, 10000.0, 12000.0, 20000.0).forEach { hz ->
            assertEquals(hz, eqFrequencyAt(eqFrequencyFraction(hz)), .01)
        }
        assertEquals(632.4555, eqFrequencyAt(.5f), .001)
        assertTrue(eqFrequencyFraction(5000.0) > eqFrequencyFraction(1000.0))
    }
    @Test fun draggingBeyondGraphEdgesKeepsFrequencyAndGainInSafeRanges() {
        assertEquals(20.0, eqFrequencyAt(-1f), 0.0)
        assertEquals(20000.0, eqFrequencyAt(2f), .001)
        assertEquals(12.0, eqGainAt(-1f), 0.0)
        assertEquals(-12.0, eqGainAt(2f), 0.0)
        assertEquals(0.0, eqGainAt(eqGainFraction(0.0)), 0.0)
    }
}
