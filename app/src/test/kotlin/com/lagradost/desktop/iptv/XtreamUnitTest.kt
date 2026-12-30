package com.lagradost.desktop.iptv

import com.lagradost.cloudstream3.mapper
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import java.net.URLDecoder
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Reading what people type and paste into the Xtream login form, and the addresses that come out of it */
class XtreamLoginTest {
    @Test
    fun readsAddressesWithAndWithoutScheme() {
        // no scheme typed: https://, on any port, and nothing else
        val bare = XtreamLogin.read("tv.example.com:8080")!!
        assertEquals("https://tv.example.com:8080", bare.server)
        assertFalse(bare.schemeTyped)
        assertFalse(bare.unencrypted)
        assertEquals(listOf("https://tv.example.com:8080"), bare.servers())
        assertEquals("https://tv.example.com", XtreamLogin.read("tv.example.com")!!.server)
        assertEquals("https://tv.example.com:8443", XtreamLogin.read("tv.example.com:8443")!!.server)

        val typed = XtreamLogin.read("https://tv.example.com:8443/", "  alice  ", "p@ss")!!
        assertEquals("https://tv.example.com:8443", typed.server)
        assertEquals("alice", typed.user)
        assertEquals("p@ss", typed.pass)
        assertTrue(typed.schemeTyped)
        assertFalse(typed.unencrypted)
        assertEquals(listOf("https://tv.example.com:8443"), typed.servers())

        // an explicit http:// is still usable as typed, and known to be unencrypted
        val path = XtreamLogin.read("http://tv.example.com/panel/", "u", "p")!!
        assertEquals("http://tv.example.com/panel", path.server)
        assertTrue(path.schemeTyped)
        assertTrue(path.unencrypted)
        assertEquals(listOf("http://tv.example.com/panel"), path.servers())
        assertEquals("http://tv.example.com:8080", XtreamLogin.read("HTTP://tv.example.com:8080", "u", "p")!!.server)
    }

    @Test
    fun bareAddressNeverFallsBackToPlainHttp() {
        val bare = XtreamLogin.read("tv.example.com:2095", "alice", "SuperSecret99")!!
        assertEquals("https://tv.example.com:2095", bare.server)
        assertEquals(listOf("https://tv.example.com:2095"), bare.servers())

        // https did not work: the person is told that http:// was not tried and how to allow it knowingly
        for (problem in listOf(XtreamProblem.Unreachable, XtreamProblem.NotXtream, XtreamProblem.Timeout)) {
            val original = XtreamException(problem, "host stopped answering")
            val explained = bare.httpsOnly(original)
            val message = explained.message!!
            assertEquals(problem, explained.problem)
            assertTrue(message.contains("Only https:// was tried"), message)
            assertTrue(message.contains("start the server address with http://"), message)
            assertFalse(message.contains("SuperSecret99"), message)
            assertFalse(message.contains("alice"), message)
        }
        // a server that answered about the login keeps its own message (no hint about trying http)
        val wrong = XtreamException(XtreamProblem.WrongLogin, "The user name or password is wrong")
        assertSame(wrong, bare.httpsOnly(wrong))
        val expired = XtreamException(XtreamProblem.Expired, "This subscription has ended")
        assertSame(expired, bare.httpsOnly(expired))
        val broken = XtreamException(XtreamProblem.ServerError, "The server has a problem right now (code 500)")
        assertSame(broken, bare.httpsOnly(broken))

        // explicit schemes are taken as typed: no hint about http either way
        val plain = XtreamLogin.read("http://tv.example.com:2095", "alice", "SuperSecret99")!!
        assertTrue(plain.unencrypted)
        assertEquals(listOf("http://tv.example.com:2095"), plain.servers())
        val down = XtreamException(XtreamProblem.Unreachable, "host stopped answering")
        assertSame(down, plain.httpsOnly(down))
        val secure = XtreamLogin.read("https://tv.example.com", "alice", "SuperSecret99")!!
        assertFalse(secure.unencrypted)
        assertSame(down, secure.httpsOnly(down))
        // the printed form names the host only
        assertFalse(bare.toString().contains("alice"))
        assertFalse(bare.toString().contains("SuperSecret99"))
    }

    @Test
    fun readsPastedLinksAndFillsTheFields() {
        val link = "http://tv.example.com:8080/get.php?username=alice%26bob&password=p%40ss%2Fw+rd&type=m3u_plus&output=ts"
        val read = XtreamLogin.read(link, "typed", "typedpass")!!
        assertEquals("http://tv.example.com:8080", read.server)
        assertEquals("alice&bob", read.user)
        assertEquals("p@ss/w rd", read.pass)
        // what the server box does when the link is pasted in it
        assertEquals(read, XtreamLogin.fromLink(link))

        val api = XtreamLogin.fromLink("https://tv.example.com/player_api.php?username=u1&password=p1")!!
        assertEquals("https://tv.example.com", api.server)
        assertEquals("u1", api.user)
        assertEquals("p1", api.pass)

        // a link pasted without a scheme becomes https:// too, never plain http
        val xmltv = XtreamLogin.fromLink("tv.example.com:2095/xmltv.php?username=u2&password=p2&output=ts")!!
        assertEquals("https://tv.example.com:2095", xmltv.server)
        assertFalse(xmltv.schemeTyped)
        assertFalse(xmltv.unencrypted)
        // a link that says http:// is taken as http://, and flagged as unencrypted
        val plain = XtreamLogin.fromLink("http://tv.example.com:2095/get.php?username=u2&password=p2")!!
        assertEquals("http://tv.example.com:2095", plain.server)
        assertTrue(plain.unencrypted)

        // a script typed or pasted in the server box without a login: the script is dropped, what was typed stays
        val script = XtreamLogin.read("http://tv.example.com:8080/player_api.php", "u2", "p2")!!
        assertEquals("http://tv.example.com:8080", script.server)
        assertEquals("u2", script.user)
        assertEquals("p2", script.pass)
        val panel = XtreamLogin.read("tv.example.com:2095/panel/get.php/", "u2", "p2")!!
        assertEquals("https://tv.example.com:2095/panel", panel.server)

        // not a full login link, or no server at all
        assertNull(XtreamLogin.fromLink("http://tv.example.com/get.php?username=u1"))
        assertNull(XtreamLogin.fromLink("https://tv.example.com/playlist.m3u8"))
        assertNull(XtreamLogin.read(""))
        assertNull(XtreamLogin.read("   "))
        assertNull(XtreamLogin.read("http://"))
    }

    @Test
    fun keepsPasswordsAsTypedAndNeverPrintsThem() {
        val login = XtreamLogin.read("http://tv.example.com", "alice", " pass word ")!!
        assertEquals(" pass word ", login.pass)
        val hidden = XtreamLogin.read("http://tv.example.com", "alice", "TopSecret99")!!
        assertFalse(hidden.toString().contains("alice"), hidden.toString())
        assertFalse(hidden.toString().contains("TopSecret99"), hidden.toString())
        val page = IptvPlaylist("p1", "P", "http://tv.example.com", "alice", "TopSecret99")
        assertFalse(page.toString().contains("alice"), page.toString())
        assertFalse(page.toString().contains("TopSecret99"), page.toString())
    }

