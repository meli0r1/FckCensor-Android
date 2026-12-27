package ru.fcensor.android.data

import java.util.Collections
import java.util.UUID
import kotlin.math.ln
import ru.fcensor.android.player.dsp.EQResponse

enum class EQFilterType(val title: String, val usesGain: Boolean = true) {
    BELL("Колокол"), LOW_SHELF("Низкая полка"), HIGH_SHELF("Высокая полка"),
    LOW_PASS("Срез высоких", false), HIGH_PASS("Срез низких", false)
}

internal fun eqClamp(value: Double, minimum: Double, maximum: Double, fallback: Double): Double =
    if (value.isFinite()) value.coerceIn(minimum, maximum) else fallback

data class EQBand(
    val id: String = UUID.randomUUID().toString(),
    val type: EQFilterType = EQFilterType.BELL,
    val frequency: Double = 1000.0,
    val gain: Double = 0.0,
    val q: Double = 1.0,
    val dynamic: Boolean = false,
    val threshold: Double = -24.0,
    val ratio: Double = 2.0,
    val attack: Double = 20.0,
    val release: Double = 180.0
) {
    fun normalized() = copy(
        id = id.take(200), frequency = eqClamp(frequency, 20.0, 20000.0, 1000.0),
        gain = if (type.usesGain) eqClamp(gain, -12.0, 12.0, 0.0) else 0.0,
        q = eqClamp(q, .1, 12.0, 1.0), dynamic = dynamic && type == EQFilterType.BELL,
        threshold = eqClamp(threshold, -60.0, 0.0, -24.0), ratio = eqClamp(ratio, 1.0, 12.0, 2.0),
        attack = eqClamp(attack, 1.0, 200.0, 20.0), release = eqClamp(release, 20.0, 2000.0, 180.0)
    )
}

data class EQTrackProfile(val enabled: Boolean = false, val bands: List<EQBand> = emptyList()) {
    fun normalized() = copy(bands = immutableList(bands.distinctBy { it.id }.take(8).map { it.normalized() }))
}

data class EQProcessingConfiguration(
    val bands: List<EQBand> = emptyList(), val preampDB: Double = 0.0, val enabled: Boolean = false
)

data class EqualizerSettings(
    val globalEnabled: Boolean = false,
    val globalGains: List<Double> = List(6) { 0.0 },
    val tracks: Map<String, EQTrackProfile> = emptyMap()
) {
    fun normalized() = copy(
        globalGains = normalizedGlobalGains(globalGains),
        tracks = immutableMap(tracks.asSequence().filter { it.key.isNotEmpty() && it.key.length <= 200 }
            .take(10000).associate { it.key to it.value.normalized() })
    )

    fun configurationFor(trackId: String, sampleRate: Double = 48000.0): EQProcessingConfiguration {
        val bands = ArrayList<EQBand>(14)
        if (globalEnabled) {
            val safe = normalizedGlobalGains(globalGains)
            frequencies.forEachIndexed { index, frequency ->
                bands += EQBand(id = "global:$index", frequency = frequency, gain = safe[index], q = 1.4)
            }
        }
        val track = tracks[trackId]
        if (track?.enabled == true) bands += track.normalized().bands
        val enabled = globalEnabled || track?.enabled == true && bands.isNotEmpty()
        val immutable = immutableList(bands)
        return EQProcessingConfiguration(immutable,
            if (enabled) EQResponse.headroomDB(immutable, sampleRate) else 0.0, enabled)
    }

    companion object {
        val frequencies: List<Double> = immutableList(listOf(60.0, 250.0, 1000.0, 5000.0, 10000.0, 12000.0))
        private val legacy = doubleArrayOf(31.5, 63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)
        fun normalizedGlobalGains(gains: List<Double>): List<Double> {
            val safe = gains.map { eqClamp(it, -12.0, 12.0, 0.0) }
            if (gains.size != legacy.size) return immutableList(frequencies.indices.map { safe.getOrElse(it) { 0.0 } })
            return immutableList(frequencies.map { frequency ->
                val upper = legacy.indexOfFirst { it >= frequency }
                when {
                    upper < 0 -> safe.last()
                    upper == 0 -> safe.first()
                    else -> {
                        val lower = upper - 1
                        val fraction = ln(frequency / legacy[lower]) / ln(legacy[upper] / legacy[lower])
                        safe[lower] + (safe[upper] - safe[lower]) * fraction
                    }
                }
            })
        }
    }
}

enum class EQPreset(val title: String, val gains: List<Double>) {
    FLAT("Ровно", immutableList(List(6) { 0.0 })),
    BASS("Бас", immutableList(listOf(5.0, 0.0, -1.0, 1.0, 2.0, 2.0))),
    VOCAL("Вокал", immutableList(listOf(-1.0, 1.0, 4.0, 1.0, 0.0, -1.0))),
    CLEAR("Ясность", immutableList(listOf(0.0, -2.0, 2.0, 3.0, 2.0, 1.0)))
}

internal fun <T> immutableList(values: Collection<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
internal fun <K, V> immutableMap(values: Map<K, V>): Map<K, V> = Collections.unmodifiableMap(LinkedHashMap(values))

/** Queue entries without an enabled custom profile share one prepared global curve. */
internal class EqualizerConfigurationCache {
    private var globalEnabled = false
    private var globalGains: List<Double>? = null
    private val emptyProfile = EQTrackProfile()
    private val configurations = HashMap<EQTrackProfile, EQProcessingConfiguration>()

    @Synchronized fun configurationFor(settings: EqualizerSettings, trackId: String): EQProcessingConfiguration {
        if (globalEnabled != settings.globalEnabled || globalGains != settings.globalGains) {
            globalEnabled = settings.globalEnabled; globalGains = settings.globalGains
            configurations.clear()
        }
        val profile = settings.tracks[trackId]?.takeIf { it.enabled && it.bands.isNotEmpty() } ?: emptyProfile
        configurations[profile]?.let { return it }
        val result = settings.configurationFor(trackId)
        if (configurations.size >= 256) configurations.clear()
        configurations[profile] = result
        return result
    }
}
