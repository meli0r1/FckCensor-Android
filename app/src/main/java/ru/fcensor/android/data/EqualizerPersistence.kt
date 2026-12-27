package ru.fcensor.android.data

import org.json.JSONArray
import org.json.JSONObject

/** One outstanding write, with newer immutable snapshots coalesced by destination. */
internal class EqualizerWriteQueue<K, V> {
    data class Write<K, V>(val key: K, val revision: Long, val value: V)
    private data class Pending<V>(val revision: Long, val value: V, var failed: Boolean = false)
    private val pending = LinkedHashMap<K, Pending<V>>()
    private var revision = 0L
    private var active: Write<K, V>? = null

    @Synchronized fun offer(key: K, value: V) {
        // Do not re-enqueue an unchanged in-flight snapshot on flush/account bind.
        if (pending[key]?.value == value || active?.let { it.key == key && it.value == value && !pending.containsKey(key) } == true) return
        pending[key] = Pending(++revision, value)
    }
    @Synchronized fun next(): Write<K, V>? {
        if (active != null) return null
        val entry = pending.entries.firstOrNull { !it.value.failed } ?: return null
        return Write(entry.key, entry.value.revision, entry.value.value).also { active = it }
    }
    @Synchronized fun complete(write: Write<K, V>, succeeded: Boolean) {
        if (active != write) return
        active = null
        val current = pending[write.key]
        if (current?.revision != write.revision) return // an A→B→A change is still a new snapshot
        if (succeeded) pending.remove(write.key) else current.failed = true
    }
    @Synchronized fun retryFailed() { pending.values.forEach { it.failed = false } }
    @Synchronized fun latest(key: K): V? = pending[key]?.value
}

internal object EqualizerJson {
    fun global(settings: EqualizerSettings): String = JSONObject().put("enabled", settings.globalEnabled)
        .put("gains", JSONArray(settings.globalGains)).toString()

    fun readGlobal(text: String): Pair<Boolean, List<Double>> {
        val objectValue = JSONObject(text)
        val gains = objectValue.optJSONArray("gains") ?: JSONArray()
        return objectValue.optBoolean("enabled", false) to EqualizerSettings.normalizedGlobalGains(
            List(gains.length()) { gains.optDouble(it, 0.0) })
    }

    fun profiles(profiles: Map<String, EQTrackProfile>): String = JSONObject().also { root ->
        profiles.forEach { (key, profile) ->
            root.put(key, JSONObject().put("enabled", profile.enabled).put("bands", JSONArray().also { array ->
                profile.bands.forEach { band ->
                    array.put(JSONObject().put("id", band.id).put("type", band.type.name)
                        .put("frequency", band.frequency).put("gain", band.gain).put("q", band.q)
                        .put("dynamic", band.dynamic).put("threshold", band.threshold).put("ratio", band.ratio)
                        .put("attack", band.attack).put("release", band.release))
                }
            }))
        }
    }.toString()

    fun readProfiles(text: String): Map<String, EQTrackProfile> {
        val root = JSONObject(text)
        val profiles = LinkedHashMap<String, EQTrackProfile>()
        val keys = root.keys()
        while (keys.hasNext() && profiles.size < 10000) {
            val key = keys.next()
            if (key.isEmpty() || key.length > 200) continue
            val profile = root.optJSONObject(key) ?: continue
            val array = profile.optJSONArray("bands") ?: JSONArray()
            val bands = ArrayList<EQBand>(minOf(8, array.length()))
            for (index in 0 until minOf(array.length(), 8)) {
                val band = array.optJSONObject(index) ?: continue
                val typeName = band.optString("type", "BELL")
                val type = EQFilterType.entries.firstOrNull { it.name == typeName }
                    ?: when (typeName) { "lowShelf" -> EQFilterType.LOW_SHELF; "highShelf" -> EQFilterType.HIGH_SHELF
                        "lowPass" -> EQFilterType.LOW_PASS; "highPass" -> EQFilterType.HIGH_PASS; else -> EQFilterType.BELL }
                bands += EQBand(id = band.optString("id", "band:$index"), type = type,
                    frequency = band.optDouble("frequency", 1000.0), gain = band.optDouble("gain", 0.0),
                    q = band.optDouble("q", 1.0), dynamic = band.optBoolean("dynamic", false),
                    threshold = band.optDouble("threshold", -24.0), ratio = band.optDouble("ratio", 2.0),
                    attack = band.optDouble("attack", 20.0), release = band.optDouble("release", 180.0)).normalized()
            }
            profiles[key] = EQTrackProfile(profile.optBoolean("enabled", false), bands).normalized()
        }
        return immutableMap(profiles)
    }
}
