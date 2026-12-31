package com.lagradost.desktop.iptv

import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.buildResultEpisode
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.core.Kids
import com.lagradost.desktop.net.PluginLoadState
import com.lagradost.desktop.runtime.AndroidRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Base64

/** A player channel list contains catalog metadata. Only [tune] may resolve the chosen channel. */
internal interface LiveChannelQueue {
    val size: Int
    val current: Int
    val hasNext: Boolean get() = current < size - 1
    val hasPrev: Boolean get() = current > 0
    fun at(index: Int): LiveChannelQueue
    fun episode(index: Int): ResultEpisode
    suspend fun tune(): RepoLinkGenerator?
}

internal data class ExtensionLiveProvider(val key: String, val api: MainAPI) {
    val name: String get() = api.name
}

internal object ExtensionLiveTv {
    private const val DISABLED = "desktop_live_tv_disabled_providers"
    private const val MAX_PAGES_PER_ROW = 10
    private const val MAX_CHANNELS = 10_000
    private const val CATALOG_TIMEOUT_MS = 25_000L
    private const val TUNE_TIMEOUT_MS = 25_000L
    private val requests = Semaphore(6)
    private val changes = MutableStateFlow<Map<String, Long>>(emptyMap())
    val settingsRevisions = changes.asStateFlow()