    @Test
    fun encodesSpecialCharactersInQueryAndPath() {
        assertEquals("a%20b%2Fc%3Fd%25e", Xtream.pathPart("a b/c?d%e"))
        val user = "us er&/=?"
        val pass = "p@ss:w/rd?&#%+"
        val p = IptvPlaylist("p1", "P", "http://tv.example.com:8080/panel", user, pass)
        val api = Xtream.apiUrl(p, "player_api.php", mapOf("action" to "get_series_info", "series_id" to "12")).toString()
        assertTrue(api.startsWith("http://tv.example.com:8080/panel/player_api.php?"), api)
        val raw = api.substringAfter('?')
        assertTrue("username=us+er%26%2F%3D%3F" in raw, raw)
        assertTrue("password=p%40ss%3Aw%2Frd%3F%26%23%25%2B" in raw, raw)
        assertTrue("&action=get_series_info&series_id=12" in raw, raw)
        // a server reading the query gets back exactly what was typed
        val decoded = raw.split('&').associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        assertEquals(user, decoded["username"])
        assertEquals(pass, decoded["password"])
        // the path parts keep a space as %20 and a slash as %2F
        assertEquals(
            "http://tv.example.com:8080/panel/series/us%20er%26%2F%3D%3F/p%40ss%3Aw%2Frd%3F%26%23%25%2B/77.mkv",
            Xtream.streamUrl(p, "series", "77", "mkv"),
        )
        assertEquals("http://tv.example.com:8080/panel/movie/u/p/9.mp4", Xtream.streamUrl(IptvPlaylist("p", "P", "http://tv.example.com:8080/panel/", "u", "p"), "movie", "9", "mp4"))
    }

    @Test
    fun internalAddressesRoundTrip() {
        val a = IptvAddress.parse("iptv://abcd/movie/2001.mkv")!!
        assertEquals(IptvAddress("abcd", "movie", "2001", "mkv"), a)
        assertEquals("iptv://abcd/movie/2001.mkv", a.toString())
        assertEquals(IptvAddress("abcd", "series", "3001", null), IptvAddress.parse("iptv://abcd/series/3001"))
        assertEquals(IptvAddress("abcd", "episode", "4001", "mp4"), IptvAddress.parse("iptv://abcd/episode/4001.mp4"))
        assertEquals(IptvAddress("abcd", "live", "101", null), IptvAddress.parse("iptv://abcd/live/101"))
        // the engine puts the source's own address in front of one that is not http
        assertEquals(IptvAddress("abcd", "movie", "2001", "mkv"), IptvAddress.parse("iptv://abcd/iptv://abcd/movie/2001.mkv"))
        assertNull(IptvAddress.parse("https://example.com/movie/2001.mkv"))
        assertNull(IptvAddress.parse("iptv://abcd/movie/2001.mkv?x=1"))

        // what an earlier version saved: the real address with the login in it
        assertEquals("101", IptvAddress.oldChannel("http://tv.example.com:8080/live/alice/p%40ss/101.m3u8"))
        assertEquals("102", IptvAddress.oldChannel("http://tv.example.com/live/alice/secret/102.ts?token=x"))
        assertNull(IptvAddress.oldChannel("http://tv.example.com/movie/alice/secret/2001.mkv"))
        assertNull(IptvAddress.oldChannel("iptv://abcd/live/101"))
    }
}

/** Addresses that must never be put on the clipboard or shared: the login of an Xtream service is written into them */
class XtreamUrlsTest {
    @Test
    fun recognisesTheBroadShapeOfXtreamAddressesForLogs() {
        val withLogin = listOf(
            "http://tv.example.com:8080/live/alice/SuperSecret1/101.m3u8",
            "https://tv.example.com/movie/alice/SuperSecret1/2001.mkv",
            "http://tv.example.com/series/alice/SuperSecret1/4001.mp4?token=x",
            "https://tv.example.com/timeshift/alice/SuperSecret1/101/2026-12-30:20-00.m3u8",
            "https://tv.example.com/panel/live/alice/SuperSecret1/101.ts",
            "http://tv.example.com/live/us%20er/p%40ss/101.m3u8",
            "http://tv.example.com:8080/alice/SuperSecret1/101",
            "http://tv.example.com:8080/alice/SuperSecret1/101.ts",
            "http://tv.example.com/player_api.php?username=alice&password=SuperSecret1&action=get_live_streams",
            "https://tv.example.com/get.php?username=alice&password=SuperSecret1&type=m3u_plus",
            "http://tv.example.com/xmltv.php?password=SuperSecret1&username=alice",
            "  https://tv.example.com/movie/alice/SuperSecret1/2001.mkv  ",
        )
        for (u in withLogin) assertTrue(XtreamUrls.looksLikeLogin(u), u)
    }

    @Test
    fun ordinaryLinksAreNotLoginsEvenWhenTheLogPatternMatchesThem() {
        // streams, pages and links of other providers, including shapes that only look a little like a panel's
        val ordinary = listOf(
            "https://cdn.example/video/12345.mp4",
            "https://cdn.example/live/index.m3u8",
            "https://example.com/movie/the-matrix/",
            "https://example.com/series/breaking-bad/season-1/episode-1.m3u8",
            "https://cdn.example/videos/hd/123.mp4",
            "https://example.com/watch?v=abc123",
            "https://example.com/get.php?type=m3u_plus",
            "https://example.com/player_api.php?username=alice",
            "https://example.com/player_api.php?password=SuperSecret1",
            "http://example.com:8080/api/v1/status",
            "http://localhost:8080/health",
            "magnet:?xt=urn:btih:0123456789abcdef",
            "iptv://abcd/movie/2001.mkv",
            "",
        )
        for (u in ordinary) assertFalse(XtreamUrls.hasLogin(u), u)
        // these two match the broad log pattern, but with no saved login on their host or with their user name they are ordinary links:
        // they stay copyable and openable, and the card Details dialog shows them in full (see cardDetailsText in the panel tests)
        val lookalikes = listOf(
            "https://example.com/series/breaking-bad/season-1/3",
            "http://192.168.1.10:8000/media/films/12.mp4",
        )
        for (u in lookalikes) {
            assertTrue(XtreamUrls.looksLikeLogin(u), u)
            assertFalse(XtreamUrls.hasLogin(u), u)
        }
    }

    @Test
    fun keyWithHashHasExactlyThatJavaHashAndHoldsNothingElse() {
        val hashes = listOf(0, 1, 31, 32, 12345, -1, Int.MIN_VALUE, Int.MAX_VALUE, Int.MAX_VALUE - 1,
            "http://tv.example.com:8080/live/alice/SuperSecret1/102.m3u8".replace("/", "").hashCode(),
            "iptv-1234abcd-live-101".hashCode())
        for (h in hashes) {
            val key = XtreamUrls.keyWithHash(h)
            assertEquals(7, key.length, "hash $h")
            assertEquals(h, key.hashCode(), "hash $h")
            // the key is not an address and has no slash (the engine strips slashes from what it hashes)
            assertFalse(key.contains('/'), key)
            assertFalse(XtreamUrls.looksLikeLogin(key), key)
            assertFalse(XtreamUrls.hasLogin(key), key)
            assertTrue(XtreamUrls.keyWithHash(h) == key, "the stand-in must be the same every time")
        }
        // two different saved numbers never get the same stand-in
        assertFalse(XtreamUrls.keyWithHash(42) == XtreamUrls.keyWithHash(43))
    }
}

