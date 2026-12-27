package ru.fcensor.android.data

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.ContentMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import org.json.JSONObject
import ru.fcensor.android.FckCensorApplication
import ru.fcensor.android.model.*
import ru.fcensor.android.player.OfflineDownloadService
import ru.fcensor.android.player.QueuedTrack
import ru.fcensor.android.player.TrackMediaItem

enum class DownloadUiPhase { IDLE, PREPARING, WAITING, PAUSED, DOWNLOADING, SAVING, COMPLETE, ERROR }
data class DownloadPresentation(val phase: DownloadUiPhase, val fraction: Float? = null, val bytes: Long = 0,
    val totalBytes: Long? = null, val entry: OfflineDownloadEntry? = null, val identityId: String? = null) {
    val isActive get() = phase !in setOf(DownloadUiPhase.IDLE, DownloadUiPhase.COMPLETE, DownloadUiPhase.ERROR)
    val saved get() = phase == DownloadUiPhase.COMPLETE
}
private data class PendingOffline(val identity: OfflineIdentity, val requestedChoice: TrackVersionChoice,
    val estimatedBytes: Long, val createdAtMs: Long, val failed: Boolean = false) {
    val reservation get() = PendingDownloadReservation(identity.id, estimatedBytes, createdAtMs, failed)
}
private object OfflineUi {
    var revision by mutableIntStateOf(0)
    val pending = mutableStateMapOf<String, PendingOffline>()
    var lengths: Map<String, Long> = emptyMap()
    var completedCache: Map<String, Boolean> = emptyMap()
    var legacyOwner: String? = null
    var indexedEntries: List<OfflineDownloadEntry>? = null
    var byId: Map<String, OfflineDownloadEntry> = emptyMap()
    var byTrack: Map<String, List<OfflineDownloadEntry>> = emptyMap()
    var networkQuality = "nq"
    var networkQualityTime = Long.MIN_VALUE
    fun index(entries: List<OfflineDownloadEntry>) {
        if (indexedEntries === entries) return
        indexedEntries = entries
        byId = entries.associateBy { it.id }
        byTrack = entries.groupBy { it.track.id }
    }
}

