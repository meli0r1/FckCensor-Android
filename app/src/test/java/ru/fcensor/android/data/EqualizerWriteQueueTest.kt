package ru.fcensor.android.data

import org.junit.Assert.*
import org.junit.Test

class EqualizerWriteQueueTest {
    @Test fun repeatedFlushDoesNotDuplicatePendingOrActiveWrite() {
        val queue = EqualizerWriteQueue<String, String>()
        queue.offer("A", "settings-1")
        val first = queue.next()!!
        queue.offer("A", "settings-1"); queue.retryFailed()
        assertNull(queue.next())
        queue.complete(first, true)
        assertNull(queue.next())
    }

    @Test fun returningFromAccountAToBBeforeWriteCompletesPreservesNewestA() {
        val queue = EqualizerWriteQueue<String, List<Int>>()
        queue.offer("A", listOf(1))
        val firstA = queue.next()!!
        queue.offer("B", listOf(2))
        queue.offer("A", listOf(3))
        assertEquals(listOf(3), queue.latest("A"))
        queue.complete(firstA, true)
        val latestA = queue.next()!!
        assertEquals("A", latestA.key); assertEquals(listOf(3), latestA.value)
        queue.complete(latestA, true)
        val b = queue.next()!!
        assertEquals("B", b.key); assertEquals(listOf(2), b.value)
        queue.complete(b, true)
        assertNull(queue.next())
    }

    @Test fun changingAtoBtoAWhileFirstAIsWritingCannotLoseFinalRevert() {
        val queue = EqualizerWriteQueue<String, String>()
        queue.offer("account", "A")
        val original = queue.next()!!
        queue.offer("account", "B"); queue.offer("account", "A")
        queue.complete(original, true)
        val reverted = queue.next()!!
        assertEquals("A", reverted.value)
        assertTrue(reverted.revision > original.revision)
        queue.complete(reverted, true)
        assertNull(queue.next())
    }

    @Test fun failureWaitsForExplicitRetryAndDoesNotBlockAnotherAccount() {
        val queue = EqualizerWriteQueue<String, String>()
        queue.offer("A", "a")
        val failed = queue.next()!!; queue.complete(failed, false)
        assertNull(queue.next())
        queue.offer("B", "b")
        val b = queue.next()!!; assertEquals("B", b.key); queue.complete(b, true)
        queue.retryFailed()
        val retry = queue.next()!!; assertEquals(failed, retry)
        queue.complete(retry, true)
        assertNull(queue.next())
    }

    @Test fun staleFailedCompletionCannotMarkNewerSnapshotFailed() {
        val queue = EqualizerWriteQueue<String, String>()
        queue.offer("A", "old")
        val old = queue.next()!!
        queue.offer("A", "new")
        queue.complete(old, false)
        assertEquals("new", queue.next()!!.value)
    }
}
