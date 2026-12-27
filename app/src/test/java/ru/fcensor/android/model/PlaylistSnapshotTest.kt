package ru.fcensor.android.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlaylistSnapshotTest {
    private fun parse(json: String, fallback: String? = null) = MusicPlaylist.fromJson(JSONObject(json), fallback)

    @Test fun parsesDirectAndWrappedPlaylistsWithStableOwnerKindIdentity() {
        val direct = parse("""{"owner":{"uid":42},"kind":7,"title":"Own"}""")!!
        val wrapped = parse("""{"playlist":{"id":"00042:0007","title":"Wrapped","cover":{"itemsUri":["avatars.fixture/%%"]}}}""")!!
        assertEquals("42:7", direct.id)
        assertEquals(direct.id, wrapped.id)
        assertEquals("https://avatars.fixture/400x400", wrapped.cover)
        assertEquals("55:8", parse("""{"owner":55,"kind":"8"}""")!!.id)
        assertEquals("42:9", parse("""{"kind":9}""", "42")!!.id)
    }

    @Test fun rejectsFractionalBooleanNegativeAndConflictingIdentifiers() {
        listOf("""{"owner":true,"kind":7}""", """{"owner":42.5,"kind":7}""",
            """{"owner":42,"kind":-1}""", """{"owner":42,"kind":true}""",
            """{"owner":42,"kind":"55:7"}""", """{"id":"42:7:8"}""").forEach { assertNull(it, parse(it)) }
        assertEquals("42:7", parse("""{"owner":"00042.000","kind":7.0}""")!!.id)
    }

    @Test fun deletedNullPlaylistIsSkippedButMalformedCategoryFailsAsAWhole() {
        val found = parsePlaylistList(JSONArray("""[{"playlist":null},{"owner":42,"kind":7},{"owner":42,"kind":7}]"""))
        assertEquals(listOf("42:7"), found.map(MusicPlaylist::id))
        listOf("{}", "null", "[{\"owner\":42,\"kind\":7},{}]", "[false]", "[{\"playlist\":false}]").forEach { raw ->
            val value = org.json.JSONTokener(raw).nextValue()
            assertFalse(raw, runCatching { parsePlaylistList(value) }.isSuccess)
        }
    }

    @Test fun failedCategoryRetainsItsCacheWhileSuccessfulEmptyCategoryClears() {
        val own = parse("""{"owner":42,"kind":7}""")!!
        // A liked category may include an owned playlist; its category cannot be inferred from owner.
        val likedSameOwner = parse("""{"owner":42,"kind":8}""")!!
        val cached = PlaylistCategories(listOf(own), listOf(likedSameOwner))
        val partial = cached.applying(owned = emptyList(), liked = null)
        assertEquals(emptyList<MusicPlaylist>(), partial.owned)
        assertEquals(listOf(likedSameOwner), partial.merged)
        assertEquals(listOf(own), cached.applying(owned = null, liked = emptyList()).merged)
        assertEquals(listOf(own), PlaylistCategories(listOf(own), listOf(own)).merged)
    }

    @Test fun persistentCategoryRoundTripKeepsOwnerKindAndMetadata() {
        val source = listOf(parse("""{"owner":42,"kind":7,"title":"Saved","trackCount":11,"coverUri":"https://fixture.invalid/cover.png"}""")!!)
        assertEquals(source, parsePlaylistList(JSONArray(encodePlaylistList(source))))
    }
}