/** No polling while idle, failed, paused or waiting for the network. Listeners wake observation. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
object OfflineProgressMonitor {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var boundApp: FckCensorApplication? = null
    private var updateJob: Job? = null
    private var pollJob: Job? = null
    private var dirty = false
    private var accountListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    fun bind(app: FckCensorApplication) {
        if (boundApp != null) return
        boundApp = app
        val prefs = app.getSharedPreferences("library", Context.MODE_PRIVATE)
        if (!prefs.contains("legacy_offline_owner")) {
            prefs.edit().putString("legacy_offline_owner", prefs.getString("account_id", null) ?: "guest").apply()
        }
        OfflineUi.legacyOwner = prefs.getString("legacy_offline_owner", null)
        accountListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "account_id" || key == "account_epoch") scope.launch { requestUpdate() }
        }.also(prefs::registerOnSharedPreferenceChangeListener)
        app.downloadManager.addListener(object : DownloadManager.Listener {
            override fun onDownloadChanged(manager: DownloadManager, download: Download, finalException: Exception?) = requestUpdate()
            override fun onDownloadRemoved(manager: DownloadManager, download: Download) = requestUpdate()
            override fun onDownloadsPausedChanged(manager: DownloadManager, downloadsPaused: Boolean) = requestUpdate()
            override fun onRequirementsStateChanged(manager: DownloadManager,
                requirements: androidx.media3.exoplayer.scheduler.Requirements, notMetRequirements: Int) = requestUpdate()
        })
        requestUpdate()
    }

    internal fun pendingChanged() { requestUpdate() }

    private fun prunePending(app: FckCensorApplication) {
        val owner = app.appState.accountId ?: "guest"
        val now = SystemClock.elapsedRealtime()
        for ((id, item) in OfflineUi.pending.toMap()) {
            when {
                item.identity.account != owner -> OfflineUi.pending.remove(id)
                item.failed && now - item.createdAtMs > 300_000 -> OfflineUi.pending.remove(id)
                !item.failed && pendingDownloadExpired(item.createdAtMs, now) -> OfflineUi.pending[id] = item.copy(failed = true)
            }
        }
        OfflineUi.pending.entries.filter { it.value.failed }.sortedByDescending { it.value.createdAtMs }.drop(128)
            .forEach { OfflineUi.pending.remove(it.key) }
    }

    private fun needsPolling(app: FckCensorApplication): Boolean =
        app.downloadManager.currentDownloads.any { it.state == Download.STATE_DOWNLOADING } ||
            OfflineUi.pending.values.any { !it.failed && !pendingDownloadExpired(it.createdAtMs, SystemClock.elapsedRealtime()) }

    private fun synchronizePolling(app: FckCensorApplication) {
        if (!needsPolling(app)) { pollJob?.cancel(); pollJob = null; return }
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive && needsPolling(app)) {
                delay(750)
                requestUpdate()
            }
        }
    }

    private fun requestUpdate() {
        val app = boundApp ?: return
        prunePending(app)
        dirty = true
        if (updateJob?.isActive == true) { synchronizePolling(app); return }
        updateJob = scope.launch {
            try {
                do {
                    dirty = false
                    app.appState.refreshDownloads()
                    val snapshot = withContext(Dispatchers.IO) {
                        val lengths = mutableMapOf<String, Long>()
                        val completed = mutableMapOf<String, Boolean>()
                        val cursor = app.downloadManager.downloadIndex.getDownloads()
                        try {
                            while (cursor.moveToNext()) {
                                val download = cursor.download
                                lengths[download.request.id] = download.contentLength
                                if (download.state == Download.STATE_COMPLETED) {
                                    val key = download.request.customCacheKey ?: download.request.uri.toString()
                                    val metadataLength = ContentMetadata.getContentLength(app.offlineCache.getContentMetadata(key))
                                    val length = expectedOfflineCacheLength(download.contentLength, metadataLength, download.bytesDownloaded)
                                    val cached = app.offlineCache.getCachedBytes(key, 0, Long.MAX_VALUE)
                                    val full = length?.let { app.offlineCache.isCached(key, 0, it) } ?: false
                                    val spansExist = app.offlineCache.getCachedSpans(key).all { it.file?.isFile == true }
                                    completed[download.request.id] = spansExist && validCompletedOfflineCache(length, cached, full)
                                }
                            }
                        } finally { cursor.close() }
                        lengths to completed
                    }
                    OfflineUi.lengths = snapshot.first
                    OfflineUi.completedCache = snapshot.second
                    app.appState.offlineDownloads.forEach { OfflineUi.pending.remove(it.id) }
                    prunePending(app)
                    OfflineUi.revision++
                } while (dirty)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* A transient database failure must not terminate the application observer. */ }
            finally { synchronizePolling(app) }
        }
    }
}

