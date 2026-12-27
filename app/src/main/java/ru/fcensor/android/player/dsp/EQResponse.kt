package ru.fcensor.android.player.dsp

import ru.fcensor.android.data.EQBand
import ru.fcensor.android.data.EQFilterType
import ru.fcensor.android.data.eqClamp
import kotlin.math.*

/** RBJ coefficients used by both the audible filters and the response graph. */
internal class BiquadCoefficients {
    var b0 = 1.0; var b1 = 0.0; var b2 = 0.0; var a1 = 0.0; var a2 = 0.0
    fun identity() { b0 = 1.0; b1 = 0.0; b2 = 0.0; a1 = 0.0; a2 = 0.0 }
    fun neutralFor(other: BiquadCoefficients) {
        // Unity transfer with the target poles. Starting a new stage at a0=1,
        // a1=a2=0 makes coefficient interpolation spend most of its ramp merely
        // approaching a resonant topology, delaying the audible gain change.
        b0 = 1.0; b1 = other.a1; b2 = other.a2; a1 = other.a1; a2 = other.a2
    }
    fun copyFrom(other: BiquadCoefficients) { b0 = other.b0; b1 = other.b1; b2 = other.b2; a1 = other.a1; a2 = other.a2 }
    fun set(type: EQFilterType, frequency: Double, db: Double, q: Double, rate: Double) {
        val w = 2 * PI * frequency.coerceIn(20.0, rate * .45) / rate
        val c = cos(w); val alpha = sin(w) / (2 * q.coerceIn(.1, 12.0)); val a = 10.0.pow(db.coerceIn(-36.0, 12.0) / 40)
        val root = 2 * sqrt(a) * alpha
        val n0: Double; val n1: Double; val n2: Double; val d0: Double; val d1: Double; val d2: Double
        when (type) {
            EQFilterType.BELL -> { n0 = 1 + alpha * a; n1 = -2 * c; n2 = 1 - alpha * a
                d0 = 1 + alpha / a; d1 = -2 * c; d2 = 1 - alpha / a }
            EQFilterType.LOW_PASS -> { n0 = (1 - c) / 2; n1 = 1 - c; n2 = n0
                d0 = 1 + alpha; d1 = -2 * c; d2 = 1 - alpha }
            EQFilterType.HIGH_PASS -> { n0 = (1 + c) / 2; n1 = -(1 + c); n2 = n0
                d0 = 1 + alpha; d1 = -2 * c; d2 = 1 - alpha }
            EQFilterType.LOW_SHELF -> {
                n0 = a * ((a + 1) - (a - 1) * c + root); n1 = 2 * a * ((a - 1) - (a + 1) * c)
                n2 = a * ((a + 1) - (a - 1) * c - root); d0 = (a + 1) + (a - 1) * c + root
                d1 = -2 * ((a - 1) + (a + 1) * c); d2 = (a + 1) + (a - 1) * c - root
            }
            EQFilterType.HIGH_SHELF -> {
                n0 = a * ((a + 1) + (a - 1) * c + root); n1 = -2 * a * ((a - 1) + (a + 1) * c)
                n2 = a * ((a + 1) + (a - 1) * c - root); d0 = (a + 1) - (a - 1) * c + root
                d1 = 2 * ((a - 1) - (a + 1) * c); d2 = (a + 1) - (a - 1) * c - root
            }
        }
        b0 = n0 / d0; b1 = n1 / d0; b2 = n2 / d0; a1 = d1 / d0; a2 = d2 / d0
    }
    fun setDetector(frequency: Double, q: Double, rate: Double) {
        val w = 2 * PI * frequency.coerceIn(20.0, rate * .45) / rate
        val a = sin(w) / (2 * q.coerceIn(.1, 12.0)); val denominator = 1 + a
        b0 = a / denominator; b1 = 0.0; b2 = -b0
        a1 = -2 * cos(w) / denominator; a2 = (1 - a) / denominator
    }
    fun decibels(frequency: Double, rate: Double): Double {
        val t = 2 * PI * eqClamp(frequency, 1.0, rate * .499, 1000.0) / rate
        val nr = b0 + b1 * cos(t) + b2 * cos(2 * t); val ni = -b1 * sin(t) - b2 * sin(2 * t)
        val dr = 1 + a1 * cos(t) + a2 * cos(2 * t); val di = -a1 * sin(t) - a2 * sin(2 * t)
        val db = 10 * log10(max(1e-24, (nr * nr + ni * ni) / max(1e-24, dr * dr + di * di)))
        return if (db.isFinite()) db else 0.0
    }
}

object EQResponse {
    fun decibels(frequency: Double, bands: List<EQBand>, sampleRate: Double = 48000.0): Double {
        val rate = eqClamp(sampleRate, 8000.0, 384000.0, 48000.0)
        val coefficient = BiquadCoefficients()
        return bands.sumOf { band ->
            val b = band.normalized(); coefficient.set(b.type, b.frequency, b.gain, b.q, rate)
            coefficient.decibels(frequency, rate)
        }
    }
    fun headroomDB(bands: List<EQBand>, sampleRate: Double = 48000.0): Double {
        if (bands.isEmpty()) return 0.0
        var peak = 0.0
        for (index in 0..256) peak = max(peak, decibels(20 * 1000.0.pow(index / 256.0), bands, sampleRate))
        for (band in bands) peak = max(peak, decibels(band.frequency, bands, sampleRate))
        return if (peak > .01) -min(120.0, peak + .35) else 0.0
    }
}