/** Saved ids of IPTV episodes: first four bytes of SHA-256 over playlist|episode|streamId, not the number the provider displays */
class IptvIdsTest {
    private fun expected(playlist: String, stream: String): Int {
        val d = java.security.MessageDigest.getInstance("SHA-256").digest("$playlist|episode|$stream".toByteArray(Charsets.UTF_8))
        return java.nio.ByteBuffer.wrap(d, 0, 4).int
    }

    @Test
    fun episodeIdFollowsTheStreamIdOnly() {
        val a = IptvIds.episodeId("iptv://abc/episode/4001.mkv")!!
        val b = IptvIds.episodeId("iptv://abc/episode/4002.mp4")!!
        assertTrue(a != b)
        // the same stream id gives the same saved id whatever the extension, the season or the displayed number: reordering, adding episodes or
        // renumbering them does not move a saved position to another episode
        assertEquals(a, IptvIds.episodeId("iptv://abc/episode/4001.mp4"))
        assertEquals(a, IptvIds.episodeId("iptv://abc/iptv://abc/episode/4001.mkv"))
        assertEquals(a, IptvIds.episodeId("iptv://abc/episode/4001"))
        // the id is the first four bytes of SHA-256 over playlist|episode|streamId (here abc|episode|4001 = 0x3a0212a8)
        assertEquals(973214376, a)
        assertEquals(expected("abc", "4001"), a)
        // large stream ids and other numeric shapes stay distinct
        val big1 = IptvIds.episodeId("iptv://abc/episode/4000000000.mp4")!!
        val big2 = IptvIds.episodeId("iptv://abc/episode/4000000001.mp4")!!
        assertTrue(big1 != big2)
        // another playlist gives another id for the same stream id
        assertTrue(a != IptvIds.episodeId("iptv://abd/episode/4001.mkv"))
        // not an IPTV episode: the engine keeps its own id (null)
        assertNull(IptvIds.episodeId("iptv://abc/movie/4001.mkv"))
        assertNull(IptvIds.episodeId("iptv://abc/series/3001"))
        assertNull(IptvIds.episodeId("https://cdn.example/series/file.mp4"))
        assertNull(IptvIds.episodeId(""))
        assertNull(IptvIds.episodeId("https://cdn.example/episode/4001.mp4"))
    }

    @Test
    fun episodeIdsDoNotCollideBetweenNeighbouringSeries() {
        // series 3001 and 3002 have neighbouring title numbers ("iptv-abc-series-3001" / "...-3002"): adding the title number to the stream id
        // made episode 90002 of series 3001 and episode 90001 of series 3002 the very same saved id
        val main3001 = "iptv-abc-series-3001".hashCode()
        val main3002 = "iptv-abc-series-3002".hashCode()
        assertEquals(main3001 + 1, main3002)
        assertEquals(main3001 + 90002, main3002 + 90001)
        val ep3001 = IptvIds.episodeId("iptv://abc/episode/90002.mkv")!!
        val ep3002 = IptvIds.episodeId("iptv://abc/episode/90001.mp4")!!
        assertTrue(ep3001 != ep3002, "series 3001 episode 90002 and series 3002 episode 90001 share a saved id")
        // the ids are SHA-256 over playlist|episode|streamId, with no title number mixed in (0xcf1d8481 and 0xc855718a)
        assertEquals(-820149119, ep3001)
        assertEquals(-933924470, ep3002)
        assertEquals(expected("abc", "90002"), ep3001)
        assertEquals(expected("abc", "90001"), ep3002)
        assertEquals(ep3001, IptvIds.episodeId("iptv://abc/episode/90002.mp4"))
        assertEquals(ep3002, IptvIds.episodeId("iptv://abc/episode/90001"))
    }
}

/** Redirects of an Xtream request: an https:// address is never sent on to http://, and the login never goes to another host */
class XtreamRedirectTest {
    private val https = "https://tv.example.com:8443/player_api.php?username=alice&password=SuperSecret1".toHttpUrl()
    private val http = "http://tv.example.com:8080/player_api.php?username=alice&password=SuperSecret1".toHttpUrl()

    @Test
    fun httpsIsNeverSentOnToPlainHttp() {
        // the downgrade, on the same host and with the login in the address: refused, with an explanation and how to allow http knowingly
        val down = "http://tv.example.com:8443/player_api.php?username=alice&password=SuperSecret1"
        assertNull(Xtream.redirectTarget(https, down))
        val refusal = Xtream.redirectRefusal(https, down)!!
        assertEquals(XtreamProblem.UnsafeRedirect, refusal.problem)
        assertTrue(refusal.message.orEmpty().contains("from https:// to an unencrypted http://"), refusal.message)
        assertTrue(refusal.message.orEmpty().contains("start the address with http://"), refusal.message)
        assertFalse(refusal.message.orEmpty().contains("SuperSecret1"), refusal.message)
        assertFalse(refusal.message.orEmpty().contains("alice"), refusal.message)
        // even a downgrade through a relative or upper-case location is the same refusal
        assertNull(Xtream.redirectTarget(https, "HTTP://tv.example.com:8443/player_api.php"))
        assertEquals(XtreamProblem.UnsafeRedirect, Xtream.redirectRefusal(https, "HTTP://tv.example.com:8443/player_api.php")?.problem)

        // same-scheme redirects on the same host are kept: a moved api folder, relative or absolute, any port on that host
        assertEquals(
            "https://tv.example.com:8443/player_api.php?username=alice&password=SuperSecret1",
            Xtream.redirectTarget(https, "/player_api.php?username=alice&password=SuperSecret1").toString(),
        )
        assertEquals("https://tv.example.com:8443/moved/player_api.php", Xtream.redirectTarget(https, "https://tv.example.com:8443/moved/player_api.php").toString())
        assertEquals("https://tv.example.com:9443/moved/player_api.php", Xtream.redirectTarget(https, "https://tv.example.com:9443/moved/player_api.php").toString())
        assertNull(Xtream.redirectRefusal(https, "/moved/player_api.php"))

        // another host is never given the login, whatever the scheme
        val other = "https://other.example/player_api.php?username=alice&password=SuperSecret1"
        assertNull(Xtream.redirectTarget(https, other))
        assertEquals(XtreamProblem.UnsafeRedirect, Xtream.redirectRefusal(https, other)?.problem)
        assertTrue(Xtream.redirectRefusal(https, other)!!.message.orEmpty().contains("another host (other.example)"))
        assertFalse(Xtream.redirectRefusal(https, other)!!.message.orEmpty().contains("SuperSecret1"))

        // nothing else is a server address; an empty location is no redirect target
        assertNull(Xtream.redirectTarget(https, "ftp://tv.example.com/file"))
        assertNull(Xtream.redirectTarget(https, "javascript:alert(1)"))
        assertNull(Xtream.redirectTarget(https, null))
        assertNull(Xtream.redirectTarget(https, "   "))
        assertNull(Xtream.redirectRefusal(https, null))
        // host names do not depend on case
        assertNotNull(Xtream.redirectTarget(https, "https://TV.Example.COM/moved"))
    }

