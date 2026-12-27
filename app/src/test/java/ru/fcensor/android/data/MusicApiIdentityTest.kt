package ru.fcensor.android.data

import org.junit.Assert.*
import org.junit.Test

class MusicApiIdentityTest {
    @Test fun accountLoadKeepsOneCapturedCredentialAcrossAllRequests() {
        var stored = "fixture-account-A"
        val authorizations = mutableListOf<String?>()
        val transport = object : HttpTransport {
            override fun execute(url: String, method: String, headers: Map<String, String>, body: ByteArray?, timeoutMs: Int): HttpResult {
                authorizations += headers["Authorization"]
                stored = "fixture-account-B"
                val json = when {
                    url.endsWith("account/status") -> """{"result":{"account":{"uid":42}}}"""
                    url.endsWith("users/42/likes/tracks") -> """{"result":{"library":{"tracks":[{"id":99}]}}}"""
                    url.contains("/tracks?") -> """{"result":[{"id":99,"title":"Fixture","artists":[{"id":7,"name":"Artist"}]}]}"""
                    else -> error("Unexpected fixture endpoint")
                }
                return HttpResult(200, json.toByteArray(), emptyMap())
            }
        }
        val api = MusicApi({ stored }, transport)
        val account = api.account()
        assertEquals("42", account.uid)
        assertEquals("Fixture", account.liked.single().title)
        assertEquals(List(3) { "OAuth fixture-account-A" }, authorizations)
    }

    @Test fun explicitReactionAndPlaylistRequestsUseCapturedCredentialsAndRevalidate() {
        val calls = mutableListOf<Pair<String, Map<String, String>>>()
        val api = MusicApi({ "fixture-current-B" }, object : HttpTransport {
            override fun execute(url: String, method: String, headers: Map<String, String>, body: ByteArray?, timeoutMs: Int): HttpResult {
                calls += url to headers
                val json = if (method == "POST") """{"result":{"revision":1}}"""
                    else """{"result":[{"playlist":{"owner":{"uid":55},"kind":7}},{"playlist":null}]}"""
                return HttpResult(200, json.toByteArray(), emptyMap())
            }
        })
        assertTrue(api.react("42", "99", dislike = false, remove = false, token = "fixture-captured-A"))
        assertEquals(listOf("55:7"), api.likedPlaylists("42", "fixture-captured-A").map { it.id })
        assertTrue(calls[0].first.endsWith("users/42/likes/tracks/add-multiple"))
        assertEquals(List(2) { "OAuth fixture-captured-A" }, calls.map { it.second["Authorization"] })
        assertEquals("no-cache", calls[1].second["Cache-Control"])
    }

    @Test fun cancellationIsNotConvertedToANetworkError() {
        val cancelled = kotlinx.coroutines.CancellationException("fixture cancellation")
        val api = MusicApi({ "fixture-account" }, object : HttpTransport {
            override fun execute(url: String, method: String, headers: Map<String, String>, body: ByteArray?, timeoutMs: Int): HttpResult = throw java.io.IOException("fixture wrapper", cancelled)
        })
        val thrown = runCatching { api.ownedPlaylists("42", "fixture-account") }.exceptionOrNull()
        assertSame(cancelled, thrown)
    }
}
