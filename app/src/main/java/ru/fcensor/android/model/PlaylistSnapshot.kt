package ru.fcensor.android.model

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal

/** Empty means successful deletion; null means failure and retains that exact category. */
internal data class PlaylistCategories(val owned: List<MusicPlaylist> = emptyList(), val liked: List<MusicPlaylist> = emptyList()) {
    fun applying(owned: List<MusicPlaylist>? = null, liked: List<MusicPlaylist>? = null): PlaylistCategories =
        PlaylistCategories(owned ?: this.owned, liked ?: this.liked)
    val merged: List<MusicPlaylist> get() = (owned + liked).distinctBy(MusicPlaylist::id)
}

internal fun parsePlaylistList(value: Any?, ownerFallback: String? = null): List<MusicPlaylist> {
    val rows = value as? JSONArray ?: throw IllegalArgumentException("Яндекс вернул непонятный список плейлистов.")
    return (0 until rows.length()).mapNotNull { index ->
        val row = rows.opt(index) as? JSONObject ?: throw IllegalArgumentException("Яндекс вернул непонятный список плейлистов.")
        if (row.has("playlist") && row.isNull("playlist")) null
        else MusicPlaylist.fromJson(row, ownerFallback) ?: throw IllegalArgumentException("Яндекс вернул непонятный список плейлистов.")
    }.distinctBy(MusicPlaylist::id)
}

internal fun playlistIdentifier(raw: Any?): String? {
    val text = when (raw) {
        is String -> raw.trim()
        is Number -> try { BigDecimal(raw.toString()).toPlainString() } catch (_: NumberFormatException) { return null }
        else -> return null
    }
    if (!Regex("[0-9]{1,64}(?:\\.0+)?").matches(text)) return null
    return text.substringBefore('.').trimStart('0').ifEmpty { "0" }
}

internal fun parsePlaylist(value: JSONObject, fallback: String?): MusicPlaylist? {
    if (value.has("playlist") && value.isNull("playlist")) return null
    if (value.has("playlist") && value.opt("playlist") !is JSONObject) return null
    val nested = value.optJSONObject("playlist")
    val item = nested ?: value
    val owner = item.optJSONObject("owner")
    val wrapperOwner = if (nested != null) value.optJSONObject("owner") else null
    val knownOwner = sequenceOf(owner?.opt("uid"), owner?.opt("id"), item.opt("owner"), item.opt("ownerUid"),
        item.opt("ownerId"), item.opt("uid"), wrapperOwner?.opt("uid"), value.opt("ownerUid"), value.opt("ownerId"))
        .mapNotNull(::playlistIdentifier).firstOrNull()
    val rawKind = item.opt("kind").takeUnless { it == null || it == JSONObject.NULL }
        ?: if (nested != null) value.opt("kind") else null
    fun composite(raw: Any?): Pair<String, String>? {
        val parts = (raw as? String)?.trim()?.split(':') ?: return null
        if (parts.size != 2) return null
        return (playlistIdentifier(parts[0]) ?: return null) to (playlistIdentifier(parts[1]) ?: return null)
    }
    val pair = composite(rawKind) ?: composite(item.opt("id")) ?: if (nested != null) composite(value.opt("id")) else null
    val actualOwner: String
    val kind: String
    if (pair != null) {
        if (knownOwner != null && knownOwner != pair.first) return null
        actualOwner = pair.first; kind = pair.second
    } else {
        actualOwner = knownOwner ?: playlistIdentifier(fallback) ?: return null
        kind = playlistIdentifier(rawKind) ?: return null
    }
    val cover = item.optJSONObject("cover")
    val uri = cover?.optStringOrNull("uri") ?: cover?.optJSONArray("itemsUri")?.optString(0)
        ?: item.optStringOrNull("coverUri")
    return MusicPlaylist(actualOwner, kind, item.optStringOrNull("title")?.trim()?.ifEmpty { null } ?: "Плейлист",
        coverUrl(uri), playlistIdentifier(item.opt("trackCount"))?.toIntOrNull() ?: 0)
}

internal fun encodePlaylistList(playlists: List<MusicPlaylist>): String = JSONArray().apply {
    playlists.forEach { put(JSONObject().put("ownerUid", it.owner).put("kind", it.kind).put("title", it.title)
        .put("coverUri", it.cover).put("trackCount", it.count)) }
}.toString()
