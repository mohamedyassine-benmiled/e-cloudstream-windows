package com.lagradost.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsMaskTest {
    @Test
    fun masksQueryAndPathSecrets() {
        val masked = Diagnostics.mask("GET https://example.com/get.php?username=me&password=mySecret123&token=abcXYZ")
        assertFalse(masked.contains("mySecret123"), masked)
        assertFalse(masked.contains("abcXYZ"), masked)
        assertTrue(masked.contains("password=…"), masked)
        assertTrue(masked.contains("token=…"), masked)
    }

    @Test
    fun masksStremioEncodedJsonAndDebridKeys() {
        val encoded = "manifest https://pengu.uk/%7B%22auth_token%22%3A%22W8zK1InQyHdLHpm5Tsk1mFKsyFlwlu-FblWFFSgVFIU%22%7D/manifest.json: timeout"
        val maskedEncoded = Diagnostics.mask(encoded)
        assertFalse(maskedEncoded.contains("W8zK1InQyHdLHpm5"), maskedEncoded)
        assertTrue(maskedEncoded.contains("pengu.uk"), maskedEncoded)

        val debrid = "https://torrentio.strem.fun/providers=yts|realdebrid=SUPERSECRETKEY123/stream/movie/tt1.json"
        val maskedDebrid = Diagnostics.mask(debrid)
        assertFalse(maskedDebrid.contains("SUPERSECRETKEY123"), maskedDebrid)
        assertTrue(maskedDebrid.contains("realdebrid=…/stream/movie/tt1.json"), maskedDebrid)

        val json = """{"auth_token":"secret_val_42","ok":true}"""
        val maskedJson = Diagnostics.mask(json)
        assertFalse(maskedJson.contains("secret_val_42"), maskedJson)
        assertTrue(maskedJson.contains("\"auth_token\":\"…\""), maskedJson)
    }

    @Test
    fun masksBasicAuthUrlsAndBearerHeaders() {
        val iptv = "Failed to open http://myuser:mypass99@tv.example.com:8080/live/123.m3u8"
        val maskedIptv = Diagnostics.mask(iptv)
        assertFalse(maskedIptv.contains("myuser"), maskedIptv)
        assertFalse(maskedIptv.contains("mypass99"), maskedIptv)
        assertTrue(maskedIptv.contains("http://…:…@tv.example.com:8080/live/123.m3u8"), maskedIptv)

        val bearer = "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig"
        val maskedBearer = Diagnostics.mask(bearer)
        assertFalse(maskedBearer.contains("eyJhbGci"), maskedBearer)
        assertEquals("Authorization: Bearer …", maskedBearer)
    }

    @Test
    fun leavesOrdinaryLinesUntouched() {
        val plain = "11-19 17:56:13.215 I MpvPlayer: timing: first frame 2407 ms after loadfile"
        assertEquals(plain, Diagnostics.mask(plain))
    }

    @Test
    fun masksSignInCodesAndCookieHeaders() {
        val redirect = Diagnostics.mask("opened cloudstreamapp://anilist?code=def50200a1b2c3&state=x")
        assertFalse(redirect.contains("def50200a1b2c3"), redirect)
        assertTrue(redirect.contains("?code=…&state=x"), redirect)
        // not an address: stays as it is
        assertEquals("the sandbox program ended (exit code=1)", Diagnostics.mask("the sandbox program ended (exit code=1)"))

        val cookie = Diagnostics.mask("--> GET https://site.example/x\nCookie: cf_clearance=abc123; PHPSESSID=zz9")
        assertFalse(cookie.contains("abc123"), cookie)
        assertFalse(cookie.contains("zz9"), cookie)
        assertTrue(cookie.contains("Cookie: …"), cookie)
        val apiKey = Diagnostics.mask("X-Api-Key: 0123456789abcdef")
        assertEquals("X-Api-Key: …", apiKey)
    }

    @Test
    fun everyLogLineIsMaskedBeforeItIsKept() {
        com.lagradost.desktop.runtime.LogBuffer.add(4, "MaskTest", "loading https://example.com/a.m3u8?token=SHOULD_NOT_STAY")
        val kept = com.lagradost.desktop.runtime.LogBuffer.snapshot().filter { it.contains("MaskTest") }
        assertTrue(kept.isNotEmpty())
        assertFalse(kept.any { it.contains("SHOULD_NOT_STAY") }, kept.joinToString("\n"))
    }

    @Test
    fun masksXtreamLoginsInQueriesAndStreamPaths() {
        // player_api.php, get.php and xmltv.php carry the login in the query
        val api = Diagnostics.mask("GET http://tv.example.com:8080/player_api.php?username=alice&password=SuperSecret1&action=get_live_streams")
        assertFalse(api.contains("alice"), api)
        assertFalse(api.contains("SuperSecret1"), api)
        assertTrue(api.contains("username=…&password=…&action=get_live_streams"), api)
        val xmltv = Diagnostics.mask("guide http://tv.example.com/xmltv.php?username=alice&password=SuperSecret1")
        assertFalse(xmltv.contains("alice") || xmltv.contains("SuperSecret1"), xmltv)
        val get = Diagnostics.mask("http://tv.example.com/get.php?username=alice&password=SuperSecret1&type=m3u_plus")
        assertFalse(get.contains("alice") || get.contains("SuperSecret1"), get)

        // live, movie, series and timeshift streams carry it in the path; the channel or title number stays readable
        for (folder in listOf("live", "movie", "series", "timeshift")) {
            val masked = Diagnostics.mask("failed to open http://tv.example.com:8080/$folder/alice/SuperSecret1/12345.m3u8 (403)")
            assertFalse(masked.contains("alice"), masked)
            assertFalse(masked.contains("SuperSecret1"), masked)
            assertTrue(masked.contains("http://tv.example.com:8080/$folder/…/…/12345.m3u8 (403)"), masked)
        }
        // a playlist in the short form without a folder
        val short = Diagnostics.mask("http://tv.example.com:8080/alice/SuperSecret1/12345")
        assertFalse(short.contains("alice") || short.contains("SuperSecret1"), short)
        assertTrue(short.contains("http://tv.example.com:8080/…/…/12345"), short)

        // ordinary addresses that only look a little like it stay readable in a bug report
        assertEquals("GET https://example.com/movie/the-matrix/", Diagnostics.mask("GET https://example.com/movie/the-matrix/"))
        assertEquals("https://cdn.example/live/index.m3u8", Diagnostics.mask("https://cdn.example/live/index.m3u8"))
    }

    @Test
    fun masksTheUserNamesAndPasswordsOfSavedIptvLogins() {
        val logMask = com.lagradost.desktop.runtime.LogMask
        try {
            logMask.hide(listOf("alice-iptv", "p@ss/word 1", "1234"))
            // an address cut off before the number no longer looks like one with a login
            val cut = Diagnostics.mask("poster is at http://cdn.example/img/alice-iptv/p%40ss%2Fword+1/poster.jpg?size=1")
            assertFalse(cut.contains("alice-iptv"), cut)
            assertFalse(cut.contains("p%40ss%2Fword+1"), cut)
            assertTrue(cut.contains("poster.jpg?size=1"), cut)
            // a very short login is left to the patterns above: "1234" is part of too many ordinary numbers
            assertEquals("channel 1234 is fine", Diagnostics.mask("channel 1234 is fine"))
            // spaces are hidden in the query ("+") and path ("%20") forms alike
            logMask.hide(listOf("my user"))
            val spaced = Diagnostics.mask("x http://h/my%20user/y and http://h/my+user/z")
            assertFalse(spaced.contains("my%20user") || spaced.contains("my+user"), spaced)
        } finally {
            logMask.hide(emptyList())
        }
    }
}
