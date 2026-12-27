package ru.fcensor.android.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LibraryCacheWriterTest {
    @Test fun queuedWritesKeepImmutableAccountKeysAndJsonInSubmissionOrder() = runBlocking {
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val release = CompletableDeferred<Unit>()
            val finished = CompletableDeferred<Unit>()
            val writes = mutableListOf<CapturedLibraryCacheWrite>()
            val writer = SequentialLibraryCacheWriter(app) { write ->
                if (writes.isEmpty()) release.await()
                writes += write
                true
            }
            val input = mutableMapOf("liked_tracks" to "[\"A\"]")
            writer.enqueue("42", input) { assertTrue(it) }
            input["liked_tracks"] = "[\"changed after capture\"]"
            writer.enqueue("55", mapOf("liked_tracks" to "[\"B\"]")) { assertTrue(it); finished.complete(Unit) }
            release.complete(Unit)
            finished.await()
            assertEquals(listOf("42", "55"), writes.map(CapturedLibraryCacheWrite::uid))
            assertEquals(mapOf("liked_tracks_42" to "[\"A\"]"), writes[0].entries)
            assertEquals(mapOf("liked_tracks_55" to "[\"B\"]"), writes[1].entries)
            assertFalse(writes.any { "liked_tracks" in it.entries })
        } finally { app.cancel() }
    }

    @Test fun diskFailureIsReportedSeparatelyAndDoesNotStopFollowingWrites() = runBlocking {
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val finished = CompletableDeferred<Unit>()
            val outcomes = mutableListOf<Boolean>()
            var count = 0
            val writer = SequentialLibraryCacheWriter(app) {
                count++
                when (count) { 1 -> throw java.io.IOException("fixture disk error"); 2 -> false; else -> true }
            }
            repeat(3) { index ->
                writer.enqueue("42", mapOf("playlists_owned" to "[]")) {
                    outcomes += it
                    if (index == 2) finished.complete(Unit)
                }
            }
            finished.await()
            assertEquals(listOf(false, false, true), outcomes)
        } finally { app.cancel() }
    }
}