    @Test
    fun explicitHttpStaysAllowedAndUpgradesToHttpsAreFollowed() {
        // an explicitly entered http:// login keeps working as http://, and same-scheme redirects on its host are followed
        assertEquals("http://tv.example.com:8080/moved/player_api.php", Xtream.redirectTarget(http, "/moved/player_api.php").toString())
        assertEquals("http://tv.example.com/moved/player_api.php", Xtream.redirectTarget(http, "http://tv.example.com/moved/player_api.php").toString())
        assertNull(Xtream.redirectRefusal(http, "/moved/player_api.php"))
        // an http -> https redirect is an upgrade, not a downgrade: followed (same host)
        val upgrade = "https://tv.example.com/player_api.php?username=alice&password=SuperSecret1"
        assertEquals(upgrade, Xtream.redirectTarget(http, upgrade).toString())
        assertNull(Xtream.redirectRefusal(http, upgrade))
        // from http too, another host is refused
        assertNull(Xtream.redirectTarget(http, "http://other.example/player_api.php"))
        assertEquals(XtreamProblem.UnsafeRedirect, Xtream.redirectRefusal(http, "http://other.example/player_api.php")?.problem)
    }
}

/** What an Xtream panel says about a login, and how wrong or messy answers are read */
class XtreamAccountTest {
    private val probe = IptvPlaylist("e1", "E", "http://tv.example.com:8080", "u", "p")

    private fun account(json: String, now: Long = 1_800_000_000_000L) = Xtream.parseAccount(probe, mapper.readTree(json), now)

    private fun problem(json: String, now: Long = 1_800_000_000_000L): XtreamProblem =
        assertFailsWith<XtreamException> { account(json, now) }.problem

    @Test
    fun readsAccountAndSummarisesIt() {
        val a = account(
            """{"user_info":{"username":"u","password":"p","auth":1,"status":"Active","exp_date":"1893456000","active_cons":"3","max_connections":5,"allowed_output_formats":["M3U8"," Ts "]}}""",
        )
        assertEquals("Active", a.status)
        assertEquals(1893456000000L, a.expires)
        assertEquals(3, a.active)
        assertEquals(5, a.max)
        assertEquals(listOf("m3u8", "ts"), a.formats)
        assertEquals("Active · valid until ${Xtream.day(1893456000000L)} · 3 of 5 connections in use", a.summary())
        assertTrue(a.summary().contains("3 of 5 connections"))
        // stored with the playlist and read back
        assertEquals(a.summary(), XtreamAccount.fromJson(a.toJson()).summary())
        assertEquals(a.formats, XtreamAccount.fromJson(a.toJson()).formats)
        assertEquals(a.expires, XtreamAccount.fromJson(a.toJson()).expires)

        // numbers sent as numbers, never expires as "0", missing connections
        val plain = account("""{"user_info":{"status":"Active","exp_date":0,"auth":1}}""")
        assertNull(plain.expires)
        assertNull(plain.active)
        assertNull(plain.max)
        assertEquals("Active · no end date", plain.summary())
        val noStatus = account("""{"user_info":{"auth":"1"}}""")
        assertEquals("", noStatus.status)
        // a list or null instead of an object for the formats is no formats, not a crash
        assertTrue(account("""{"user_info":{"status":"Active","allowed_output_formats":null}}""").formats.isEmpty())
        assertTrue(account("""{"user_info":{"status":"Active","allowed_output_formats":[]}}""").formats.isEmpty())
    }

    @Test
    fun explainsWrongExpiredBannedAndDisabledLogins() {
        assertEquals(XtreamProblem.WrongLogin, problem("""{"user_info":{"auth":0}}"""))
        assertEquals(XtreamProblem.WrongLogin, problem("""{"user_info":{"auth":"0"}}"""))
        assertEquals(XtreamProblem.WrongLogin, problem("""[]"""))
        assertEquals(XtreamProblem.WrongLogin, problem("""null"""))
        assertEquals(XtreamProblem.Expired, problem("""{"user_info":{"status":"Expired","auth":1,"exp_date":"1600000000"}}"""))
        assertEquals(XtreamProblem.Expired, problem("""{"user_info":{"status":"Active","auth":1,"exp_date":"1600000000"}}"""))
        assertEquals(XtreamProblem.Expired, problem("""{"user_info":{"status":"Active","auth":1,"exp_date":"2020-01-01 00:00:00"}}"""))
        assertEquals(XtreamProblem.Banned, problem("""{"user_info":{"status":"Banned","auth":1}}"""))
        for (s in listOf("Disabled", "Suspended", "Blocked", "Inactive")) {
            assertEquals(XtreamProblem.Disabled, problem("""{"user_info":{"status":"$s","auth":1}}"""), s)
        }
        assertEquals(XtreamProblem.NotXtream, problem("""{}"""))
        assertEquals(XtreamProblem.NotXtream, problem("""{"user_info":[]}"""))
        assertEquals(XtreamProblem.NotXtream, problem("""{"message":"hello"}"""))

        // a wrong login says nothing about the login that was tried
        val e = assertFailsWith<XtreamException> {
            Xtream.parseAccount(IptvPlaylist("e2", "E", "http://tv.example.com:8080", "SomeUser", "SomePass99"), mapper.readTree("""{"user_info":{"auth":0}}"""))
        }
        assertEquals(XtreamProblem.WrongLogin, e.problem)
        assertFalse(e.message.orEmpty().contains("SomePass99"), e.message)
        assertFalse(e.message.orEmpty().contains("SomeUser"), e.message)
    }

    @Test
    fun readsExpiryDatesInSeveralForms() {
        assertEquals(1893456000000L, Xtream.time("1893456000"))
        assertEquals(1893456000000L, Xtream.time("2030-01-01 00:00:00"))
        assertEquals(Instant.parse("2030-01-01T00:00:00Z").toEpochMilli(), Xtream.time("2030-01-01"))
        assertEquals(Instant.parse("2027-03-12T10:30:00Z").toEpochMilli(), Xtream.time("2027-03-12 10:30:00"))
        assertEquals(1893456000123L, Xtream.time("1893456000123"))
        assertNull(Xtream.time("0"))
        assertNull(Xtream.time("-1"))
        assertNull(Xtream.time("never"))
        assertNull(Xtream.time(""))
    }

    @Test
    fun liveExtensionFollowsAllowedFormats() {
        assertEquals("m3u8", Xtream.liveExtension(null))
        assertEquals("m3u8", Xtream.liveExtension(XtreamAccount("Active", null, null, null, emptyList())))
        assertEquals("m3u8", Xtream.liveExtension(XtreamAccount("Active", null, null, null, listOf("m3u8", "ts"))))
        assertEquals("ts", Xtream.liveExtension(XtreamAccount("Active", null, null, null, listOf("ts"))))
        assertEquals("ts", Xtream.liveExtension(XtreamAccount("Active", null, null, null, listOf("TS"))))
    }

    @Test
    fun guideTextsAreDecodedOnlyWhenTheyAreCleanlyBase64() {
        assertEquals("Evening News", Xtream.plain("RXZlbmluZyBOZXdz"))
        assertEquals("Main bulletin", Xtream.plain("TWFpbiBidWxsZXRpbg=="))
        // plain words that happen to be valid base64 are left alone
        assertEquals("News", Xtream.plain("News"))
        assertEquals("Sport", Xtream.plain("   Sport  "))
        assertNull(Xtream.plain(""))
        assertNull(Xtream.plain(null))
    }

