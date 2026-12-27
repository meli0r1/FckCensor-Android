package ru.fcensor.android.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LibraryRefreshTest {
    @Test fun cancellingOneScreenDoesNotCancelSharedApplicationRefresh() = runBlocking {
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val operation = RefreshOperation(app)
            val release = CompletableDeferred<Unit>()
            var requests = 0
            var published = false
            val first = launch(start = CoroutineStart.UNDISPATCHED) {
                operation.run("account:1") { requests++; release.await(); published = true }
            }
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                operation.run("account:1") { error("Duplicate request") }
            }
            first.cancelAndJoin()
            assertTrue(operation.isRunning)
            release.complete(Unit)
            second.await()
            assertEquals(1, requests)
            assertTrue(published)
            assertFalse(operation.isRunning)
        } finally { app.cancel() }
    }

    @Test fun accountEpochInvalidatesEarlierConnectionOfTheSameAccount() = runBlocking {
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val operation = RefreshOperation(app)
            val oldGate = CompletableDeferred<Unit>()
            val newGate = CompletableDeferred<Unit>()
            val published = mutableListOf<String>()
            val old = launch(start = CoroutineStart.UNDISPATCHED) {
                operation.run("0:42") { oldGate.await(); published += "old A" }
            }
            operation.run("1:55") { published += "B" }
            val latest = launch(start = CoroutineStart.UNDISPATCHED) {
                operation.run("2:42") { newGate.await(); published += "new A" }
            }
            oldGate.complete(Unit)
            old.join()
            assertTrue(operation.isRunning)
            newGate.complete(Unit)
            latest.join()
            assertEquals(listOf("B", "new A"), published)
        } finally { app.cancel() }
    }

    @Test fun aSlowLikesRequestDoesNotPreventPlaylistRefresh() = runBlocking {
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val likes = RefreshOperation(app)
            val playlists = RefreshOperation(app)
            val gate = CompletableDeferred<Unit>()
            var playlistPublished = false
            val slow = launch(start = CoroutineStart.UNDISPATCHED) { likes.run { gate.await() } }
            playlists.run { playlistPublished = true }
            assertTrue(playlistPublished)
            assertTrue(likes.isRunning)
            gate.complete(Unit)
            slow.join()
        } finally { app.cancel() }
    }

    @Test fun catalogRequestRevalidatesWithoutApiCredentials() {
        val first = catalogRefreshRequest("https://fixture.invalid/list.json", "first")
        val second = catalogRefreshRequest("https://fixture.invalid/list.json", "second")
        assertNotEquals(first.url, second.url)
        assertTrue(first.url.endsWith("?t=first"))
        assertEquals("no-cache", first.headers["Cache-Control"])
        assertFalse(first.headers.keys.any { it.equals("Authorization", true) })
        assertEquals("https://fixture.invalid/list.json?version=2&t=next",
            catalogRefreshRequest("https://fixture.invalid/list.json?version=2", "next").url)
    }
}
