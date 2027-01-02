package com.lagradost.desktop.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.core.Kids
import com.lagradost.desktop.core.LocalNavEntry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.core.rememberEntryState
import com.lagradost.desktop.iptv.Channels
import com.lagradost.desktop.iptv.ExtensionLiveProvider
import com.lagradost.desktop.iptv.ExtensionLiveTv
import com.lagradost.desktop.iptv.IptvApi
import com.lagradost.desktop.iptv.IptvPlaylist
import com.lagradost.desktop.iptv.IptvPlaylists
import com.lagradost.desktop.net.ActiveProviders
import com.lagradost.desktop.net.PluginLoadState
import com.lagradost.desktop.tv.TvCursor
import com.lagradost.desktop.tv.TvLine
import com.lagradost.desktop.ui.components.RemoteImage
import com.lagradost.desktop.ui.fluent.Chip
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.PageHeader
import com.lagradost.desktop.ui.screens.home.openCard
import com.lagradost.desktop.ui.shell.LocalDockInset
import com.lagradost.desktop.ui.shell.TopBarHeight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

// A group literally named "all" is different from the All control.
internal const val TV_LIVE_GROUP_ALL = "\u0000all"
internal fun tvLiveGroupKey(group: String): String = "g:$group"
internal fun tvLiveGroupOf(key: String?): String? = if (key == null || key == TV_LIVE_GROUP_ALL) null else key.removePrefix("g:")

private const val SETTINGS = "settings"
private const val REFRESH = "refresh"
private const val FILTERS = "groups"
private const val GRID = "channels"

internal class Channel(
    val id: String,
    val card: SearchResponse,
    val category: String,
    val provider: String,
    val queue: ExtensionLiveTv.Queue? = null,
)

internal class ChannelRead(val channels: List<Channel> = emptyList(), val incomplete: Boolean = false)
internal data class CompletedRead(val refresh: Int, val result: ChannelRead)
private data class SourceRead(val result: ChannelRead?, val loading: Boolean)
private data class PlaylistKey(val id: String, val name: String, val revision: Long)
private data class ExtensionKey(val provider: ExtensionLiveProvider, val profile: Int, val revision: Long)
private val playlistReads = Semaphore(4)

private suspend fun readPlaylist(playlist: IptvPlaylist, refresh: Boolean): ChannelRead = withContext(Dispatchers.IO) {
    playlistReads.withPermit {
        val api = IptvApi(playlist.id, playlist.name)
        val channels = if (refresh) Channels.refresh(playlist) else Channels.of(playlist)
        ChannelRead(channels.mapIndexed { index, channel ->
            val card = api.newLiveSearchResponse(channel.name, channel.url, fix = false) { posterUrl = channel.logo }
            Channel("p:${playlist.id}:$index:${channel.url}", card, channel.group, api.name)
        })
    }
}

private suspend fun readExtension(provider: ExtensionLiveProvider, profile: Int): ChannelRead = withContext(Dispatchers.IO) {
    val read = ExtensionLiveTv.read(provider)
    ChannelRead(read.channels.mapIndexed { index, channel ->
        Channel(
            "e:${provider.key}:${channel.card.url}", channel.card, channel.category, provider.name,
            ExtensionLiveTv.Queue(provider, read.channels, index, profile),
        )
    }, incomplete = read.incomplete)
}

/**
 * One revalidation of a source, run once per composition of the source (each time its page is entered, and when its key or refresh
 * count changes). The previous result stays in [reads] until the new one is stored, so the cards stay on the screen meanwhile.
 * `read(fresh)` receives `fresh = true` only after a Refresh press; otherwise the playlist's own TTL (`Channels`) decides whether
 * there is any network I/O.
 */
internal suspend fun revalidateRead(
    key: Any, refresh: Int, reads: MutableMap<Any, CompletedRead>, read: suspend (Boolean) -> ChannelRead,
) {
    val previous = reads[key]
    val result = try {
        read(refresh != (previous?.refresh ?: 0))
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        ChannelRead(incomplete = true)
    }
    currentCoroutineContext().ensureActive()
    reads[key] = CompletedRead(refresh, keepEarlierChannels(result, previous, refresh))
}