    @Test
    fun shortGuideIsReadAndSorted() {
        val shows = Xtream.parseShortGuide(
            mapper.readTree(
                """{"epg_listings":[
                    {"title":"TGF0ZQ==","description":"TGF0ZSBzaG93","start_timestamp":"1800003600","stop_timestamp":"1800007200"},
                    {"title":"TmV3cyBhdCA2","start":"1800000000","stop":"1800003600"},
                    {"title":"","start_timestamp":"1800000000","stop_timestamp":"1800003600"},
                    {"title":"Tm8gc3RvcA==","start_timestamp":"1800000000"},
                    {"title":null,"start_timestamp":"1800000000","stop_timestamp":"1800003600"}
                ]}""",
            ),
        )
        assertEquals(listOf("News at 6", "Late"), shows.map { it.title })
        assertEquals("Late show", shows[1].desc)
        assertEquals(1800000000000L, shows[0].start)
        assertEquals(1800007200000L, shows[1].stop)
        assertTrue(Xtream.parseShortGuide(mapper.readTree("""{"epg_listings":[]}""")).isEmpty())
        assertTrue(Xtream.parseShortGuide(mapper.readTree("""{"epg_listings":false}""")).isEmpty())
        assertTrue(Xtream.parseShortGuide(null).isEmpty())
    }
}

/** Lists of the panel that are read as they come */
class XtreamRowsTest {
    private fun rows(json: String, wanted: Set<String> = setOf("stream_id", "name", "rating", "category_id", "tv_archive"), size: Int): List<Map<String, String>> {
        val out = ArrayList<Map<String, String>>()
        Xtream.readRows(json.byteInputStream(), wanted) { r -> out += HashMap(r) }
        assertEquals(size, out.size)
        return out
    }

    @Test
    fun readsListsRowByRowWithNumbersAsTextAndStructuresSkipped() {
        val json = """[
            {"stream_id":1,"name":"One","rating":7.5,"category_id":"3","nested":{"a":[1,2],"b":{"c":1}},"tags":[1,2,3],"tv_archive":1},
            {"stream_id":"2","name":"Two","rating":"8.1","category_id":4,"tv_archive":true,"other":null},
            {"stream_id":" 3 ","name":"Three","rating":null,"category_id":null,"tv_archive":false},
            {"num":4,"name":"No id"}
        ]"""
        val out = rows(json, size = 4)
        assertEquals(mapOf("stream_id" to "1", "name" to "One", "rating" to "7.5", "category_id" to "3", "tv_archive" to "1"), out[0])
        assertEquals("2", out[1]["stream_id"])
        assertEquals("8.1", out[1]["rating"])
        assertEquals("4", out[1]["category_id"])
        assertEquals("1", out[1]["tv_archive"])
        assertFalse("rating" in out[2])
        assertFalse("category_id" in out[2])
        assertEquals("0", out[2]["tv_archive"])
        assertFalse("stream_id" in out[3])
        assertEquals("No id", out[3]["name"])
    }

    @Test
    fun readsListsSentAsObjectsAndEmptyAnswers() {
        val keyed = rows("""{"10":{"stream_id":"a","name":"First"},"20":{"stream_id":"b","name":"Second"}}""", size = 2)
        assertEquals(listOf("First", "Second"), keyed.map { it["name"] })
        assertTrue(rows("""{"10":"not an object","20":["no"]}""", size = 0).isEmpty())
        assertTrue(rows("false", size = 0).isEmpty())
        assertTrue(rows("null", size = 0).isEmpty())
        assertTrue(rows("[]", size = 0).isEmpty())
        assertTrue(rows("{}", size = 0).isEmpty())
        assertTrue(rows("\"text\"", size = 0).isEmpty())
    }

    @Test
    fun aListAskedWithALoginThatNoLongerWorksIsAWrongLogin() {
        val e = assertFailsWith<XtreamException> {
            Xtream.readRows("""{"user_info":{"auth":0}}""".byteInputStream(), setOf("name")) { }
        }
        assertEquals(XtreamProblem.WrongLogin, e.problem)
        // the user_info may come after other keys
        val e2 = assertFailsWith<XtreamException> {
            Xtream.readRows("""{"10":{"name":"x"},"user_info":{"auth":0}}""".byteInputStream(), setOf("name")) { }
        }
        assertEquals(XtreamProblem.WrongLogin, e2.problem)
        // other objects that are not titles are skipped, not taken for titles
        val out = ArrayList<Map<String, String>>()
        Xtream.readRows("""{"username":"u","10":{"name":"x"},"20":{"name":"y"}}""".byteInputStream(), setOf("name")) { out += HashMap(it) }
        assertEquals(listOf("x", "y"), out.map { it["name"] })
    }
}

/** Title pages: what the provider sends about a film or a series, however it sends it */
class XtreamTitlesTest {
    private fun node(json: String) = mapper.readTree(json)

    @Test
    fun readsMovieDetailsAndFallsBackWhenPartsAreMissing() {
        val movie = XtreamTitles.movie(
            node(
                """{"info":{"movie_image":"http://img.example/dune.jpg","backdrop_path":["http://img.example/dune-b.jpg"],"plot":"A mythic journey.",
                    "year":"2021","rating":"7.8","genre":"Science Fiction, Adventure","cast":"Timothée Chalamet, Rebecca Ferguson",
                    "duration_secs":"9360","tmdb_id":"438631","youtube_trailer":"https://www.youtube.com/watch?v=n9xhJrPXop4","container_extension":"webm"},
                   "movie_data":{"stream_id":2001,"name":"Dune","container_extension":"mkv","extension":""}}""",
            ),
        )
        assertEquals("Dune", movie.name)
        assertEquals("http://img.example/dune.jpg", movie.poster)
        assertEquals("http://img.example/dune-b.jpg", movie.backdrop)
        assertEquals("A mythic journey.", movie.plot)
        assertEquals(2021, movie.year)
        assertEquals(7.8, movie.rating)
        assertEquals(listOf("Science Fiction", "Adventure"), movie.genres)
        assertEquals(listOf("Timothée Chalamet", "Rebecca Ferguson"), movie.cast)
        assertEquals(156, movie.minutes)
        assertEquals("438631", movie.tmdb)
        assertEquals("https://www.youtube.com/watch?v=n9xhJrPXop4", movie.trailer)
        // the stream's own extension (movie_data) wins over the one written with the description
        assertEquals("mkv", movie.extension)

        // half of it is false, [] or null: none of it throws
        val messy = XtreamTitles.movie(
            node("""{"info":{"movie_image":false,"backdrop_path":[],"plot":null,"year":null,"rating":"0","genre":[],"cast":null,"duration":"","tmdb_id":"0","youtube_trailer":"","container_extension":"not an extension!"},"movie_data":[]}"""),
        )
        assertNull(messy.name)
        assertNull(messy.poster)
        assertNull(messy.backdrop)
        assertNull(messy.plot)
        assertNull(messy.year)
        assertNull(messy.rating)
        assertTrue(messy.genres.isEmpty())
        assertTrue(messy.cast.isEmpty())
        assertNull(messy.minutes)
        assertNull(messy.tmdb)
        assertNull(messy.trailer)
        assertNull(messy.extension)
        // info as a list, or nothing at all
        assertNull(XtreamTitles.movie(node("""{"info":[],"movie_data":false}""")).name)
        assertNull(XtreamTitles.movie(node("""[]""")).name)
        assertNull(XtreamTitles.movie(null).name)

        // a five-point rating, a release date and a bare film name
        val five = XtreamTitles.movie(node("""{"info":{"name":"Film","rating_5based":"4.2","releaseDate":"2021-10-22","youtube_trailer":"n9xhJrPXop4","container_extension":".MP4"}}"""))
        assertEquals("Film", five.name)
        assertEquals(8.4, five.rating)
        assertEquals(2021, five.year)
        assertEquals("https://www.youtube.com/watch?v=n9xhJrPXop4", five.trailer)
        assertEquals("mp4", five.extension)
    }

