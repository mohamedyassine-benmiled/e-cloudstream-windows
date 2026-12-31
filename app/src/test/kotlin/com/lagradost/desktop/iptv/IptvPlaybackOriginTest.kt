package com.lagradost.desktop.iptv

import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.net.PrivateNetworkBlockedException
import com.lagradost.desktop.net.PrivateNetworkHttp
import com.lagradost.desktop.player.ExternalPlayers
import com.lagradost.desktop.player.MpvRecorder
import com.lagradost.desktop.player.VideoProxyRouter
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class IptvPlaybackOriginTest {
    private val added = mutableListOf<String>()
    private val wrapped = mutableSetOf<String>()
    private val servers = mutableListOf<HttpServer>()
    private val local = InetAddress.getByName("127.0.0.1")
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).callTimeout(8, TimeUnit.SECONDS).build()
    private val rejected = PrivateNetworkHttp.PLAYBACK_ADDRESS_BLOCKED_STATUS

    @BeforeTest
    fun boot() {
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
            val dir = Files.createTempDirectory("iptv-origin-test").toFile().also { it.deleteOnExit() }
            DesktopBootstrap.init(if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else dir)
        }
    }

    @AfterTest
    fun close() {
        wrapped.forEach(VideoProxyRouter::cancel)
        added.forEach(IptvPlaylists::remove)
        servers.forEach { it.stop(0) }
        client.connectionPool.evictAll()
    }

    private fun server(answer: (HttpExchange) -> Unit): String {
        val server = HttpServer.create(InetSocketAddress(local, 0), 8).apply {
            createContext("/") { exchange -> exchange.use(answer) }
            start()
        }
        servers += server
        return "http://127.0.0.1:${server.address.port}"
    }

    private fun HttpExchange.respond(text: String, type: String? = null) {
        if (type != null) responseHeaders.add("Content-Type", type)
        val bytes = text.toByteArray()
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.write(bytes)
    }

    private fun HttpExchange.redirect(target: String) {
        responseHeaders.add("Location", target)
        sendResponseHeaders(302, -1)
    }

    private fun get(url: String): Pair<Int, String> =
        client.newCall(Request.Builder().url(url).build()).execute().use { it.code to it.body.string() }

    private fun wrap(link: ExtractorLink): String = VideoProxyRouter.wrap(link).also { wrapped += it }

    private suspend fun addXtream(base: String, user: String): IptvPlaylist =
        IptvPlaylists.signIn(base, user, "fixture-pass", wantedName = "Fixture $user", prefetch = false)
            .getOrThrow().playlist.also { added += it.id }

    private fun HttpExchange.panel() {
        val query = requestURI.rawQuery.orEmpty()
        val format = if ("username=fixture-ts" in query) "ts" else "m3u8"
        respond(
            when {
                "action=get_live_streams" in query -> """[{"name":"News","stream_id":12}]"""
                "action=" in query -> "[]"
                else -> """{"user_info":{"auth":1,"status":"Active","allowed_output_formats":["$format"]}}"""
            },
            "application/json"
        )
    }

    private suspend fun link(playlist: IptvPlaylist, section: IptvSection, data: String): ExtractorLink {
        val api = IptvApi(playlist.id, playlist.name + section.suffix, section)
        var link: ExtractorLink? = null
        assertTrue(api.loadLinks(data, false, {}, { link = it }))
        return assertNotNull(link)
    }

    private suspend fun live(playlist: IptvPlaylist, id: String) =
        link(playlist, IptvSection.Live, IptvAddress(playlist.id, IptvAddress.LIVE, id).toString())

    @Test
    fun builtinXtreamPlaysHlsChildrenTsAndMovieThroughGuardedLoopback() = runBlocking {
        val tsRequests = AtomicInteger()
        val base = server { ex ->
            with(ex) {
                when (requestURI.path) {
                    "/player_api.php" -> panel()
                    "/live/fixture-hls/fixture-pass/12.m3u8" -> redirect("/manifests/master.m3u8")
                    "/manifests/master.m3u8" -> respond("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=300000\nvariant.m3u8\n")
                    "/manifests/variant.m3u8" -> respond(
                        "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n#EXTINF:4,\nsegment.ts\n#EXT-X-ENDLIST\n"
                    )
                    "/manifests/key.bin" -> respond("1234567890123456")
                    "/manifests/segment.ts" -> respond("fixture-segment", "video/mp2t")
                    "/live/fixture-ts/fixture-pass/12.ts" -> {
                        tsRequests.incrementAndGet()
                        respond("fixture-ts-content", "video/mp2t")
                    }
                    "/movie/fixture-hls/fixture-pass/42.mp4" -> respond("fixture-movie-content", "video/mp4")
                    else -> sendResponseHeaders(404, -1)
                }
            }
        }
        val hls = addXtream(base, "fixture-hls")
        val liveLink = live(hls, "12")
        val playback = wrap(liveLink)
        assertFalse(playback.contains("fixture"))
        val master = get(playback)
        assertEquals(200, master.first)
        val variant = master.second.lineSequence().first { it.startsWith("http://127.0.0.1:") }
        val media = get(variant)
        assertEquals(200, media.first)
        val key = media.second.substringAfter("URI=\"").substringBefore('"')
        val segment = media.second.lineSequence().first { it.startsWith("http://127.0.0.1:") }
        assertEquals(200 to "1234567890123456", get(key))
        assertEquals(200 to "fixture-segment", get(segment))

        val ts = live(addXtream(base, "fixture-ts"), "12")
        assertEquals(200 to "fixture-ts-content", get(wrap(ts)))
        assertEquals(1, tsRequests.get(), "Live TS must open a single upstream stream")
        val movie = link(hls, IptvSection.Movies, IptvAddress(hls.id, IptvAddress.MOVIE, "42", "mp4").toString())
        val recording = MpvRecorder.prepareRecording(movie)
        val recordingAddress = assertNotNull(recording.proxied).also { wrapped += it }
        assertEquals(200 to "fixture-movie-content", get(recordingAddress))
        val externalAddress = ExternalPlayers.mpvCommand(File("mpv"), liveLink, "News").last().also { wrapped += it }
        assertFalse(externalAddress.contains("fixture"))
        assertEquals(200, get(externalAddress).first)
    }

    @Test
    fun extensionImitationAndCrossOriginRequestsStayBlocked() = runBlocking {
        val otherHits = AtomicInteger()
        val other = server { otherHits.incrementAndGet(); it.respond("wrong origin") }
        val base = server { ex ->
            with(ex) {
                when (requestURI.path) {
                    "/player_api.php" -> panel()
                    "/live/fixture-hls/fixture-pass/12.m3u8" -> respond("#EXTM3U\n#EXTINF:4,\n$other/no.ts\n")
                    "/live/fixture-hls/fixture-pass/13.m3u8" -> redirect("$other/follow.m3u8")
                    "/live/fixture-hls/fixture-pass/14.m3u8" -> respond("#EXTM3U\n#EXTINF:4,\n/go.ts\n")
                    "/go.ts" -> redirect("$other/follow.ts")
                    else -> sendResponseHeaders(404, -1)
                }
            }
        }
        val playlist = addXtream(base, "fixture-hls")
        val fromBuiltin = live(playlist, "12")
        val imitation = newExtractorLink(fromBuiltin.source, fromBuiltin.name, fromBuiltin.url, ExtractorLinkType.M3U8) {
            headers = fromBuiltin.headers
        }
        assertFalse(VideoProxyRouter.isAllowedLink(imitation))
        assertEquals(rejected, get(wrap(fromBuiltin)).first)
        assertEquals(rejected, get(wrap(live(playlist, "13"))).first)
        val segment = get(wrap(live(playlist, "14"))).second.lineSequence().first { it.startsWith("http://") }
        assertEquals(rejected, get(segment).first)
        assertEquals(0, otherHits.get())
    }

    @Test
    fun m3uExceptionFollowsTheEnabledSavedOrigin() = runBlocking {
        val other = server { it.respond("other") }
        val base = server { ex ->
            if (ex.requestURI.path == "/channels.m3u") ex.respond("#EXTM3U\n#EXTINF:-1,News\n/video.ts\n")
            else ex.respond("own-origin")
        }
        val playlist = IptvPlaylists.add("$base/channels.m3u", "Fixture M3U").getOrThrow().first.also { added += it.id }
        fun data(url: String) = IptvChannel("News", url, null, "Fixture", null, emptyMap()).toJson()
        val own = link(playlist, IptvSection.Live, data("$base/video.ts"))
        assertFalse(VideoProxyRouter.isAllowedLink(link(playlist, IptvSection.Live, data("$other/video.ts"))))
        assertFalse(VideoProxyRouter.isAllowedLink(link(playlist, IptvSection.Live, data(base.replace("http:", "https:") + "/video.ts"))))
        val address = wrap(own)
        assertEquals(200 to "own-origin", get(address))
        IptvPlaylists.setEnabled(playlist.id, false)
        assertFalse(VideoProxyRouter.isAllowedLink(own))
        assertEquals(rejected, get(address).first)
        IptvPlaylists.remove(playlist.id)
        added -= playlist.id
        assertFalse(VideoProxyRouter.isAllowedLink(own))
        assertEquals(rejected, get(address).first)
    }

    @Test
    fun guardedDnsPinsOnlyTheConfiguredPrivateHostAndRefusesPublicRebinding() {
        val base = server { it.respond("own-origin") }
        val address = base.replace("127.0.0.1", "panel.example")
        val dns = Dns { listOf(local) }
        val scope = PrivateNetworkHttp.PlaybackOrigin(address, { true }, live = true)
        val guarded = PrivateNetworkHttp.guard(client.newBuilder(), dns, scope).build()
        guarded.newCall(Request.Builder().url(address).build()).execute().use { assertEquals("own-origin", it.body.string()) }
        assertFailsWith<PrivateNetworkBlockedException> {
            guarded.newCall(Request.Builder().url(address.replace("panel.example", "alias.example")).build()).execute().close()
        }

        val public = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val calls = AtomicInteger()
        val rebinding = Dns { listOf(if (calls.getAndIncrement() == 0) public else local) }
        val publicScope = PrivateNetworkHttp.PlaybackOrigin(address, { true }, live = true)
        val publicClient = PrivateNetworkHttp.guard(client.newBuilder(), rebinding, publicScope).build()
        assertFailsWith<PrivateNetworkBlockedException> {
            publicClient.newCall(Request.Builder().url(address).build()).execute().close()
        }
    }
}
