package ru.fcensor.android.player.dsp

data class PlaybackAudioLevels(val energy: Float, val bass: Float, val onset: Float, val timestampMs: Long)

/** One audio-thread writer. Reading allocates only on the UI/control thread. */
class AudioLevelMeter {
    @Volatile private var sequence = 0L
    @Volatile private var energy = 0f
    @Volatile private var bass = 0f
    @Volatile private var onset = 0f
    @Volatile private var timestampMs = 0L

    internal fun publish(energy: Float, bass: Float, onset: Float, timestampMs: Long) {
        sequence++
        this.energy = energy; this.bass = bass; this.onset = onset; this.timestampMs = timestampMs
        sequence++
    }

    fun read(): PlaybackAudioLevels {
        // A bounded snapshot never spins on a preempted render thread.
        repeat(2) {
            val version = sequence
            if (version and 1L != 0L) return@repeat
            val e = energy; val b = bass; val o = onset; val t = timestampMs
            if (sequence == version) return PlaybackAudioLevels(e, b, o, t)
        }
        return PlaybackAudioLevels(0f, 0f, 0f, 0L)
    }
}
