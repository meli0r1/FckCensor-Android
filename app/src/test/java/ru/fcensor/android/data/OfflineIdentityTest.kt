package ru.fcensor.android.data

import org.junit.Assert.*
import org.junit.Test
import ru.fcensor.android.model.TrackVersionChoice

class OfflineIdentityTest {
    @Test fun progressComesFromMeasuredBytesNotElapsedTime() {
        assertNull(realDownloadFraction(0, null))
        assertNull(realDownloadFraction(200, -1))
        assertNull(realDownloadFraction(200, 0))
        assertEquals(0.10f, realDownloadFraction(100, 1_000)!!, 0.00001f)
        assertEquals(0.59f, realDownloadFraction(590, 1_000)!!, 0.00001f)
        assertEquals(0.10f, realDownloadFraction(100, 1_000)!!, 0.00001f)
    }

    @Test fun bytesAreBoundedAndOnlyCompletedStateOverridesUnknownLength() {
        assertEquals(0f, realDownloadFraction(-20, 1_000)!!, 0f)
        assertEquals(1f, realDownloadFraction(1_100, 1_000)!!, 0f)
        assertEquals(1f, realDownloadFraction(0, null, completed = true)!!, 0f)
        // A fraction of one can still mean finalizing; saved is a separate Media3 state.
        assertEquals(1f, realDownloadFraction(1_000, 1_000, completed = false)!!, 0f)
    }

    @Test fun aggregateCountsEachIdentityOnceAndPreservesRealPartialFraction() {
        val result = aggregateUniqueDownloads(listOf(
            "one" to (true to 1f),
            "two" to (false to 0.10f),
            "two" to (false to 0.10f),
            "three" to (false to 0.59f)
        ))
        assertEquals(1, result.saved)
        assertEquals(3, result.total)
        assertEquals((1f + 0.1f + 0.59f) / 3, result.fraction!!, 0.00001f)
    }

    @Test fun unknownActiveLengthMakesAggregateIndeterminateWithoutLosingSavedCount() {
        val unknown = aggregateUniqueDownloads(listOf("one" to (true to null), "two" to (false to null)))
        assertEquals(1, unknown.saved)
        assertEquals(2, unknown.total)
        assertNull(unknown.fraction)
        val allSaved = aggregateUniqueDownloads(listOf("one" to (true to null), "two" to (true to null)))
        assertEquals(2, allSaved.saved)
        assertEquals(1f, allSaved.fraction!!, 0f)
        assertEquals(DownloadAggregate(0, 0, 0f), aggregateUniqueDownloads(emptyList()))
    }

    @Test fun automaticChoiceResolvesOnceWhileExplicitChoiceStaysExplicit() {
        assertEquals(TrackVersionChoice.REPLACEMENT, effectiveOfflineVersion(TrackVersionChoice.AUTOMATIC, hasReplacement = true))
        assertEquals(TrackVersionChoice.ORIGINAL, effectiveOfflineVersion(TrackVersionChoice.AUTOMATIC, hasReplacement = false))
        assertEquals(TrackVersionChoice.ORIGINAL, effectiveOfflineVersion(TrackVersionChoice.ORIGINAL, hasReplacement = true))
        assertEquals(TrackVersionChoice.REPLACEMENT, effectiveOfflineVersion(TrackVersionChoice.REPLACEMENT, hasReplacement = false))
    }

    @Test fun downloadIdentitySeparatesVersionQualityAndAccount() {
        val original = OfflineIdentity("99", TrackVersionChoice.ORIGINAL, "hq", "42")
        val variants = listOf(original, original.copy(quality = "nq"), original.copy(account = "55"),
            original.copy(version = TrackVersionChoice.REPLACEMENT, quality = "source"), original.copy(account = "guest"))
        assertEquals(variants.size, variants.map(OfflineIdentity::id).distinct().size)
        assertEquals(original.id, original.copy().id)
        assertEquals("hq", original.quality)
        assertEquals("42", original.account)
    }
}