/**
 * What a source shows after one revalidation. An incomplete read (a failure, or an extension that stopped part way through its list) never
 * replaces a complete earlier list of the same refresh: the earlier channels stay and the source is marked incomplete. A Refresh press (a new
 * refresh count) asks for what the source has now, so its partial list is shown as it is, unless it is empty.
 */
internal fun keepEarlierChannels(result: ChannelRead, previous: CompletedRead?, refresh: Int): ChannelRead {
    if (!result.incomplete || previous == null) return result
    val earlier = previous.result
    val sameRefresh = previous.refresh == refresh
    return if (result.channels.isEmpty() || (sameRefresh && !earlier.incomplete)) {
        ChannelRead(earlier.channels, incomplete = true)
    } else {
        result
    }
}

@Composable
private fun ReadSource(
    key: Any, refresh: Int, reads: SnapshotStateMap<Any, CompletedRead>, read: suspend (Boolean) -> ChannelRead,
): SourceRead {
    val cached = reads[key]
    // Cards from an earlier visit are shown while this visit revalidates them; only a source never read before starts empty.
    var loading by remember(key, refresh) { mutableStateOf(true) }
    LaunchedEffect(key, refresh) {
        try {
            revalidateRead(key, refresh, reads, read)
        } finally {
            loading = false
        }
    }
    return SourceRead(cached?.result, loading)
}

@Composable
internal fun TvLiveTv() = LiveTvScreen(tv = true)

@Composable
internal fun rememberLiveTvProviders(refresh: Int = 0): List<ExtensionLiveProvider> {
    val plugins by PluginLoadState.state.collectAsState()
    return remember(plugins.revision, refresh) { ExtensionLiveTv.installed() }
}

