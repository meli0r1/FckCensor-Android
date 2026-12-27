package ru.fcensor.android.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ExplicitReactionTest {
    @Test fun repeatedPositiveEventsJoinAndNeverToggleSuccessfulLikeOff() = runBlocking {
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = ExplicitReactionCoordinator<Boolean>(app)
            val gate = CompletableDeferred<Unit>()
            var liked = false
            var requests = 0
            suspend fun set() = coordinator.set("0:42:99", true, { liked }) { requests++; gate.await(); liked = true; true }
            val first = async(start = CoroutineStart.UNDISPATCHED) { set() }
            val duplicate = async(start = CoroutineStart.UNDISPATCHED) { set() }
            first.cancelAndJoin()
            gate.complete(Unit)
            assertTrue(duplicate.await())
            assertTrue(set())
            assertEquals(1, requests)
            assertTrue(liked)
        } finally { app.cancel() }
    }

    @Test fun oppositeExplicitIntentsAreSerializedInTheirRequestedOrder() = runBlocking {
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = ExplicitReactionCoordinator<Boolean>(app)
            val firstGate = CompletableDeferred<Unit>()
            val sent = mutableListOf<Boolean>()
            var liked = false
            suspend fun set(desired: Boolean) = coordinator.set("0:42:99", desired, { liked == desired }) {
                sent += desired
                if (sent.size == 1) firstGate.await()
                liked = desired
                true
            }
            val positive = async(start = CoroutineStart.UNDISPATCHED) { set(true) }
            val negative = async(start = CoroutineStart.UNDISPATCHED) { set(false) }
            val positiveAgain = async(start = CoroutineStart.UNDISPATCHED) { set(true) }
            firstGate.complete(Unit)
            assertTrue(positive.await()); assertTrue(negative.await()); assertTrue(positiveAgain.await())
            assertEquals(listOf(true, false, true), sent)
            assertTrue(liked)
        } finally { app.cancel() }
    }

    @Test fun changingAccountCancelsAllQueuedIntentsIncludingTheirPredecessors() = runBlocking {
        val app = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = ExplicitReactionCoordinator<Boolean>(app)
            val gate = CompletableDeferred<Unit>()
            var oldWrites = 0
            val old = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.set("0:42:99", true, { false }) { gate.await(); oldWrites++; true }
            }
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.set("0:42:99", false, { false }) { oldWrites++; true }
            }
            coordinator.cancel()
            gate.complete(Unit)
            // The application jobs are cancelled immediately; their UI awaiters resume on their own dispatcher.
            old.join()
            queued.join()
            assertTrue(old.isCancelled)
            assertTrue(queued.isCancelled)
            assertEquals(0, oldWrites)
            assertTrue(coordinator.set("2:42:99", true, { false }) { true })
        } finally { app.cancel() }
    }
}
