package ru.fcensor.android.player

import android.content.Context
import android.content.SharedPreferences
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ru.fcensor.android.FckCensorApplication
import ru.fcensor.android.data.EQProcessingConfiguration
import ru.fcensor.android.player.dsp.EqualizerAudioProcessor
import ru.fcensor.android.player.dsp.PlaybackAudioLevels
import kotlin.math.sqrt

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal class PlayerDspBinding(private val app: FckCensorApplication, private val players: List<ExoPlayer>,
    private val processors: List<EqualizerAudioProcessor>, private val scope: CoroutineScope,
    private val audibleGains: List<AudibleGain>) {
    @Volatile private var configurations: Map<String, EQProcessingConfiguration> = emptyMap()
    private val preferences = app.getSharedPreferences("library", Context.MODE_PRIVATE)
    private var settingsJob: Job? = null
    private var meterJob: Job? = null
    private val accountListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "account_id" || key == "account_epoch") {
            players.forEach { it.pause() } // Cancels the old account's native resume intent.
            app.equalizer.setAccount(preferences.getString("account_id", null))
            update()
        }
    }
    private val listener = object : Player.Listener {
        override fun onTimelineChanged(timeline: Timeline, reason: Int) = update()
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = update()
    }
    fun bind() {
        app.equalizer.setAccount(preferences.getString("account_id", null))
        preferences.registerOnSharedPreferenceChangeListener(accountListener)
        players.forEach { it.addListener(listener) }
        processors.forEach { processor -> processor.setStreamConfigurationResolver { id -> configurations[id] } }
        settingsJob = scope.launch { app.equalizer.state.collect { update() } }
        meterJob = scope.launch {
            while (true) {
                if (!AudioLevelBus.observed) { delay(250); continue }
                var energySquared = 0f; var bassSquared = 0f; var onset = 0f
                val now = System.nanoTime() / 1_000_000
                players.forEachIndexed { index, player ->
                    if (player.isPlaying && audibleGains[index].value > 0f) {
                        val value = processors[index].levels.read()
                        if (now - value.timestampMs in 0..250) {
                            val gain = audibleGains[index].value
                            energySquared += value.energy * value.energy * gain * gain
                            bassSquared += value.bass * value.bass * gain * gain
                            onset = maxOf(onset, value.onset * gain)
                        }
                    }
                }
                AudioLevelBus.publish(PlaybackAudioLevels(sqrt(energySquared).coerceIn(0f, 1f),
                    sqrt(bassSquared).coerceIn(0f, 1f), onset.coerceIn(0f, 1f), now))
                delay(50)
            }
        }
        PlaybackDiagnostics.counters = {
            processors.mapIndexed { i, p -> "pcm[$i] blocks=${p.processedBlocks} frames=${p.processedFrames}" +
                " prepare=${p.prepareCount} reset=${p.resetCount} sourceErrors=${p.sourceErrors} invalid=${p.invalidSamples}" }.joinToString("\n")
        }
        update()
    }
    private fun update() {
        val ids = players.flatMap { p -> (0 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaId } }.distinct()
        configurations = ids.associateWith(app.equalizer::configurationFor)
        players.forEachIndexed { i, player ->
            processors[i].setConfiguration(app.equalizer.configurationFor(player.currentMediaItem?.mediaId.orEmpty()))
        }
    }
    fun release() {
        preferences.unregisterOnSharedPreferenceChangeListener(accountListener)
        players.forEach { it.removeListener(listener) }
        settingsJob?.cancel(); meterJob?.cancel()
        app.equalizer.flush()
        PlaybackDiagnostics.counters = null
        AudioLevelBus.publish(PlaybackAudioLevels(0f, 0f, 0f, System.nanoTime() / 1_000_000))
    }
}
