package com.lagradost.desktop.iptv

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.screens.player.PlayerSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.awt.EventQueue
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExtensionLiveTvTest {
    private val registered = mutableListOf<MainAPI>()

    private class Station(path: String) : MainAPI() {
        override var name = "Live TV test provider"
        override var mainUrl = "https://catalog.example.test"
        override val supportedTypes = setOf(TvType.Live, TvType.Movie)
        override val hasMainPage = true
        override val mainPage = mainPageOf("news" to "News", "broken" to "Broken", "sport" to "Sport")
        val loads = mutableListOf<String>()
        val links = mutableListOf<String>()

        init { sourcePlugin = path }

        override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse = when (request.data) {
            "news" -> {
                val channel = newLiveSearchResponse("Station $page", "$mainUrl/live/$page") { posterUrl = "$mainUrl/logo.png" }
                newHomePageResponse(request, listOf(channel, channel, newMovieSearchResponse("Film", "$mainUrl/movie/1")), hasNext = page == 1)
            }
            // This shelf starts with the same channel as News but has a distinct second page.
            "sport" -> if (page == 1) {
                newHomePageResponse(request, listOf(newLiveSearchResponse("Station 1", "$mainUrl/live/1")), hasNext = true)
            } else {
                newHomePageResponse(request, listOf(newLiveSearchResponse("Sports", "$mainUrl/live/sport")), hasNext = false)
            }
            else -> error("Synthetic failing shelf")
        }

        override suspend fun load(url: String) =
            newLiveStreamLoadResponse("Live station", url, "${url.substringAfterLast('/')}/${loads.size + 1}").also { loads += url }

        override suspend fun loadLinks(
            data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
        ): Boolean {
            links += data
            callback(newExtractorLink(name, "Live", "https://media.example.test/$data.m3u8", ExtractorLinkType.M3U8))
            return true
        }
    }

    @BeforeTest
    fun boot() {
        if (!AndroidRuntime.isInitialized) DesktopBootstrap.init(Files.createTempDirectory("extension-live-tv").toFile())
    }

    @AfterTest
    fun clear() {
        ExtensionLiveTv.installed(registered).forEach { ExtensionLiveTv.setEnabled(it, true) }
        APIHolder.allProviders.removeAll(registered.toSet())
    }

    private fun register(provider: MainAPI): ExtensionLiveProvider {
        registered += provider
        APIHolder.allProviders.add(provider)
        return ExtensionLiveTv.installed(listOf(provider)).single()
    }

    @Test
    fun mixedShelvesKeepOnlyLiveCardsAndFailedShelvesDoNotDiscardUsableChannels() = runBlocking {
        val provider = Station("mixed-live-tv.cs3")
        val movieOnly = object : MainAPI() {
            override val supportedTypes = setOf(TvType.Movie)
            init { sourcePlugin = "movie-only.cs3" }
        }
        val uninstalled = Station("uninstalled.cs3").apply { sourcePlugin = null }
        val eligible = ExtensionLiveTv.installed(listOf(movieOnly, provider, uninstalled, IptvApi("fixture", "Playlist")))
        assertEquals(listOf(provider), eligible.map { it.api })

        val catalog = ExtensionLiveTv.read(eligible.single())
        assertTrue(catalog.incomplete)
        assertEquals(listOf("Station 1", "Station 2", "Sports"), catalog.channels.map { it.card.name })
        assertEquals(listOf("News", "News", "Sport"), catalog.channels.map { it.category })
        assertEquals("${provider.mainUrl}/logo.png", catalog.channels.first().card.posterUrl)
        assertTrue(provider.loads.isEmpty())
        assertTrue(provider.links.isEmpty())
    }

    @Test
    fun tuneOnlyResolvesPickedChannelAndNeverReusesAnOldPageOrLink() = runBlocking {
        val api = Station("dynamic-live-tv.cs3")
        val provider = register(api)
        val sameName = Station("other-live-tv.cs3")
        register(sameName)
        val listing = ExtensionLiveTv.Queue(provider, ExtensionLiveTv.read(provider).channels, 0)
        assertEquals("Sports", listing.episode(2).name)
        assertTrue(api.loads.isEmpty())
        val picked = listing.at(2)
        assertTrue(picked.hasPrev)
        assertFalse(picked.hasNext)

        repeat(2) { index ->
            val generator = assertNotNull(picked.tune())
            assertFalse(generator.hasCache)
            assertEquals(picked, generator.liveQueue)
            assertEquals(listOf("Sports"), generator.videos.map { it.name })
            val urls = mutableListOf<String>()
            assertTrue(generator.generateLinks(false, setOf(ExtractorLinkType.M3U8), { link -> urls += link.first!!.url }, {}, 0, false))
            assertEquals(listOf("https://media.example.test/sport/${index + 1}.m3u8"), urls)
        }
        assertEquals(List(2) { "${api.mainUrl}/live/sport" }, api.loads)
        assertEquals(listOf("sport/1", "sport/2"), api.links)
        assertTrue(sameName.loads.isEmpty())
        assertTrue(sameName.links.isEmpty())

        ExtensionLiveTv.setEnabled(provider, false)
        val replacement = register(Station("dynamic-live-tv.cs3"))
        assertTrue(replacement.key in ExtensionLiveTv.disabled())
        assertFalse(ExtensionLiveTv.installed(listOf(sameName)).single().key in ExtensionLiveTv.disabled())
        assertNull(picked.tune())
        ExtensionLiveTv.setEnabled(replacement, true)
        APIHolder.allProviders.remove(api)
        assertNull(picked.tune(), "A stale card cannot tune through a replaced plugin instance")
    }

    @Test
    fun playerCanSkipAnOutstandingTuneAndLoadsOnlyTheLatestChannelsLinks() = runBlocking {
        val slowStarted = CompletableDeferred<Unit>()
        val slowCancelled = CompletableDeferred<Unit>()
        val played = CompletableDeferred<String>()
        val api = object : MainAPI() {
            override var name = "Rapid zap fixture"
            override var mainUrl = "https://zap.example.test"
            override val supportedTypes = setOf(TvType.Live)

            init { sourcePlugin = "rapid-zap-fixture.cs3" }

            override suspend fun load(url: String): com.lagradost.cloudstream3.LoadResponse {
                if (url.endsWith("/slow")) {
                    slowStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        slowCancelled.complete(Unit)
                    }
                }
                return newLiveStreamLoadResponse(name, url, url.substringAfterLast('/'))
            }

            override suspend fun loadLinks(
                data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
            ): Boolean {
                if (data != "first") played.complete(data)
                return false // No native player or network needed to exercise the real session.
            }
        }
        val provider = register(api)
        val channels = listOf("first", "slow", "last").map {
            ExtensionLiveTv.Channel(api.newLiveSearchResponse(it, "${api.mainUrl}/$it"), "News")
        }
        val first = assertNotNull(ExtensionLiveTv.Queue(provider, channels, 0).tune())
        val vm = PlayerGeneratorViewModel()
        lateinit var session: PlayerSession
        EventQueue.invokeAndWait { session = PlayerSession(vm, first, 0, SyncViewModel(), null, exit = {}) }
        try {
            EventQueue.invokeAndWait { session.nextEpisode() }
            withTimeout(5_000) { slowStarted.await() }
            EventQueue.invokeAndWait { session.nextEpisode() }
            withTimeout(5_000) {
                slowCancelled.await()
                assertEquals("last", played.await())
                while (vm.isLoadingLinks) delay(10)
            }
            EventQueue.invokeAndWait {
                assertEquals("last", session.episodes().single { it.current }.episode.name)
                assertTrue(session.hasPrev)
                assertFalse(session.hasNext)
            }
        } finally {
            EventQueue.invokeAndWait { session.release() }
        }
    }
}
