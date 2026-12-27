package ru.fcensor.android.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Work belongs to the application; cancelling a screen only cancels its await. */
internal class RefreshOperation(private val scope: CoroutineScope) {
    private data class Active(val key: String, val task: Deferred<Unit>)
    private val lock = Any()
    private var active: Active? = null
    val isRunning: Boolean get() = synchronized(lock) { active?.task?.isCompleted == false }

    suspend fun run(key: String = "default", operation: suspend () -> Unit) {
        currentCoroutineContext().ensureActive()
        val task = synchronized(lock) {
            active?.takeIf { it.key == key && !it.task.isCompleted }?.task ?: kotlin.run {
                active?.task?.cancel()
                val created = scope.async(start = CoroutineStart.LAZY) { operation() }
                active = Active(key, created)
                created.invokeOnCompletion { synchronized(lock) { if (active?.task === created) active = null } }
                created
            }
        }
        task.start()
        task.await()
    }

    fun cancel() = synchronized(lock) { active?.task?.cancel(); active = null }
}

/** Equal explicit intents join; opposite intents run in order, never as toggles. */
internal class ExplicitReactionCoordinator<Intent>(private val scope: CoroutineScope) {
    private data class Active<Intent>(val intent: Intent, val task: Deferred<Boolean>)
    private val lock = Any()
    private val active = mutableMapOf<String, Active<Intent>>()
    private val pending = mutableSetOf<Deferred<Boolean>>()

    suspend fun set(key: String, intent: Intent, alreadySet: () -> Boolean, request: suspend () -> Boolean): Boolean {
        currentCoroutineContext().ensureActive()
        val task = synchronized(lock) {
            val previous = active[key]
            if (previous != null && previous.intent == intent && !previous.task.isCompleted) previous.task
            else {
                val created = scope.async(start = CoroutineStart.LAZY) {
                    previous?.task?.await()
                    currentCoroutineContext().ensureActive()
                    if (alreadySet()) true else request()
                }
                active[key] = Active(intent, created)
                pending += created
                created.invokeOnCompletion { synchronized(lock) {
                    pending.remove(created)
                    if (active[key]?.task === created) active.remove(key)
                } }
                created
            }
        }
        task.start()
        return task.await()
    }

    fun cancel() = synchronized(lock) { val tasks = pending.toList(); active.clear(); pending.clear(); tasks.forEach { it.cancel() } }
}

/** A force refresh cannot reuse a CDN's cached response; credentials never belong here. */
internal data class CatalogRefreshRequest(val url: String, val headers: Map<String, String>)
internal fun catalogRefreshRequest(source: String, nonce: String): CatalogRefreshRequest = CatalogRefreshRequest(
    source + if ('?' in source) "&t=$nonce" else "?t=$nonce",
    mapOf("User-Agent" to "F_ckCensor-Android", "Cache-Control" to "no-cache", "Pragma" to "no-cache")
)

internal fun refreshCancellation(error: Throwable): CancellationException? {
    var current: Throwable? = error
    repeat(8) {
        val cause = current ?: return null
        if (cause is CancellationException) return cause
        current = cause.cause.takeUnless { it === cause }
    }
    return null
}