    private fun prefs() = PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)

    fun disabled(): Set<String> = if (AndroidRuntime.isInitialized) prefs().getStringSet(DISABLED, emptySet()).orEmpty() else emptySet()

    @Synchronized
    fun setEnabled(provider: ExtensionLiveProvider, enabled: Boolean) {
        val old = disabled()
        val next = if (enabled) old - provider.key else old + provider.key
        if (old == next) return
        prefs().edit().putStringSet(DISABLED, next).apply()
        changes.value = changes.value + (provider.key to (changes.value.getOrDefault(provider.key, 0L) + 1L))
    }

    fun installed(providers: List<MainAPI> = APIHolder.allProviders.toList()): List<ExtensionLiveProvider> =
        providers.mapNotNull { api ->
            val path = api.sourcePlugin?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (api is IptvApi || TvType.Live !in api.supportedTypes) return@mapNotNull null
            // Encode the path/name pair for the XML-backed preference store.
            val owner = "${PluginLoadState.normalizePath(path)}\u0000${api.name}"
            ExtensionLiveProvider(Base64.getUrlEncoder().withoutPadding().encodeToString(owner.toByteArray()), api)
        }.distinctBy { it.key }.sortedBy { it.name.lowercase() }

    private fun available(provider: ExtensionLiveProvider, profile: Int): Boolean =
        profile == DataStoreHelper.selectedKeyIndex && Kids.allows(provider.api) &&
            provider.key !in disabled() && APIHolder.allProviders.toList().any { it === provider.api }

    class Channel(val card: SearchResponse, val category: String)
    class Catalog(val channels: List<Channel>, val incomplete: Boolean)

    /**
     * Read native Home categories, retaining the first occurrence of a live address. Mixed shelves
     * are filtered by the cards' declared type. A search-only provider may expose channels for an
     * empty query; there is no separate enumeration API. Never call load/loadLinks here.
     */
    suspend fun read(provider: ExtensionLiveProvider): Catalog = withContext(Dispatchers.IO) {
        requests.withPermit {
            val api = provider.api
            val repo = APIRepository(api)
            val channels = LinkedHashMap<String, Channel>()
            var incomplete = false

            suspend fun <T> readPart(fetch: suspend () -> T): T? = try {
                fetch()
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                incomplete = true
                null
            } catch (_: Throwable) {
                incomplete = true
                null
            }

            fun addChannels(category: String, results: List<SearchResponse>, seen: MutableSet<String>): Boolean {
                var added = false
                for (card in results) {
                    if (channels.size >= MAX_CHANNELS) break
                    if (card.type == TvType.Live && card.apiName == api.name &&
                        !APIRepository.isInvalidData(card.url) && card.url.isNotBlank()
                    ) {
                        if (seen.add(card.url)) added = true
                        channels.putIfAbsent(card.url, Channel(card, category))
                    }
                }
                return added
            }

            val finished = withTimeoutOrNull(CATALOG_TIMEOUT_MS) {
                if (api.hasMainPage) {
                    // Give every category its first page before paging any one of them further.
                    val rows = api.mainPage.ifEmpty { listOf(MainPageData("", "")) }
                    val seenByRow = HashMap<MainPageData, MutableSet<String>>()
                    var remaining = rows
                    for (page in 1..MAX_PAGES_PER_ROW) {
                        if (remaining.isEmpty() || channels.size >= MAX_CHANNELS) break
                        remaining = buildList {
                            for ((index, row) in remaining.withIndex()) {
                                if (channels.size >= MAX_CHANNELS) break
                                if (api.sequentialMainPage) {
                                    if (page > 1) repo.waitForHomeDelay()
                                    else if (index > 0) delay(api.sequentialMainPageDelay)
                                }
                                val result = readPart { repo.fetchMainPage(page, row) }
                                currentCoroutineContext().ensureActive()
                                if (result == null) {
                                    incomplete = true
                                    continue
                                }
                                var added = false
                                val seen = seenByRow.getOrPut(row) { HashSet() }
                                for (shelf in result.items) {
                                    if (addChannels(shelf.name.ifBlank { row.name }, shelf.list, seen)) added = true
                                }
                                // Don't crawl VOD-only shelves or a provider repeating the same page.
                                if (added && result.hasNext) add(row)
                            }
                        }
                    }
                } else {
                    val seen = HashSet<String>()
                    for (page in 1..MAX_PAGES_PER_ROW) {
                        // APIRepository.search skips empty queries for the interactive search screen.
                        val result = readPart { api.search("", page) } ?: break
                        if (!addChannels("", result.items, seen) || !result.hasNext || channels.size >= MAX_CHANNELS) break
                    }
                }
                true
            }
            Catalog(channels.values.toList(), incomplete || finished == null)
        }
    }

    class Queue(
        private val provider: ExtensionLiveProvider,
        private val channels: List<Channel>,
        override val current: Int,
        private val profile: Int = DataStoreHelper.selectedKeyIndex,
    ) : LiveChannelQueue {
        override val size: Int get() = channels.size
        override fun at(index: Int) = Queue(provider, channels, index, profile)
        override fun episode(index: Int): ResultEpisode = episode(index, "")

        private fun episode(index: Int, data: String): ResultEpisode {
            val card = channels[index].card
            val id = "${provider.key}|${card.url}".hashCode()
            return buildResultEpisode(
                headerName = card.name, name = card.name, poster = card.posterUrl, episode = index + 1,
                seasonIndex = null, season = null, data = data, apiName = provider.name, id = id,
                index = index, tvType = TvType.Live, parentId = id,
            )
        }

        override suspend fun tune(): RepoLinkGenerator? = withContext(Dispatchers.IO) {
            if (!available(provider, profile)) return@withContext null
            val channel = channels.getOrNull(current) ?: return@withContext null
            val page = withTimeoutOrNull(TUNE_TIMEOUT_MS) {
                APIRepository(provider.api).loadFresh(channel.card.url)
            } ?: return@withContext null
            val data = when (page) {
                is LiveStreamLoadResponse -> page.dataUrl
                is MovieLoadResponse -> page.dataUrl
                else -> return@withContext null
            }
            if (page.apiName != provider.name || APIRepository.isInvalidData(data) || data.isBlank() || !available(provider, profile)) {
                return@withContext null
            }
            RepoLinkGenerator(listOf(episode(current, data)), page, this@Queue) {
                provider.api.takeIf { available(provider, profile) }
            }
        }
    }
}
