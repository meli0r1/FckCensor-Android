package ru.fcensor.android.data

import ru.fcensor.android.model.TrackVersionChoice

internal const val OFFLINE_PREPARING_TIMEOUT_MS = 20_000L

internal data class PendingDownloadReservation(val id: String, val bytes: Long, val createdAtMs: Long, val failed: Boolean = false)

internal fun pendingDownloadExpired(createdAtMs: Long, nowMs: Long): Boolean =
    nowMs - createdAtMs >= OFFLINE_PREPARING_TIMEOUT_MS

internal fun pendingOfflineReservationBytes(pending: List<PendingDownloadReservation>, indexedIds: Set<String>, nowMs: Long): Long =
    pending.distinctBy(PendingDownloadReservation::id).asSequence()
        .filter { !it.failed && it.id !in indexedIds && !pendingDownloadExpired(it.createdAtMs, nowMs) }
        .sumOf { it.bytes.coerceAtLeast(0) }

internal fun expectedOfflineCacheLength(indexLength: Long?, metadataLength: Long?, downloadedBytes: Long): Long? =
    indexLength?.takeIf { it > 0 } ?: metadataLength?.takeIf { it > 0 } ?: downloadedBytes.takeIf { it > 0 }

/** Completed is supplied by the downloader after EOF; a missing file is never accepted. */
internal fun validCompletedOfflineCache(expectedLength: Long?, cachedBytes: Long, completeRange: Boolean): Boolean =
    cachedBytes > 0 && (expectedLength == null || completeRange)

internal fun matchesFrozenOfflineTarget(target: OfflineIdentity, requestedChoice: TrackVersionChoice,
    candidate: OfflineIdentity, candidateRequestedChoice: TrackVersionChoice, active: Boolean, configuredQuality: String): Boolean {
    if (target.trackId != candidate.trackId || target.account != candidate.account) return false
    val sameVersion = target.version == candidate.version
    if (active) return sameVersion || (requestedChoice == TrackVersionChoice.AUTOMATIC && candidateRequestedChoice == requestedChoice)
    return sameVersion && (target.quality == candidate.quality || configuredQuality == "automatic")
}
