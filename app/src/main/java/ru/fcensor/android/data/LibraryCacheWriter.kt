package ru.fcensor.android.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** Keys and JSON are captured before dispatch; an old account can only write its own cache. */
internal class CapturedLibraryCacheWrite(uid: String, values: Map<String, String>) {
    val uid: String = uid
    val entries: Map<String, String>
    init {
        require(uid.isNotEmpty() && uid.all { it in '0'..'9' })
        require(values.keys.all { it in setOf("liked_tracks", "disliked_tracks", "playlists_owned", "playlists_liked") })
        entries = values.mapKeys { (category, _) -> "${category}_$uid" }.toMap()
    }
}

/** Disk writes are ordered independently of the view or refresh caller awaiting network data. */
internal class SequentialLibraryCacheWriter(scope: CoroutineScope, private val persist: suspend (CapturedLibraryCacheWrite) -> Boolean) {
    private class Pending(val write: CapturedLibraryCacheWrite, val completed: (Boolean) -> Unit)
    private val pending = Channel<Pending>(Channel.UNLIMITED)
    init {
        scope.launch {
            for (item in pending) {
                val saved = try { persist(item.write) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { false }
                item.completed(saved)
            }
        }
    }
    fun enqueue(uid: String, values: Map<String, String>, completed: (Boolean) -> Unit) {
        if (!pending.trySend(Pending(CapturedLibraryCacheWrite(uid, values), completed)).isSuccess) completed(false)
    }
}