internal fun currentOfflineQuality(app: FckCensorApplication, version: TrackVersionChoice): String {
    if (version == TrackVersionChoice.REPLACEMENT) return "source"
    return when (app.appState.audioQuality) {
        "high" -> "hq"
        "economy" -> "nq"
        else -> {
            val now = SystemClock.elapsedRealtime()
            if (OfflineUi.networkQualityTime != Long.MIN_VALUE && now - OfflineUi.networkQualityTime < 1_000) return OfflineUi.networkQuality
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.activeNetwork?.let(cm::getNetworkCapabilities)
            val quality = if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true) "hq" else "nq"
            OfflineUi.networkQuality = quality; OfflineUi.networkQualityTime = now
            quality
        }
    }
}
internal fun AppState.offlineIdentity(track: YandexTrack, choice: TrackVersionChoice): OfflineIdentity {
    val app = FckCensorApplication.instance
    val version = effectiveOfflineVersion(choice, app.catalog.find(track.id) != null)
    return OfflineIdentity(track.id, version, currentOfflineQuality(app, version), accountId ?: "guest")
}

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
fun AppState.downloadPresentation(track: YandexTrack, choice: TrackVersionChoice = choiceFor(track.id)): DownloadPresentation {
    OfflineUi.revision
    OfflineUi.index(offlineDownloads)
    val trackEntries = OfflineUi.byTrack[track.id].orEmpty()
    val identity = offlineIdentity(track, choice)
    val owner = accountId ?: "guest"
    fun metadata(entry: OfflineDownloadEntry) = runCatching { JSONObject(String(entry.requestData, Charsets.UTF_8)) }.getOrNull()
    fun active(entry: OfflineDownloadEntry) = entry.state in setOf(Download.STATE_QUEUED, Download.STATE_STOPPED, Download.STATE_DOWNLOADING, Download.STATE_RESTARTING)
    fun sameTarget(entry: OfflineDownloadEntry): Boolean {
        if (entry.track.id != track.id) return false
        val data = metadata(entry) ?: return false
        val requested = runCatching { TrackVersionChoice.valueOf(data.optString("requestedVersion")) }.getOrDefault(entry.version)
        return matchesFrozenOfflineTarget(identity, choice,
            OfflineIdentity(entry.track.id, entry.version, data.optString("quality"), data.optString("owner")),
            requested, active(entry), audioQuality)
    }
    val exact = OfflineUi.byId[identity.id]
    val candidates = trackEntries.filter(::sameTarget)
    val entry = exact?.takeIf(::active) ?: candidates.firstOrNull(::active)
        ?: exact?.takeIf { it.state == Download.STATE_COMPLETED }
        ?: candidates.firstOrNull { it.state == Download.STATE_COMPLETED && OfflineUi.completedCache[it.id] != false }
        ?: exact
        ?: trackEntries.firstOrNull { it.version == choice && owner == OfflineUi.legacyOwner &&
            (it.state != Download.STATE_COMPLETED || audioQuality == "automatic") &&
            !it.id.contains("@hq") && !it.id.contains("@nq") && !it.id.contains("@source") }
    val now = SystemClock.elapsedRealtime()
    fun livePending(item: PendingOffline) = !item.failed && !pendingDownloadExpired(item.createdAtMs, now)
    val exactPending = OfflineUi.pending[identity.id]?.takeIf { it.identity.account == owner }
    val pending = exactPending?.takeIf(::livePending)
        ?: OfflineUi.pending.values.firstOrNull { livePending(it) && it.identity.account == owner && it.identity.trackId == track.id &&
            (it.identity.version == identity.version || (choice == TrackVersionChoice.AUTOMATIC && it.requestedChoice == choice)) }
        ?: exactPending
    if (pending != null && livePending(pending) && (entry == null || !active(entry))) {
        return DownloadPresentation(DownloadUiPhase.PREPARING, identityId = pending.identity.id)
    }
    if (entry == null) {
        return DownloadPresentation(if (pending == null) DownloadUiPhase.IDLE else if (pending.failed || pendingDownloadExpired(pending.createdAtMs, SystemClock.elapsedRealtime()))
            DownloadUiPhase.ERROR else DownloadUiPhase.PREPARING, identityId = pending?.identity?.id ?: identity.id)
    }
    val app = FckCensorApplication.instance
    val runtime = app.downloadManager.currentDownloads.firstOrNull { it.request.id == entry.id }
    val state = runtime?.state ?: entry.state
    val bytes = runtime?.bytesDownloaded ?: entry.bytesDownloaded
    val length = runtime?.contentLength?.takeIf { it > 0 } ?: OfflineUi.lengths[entry.id]?.takeIf { it > 0 }
    val validCompleted = state == Download.STATE_COMPLETED && OfflineUi.completedCache[entry.id] == true
    val fraction = realDownloadFraction(bytes, length, validCompleted)
    val phase = when {
        state == Download.STATE_COMPLETED -> when (OfflineUi.completedCache[entry.id]) {
            true -> DownloadUiPhase.COMPLETE
            false -> DownloadUiPhase.ERROR
            null -> DownloadUiPhase.SAVING
        }
        state == Download.STATE_FAILED -> DownloadUiPhase.ERROR
        runtime?.stopReason?.let { it != Download.STOP_REASON_NONE } == true || state == Download.STATE_STOPPED || downloadsPaused -> DownloadUiPhase.PAUSED
        app.downloadManager.notMetRequirements != 0 -> DownloadUiPhase.WAITING
        state == Download.STATE_DOWNLOADING && fraction == 1f -> DownloadUiPhase.SAVING
        state == Download.STATE_DOWNLOADING -> DownloadUiPhase.DOWNLOADING
        else -> DownloadUiPhase.WAITING
    }
    return DownloadPresentation(phase, fraction, bytes, length, entry, entry.id)
}
fun AppState.downloadAggregate(tracks: List<YandexTrack>): DownloadAggregate = aggregateUniqueDownloads(tracks.map {
    val view = downloadPresentation(it)
    (view.identityId ?: offlineIdentity(it, choiceFor(it.id)).id) to (view.saved to if (view.phase == DownloadUiPhase.IDLE) 0f else view.fraction)
})

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
fun AppState.queueOfflineDownload(track: YandexTrack, choice: TrackVersionChoice = choiceFor(track.id)) {
    val app = FckCensorApplication.instance
    val identity = offlineIdentity(track, choice)
    if (identity.version == TrackVersionChoice.ORIGINAL && !connected) { message = "Для оригинала подключите Яндекс Музыку."; return }
    if (identity.version == TrackVersionChoice.REPLACEMENT && app.catalog.find(track.id) == null) { message = "Замена недоступна."; return }
    val presentation = downloadPresentation(track, choice)
    if (presentation.saved) { message = "Уже скачано."; return }
    if (presentation.phase == DownloadUiPhase.PAUSED && presentation.entry != null) { resumeDownload(presentation.entry); return }
    if (presentation.isActive) return
    val estimate = estimateOfflineDownloadBytes(track.durationMs)
    val indexed = offlineDownloads.mapTo(mutableSetOf(), OfflineDownloadEntry::id)
    val now = SystemClock.elapsedRealtime()
    val pendingBytes = pendingOfflineReservationBytes(OfflineUi.pending.values.map { it.reservation }, indexed, now)
    val incomingBytes = if (identity.id in indexed) 0 else estimate
    if (offlineDownloadsSnapshot().projectedBytes + pendingBytes + incomingBytes > offlineStorageLimit) {
        message = "Не хватает места в выбранном лимите. Удалите загрузки или увеличьте лимит."; return
    }
    val uri = TrackMediaItem.uri(QueuedTrack(track, identity.version, quality = identity.quality, scope = identity.account))
    val data = encodeTrackCacheEntry(track).put("trackId", track.id).put("version", identity.version.name)
        .put("requestedVersion", choice.name).put("durationMs", track.durationMs).put("quality", identity.quality).put("owner", identity.account)
        .toString().toByteArray(Charsets.UTF_8)
    OfflineUi.pending[identity.id] = PendingOffline(identity, choice, estimate, now)
    try {
        val request = DownloadRequest.Builder(identity.id, uri).setCustomCacheKey(uri.toString())
            .setMimeType("audio/mpeg").setData(data).build()
        DownloadService.sendAddDownload(app, OfflineDownloadService::class.java, request, true)
    } catch (_: Exception) {
        OfflineUi.pending[identity.id] = PendingOffline(identity, choice, estimate, now, failed = true)
        message = "Не удалось начать загрузку. Можно повторить."
    }
    OfflineProgressMonitor.pendingChanged()
}
