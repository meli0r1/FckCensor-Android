package ru.fcensor.android.data

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.security.MessageDigest

/** Application-owned settings; control threads never write files and renderers only receive snapshots. */
class EqualizerStore(context: Context) {
    private sealed interface Document {
        data class Global(val enabled: Boolean, val gains: List<Double>) : Document
        data class Tracks(val profiles: Map<String, EQTrackProfile>) : Document
    }
    private val directory = File(context.applicationContext.filesDir, "equalizer")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val mutableState = MutableStateFlow(EqualizerSettings().normalized())
    val state: StateFlow<EqualizerSettings> = mutableState.asStateFlow()
    private val cachedAccounts = HashMap<String, Map<String, EQTrackProfile>>()
    private val editedAccounts = HashSet<String>()
    private val loadingAccounts = HashSet<String>()
    private var accountKey = "guest"
    private var globalRevision = 0L
    private var debounce: Job? = null
    private val writes = EqualizerWriteQueue<String, Document>()
    private val configurationCache = EqualizerConfigurationCache()
    private val wakeWriter = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            for (ignored in wakeWriter) {
                while (true) {
                    val write = writes.next() ?: break
                    val success = try {
                        val text = when (val document = write.value) {
                            is Document.Global -> EqualizerJson.global(EqualizerSettings(document.enabled, document.gains))
                            is Document.Tracks -> EqualizerJson.profiles(document.profiles)
                        }
                        atomicWrite(File(directory, write.key), text)
                    } catch (_: Exception) { false }
                    writes.complete(write, success)
                }
            }
        }
        scope.launch {
            val saved = readFile("global.json")?.let { runCatching { EqualizerJson.readGlobal(it) }.getOrNull() }
            synchronized(lock) {
                if (saved != null && globalRevision == 0L) mutableState.value = mutableState.value.copy(
                    globalEnabled = saved.first, globalGains = saved.second)
            }
        }
        loadAccount("guest")
    }

    fun setAccount(accountId: String?) {
        // Account text is never used as a path or included in diagnostics.
        val key = accountId?.takeIf { it.isNotBlank() }?.let { id ->
            "account-" + MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
        } ?: "guest"
        synchronized(lock) {
            if (key == accountKey) return
            flushLocked()
            cachedAccounts[accountKey] = mutableState.value.tracks
            accountKey = key
            mutableState.value = mutableState.value.copy(tracks = cachedAccounts[key] ?: emptyMap())
        }
        loadAccount(key)
    }

    fun profileFor(trackId: String): EQTrackProfile = state.value.tracks[trackId] ?: EQTrackProfile()
    fun configurationFor(trackId: String): EQProcessingConfiguration = configurationCache.configurationFor(state.value, trackId)

    fun setGlobalEnabled(enabled: Boolean) = updateGlobal { it.copy(globalEnabled = enabled) }
    fun setGlobalGain(index: Int, gain: Double) {
        if (index !in EqualizerSettings.frequencies.indices) return
        updateGlobal { settings ->
            settings.copy(globalGains = immutableList(settings.globalGains.mapIndexed { i, previous ->
                if (i == index) eqClamp(gain, -12.0, 12.0, 0.0) else previous }))
        }
    }
    fun applyPreset(preset: EQPreset) = updateGlobal { it.copy(globalEnabled = true, globalGains = preset.gains) }
    fun resetGlobal() = updateGlobal { it.copy(globalGains = immutableList(List(6) { 0.0 })) }

    fun setProfile(trackId: String, profile: EQTrackProfile) {
        if (trackId.isEmpty() || trackId.length > 200) return
        synchronized(lock) {
            val safe = profile.normalized()
            val current = mutableState.value
            if (current.tracks[trackId] == safe) return
            if (current.tracks.size >= 10000 && !current.tracks.containsKey(trackId)) return
            val next = immutableMap(current.tracks + (trackId to safe))
            mutableState.value = current.copy(tracks = next)
            enqueueTracks(next)
        }
    }
    fun resetProfile(trackId: String) {
        synchronized(lock) {
            val current = mutableState.value
            if (!current.tracks.containsKey(trackId)) return
            val next = immutableMap(current.tracks - trackId)
            mutableState.value = current.copy(tracks = next)
            enqueueTracks(next)
        }
    }

    /** Enqueue the current immutable snapshots immediately. Idempotent while a write is pending. */
    fun flush() = synchronized(lock) { flushLocked() }

    private fun updateGlobal(transform: (EqualizerSettings) -> EqualizerSettings) {
        synchronized(lock) {
            val next = transform(mutableState.value)
            if (next == mutableState.value) return
            mutableState.value = next
            globalRevision++
            writes.offer("global.json", Document.Global(next.globalEnabled, next.globalGains))
            scheduleWrite()
        }
    }
    private fun enqueueTracks(profiles: Map<String, EQTrackProfile>) {
        editedAccounts += accountKey
        cachedAccounts[accountKey] = profiles
        writes.offer("$accountKey.json", Document.Tracks(profiles))
        scheduleWrite()
    }
    private fun scheduleWrite() {
        debounce?.cancel()
        debounce = scope.launch { delay(200); wakeWriter.trySend(Unit) }
    }
    private fun flushLocked() {
        debounce?.cancel(); debounce = null
        writes.retryFailed()
        wakeWriter.trySend(Unit)
    }
    private fun loadAccount(key: String) {
        synchronized(lock) {
            if (editedAccounts.contains(key) || !loadingAccounts.add(key)) return
        }
        scope.launch {
            val loaded = readFile("$key.json")?.let { runCatching { EqualizerJson.readProfiles(it) }.getOrNull() } ?: emptyMap()
            synchronized(lock) {
                loadingAccounts.remove(key)
                // User edits, including removing the last band, always win a slow disk read.
                if (!editedAccounts.contains(key)) {
                    cachedAccounts[key] = loaded
                    if (accountKey == key) mutableState.value = mutableState.value.copy(tracks = loaded)
                }
            }
        }
    }
    private fun readFile(name: String): String? = try {
        val file = AtomicFile(File(directory, name))
        file.openRead().use { stream ->
            // Corrupt/external oversized data cannot exhaust the application heap.
            if (file.baseFile.length() > 8 * 1024 * 1024) null else stream.bufferedReader().readText()
        }
    } catch (_: Exception) { null }

    private fun atomicWrite(file: File, text: String): Boolean {
        if (!directory.exists() && !directory.mkdirs()) return false
        val atomic = AtomicFile(file)
        val stream = try { atomic.startWrite() } catch (_: Exception) { return false }
        return try {
            stream.write(text.toByteArray(Charsets.UTF_8)); atomic.finishWrite(stream); true
        } catch (_: Exception) { atomic.failWrite(stream); false }
    }
}
