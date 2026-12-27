package ru.fcensor.android.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import ru.fcensor.android.player.dsp.PlaybackAudioLevels

object AudioLevelBus {
    private val observers = java.util.concurrent.atomic.AtomicInteger(0)
    val observed: Boolean get() = observers.get() > 0
    fun acquire() { observers.incrementAndGet() }
    fun release() { observers.updateAndGet { (it - 1).coerceAtLeast(0) } }
    private val mutable = MutableStateFlow(PlaybackAudioLevels(0f, 0f, 0f, 0L))
    val frame: StateFlow<PlaybackAudioLevels> = mutable
    internal fun publish(value: PlaybackAudioLevels) { mutable.value = value }
}
