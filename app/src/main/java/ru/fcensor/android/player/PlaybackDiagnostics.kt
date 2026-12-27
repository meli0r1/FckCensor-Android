package ru.fcensor.android.player

import android.os.SystemClock
import androidx.media3.common.Player

/** Control-thread journal only. PCM code exposes numeric counters instead of logging here. */
object PlaybackDiagnostics {
    private const val LIMIT = 240
    private val lines = ArrayDeque<String>()
    var counters: (() -> String)? = null
    @Synchronized fun record(event: String, player: Player? = null) {
        // Call sites pass fixed event codes, never a URL, exception text or media metadata.
        val state = if (player == null) "" else " state=${player.playbackState} ready=${player.playWhenReady}" +
            " suppression=${player.playbackSuppressionReason} playing=${player.isPlaying}" +
            " index=${player.currentMediaItemIndex} position=${player.currentPosition}"
        if (lines.size == LIMIT) lines.removeFirst()
        lines.addLast("${SystemClock.elapsedRealtime()} $event$state")
    }
    @Synchronized fun snapshotText(): String = buildString {
        appendLine("F_ckCensor Android · audio diagnostics · monotonic milliseconds")
        lines.forEach { appendLine(it) }
        counters?.let { appendLine(it()) }
    }
}