    @Test
    fun readsDurationsInMinutes() {
        assertEquals(105, XtreamTitles.minutes(node("""{"duration":"01:45:00"}""")))
        assertEquals(105, XtreamTitles.minutes(node("""{"duration":"105 min"}""")))
        assertEquals(105, XtreamTitles.minutes(node("""{"duration":"105"}""")))
        assertEquals(52, XtreamTitles.minutes(node("""{"duration":"00:52:10"}""")))
        assertEquals(30, XtreamTitles.minutes(node("""{"duration_secs":"1800"}""")))
        assertEquals(30, XtreamTitles.minutes(node("""{"duration_secs":1800}""")))
        assertEquals(120, XtreamTitles.minutes(node("""{"episode_run_time":"120"}""")))
        assertNull(XtreamTitles.minutes(node("""{"duration":"0"}""")))
        assertNull(XtreamTitles.minutes(node("""{"duration":"unknown"}""")))
        assertNull(XtreamTitles.minutes(node("""{"duration":null}""")))
        assertNull(XtreamTitles.minutes(null))
    }

    @Test
    fun readsEpisodesGroupedBySeasonAsAnObject() {
        val (info, eps) = XtreamTitles.series(
            node(
                """{"seasons":[{"season_number":1,"name":"Season 1"},{"season_number":2}],
                    "info":{"name":"Dark","cover":"http://img.example/dark.jpg","plot":"A family saga","releaseDate":"2017-12-01","rating":"8.7","genre":"Drama, Mystery","cast":"Louis Hofmann, Lisa Vicari","duration":"50 min","tmdb_id":"70523","backdrop_path":["http://img.example/dark-b.jpg"]},
                    "episodes":{
                      "1":[
                        {"id":"4001","episode_num":1,"title":"Secrets","container_extension":"mkv","info":{"duration":"00:51:00","plot":"Pilot","releasedate":"2017-12-01","rating":"8.1","movie_image":"http://img.example/e1.jpg"}},
                        {"id":"4002","episode_num":"2","title":"Dark - S01E02 - Lies","container_extension":"mp4","info":{"duration_secs":2940}},
                        {"id":"4004","episode_num":2,"title":"Second Two","container_extension":"mkv"},
                        {"id":"4005","episode_num":null,"title":"Episode 5","container_extension":"mkv"}
                      ],
                      "2":[{"id":"4003","episode_num":1,"title":"Episode 1","info":[]}]
                    }}""",
            ),
        )
        assertEquals("Dark", info.name)
        assertEquals("http://img.example/dark.jpg", info.poster)
        assertEquals("http://img.example/dark-b.jpg", info.backdrop)
        assertEquals("A family saga", info.plot)
        assertEquals(2017, info.year)
        assertEquals(8.7, info.rating)
        assertEquals(listOf("Drama", "Mystery"), info.genres)
        assertEquals(listOf("Louis Hofmann", "Lisa Vicari"), info.cast)
        assertEquals(50, info.minutes)
        assertEquals("70523", info.tmdb)

        // in season, then episode order; a duplicate number and a missing one get numbers of their own so that nothing is dropped
        assertEquals(listOf("4001", "4002", "4004", "4005", "4003"), eps.map { it.id })
        assertEquals(listOf(1, 1, 1, 1, 2), eps.map { it.season })
        assertEquals(listOf(1, 2, 3, 4, 1), eps.map { it.number })
        assertEquals(listOf("Secrets", "Lies", "Second Two", null, null), eps.map { it.name })
        assertEquals(listOf("mkv", "mp4", "mkv", "mkv", null), eps.map { it.extension })
        assertEquals("http://img.example/e1.jpg", eps[0].picture)
        assertEquals("Pilot", eps[0].plot)
        assertEquals(51, eps[0].minutes)
        assertEquals(49, eps[1].minutes)
        assertEquals(8.1, eps[0].rating)
        assertEquals("2017-12-01", eps[0].date)
        assertNull(eps[2].picture)
        assertNull(eps[2].rating)
        assertNull(eps[4].plot)
    }

    @Test
    fun readsEpisodesAsAListOfListsOrOneList() {
        val listOfLists = XtreamTitles.series(
            node(
                """{"seasons":[{"season_number":3}],
                    "info":{"name":"Show"},
                    "episodes":[
                      [{"id":"1","episode_num":1,"title":"A"},{"id":"2","episode_num":2,"title":"B"}],
                      [{"id":"3","episode_num":1,"title":"C"}]
                    ]}""",
            ),
        ).second
        // the second list has no season entry of its own: a list after the named seasons is the next season
        assertEquals(listOf("3" to 2, "1" to 3, "2" to 3), listOfLists.map { it.id to it.season })
        assertEquals(listOf(1, 1, 2), listOfLists.map { it.number })

        val oneList = XtreamTitles.series(
            node("""{"info":{"name":"Show"},"episodes":[{"id":"1","episode_num":1,"season":2,"title":"Two"},{"id":"2","episode_num":1,"title":"One"}]}"""),
        ).second
        assertEquals(listOf("2" to 1, "1" to 2), oneList.map { it.id to it.season })

        // a season keyed "0" or "Special" goes to season 1; missing or false episodes are no episodes
        assertEquals(listOf(1), XtreamTitles.series(node("""{"info":{},"episodes":{"Special":[{"id":"9","name":"Pilot"}]}}""")).second.map { it.season })
        assertTrue(XtreamTitles.series(node("""{"info":{},"episodes":false}""")).second.isEmpty())
        assertTrue(XtreamTitles.series(node("""{"info":{},"episodes":[]}""")).second.isEmpty())
        assertTrue(XtreamTitles.series(node("""{"info":{},"episodes":null}""")).second.isEmpty())
        assertTrue(XtreamTitles.series(node("""{"info":[]}""")).second.isEmpty())

        // an episode without an id cannot be played: it is left out, not an empty page
        assertTrue(XtreamTitles.series(node("""{"info":{},"episodes":{"1":[{"episode_num":1,"title":"No id"}]}}""")).second.isEmpty())
    }

