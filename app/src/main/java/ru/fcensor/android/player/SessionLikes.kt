package ru.fcensor.android.player

import android.os.Bundle
import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.Player
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionError
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import ru.fcensor.android.data.AppState

/** SET/REMOVE commands are idempotent even when a system surface repeats an old command. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal class SessionLikes(private val state: AppState, private val scope: CoroutineScope) : MediaSession.Callback {
    private var session: MediaSession? = null
    private var observation: Job? = null
    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = update()
    }
    private fun accountEpoch(): Long = ru.fcensor.android.FckCensorApplication.instance
        .getSharedPreferences("library", android.content.Context.MODE_PRIVATE).getLong("account_epoch", 0L)
    fun bind(value: MediaSession) {
        session = value
        value.player.addListener(listener)
        observation = scope.launch {
            snapshotFlow { Triple(state.accountId, state.liked.map { it.id }, state.connected) }.collect { update() }
        }
        update()
    }
    fun release() { observation?.cancel(); session?.player?.removeListener(listener); session = null }
    private fun button(): CommandButton {
        val id = session?.player?.currentMediaItem?.mediaId
        val liked = state.liked.any { it.id == id }
        val extras = Bundle().apply { putString("track", id); putString("owner", state.accountId); putLong("epoch", accountEpoch()) }
        return CommandButton.Builder(if (liked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED)
            .setDisplayName(if (liked) "Убрать из любимого" else "Мне нравится")
            .setSessionCommand(SessionCommand(if (liked) REMOVE else ADD, extras))
            .setEnabled(state.connected && id != null).build()
    }
    private fun update() { session?.setMediaButtonPreferences(listOf(button())) }
    override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
        val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
            .add(SessionCommand(ADD, Bundle.EMPTY)).add(SessionCommand(REMOVE, Bundle.EMPTY)).build()
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
            .setAvailableSessionCommands(commands).setMediaButtonPreferences(listOf(button())).build()
    }
    override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
        if (customCommand.customAction !in setOf(ADD, REMOVE))
            return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
        val id = session.player.currentMediaItem?.mediaId
        val target = customCommand.customExtras.getString("track")
        val owner = customCommand.customExtras.getString("owner")
        if (id == null || (target != null && target != id) || (owner != null && owner != state.accountId) ||
            (customCommand.customExtras.containsKey("epoch") && customCommand.customExtras.getLong("epoch") != accountEpoch()))
            return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
        val track = state.queue.getOrNull(session.player.currentMediaItemIndex)?.track?.takeIf { it.id == id }
            ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
        val desired = customCommand.customAction == ADD
        val result = SettableFuture.create<SessionResult>()
        val job = scope.launch {
            try {
                val ok = state.setLiked(track, desired)
                result.set(SessionResult(if (ok) SessionResult.RESULT_SUCCESS else SessionError.ERROR_IO))
            } catch (_: Exception) { result.set(SessionResult(SessionError.ERROR_IO)) }
            update()
        }
        job.invokeOnCompletion { if (!result.isDone) result.set(SessionResult(SessionError.ERROR_INVALID_STATE)) }
        return result
    }
    companion object {
        const val ADD = "ru.fcensor.android.LIKE_SET"
        const val REMOVE = "ru.fcensor.android.LIKE_REMOVE"
    }
}
