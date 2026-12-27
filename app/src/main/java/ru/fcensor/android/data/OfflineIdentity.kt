package ru.fcensor.android.data

import ru.fcensor.android.model.TrackVersionChoice

data class OfflineIdentity(val trackId: String, val version: TrackVersionChoice, val quality: String, val account: String) {
    val id: String get() = "$account@$trackId@${version.name}@$quality"
}
fun effectiveOfflineVersion(choice: TrackVersionChoice, hasReplacement: Boolean): TrackVersionChoice =
    if (choice == TrackVersionChoice.AUTOMATIC) {
        if (hasReplacement) TrackVersionChoice.REPLACEMENT else TrackVersionChoice.ORIGINAL
    } else choice

fun realDownloadFraction(bytes: Long, length: Long?, completed: Boolean = false): Float? = when {
    completed -> 1f
    length == null || length <= 0 -> null
    else -> (bytes.coerceAtLeast(0).toDouble() / length).coerceIn(0.0, 1.0).toFloat()
}
data class DownloadAggregate(val saved: Int, val total: Int, val fraction: Float?)
fun aggregateUniqueDownloads(items: List<Pair<String, Pair<Boolean, Float?>>>): DownloadAggregate {
    val unique = items.distinctBy { it.first }.map { it.second }
    return DownloadAggregate(unique.count { it.first }, unique.size,
        if (unique.isEmpty()) 0f else if (unique.any { !it.first && it.second == null }) null
        else unique.sumOf { if (it.first) 1.0 else (it.second ?: 0f).toDouble() }.div(unique.size).toFloat())
}