    @Test
    fun readsEpisodesThatOnlyCarryStreamIdInAFlatListOrByObject() {
        // a flat list of episodes, each with stream_id instead of id and its own season
        val flat = XtreamTitles.series(
            node(
                """{"info":{"name":"Show"},"episodes":[
                    {"stream_id":5101,"episode_num":1,"season":1,"title":"Flat One","container_extension":"mkv"},
                    {"stream_id":"5102","episode_num":2,"season":1,"title":"Flat Two","container_extension":"mp4"},
                    {"stream_id":5103,"episode_num":1,"season":2,"title":"Flat Three"}
                ]}""",
            ),
        ).second
        assertEquals(listOf("5101", "5102", "5103"), flat.map { it.id })
        assertEquals(listOf(1, 1, 2), flat.map { it.season })
        assertEquals(listOf(1, 2, 1), flat.map { it.number })
        assertEquals(listOf("mkv", "mp4", null), flat.map { it.extension })

        // grouped by season, episodes carrying only stream_id; where both are sent "id" is used
        val grouped = XtreamTitles.series(
            node(
                """{"info":{},"episodes":{
                    "1":[{"stream_id":6001,"episode_num":1,"title":"A","info":{}},{"stream_id":"6002","episode_num":2,"title":"B"}],
                    "2":[{"id":6003,"stream_id":6100,"episode_num":1,"title":"C"}]
                }}""",
            ),
        ).second
        assertEquals(listOf("6001", "6002", "6003"), grouped.map { it.id })
        assertEquals(listOf(1, 1, 2), grouped.map { it.season })

        // a flat list mixing episodes with both fields and ones with only id keeps every episode
        val mixed = XtreamTitles.series(
            node("""{"info":{},"episodes":[{"id":7001,"stream_id":7101,"episode_num":1,"title":"One"},{"stream_id":7002,"episode_num":2,"title":"Two"}]}"""),
        ).second
        assertEquals(listOf("7001", "7002"), mixed.map { it.id })

        // objects that are neither episodes nor containers of episodes are still left alone
        assertTrue(XtreamTitles.series(node("""{"info":{},"episodes":{"1":[{"foo":"bar"},{"episode_num":1,"title":"No id"}]}}""")).second.isEmpty())
        assertTrue(XtreamTitles.series(node("""{"info":{},"episodes":{"1":{"name":"Not an episode"}}}""")).second.isEmpty())
    }

    @Test
    fun episodeNamesKeepOnlyWhatThePageDoesNotWriteItself() {
        assertEquals("Lies", XtreamTitles.episodeName("Dark - S01E02 - Lies", 2))
        assertEquals("Pilot", XtreamTitles.episodeName("Show.S02E10.Pilot", 10))
        assertEquals("The Beginning", XtreamTitles.episodeName("S1 E1 The Beginning", 1))
        assertNull(XtreamTitles.episodeName("Episode 2", 2))
        assertNull(XtreamTitles.episodeName("Episode 5", 4))
        assertNull(XtreamTitles.episodeName("2", 2))
        assertEquals("Part Two", XtreamTitles.episodeName("Part Two", 2))
        assertNull(XtreamTitles.episodeName("Dark - S01E02 - ", 2))
        assertNull(XtreamTitles.episodeName(null, 1))
    }
}

/** The film and series lists kept on disk */
class XtreamCatalogTest {
    private fun tempDir() = Files.createTempDirectory("xtream-cat").toFile().also { it.deleteOnExit() }

    private fun row(id: String, name: String, cat: String, extra: Map<String, String> = emptyMap()) =
        mapOf("stream_id" to id, "name" to name, "category_id" to cat, "container_extension" to "mkv", "stream_icon" to "http://img/$id.jpg") + extra

    private fun build(dir: File, kind: XtreamKind = XtreamKind.Movies, cats: List<Pair<String, String>>, rows: List<Map<String, String>>, at: Long = 1000L): XtreamCatalog =
        runBlocking { XtreamCatalog.write(File(dir, "${kind.name}-$at.list"), kind, cats, at) { emit -> rows.forEach { emit(it) } } }

    @Test
    fun cataloguePagesAreBoundedAndOrdered() {
        val dir = tempDir()
        val cats = listOf("1" to "Action", "2" to "Drama", "3" to "Drama", "4" to "Empty")
        val rows = ArrayList<Map<String, String>>()
        for (i in 1..70) rows += row("$i", "Action Film $i", "1", if (i >= 68) mapOf("added" to "${i * 100}") else emptyMap())
        for (i in 1..5) rows += row("${100 + i}", "Drama Film $i", "2")
        for (i in 1..2) rows += row("${200 + i}", "Drama Two $i", "3")
        for (i in 1..3) rows += row("${300 + i}", "Loose $i", "9")
        rows += mapOf("name" to "No id", "category_id" to "1")
        rows += mapOf("stream_id" to "900", "category_id" to "1")
        val file = File(dir, "Movies-1000.list")
        val cat = build(dir, cats = cats, rows = rows)

        assertEquals(80, cat.total)
        // "Recently added" first (when there are more titles than one page), then the provider's categories in order; a repeated name is told apart
        assertEquals(listOf("Recently added", "Action", "Drama", "Drama (2)", "Other"), cat.rows.map { it.name })
        assertEquals(listOf(3, 70, 5, 2, 3), cat.rows.map { it.count })
        assertEquals(listOf("70", "69", "68"), cat.page("Recently added", 1).map { it.id })
        assertFalse(cat.hasNext("Recently added", 1))

        // the first page holds 30, the second the rest
        assertEquals((1..30).map { "$it" }, cat.page("Action", 1).map { it.id })
        assertTrue(cat.hasNext("Action", 1))
        assertEquals((31..70).map { "$it" }, cat.page("Action", 2).map { it.id })
        assertFalse(cat.hasNext("Action", 2))
        assertTrue(cat.page("Action", 3).isEmpty())
        assertTrue(cat.page("No Such Row", 1).isEmpty())

        val small = cat.page("Drama", 1)
        assertEquals(5, small.size)
        assertFalse(cat.hasNext("Drama", 1))
        assertEquals("http://img/101.jpg", small.first().picture)
        assertEquals("mkv", small.first().extension)
        assertEquals("Drama Film 1", small.first().name)

        // a film is found by its id, and what the card needs comes with it
        val dune = build(dir, cats = listOf("1" to "Action"), rows = listOf(row("7", "Dune (2021)", "1", mapOf("rating" to "8.1", "added" to "5"))), at = 2000L)
        val d = dune.find("7")!!
        assertEquals("Dune (2021)", d.name)
        assertEquals(8.1, d.rating)
        assertEquals(2021, d.year)
        assertNull(dune.find("8"))

        // the same list read from disk again after a restart
        val opened = XtreamCatalog.open(file)!!
        assertEquals(cat.total, opened.total)
        assertEquals(cat.rows.map { listOf(it.name, it.count, it.recent) }, opened.rows.map { listOf(it.name, it.count, it.recent) })
        assertEquals(cat.page("Action", 2).map { it.id }, opened.page("Action", 2).map { it.id })
        assertEquals("70", opened.find("70")?.id)
        assertEquals(1000L, opened.at)
    }

    @Test
    fun aShortCatalogueHasNoRecentlyAddedRow() {
        val dir = tempDir()
        val rows = (1..30).map { row("$it", "Film $it", "1", mapOf("added" to "$it")) }
        val cat = build(dir, cats = listOf("1" to "Action"), rows = rows)
        assertEquals(listOf("Action"), cat.rows.map { it.name })
        assertEquals(30, cat.page("Action", 1).size)
        assertTrue(build(dir, cats = listOf("1" to "Action"), rows = rows.take(29) + row("x", "Extra", "1", mapOf("added" to "99"))).rows.none { it.recent })
    }