@Composable
internal fun LiveTvScreen(tv: Boolean = false) {
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { IptvPlaylists.load() } }
    var refresh by rememberEntryState("live:refresh") { mutableStateOf(0) }
    val providers = rememberLiveTvProviders(refresh)
    val settingsRevisions by ExtensionLiveTv.settingsRevisions.collectAsState()
    val disabled = remember(settingsRevisions) { ExtensionLiveTv.disabled() }
    val profile = DataStoreHelper.selectedKeyIndex
    val extensions = providers.filter { it.key !in disabled && Kids.allows(it.api) }
    val playlists = IptvPlaylists.playlists.filter {
        it.enabled && it.live != false && (!Kids.active || Kids.allows(IptvApi(it.id, it.name)))
    }
    val playlistKeys = playlists.map { PlaylistKey(it.id, it.name, IptvPlaylists.revision(it.id)) }
    val extensionKeys = extensions.map { ExtensionKey(it, profile, settingsRevisions.getOrDefault(it.key, 0L)) }
    val wanted = playlistKeys + extensionKeys
    // The cards of the last read stay with this navigation entry, so re-entering Live TV shows them at once while each source
    // is revalidated. A playlist's own TTL (Channels.of) decides whether its re-entry does any I/O; Refresh forces it.
    val reads = rememberEntryState("live:reads") { mutableStateMapOf<Any, CompletedRead>() }
    LaunchedEffect(wanted) { reads.keys.retainAll(wanted.toSet()) }
    val playlistResults = playlists.mapIndexed { index, playlist ->
        val source = playlistKeys[index]
        androidx.compose.runtime.key(source) {
            ReadSource(source, refresh, reads) { fresh -> readPlaylist(playlist, fresh) }
        }
    }
    val extensionResults = extensionKeys.map { source ->
        androidx.compose.runtime.key(source) {
            ReadSource(source, refresh, reads) { readExtension(source.provider, source.profile) }
        }
    }
    val results = playlistResults + extensionResults
    val catalogs = results.map { it.result }
    val channels = remember(catalogs) { catalogs.flatMap { it?.channels.orEmpty() } }
    val loading = results.any { it.loading }
    val incomplete = catalogs.any { it?.incomplete == true }
    val groups = remember(channels) { channels.mapNotNull { it.category.takeIf(String::isNotBlank) }.distinct() }
    var group by rememberEntryState("tvlivetv:group") { mutableStateOf<String?>(null) }
    val activeGroup = group?.takeIf { it in groups }
    val shown = remember(channels, activeGroup) { if (activeGroup == null) channels else channels.filter { it.category == activeGroup } }
    val controls = remember(groups) {
        buildList {
            add(TV_LIVE_GROUP_ALL)
            add(REFRESH)
            groups.forEach { add(tvLiveGroupKey(it)) }
            add(SETTINGS)
        }
    }

    val scope = rememberCoroutineScope()
    val entry = LocalNavEntry.current
    var pending by remember { mutableStateOf<Job?>(null) }
    var tuneNote by remember { mutableStateOf<String?>(null) }
    fun open(channel: Channel) {
        pending?.cancel()
        tuneNote = null
        val queue = channel.queue
        if (queue == null) {
            openCard(channel.card) // Preserve the IPTV details page, guide and catch-up.
        } else {
            tuneNote = "Tuning ${channel.card.name}…"
            pending = scope.launch {
                val generator = try {
                    ActiveProviders.tuningLiveChannel(entry, channel.provider) { queue.tune() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (entry != null && Navigator.current !== entry) return@launch
                if (generator == null) tuneNote = "Could not tune ${channel.card.name}. Select it to try again."
                else {
                    tuneNote = null
                    Navigator.go(Route.Player(generator, 0))
                }
            }
        }
    }
    fun pickControl(id: String) {
        when (id) {
            SETTINGS -> {
                pending?.cancel()
                tuneNote = null
                Navigator.go(Route.Settings(if (tv) "iptv" else "stremio"))
            }
            REFRESH -> refresh++
            else -> group = tvLiveGroupOf(id)
        }
    }
    val subtitle = if (loading && channels.isEmpty()) null else "${channels.size} channels" + (activeGroup?.let { " · $it" } ?: "")
    val status = tuneNote ?: when {
        wanted.isEmpty() -> "Enable a live provider or add a playlist in Sources."
        loading -> "Reading sources…"
        incomplete -> "Some sources could not finish. Use Refresh to try again."
        else -> null
    }

    if (tv) {
        val cursor = rememberEntryState("tv.cursor") { TvCursor() }
        val active = LocalTvPageActive.current
        val columns = tvColumns(148.dp, 14.dp)
        val ids = remember(shown) { shown.map { it.id } }
        val lines = remember(controls, ids, columns) { listOf(TvLine(FILTERS, controls)) + gridLines(GRID, ids, columns) }
        var enterGroup by remember { mutableStateOf(false) }
        var previousLines by remember { mutableStateOf(lines) }
        fun pick(id: String) {
            pickControl(id)
            if (id != SETTINGS && id != REFRESH) enterGroup = true
        }
        SideEffect {
            val keep = cursor.item?.takeIf { cursor.row?.startsWith("$GRID:") == true && previousLines !== lines }
            cursor.sync(lines)
            if (enterGroup) {
                enterGroup = false
                ids.firstOrNull()?.let { cursor.focus("$GRID:0", it) }
            } else if (keep != null) {
                val index = ids.indexOf(keep)
                if (index >= 0) cursor.focus("$GRID:${index / columns}", keep)
            }
            previousLines = lines
        }
        TvCursorKeys(cursor, active, longOk = false, onOk = {
            val id = cursor.item ?: return@TvCursorKeys
            if (cursor.row == FILTERS) pick(id)
            else shown.getOrNull(ids.indexOf(id))?.let(::open)
        }, onMenu = { pickControl(SETTINGS) })
        Column(Modifier.fillMaxSize()) {
            TvPageHeading("Live TV", subtitle)
            TvChipRow(cursor, FILTERS, controls, active, modifier = Modifier.padding(vertical = 4.dp)) { _, id, focused ->
                val click = {
                    cursor.focus(FILTERS, id)
                    pick(id)
                }
                TvButton(controlLabel(id), focused, primary = groupSelected(id, activeGroup),
                    modifier = Modifier.clickable(role = Role.Button, onClick = click), onClick = click)
            }
            if (shown.isEmpty()) {
                TvNotice(if (loading) "Loading channels…" else "No channels", status)
            } else {
                status?.let {
                    TvText(it, size = 12.5f, color = Fluent.colors.textSecondary, maxLines = 2,
                        modifier = Modifier.padding(horizontal = TvGutter, vertical = 4.dp))
                }
                TvGrid(cursor, GRID, ids, columns, active) { index, id, focused ->
                    ChannelCard(shown[index], tv = true, focused = focused) {
                        cursor.focus("$GRID:${index / columns}", id)
                        open(shown[index])
                    }
                }
            }
        }
    } else {
        val gridState = rememberEntryState("live:desktop-grid") { androidx.compose.foundation.lazy.grid.LazyGridState() }
        Column(Modifier.fillMaxSize().padding(top = TopBarHeight)) {
            PageHeader("Live TV", Modifier.padding(start = 36.dp, end = 36.dp, top = 20.dp, bottom = 8.dp), subtitle = subtitle, icon = Icons.Tv)
            LazyRow(contentPadding = PaddingValues(horizontal = 36.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(controls, key = { it }) { id ->
                    Chip(controlLabel(id), groupSelected(id, activeGroup), { pickControl(id) })
                }
            }
            val detail = status ?: "No live channels found.".takeIf { shown.isEmpty() }
            detail?.let { FText(it, Modifier.padding(horizontal = 36.dp, vertical = 4.dp), color = Fluent.colors.textSecondary, maxLines = 2) }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(148.dp), state = gridState, modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 36.dp, end = 36.dp, top = 8.dp, bottom = 16.dp + LocalDockInset.current),
                horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                itemsIndexed(shown, key = { _, channel -> channel.id }) { _, channel ->
                    ChannelCard(channel, tv = false, focused = false) { open(channel) }
                }
            }
        }
    }
}

