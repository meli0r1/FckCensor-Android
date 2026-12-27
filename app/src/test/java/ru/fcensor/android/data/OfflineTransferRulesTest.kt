package ru.fcensor.android.data

import org.junit.Assert.*
import org.junit.Test
import ru.fcensor.android.model.TrackVersionChoice

class OfflineTransferRulesTest {
    @Test fun queuedReservationsCountBeforeDownloadIndexAndStopDoubleCountingAfterwards() {
        val pending = listOf(PendingDownloadReservation("one", 30, 1_000), PendingDownloadReservation("two", 40, 1_000))
        assertEquals(70L, pendingOfflineReservationBytes(pending, emptySet(), 1_500))
        assertEquals(40L, pendingOfflineReservationBytes(pending, setOf("one"), 1_500))
        assertEquals(0L, pendingOfflineReservationBytes(pending, setOf("one", "two"), 1_500))
        // A 50-byte base plus both queued transfers exceeds a 100-byte limit.
        assertTrue(50 + pendingOfflineReservationBytes(pending, emptySet(), 1_500) > 100)
    }

    @Test fun failedTimedOutAndDuplicatePendingRowsDoNotReserveSpaceForever() {
        val pending = listOf(PendingDownloadReservation("one", 30, 1_000), PendingDownloadReservation("one", 30, 1_000),
            PendingDownloadReservation("failed", 40, 1_000, failed = true))
        assertEquals(30L, pendingOfflineReservationBytes(pending, emptySet(), 20_999))
        assertEquals(0L, pendingOfflineReservationBytes(pending, emptySet(), 21_000))
        assertFalse(pendingDownloadExpired(1_000, 20_999))
        assertTrue(pendingDownloadExpired(1_000, 21_000))
    }

    @Test fun completeStateDoesNotAcceptMissingFilesOrPartialRanges() {
        assertFalse(validCompletedOfflineCache(1_000, 0, completeRange = true))
        assertFalse(validCompletedOfflineCache(1_000, 590, completeRange = false))
        assertTrue(validCompletedOfflineCache(1_000, 1_000, completeRange = true))
        assertFalse(validCompletedOfflineCache(null, 0, completeRange = false))
        assertTrue(validCompletedOfflineCache(null, 590, completeRange = false))
    }

    @Test fun expectedLengthUsesIndexThenCacheMetadataThenMeasuredBytesAfterEof() {
        assertEquals(1_000L, expectedOfflineCacheLength(1_000, 900, 590))
        assertEquals(900L, expectedOfflineCacheLength(-1, 900, 590))
        assertEquals(590L, expectedOfflineCacheLength(null, -1, 590))
        assertNull(expectedOfflineCacheLength(-1, 0, 0))
    }

    @Test fun activeQualityRemainsVisibleAfterNetworkOrExplicitQualityChanges() {
        val target = OfflineIdentity("99", TrackVersionChoice.ORIGINAL, "nq", "42")
        val running = target.copy(quality = "hq")
        assertTrue(matchesFrozenOfflineTarget(target, TrackVersionChoice.AUTOMATIC, running, TrackVersionChoice.AUTOMATIC, true, "automatic"))
        assertTrue(matchesFrozenOfflineTarget(target, TrackVersionChoice.ORIGINAL, running, TrackVersionChoice.ORIGINAL, true, "economy"))
        assertFalse(matchesFrozenOfflineTarget(target, TrackVersionChoice.ORIGINAL, running.copy(account = "55"), TrackVersionChoice.ORIGINAL, true, "economy"))
    }

    @Test fun readyOtherQualityIsOnlyAValidFallbackForAutomaticQuality() {
        val target = OfflineIdentity("99", TrackVersionChoice.ORIGINAL, "nq", "42")
        assertTrue(matchesFrozenOfflineTarget(target, TrackVersionChoice.ORIGINAL, target.copy(quality = "hq"), TrackVersionChoice.ORIGINAL, false, "automatic"))
        assertFalse(matchesFrozenOfflineTarget(target, TrackVersionChoice.ORIGINAL, target.copy(quality = "hq"), TrackVersionChoice.ORIGINAL, false, "economy"))
        assertTrue(matchesFrozenOfflineTarget(target, TrackVersionChoice.ORIGINAL, target, TrackVersionChoice.ORIGINAL, false, "economy"))
    }

    @Test fun automaticVersionSnapshotIsOnlyFollowedWhileTransferIsActive() {
        val replacement = OfflineIdentity("99", TrackVersionChoice.REPLACEMENT, "source", "42")
        val oldOriginal = replacement.copy(version = TrackVersionChoice.ORIGINAL, quality = "hq")
        assertTrue(matchesFrozenOfflineTarget(replacement, TrackVersionChoice.AUTOMATIC, oldOriginal, TrackVersionChoice.AUTOMATIC, true, "automatic"))
        assertFalse(matchesFrozenOfflineTarget(replacement, TrackVersionChoice.AUTOMATIC, oldOriginal, TrackVersionChoice.AUTOMATIC, false, "automatic"))
        assertFalse(matchesFrozenOfflineTarget(replacement, TrackVersionChoice.REPLACEMENT, oldOriginal, TrackVersionChoice.AUTOMATIC, true, "automatic"))
    }
}