    @Test
    fun catalogueCleansMessyTitles() {
        val dir = tempDir()
        val rows = listOf(
            mapOf("stream_id" to "1", "name" to "Tab\there\nand\u0000there", "category_id" to "1", "stream_icon" to "not a url", "rating" to "11", "container_extension" to "MKV"),
            mapOf("stream_id" to "2", "name" to "Dune (2021)", "category_id" to "1", "rating" to " 7.5 ", "stream_icon" to "https://img.example/d.jpg"),
            mapOf("stream_id" to "3", "name" to "Blade Runner 2049", "category_id" to "1", "rating" to "abc"),
            mapOf("stream_id" to "4", "name" to "Dune - 1984", "category_id" to "1"),
            mapOf("stream_id" to "5", "name" to "Dune [2021]", "category_id" to "1"),
            mapOf("stream_id" to "6", "name" to "No year 2150", "category_id" to "1"),
        )
        val cat = build(dir, cats = listOf("1" to "Action"), rows = rows)
        val items = cat.page("Action", 1).associateBy { it.id }
        assertEquals("Tab here and there", items["1"]?.name)
        assertNull(items["1"]?.picture)
        assertNull(items["1"]?.rating)
        assertEquals("mkv", items["1"]?.extension)
        assertEquals(7.5, items["2"]?.rating)
        assertEquals(2021, items["2"]?.year)
        assertEquals("https://img.example/d.jpg", items["2"]?.picture)
        assertNull(items["3"]?.year)
        assertNull(items["3"]?.rating)
        assertEquals(1984, items["4"]?.year)
        assertEquals(2021, items["5"]?.year)
        assertNull(items["6"]?.year)
    }

    @Test
    fun catalogueSearchFindsWordsAndIsBounded() {
        val dir = tempDir()
        val names = listOf("The Dune", "Dune", "Dune Part Two", "Part Dune", "Dune (2021)", "Blade Runner 2049")
        val rows = names.mapIndexed { i, n -> row("${i + 1}", n, "1") }
        val cat = build(dir, cats = listOf("1" to "Action"), rows = rows)

        // every word must be in the name, in any order and any case; those that start with what was typed come first
        assertEquals(listOf("Dune", "Dune Part Two", "Dune (2021)", "The Dune", "Part Dune"), cat.search("dune", 10).map { it.name })
        assertEquals(listOf("Dune Part Two", "Part Dune"), cat.search("dune part", 10).map { it.name })
        assertEquals(listOf("Dune Part Two", "Part Dune"), cat.search("  PART   dune ", 10).map { it.name })
        assertEquals(listOf("Dune", "Dune Part Two"), cat.search("DUNE", 2).map { it.name })
        assertEquals(listOf("Dune Part Two"), cat.search("two", 10).map { it.name })
        assertTrue(cat.search("", 10).isEmpty())
        assertTrue(cat.search("   ", 10).isEmpty())
        assertTrue(cat.search("zzz", 10).isEmpty())
        // the search looks at the name, not at the picture address or the id
        assertTrue(cat.search("http", 10).isEmpty())
    }

    @Test
    fun catalogueHandlesLargeListsBoundedly() {
        val dir = tempDir()
        val cats = (1..200).map { "$it" to "Genre $it" }
        val rows = ArrayList<Map<String, String>>(20_000)
        for (g in 1..200) for (k in 1..100) {
            val id = "${(g - 1) * 100 + k}"
            rows += row(id, if (k % 10 == 0) "Dune $id" else "Movie $id", "$g")
        }
        val file = File(dir, "Movies-5000.list")
        val cat = runBlocking { XtreamCatalog.write(file, XtreamKind.Movies, cats, 5000L) { emit -> rows.forEach { emit(it) } } }
        assertEquals(20_000, cat.total)
        assertEquals(200, cat.rows.size)
        assertEquals(30, cat.page("Genre 1", 1).size)
        assertEquals("Movie 1", cat.page("Genre 1", 1).first().name)
        // a whole category is reached page by page: 30 + 70
        val all = cat.page("Genre 100", 1) + cat.page("Genre 100", 2)
        assertEquals(100, all.size)
        assertEquals(100, all.map { it.id }.distinct().size)
        assertTrue(cat.page("Genre 100", 3).isEmpty())
        assertEquals("Dune 9900", cat.find("9900")?.name)
        assertEquals("Movie 9999", cat.find("9999")?.name)
        // search over 20,000 titles still returns no more than asked for
        val hits = cat.search("dune", 200)
        assertEquals(200, hits.size)
        assertTrue(hits.all { it.name.startsWith("Dune ") })
        assertEquals(200, hits.map { it.id }.distinct().size)
        assertEquals(listOf("Dune 12340"), cat.search("dune 12340", 50).map { it.name })

        // read back from disk: index and pages are the same, in a few milliseconds, not a second pass over the list in memory
        val opened = XtreamCatalog.open(file)!!
        assertEquals(cat.rows.size, opened.rows.size)
        assertEquals(all.map { it.id }, opened.page("Genre 100", 1).map { it.id } + opened.page("Genre 100", 2).map { it.id })
        assertEquals("Dune 9900", opened.find("9900")?.name)
        // a file that is not a list is refused, not misread
        val junk = File(dir, "junk.list").apply { writeText("not a catalogue") }
        assertNull(XtreamCatalog.open(junk))
        assertNull(XtreamCatalog.open(File(dir, "missing.list")))
    }

    @Test
    fun aCatalogueWhoseFileWasRetiredReadsOnFromTheListThatTookItsPlace() {
        val dir = tempDir()
        val rowsA = (1..5).map { row("$it", "Old $it", "1") } + row("101", "Old Extra", "2")
        val rowsB = (1..4).map { row("${200 + it}", "New ${200 + it}", "1") } + row("301", "New Dune", "2")
        val fileA = File(dir, "Movies-1000.list")
        val fileB = File(dir, "Movies-2000.list")
        val a = build(dir, cats = listOf("1" to "Action", "2" to "Drama"), rows = rowsA)
        val b = runBlocking { XtreamCatalog.write(fileB, XtreamKind.Movies, listOf("1" to "Action", "2" to "Drama"), 2000L) { emit -> rowsB.forEach { emit(it) } } }
        // the renewal published the new list and deleted the file of the old one
        a.renewed = { b }
        assertTrue(fileA.delete())
        // a reader that still holds the old catalogue goes on with the list that took over: pages, search and lookup alike
        assertEquals(listOf("New 201", "New 202", "New 203", "New 204"), a.page("Action", 1).map { it.name })
        assertEquals("New Dune", a.find("301")?.name)
        assertNull(a.find("1"))
        assertEquals(listOf("New Dune"), a.search("dune", 10).map { it.name })
        assertTrue(a.hasNext("Action", 1).not())
        // once the playlist is gone too, there is nothing left to read: empty answers, no exception
        a.renewed = { null }
        assertTrue(a.page("Action", 1).isEmpty())
        assertNull(a.find("301"))
        assertTrue(a.search("dune", 10).isEmpty())
    }
}