private fun groupSelected(id: String, group: String?): Boolean = id == (group?.let(::tvLiveGroupKey) ?: TV_LIVE_GROUP_ALL)

private fun controlLabel(id: String): String = when (id) {
    SETTINGS -> "Sources"
    REFRESH -> "Refresh"
    TV_LIVE_GROUP_ALL -> "All"
    else -> tvLiveGroupOf(id).orEmpty()
}

@Composable
private fun ChannelCard(channel: Channel, tv: Boolean, focused: Boolean, open: () -> Unit) {
    val card = channel.card
    val c = Fluent.colors
    val shape = TvCardShape
    Column(
        Modifier.fillMaxWidth().then(if (tv) Modifier.tvFocus(focused, shape, 1.04f) else Modifier)
            .clip(shape).background(if (tv) TvTokens.Panel else c.card).clickable(role = Role.Button, onClick = open)
            .testTag("live-tv-channel").padding(bottom = 8.dp),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f), contentAlignment = Alignment.Center) {
            var missingLogo by remember(card.posterUrl) { mutableStateOf(card.posterUrl.isNullOrBlank()) }
            if (missingLogo) {
                FText(card.name.take(2).uppercase(), style = Fluent.type.title, maxLines = 1, translate = false)
            } else {
                RemoteImage(card.posterUrl, card.posterHeaders, modifier = Modifier.fillMaxSize().padding(10.dp),
                    contentScale = ContentScale.Fit, onError = { missingLogo = true })
            }
        }
        Column(Modifier.padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (tv) {
                TvText(card.name, size = 13f, weight = FontWeight.SemiBold, maxLines = 1)
                TvText(channel.provider, size = 11f, color = c.textSecondary, maxLines = 1)
                if (channel.category.isNotBlank()) TvText(channel.category, size = 11f, color = c.textSecondary, maxLines = 1)
            } else {
                FText(card.name, style = Fluent.type.bodyStrong, maxLines = 1, translate = false)
                FText(channel.provider, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1, translate = false)
                if (channel.category.isNotBlank()) FText(channel.category, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1, translate = false)
            }
        }
    }
}
