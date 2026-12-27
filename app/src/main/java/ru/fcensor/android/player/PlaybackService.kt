package ru.fcensor.android.player

import androidx.media3.common.C
import androidx.media3.common.AudioAttributes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.common.TrackSelectionParameters
import ru.fcensor.android.player.dsp.EqualizerAudioProcessor
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

internal class AudibleGain { @Volatile var value = 0f }

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class PlaybackService : MediaSessionService() {
    private var mediaSession: MediaSession? = null
    private var player: CrossfadePlayer? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var recovery: PlaybackRecovery? = null
    private var dsp: PlayerDspBinding? = null
    private var likes: SessionLikes? = null
    private var routes: android.media.AudioDeviceCallback? = null

    override fun onCreate() {
        super.onCreate()
        PlaybackDiagnostics.record("service_create")
        val app = ru.fcensor.android.FckCensorApplication.instance
        val upstream = YandexDataSource.Factory(this)
        val warmedUpstream = CacheDataSource.Factory()
            .setCache(app.playbackCache)
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val cached = CacheDataSource.Factory()
            .setCache(app.offlineCache)
            .setUpstreamDataSourceFactory(warmedUpstream)
            .setCacheWriteDataSinkFactory(null)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val sourceFactory = DefaultMediaSourceFactory(this).setDataSourceFactory(cached)
        val processors = listOf(EqualizerAudioProcessor(), EqualizerAudioProcessor())
        val gains = listOf(AudibleGain(), AudibleGain())
        fun renderers(processor: EqualizerAudioProcessor) = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(context: android.content.Context, enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean): AudioSink = object : ForwardingAudioSink(DefaultAudioSink.Builder(context)
                .setAudioProcessors(arrayOf(processor)).setEnableFloatOutput(false).build()) {
                    override fun setVolume(volume: Float) {
                        gains[processors.indexOf(processor)].value = volume
                        super.setVolume(volume)
                    }
                }
        }
        val newPlayer = ExoPlayer.Builder(this, renderers(processors[0])).setMediaSourceFactory(sourceFactory)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(5_000, 10_000, 1_000, 2_000).build()).build()
        newPlayer.setAudioAttributes(AudioAttributes.DEFAULT, true)
        newPlayer.setHandleAudioBecomingNoisy(true)
        newPlayer.repeatMode = Player.REPEAT_MODE_OFF
        val warmPlayer = ExoPlayer.Builder(this, renderers(processors[1])).setMediaSourceFactory(sourceFactory)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(5_000, 10_000, 1_000, 2_000).build())
            .build().apply {
            setAudioAttributes(AudioAttributes.DEFAULT, false)
            setHandleAudioBecomingNoisy(true)
            repeatMode = Player.REPEAT_MODE_OFF
        }
        val noOffload = TrackSelectionParameters.AudioOffloadPreferences.Builder()
            .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED).build()
        listOf(newPlayer, warmPlayer).forEach { engine ->
            engine.trackSelectionParameters = engine.trackSelectionParameters.buildUpon().setAudioOffloadPreferences(noOffload).build()
        }
        QueueStore.restore(this)?.let { saved ->
            newPlayer.setMediaItems(saved.tracks.map(TrackMediaItem::create), saved.index, saved.positionMs)
            newPlayer.playWhenReady = false
        }
        val sessionPlayer = CrossfadePlayer(newPlayer, warmPlayer, serviceScope) {
            CrossfadeSettings(app.appState.crossfadeSeconds, app.appState.sleepAtEnd, app.appState.sleepDeadline)
        }
        player = sessionPlayer
        likes = SessionLikes(app.appState, serviceScope)
        mediaSession = MediaSession.Builder(this, sessionPlayer).setCallback(likes!!).build().also { likes!!.bind(it) }
        dsp = PlayerDspBinding(app, listOf(newPlayer, warmPlayer), processors, serviceScope, gains).also { it.bind() }
        app.appState.attachPlaybackPlayer(sessionPlayer)
        recovery = PlaybackRecovery(this, sessionPlayer, serviceScope).also { it.bind() }
        val audioManager = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
        routes = object : android.media.AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<android.media.AudioDeviceInfo>) {
                PlaybackDiagnostics.record("output_added_types_${addedDevices.joinToString("_") { it.type.toString() }}", sessionPlayer)
            }
            override fun onAudioDevicesRemoved(removedDevices: Array<android.media.AudioDeviceInfo>) {
                PlaybackDiagnostics.record("output_removed_types_${removedDevices.joinToString("_") { it.type.toString() }}", sessionPlayer)
            }
        }.also { audioManager.registerAudioDeviceCallback(it, android.os.Handler(mainLooper)) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onDestroy() {
        PlaybackDiagnostics.record("service_destroy", player)
        routes?.let { (getSystemService(AUDIO_SERVICE) as android.media.AudioManager).unregisterAudioDeviceCallback(it) }
        routes = null
        likes?.release(); likes = null
        dsp?.release(); dsp = null
        player?.let { ru.fcensor.android.FckCensorApplication.instance.appState.detachPlaybackPlayer(it) }
        recovery?.release()
        recovery = null
        mediaSession?.release()
        player?.release()
        serviceScope.cancel()
        mediaSession = null
        player = null
        super.onDestroy()
    }
}
