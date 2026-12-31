package com.lagradost.desktop.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.border
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.download.DownloadViewModel
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.ui.settings.extensions.ExtensionsViewModel
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.utils.DOWNLOAD_EPISODE_CACHE
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStore.getFolderName
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.core.Tab
import com.lagradost.desktop.core.appVm
import com.lagradost.desktop.core.ioTask
import com.lagradost.desktop.core.observeAsState
import com.lagradost.desktop.core.rememberEntryState
import com.lagradost.desktop.iptv.Channels
import com.lagradost.desktop.iptv.IptvPlaylists
import com.lagradost.desktop.tv.TvCursor
import com.lagradost.desktop.tv.TvInput
import com.lagradost.desktop.tv.TvKey
import com.lagradost.desktop.tv.TvLayer
import com.lagradost.desktop.tv.TvLine
import com.lagradost.desktop.tv.TvMove
import com.lagradost.desktop.ui.components.RemoteImage
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.watchedFraction
import com.lagradost.desktop.ui.screens.home.openCard
import com.lagradost.desktop.ui.screens.home.playCard
import com.lagradost.desktop.ui.screens.home.resumeSubtitle
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File

/** A heading of a page: its title and a line about it */
@Composable
internal fun TvPageHeading(title: String, subtitle: String? = null) {
    Column(Modifier.fillMaxWidth().padding(start = TvGutter, end = TvGutter, top = 4.dp, bottom = 6.dp)) {
        TvText(title, size = 26f, heading = true, weight = FontWeight.Bold, maxLines = 1, lineHeight = 32f)
        if (!subtitle.isNullOrBlank()) TvText(subtitle, size = 12.5f, color = Fluent.colors.textSecondary, maxLines = 1)
    }
}

/** A plain text button of a TV page, focusable by the cursor */
@Composable
internal fun TvButton(label: String, focused: Boolean, primary: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = Fluent.colors
    Box(
        modifier.height(38.dp).tvFocus(focused, RoundedCornerShape(8.dp), 1.05f).clip(RoundedCornerShape(8.dp))
            .background(if (focused) c.button else if (primary) c.button.copy(alpha = 0.75f) else Color(0xFF2B2B2B))
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        TvText(label, size = 13.5f, weight = if (focused || primary) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, softWrap = false, color = if (focused || primary) c.onButton else Color(0xE6FFFFFF))
    }
}

/** A key handler shared by the pages that are a single cursor over lines: moves, OK, long OK (Menu), and Up at the top hands over to the navigation */
@Composable
internal fun TvCursorKeys(
    cursor: TvCursor,
    active: Boolean,
    longOk: Boolean,
    enabled: Boolean = true,
    onOk: () -> Unit,
    onMenu: (() -> Unit)? = null,
    onText: ((String) -> Boolean)? = null,
    onBackspace: (() -> Boolean)? = null,
    onBack: (() -> Boolean)? = null,
) {
    TvLayer(TvInput.PAGE, enabled = active && enabled, longOk = { longOk && onMenu != null }, onText = onText, onBackspace = onBackspace) { press ->
        when (press.key) {
            TvKey.Up, TvKey.Down, TvKey.Left, TvKey.Right -> {
                val k = press.key.move!!
                if (cursor.move(k)) true
                else if (k == TvMove.Up && cursor.rowIndex == 0) { TvNav.focus(tvNavSelected()); true }
                else false
            }
            TvKey.Ok -> { onOk(); true }
            TvKey.Menu -> { if (onMenu != null) { onMenu(); true } else false }
            TvKey.Back -> onBack?.invoke() ?: false
            else -> false
        }
    }
}

/** Number of poster cards that fit in a row at the width of the window */
@Composable
internal fun tvColumns(itemWidth: androidx.compose.ui.unit.Dp = 112.dp, spacing: androidx.compose.ui.unit.Dp = 14.dp): Int {
    val w = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width
    val d = androidx.compose.ui.platform.LocalDensity.current
    return with(d) { ((w.toDp() - TvGutter * 2 + spacing) / (itemWidth + spacing)).toInt().coerceIn(2, 7) }
}

/** A poster card of a grid (title under a 2:3 picture, focus ring) */
@Composable
internal fun TvPosterGridCard(card: SearchResponse, focused: Boolean, subtitle: String? = null) {
    val c = Fluent.colors
    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).tvFocus(focused, TvCardShape, 1.06f).clip(TvCardShape).background(if (focused) Color(0xFF2E2E2E) else c.card)) {
            TvArtwork(card.posterUrl, card.posterHeaders, card.name, Modifier.fillMaxSize())
            card.watchedFraction()?.let { f ->
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp).background(Color(0x40FFFFFF))) {
                    Box(Modifier.fillMaxWidth(f.coerceIn(0f, 1f)).height(3.dp).background(c.accent))
                }
            }
        }
        Spacer(Modifier.height(5.dp))
        TvText(card.name, size = 12f, maxLines = 1, weight = if (focused) FontWeight.SemiBold else FontWeight.Normal, color = if (focused) Color.White else Color(0xCCFFFFFF), lineHeight = 15f)
        val sub = subtitle ?: com.lagradost.desktop.ui.fluent.typeLabel(card.type)
        if (!sub.isNullOrBlank()) TvText(sub, size = 10.5f, color = if (focused) Color(0xE6FFFFFF) else c.textTertiary, maxLines = 1, lineHeight = 13f)
    }
}

/** A grid page with a heading: a list of cards that belongs to no view model of its own (a section, the history) */
@Composable
private fun TvCardGridPage(
    title: String,
    subtitle: String?,
    cards: List<SearchResponse>,
    cursor: TvCursor,
    active: Boolean,
    emptyTitle: String,
    emptyText: String,
    onOpen: (SearchResponse) -> Unit,
    onMenu: ((SearchResponse) -> Unit)? = null,
    loadMore: (suspend () -> Boolean)? = null,
    /** a line of its own above the cards (the watch type chips of Library): its keys, what OK on one does and how it is drawn */
    topLine: TvLine? = null,
    onTop: ((String) -> Unit)? = null,
    top: (@Composable () -> Unit)? = null,
) {
    val columns = tvColumns()
    // repeated titles (the same address twice in a row, an account with two editions of one title) get numbered keys: a lazy grid
    // crashes on two items with one key
    val ids = remember(cards) { tvUniqueIds(cards.indices.map { "${cards[it].url}|${cards[it].apiName}|${cards[it].name}" }) }
    val lines = remember(ids, topLine, columns) { listOfNotNull(topLine) + gridLines("cards", ids, columns) }
    SideEffect { cursor.sync(lines) }
    val focusIndex by remember(cursor, ids) { derivedStateOf { if (cursor.row?.startsWith("cards:") == true) ids.indexOf(cursor.item ?: "") else -1 } }
    // the next page is asked for in the page's own scope: moving the cursor cancels the effect, not the load that was already on its way
    val pageScope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(focusIndex, cards.size) {
        if (loadMore != null && focusIndex >= cards.size - columns * 2) pageScope.launch { loadMore() }
    }
    val onTopRow = topLine != null && cursor.row == topLine.key
    TvCursorKeys(cursor, active, longOk = onMenu != null, onOk = {
        if (onTopRow) cursor.item?.let { onTop?.invoke(it) }
        else cursor.item?.let { id -> ids.indexOf(id).takeIf { it >= 0 }?.let { cards.getOrNull(it)?.let(onOpen) } }
    }, onMenu = onMenu?.let { menu -> {
        if (!onTopRow) cursor.item?.let { id -> ids.indexOf(id).takeIf { it >= 0 }?.let { cards.getOrNull(it)?.let(menu) } }
    } })
    Column(Modifier.fillMaxSize()) {
        TvPageHeading(title, subtitle)
        top?.invoke()
        if (cards.isEmpty()) {
            if (top == null) TvNotice(emptyTitle, emptyText) else TvNotice(emptyTitle, emptyText, Modifier.padding(top = 12.dp))
        } else {
            TvGrid(cursor, "cards", ids, columns, active, contentPadding = PaddingValues(start = TvGutter, end = TvGutter, top = if (top != null) 2.dp else 0.dp, bottom = 20.dp)) { index, _, focused ->
                cards.getOrNull(index)?.let { card -> TvPosterGridCard(card, focused, if (title == "Continue watching") resumeSubtitle(card) else null) }
            }
        }
    }
}

private fun cardMenu(rowKey: String?, card: SearchResponse, onRemove: (() -> Unit)? = null) {
    val r = card as? DataStoreHelper.ResumeWatchingResult
    val items = buildList {
        add(TvChoice("Play", "Start or resume right away") { if (rowKey == "history") openCard(card) else playCard(card) })
        add(TvChoice("Open title page") { if (rowKey == "history") Navigator.openDetails(card) else openCard(card) })
        if (r != null) add(TvChoice("Remove from Continue watching") {
            if (!r.isFromDownload && r.id != null) DataStoreHelper.removeLastWatched(r.parentId)
            onRemove?.invoke()
        })
    }
    TvOverlays.menu(card.name, null, items)
}

/** TV mode's History: everything that was started and not finished */
@Composable
internal fun TvHistory() {
    val vm = appVm<HomeViewModel>()
    val cursor = rememberEntryState("tv.cursor") { TvCursor() }
    LaunchedEffect(Unit) { vm.loadResumeWatching() }
    val resume by vm.resumeWatching.observeAsState()
    val cards = resume.orEmpty()
    TvCardGridPage(
        title = "Continue watching", subtitle = if (cards.isEmpty()) null else "${cards.size} titles", cards = cards, cursor = cursor, active = LocalTvPageActive.current,
        emptyTitle = "Nothing in progress", emptyText = "Titles you start watching appear here, also across sessions.",
        onOpen = { openCard(it) }, onMenu = { cardMenu("history", it) { vm.loadResumeWatching() } },
    )
}

/**
 * Joins a "See all" page with what is already shown: only cards not there yet, and whether another page can follow (the provider said so and
 * gave something new).
 */
internal fun tvSectionMerge(items: List<SearchResponse>, got: Pair<List<SearchResponse>, Boolean>?): Pair<List<SearchResponse>, Boolean> {
    if (got == null) return items to false
    val fresh = got.first.filter { n -> items.none { it.url == n.url && it.apiName == n.apiName } }
    val next = if (fresh.isNotEmpty()) items + fresh else items
    return next to (got.second && fresh.isNotEmpty())
}

/** A whole row of the desktop Home ("See all"): pages of cards are loaded as the focus comes near the end */
@Composable
internal fun TvSection(route: Route.Section) {
    val cursor = rememberEntryState("tv.cursor") { TvCursor() }
    var items by rememberEntryState("section:items") { mutableStateOf(route.items) }
    var hasMore by rememberEntryState("section:hasMore") { mutableStateOf(route.more != null) }
    var loading by remember { mutableStateOf(false) }
    val loadMore: suspend () -> Boolean = {
        val more = route.more
        if (more != null && hasMore && !loading) {
            loading = true
            try {
                // a cancelled load is not a failure; a real error leaves "more" on, so moving at the end asks for the next page again
                val got = try { more() } catch (e: kotlinx.coroutines.CancellationException) { loading = false; throw e } catch (_: Throwable) { null }
                if (got != null) {
                    val (next, another) = tvSectionMerge(items, got)
                    if (next !== items) items = next
                    hasMore = another
                }
            } finally {
                loading = false
            }
            true
        } else false
    }
    TvCardGridPage(
        title = route.title, subtitle = if (items.isEmpty()) null else "${items.size}${if (hasMore) "+" else ""} titles", cards = items, cursor = cursor, active = LocalTvPageActive.current,
        emptyTitle = "Nothing here yet", emptyText = "This row is empty.",
        onOpen = { openCard(it) }, onMenu = { cardMenu(null, it) }, loadMore = loadMore,
    )
}

/** TV mode's Library: the titles saved on the account, with a chip per watch type that has any (OK switches the type on or off) */
@Composable
internal fun TvLibrary() {
    val vm = appVm<HomeViewModel>()
    val cursor = rememberEntryState("tv.cursor") { TvCursor() }
    LaunchedEffect(Unit) { tvLoadSaved(vm) }
    val bookmarks by vm.bookmarks.observeAsState()
    val statusTypes by vm.availableWatchStatusTypes.observeAsState()
    val cards = bookmarks?.second.orEmpty()
    val active = LocalTvPageActive.current
    val selected = statusTypes?.first.orEmpty()
    val allTypes = statusTypes?.second.orEmpty()
    val chips = remember(allTypes, selected) {
        tvWatchTypeChips(allTypes, selected) { type -> runCatching { DesktopBootstrap.activity.getString(type.stringRes) }.getOrNull()?.takeIf { it.isNotBlank() } ?: type.name }
    }
    val chipIds = remember(chips) { chips.map { it.id } }
    val chipLine = remember(chipIds) { if (chips.isEmpty()) null else TvLine("types", chipIds) }
    TvCardGridPage(
        title = "Library", subtitle = buildString {
            if (cards.isEmpty()) return@buildString
            append("${cards.size} ${if (cards.size == 1) "title" else "titles"}")
            if (chips.size > 1) append(" · ${chips.count { it.selected }} of ${chips.size} types")
        }.takeIf { it.isNotBlank() },
        cards = cards, cursor = cursor, active = active,
        emptyTitle = "Your library is empty", emptyText = "Open a title and choose Library to keep it here.",
        onOpen = { openCard(it) }, onMenu = { cardMenu(null, it) },
        topLine = chipLine,
        onTop = { id ->
            val chip = chips.firstOrNull { it.id == id }
            if (chip != null) vm.loadStoredData(tvToggleWatchType(selected, chip.type))
        },
        top = chipLine?.let {
            {
                TvChipRow(cursor, "types", chipIds, active, modifier = Modifier.padding(vertical = 4.dp), spacing = 7.dp) { index, _, focused ->
                    val chip = chips.getOrNull(index) ?: return@TvChipRow
                    Box(
                        Modifier.height(30.dp).tvFocus(focused, RoundedCornerShape(15.dp), 1.07f).clip(RoundedCornerShape(15.dp))
                            .background(if (focused) Fluent.colors.accent else if (chip.selected) Color(0xFF3A3A3A) else Color(0xFF1F1F1F))
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                                cursor.focus("types", chip.id); vm.loadStoredData(tvToggleWatchType(selected, chip.type))
                            }
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        TvText(
                            if (chip.selected) "✓ ${chip.label}" else chip.label, size = 12.5f, maxLines = 1, softWrap = false,
                            weight = if (focused || chip.selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (focused || chip.selected) Color.White else Color(0xCCFFFFFF),
                        )
                    }
                }
            }
        },
    )
}

// ---------------------------------------------------------------------------------------------
// Live TV
// ---------------------------------------------------------------------------------------------

private class TvChannel(val card: SearchResponse, val group: String)

/**
 * The keys of the group chips of Live TV: prefixed, so the All chip and a channel group literally named "all" are two different chips
 * (with plain group names both had the key "all": picking the group went to All and the cursor could not tell them apart).
 */
internal const val TV_LIVE_GROUP_ALL = "\u0000all"
internal fun tvLiveGroupKey(group: String): String = "g:$group"
/** The group a chip key stands for: null for the All chip, the group's own name otherwise */
internal fun tvLiveGroupOf(key: String?): String? = if (key == null || key == TV_LIVE_GROUP_ALL) null else key.removePrefix("g:")

/** TV mode's Live TV: the channels of the enabled IPTV playlists, by group */
@Composable
internal fun TvLiveTv() {
    val cursor = rememberEntryState("tv.cursor") { TvCursor() }
    LaunchedEffect(Unit) { tvCatching { IptvPlaylists.load() } }
    // only a login that offers live TV: a films/series-only login has no live source and nothing to tune here
    val playlists = IptvPlaylists.playlists.filter { it.enabled && it.live != false }
    val wanted = playlists.map { it.id }
    // kept with the page's entry: coming Back from a channel returns to the same list, the same group and without reading the playlists again
    var loading by rememberEntryState("tvlivetv:loading") { mutableStateOf(true) }
    var channels by rememberEntryState("tvlivetv:channels") { mutableStateOf<List<TvChannel>>(emptyList()) }
    var loadedFor by rememberEntryState("tvlivetv:loaded") { mutableStateOf<List<String>?>(null) }
    var group by rememberEntryState("tvlivetv:group") { mutableStateOf<String?>(null) }
    LaunchedEffect(wanted) {
        if (loadedFor == wanted) {
            // the same live logins as when the list was read: keep the channels (the live list of a login only changes when it is added or edited)
            loading = false
            return@LaunchedEffect
        }
        loading = true
        // the channels of every live login (Xtream and M3U), made off the UI thread: a big login has thousands of them
        var failed = false
        val out = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val out = ArrayList<TvChannel>()
            for (p in playlists) {
                val read = runCatching { Channels.of(p) }
                val list = read.getOrNull()
                // a login whose channels could not be read (a dropped connection, a server error) is not the same as a login with no channels
                if (list == null) {
                    tvCatching { throw read.exceptionOrNull() ?: IllegalStateException("no channel list") }
                    failed = true
                    continue
                }
                // the live source of the playlist: its own name, so a channel always opens in the live lane of its own login
                val api = com.lagradost.desktop.iptv.IptvApi(p.id, p.name)
                for (c in list) {
                    val card = tvCatching { with(api) { newLiveSearchResponse(c.name, c.url, TvType.Live, false) { posterUrl = c.logo } } }.getOrNull() ?: continue
                    out += TvChannel(card, c.group)
                }
            }
            out
        }
        channels = out
        // only a read that worked is remembered: a failed one is not cached as "no channels", the next visit reads the playlists again
        if (!failed) loadedFor = wanted
        loading = false
    }
    val groups = remember(channels) { channels.map { it.group }.filter { it.isNotBlank() }.distinct() }
    if (group != null && group !in groups) group = null
    val shown = remember(channels, group) { if (group == null) channels else channels.filter { it.group == group } }
    val active = LocalTvPageActive.current
    if (playlists.isEmpty()) {
        val ids = listOf("settings")
        SideEffect { cursor.sync(listOf(TvLine("empty", ids))) }
        TvCursorKeys(cursor, active, longOk = false, onOk = { Navigator.goTab(Tab.Settings) })
        Column(Modifier.fillMaxSize()) {
            TvPageHeading("Live TV")
            Row(Modifier.padding(horizontal = TvGutter, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TvText("No IPTV playlist yet", size = 18f, heading = true, weight = FontWeight.SemiBold, maxLines = 1)
                    TvText("Add an IPTV playlist in Settings to watch live channels here, tuned by the remote.", size = 12.5f, color = Fluent.colors.textSecondary, maxLines = 2)
                }
                val focused by remember(cursor, active) { derivedStateOf { active && cursor.isAt("empty", "settings") } }
                TvButton("Open Settings", focused, primary = true) { Navigator.goTab(Tab.Settings) }
            }
        }
        return
    }
    // the group chips are the first line, the channels a grid under them
    val columns = tvColumns(148.dp, 14.dp)
    // two channels of a playlist may share address and name: numbered keys, a lazy grid needs unique ones
    val channelIds = remember(shown) { tvUniqueIds(shown.indices.map { "${shown[it].card.url}|${shown[it].card.name}" }) }
    val lines = remember(groups, channelIds, columns, group) {
        listOfNotNull(
            if (groups.size > 1) TvLine("groups", listOf(TV_LIVE_GROUP_ALL) + groups.map(::tvLiveGroupKey)) else null,
            *gridLines("channels", channelIds, columns).toTypedArray(),
        )
    }
    SideEffect { cursor.sync(lines) }
    TvCursorKeys(cursor, active, longOk = false, onOk = {
        when {
            cursor.row == "groups" -> {
                val picked = tvLiveGroupOf(cursor.item)
                group = picked
                cursor.focus("channels:0", shown.firstOrNull()?.let { "${it.card.url}|${it.card.name}" })
            }
            else -> {
                val at = channelIds.indexOf(cursor.item)
                shown.getOrNull(at)?.card?.let { openCard(it) }
            }
        }
    }, onMenu = {})
    Column(Modifier.fillMaxSize()) {
        TvPageHeading("Live TV", "${channels.size} channels" + (group?.let { " · $it" } ?: ""))
        if (groups.size > 1) {
            TvRow(cursor, "groups", listOf(TV_LIVE_GROUP_ALL) + groups.map(::tvLiveGroupKey), active, itemWidth = 118.dp, spacing = 8.dp) { index, id, focused ->
                val label = if (index == 0) "All" else groups[index - 1]
                val selected = (index == 0 && group == null) || (index > 0 && groups[index - 1] == group)
                Box(
                    Modifier.fillMaxWidth().height(30.dp).tvFocus(focused, RoundedCornerShape(15.dp), 1.05f).clip(RoundedCornerShape(15.dp))
                        .background(if (focused) Fluent.colors.accent else if (selected) Color(0xFF343434) else Color(0xFF1F1F1F)),
                    contentAlignment = Alignment.Center,
                ) {
                    TvText(label, size = 12f, weight = if (focused || selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, softWrap = false)
                }
            }
        }
        if (loading && channels.isEmpty()) TvNotice("Loading channels…", "Reading the IPTV playlists.")
        else if (shown.isEmpty()) TvNotice("No channels", "The enabled playlists have no channels in this group.")
        else TvGrid(cursor, "channels", channelIds, columns, active, contentPadding = PaddingValues(start = TvGutter, end = TvGutter, top = 6.dp, bottom = 20.dp)) { index, _, focused ->
            val ch = shown[index]
            val c = Fluent.colors
            Column(Modifier.fillMaxWidth()) {
                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).tvFocus(focused, TvCardShape, 1.06f).clip(TvCardShape).background(if (focused) Color(0xFF2E2E2E) else c.card), contentAlignment = Alignment.Center) {
                    if (!ch.card.posterUrl.isNullOrBlank()) {
                        RemoteImage(ch.card.posterUrl, null, null, Modifier.fillMaxSize().padding(10.dp), androidx.compose.ui.layout.ContentScale.Fit)
                    } else {
                        TvText(ch.card.name.take(2).uppercase(), size = 22f, heading = true, weight = FontWeight.Bold, color = Color(0xCCFFFFFF), maxLines = 1, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    }
                    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Transparent, Color(0x66000000)))))
                }
                Spacer(Modifier.height(5.dp))
                TvText(ch.card.name, size = 12f, maxLines = 1, weight = if (focused) FontWeight.SemiBold else FontWeight.Normal, color = if (focused) Color.White else Color(0xCCFFFFFF))
                if (ch.group.isNotBlank()) TvText(ch.group, size = 10.5f, color = c.textTertiary, maxLines = 1, lineHeight = 13f)
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Downloads
// ---------------------------------------------------------------------------------------------

/** TV mode's Downloads: the downloaded titles, their episodes (OK opens a title), and removing a download after a question */
@Composable
internal fun TvDownloads() {
    val ctx = DesktopBootstrap.activity
    val vm = appVm<DownloadViewModel>()
    val cursor = rememberEntryState("tv.cursor") { TvCursor() }
    LaunchedEffect(Unit) { vm.updateHeaderList(ctx) }
    val headers by vm.headerCards.observeAsState()
    val children by vm.childCards.observeAsState()
    val used by vm.usedBytes.observeAsState()
    var openHeader by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(openHeader) {
        val id = openHeader
        if (id != null) vm.updateChildList(ctx, getFolderName(DOWNLOAD_EPISODE_CACHE, id.toString())) else vm.clearChildren()
    }
    val list = (headers as? Resource.Success)?.value.orEmpty()
    data class Row(val key: String, val title: String, val hint: String?, val headerId: Int, val childId: Int?, val folder: Boolean)
    val rows = remember(list, children, openHeader) {
        val out = ArrayList<Row>()
        for (h in list) {
            val d = h.data
            val total = h.totalDownloads
            out += Row("h:${d.id}", d.name, if (h.child != null) "Downloading ${h.currentOngoingDownloads} of $total · ${h.child.name ?: ""}" else "$total episodes · ${fileSize(h.totalBytes)}", d.id, null, true)
            if (openHeader == d.id) {
                for (c in (children as? Resource.Success)?.value.orEmpty()) {
                    out += Row("c:${c.data.id}", c.data.name ?: "Episode ${c.data.episode}", "S${c.data.season ?: 1} · E${c.data.episode} · ${fileSize(c.totalBytes)}", d.id, c.data.id, false)
                }
            }
        }
        out
    }
    val ids = remember(rows) { rows.indices.map { it.toString() } }
    val lines = remember(ids) { verticalLines("dl", ids) }
    SideEffect { cursor.sync(lines) }
    val active = LocalTvPageActive.current
    val state = rememberLazyListState()
    val keep = rememberListRowKeeper(state, "dl", 1)
    LaunchedEffect(cursor.row) { if (cursor.row != null) keep(cursor) }
    fun toggle(row: Row) { openHeader = if (row.folder) (if (openHeader == row.headerId) null else row.headerId) else openHeader }
    fun menu(row: Row) {
        val label = if (row.folder) "Delete this download" else "Delete “${row.title}”"
        TvOverlays.confirm(label + "?", "The downloaded file is removed from this PC.", "Delete", "Keep", onConfirm = {
            vm.handleSingleDelete(ctx, row.childId ?: row.headerId)
            if (row.folder) openHeader = null
            ioTask { kotlinx.coroutines.delay(400); vm.updateHeaderList(ctx) }
        })
    }
    TvCursorKeys(cursor, active, longOk = rows.isNotEmpty(), onOk = {
        rows.getOrNull(cursor.item?.toIntOrNull() ?: -1)?.let { row ->
            if (row.folder) toggle(row) else TvOverlays.menu(row.title, row.hint, listOf(
                TvChoice("Delete download", "Removes the file from this PC") { menu(row) },
                TvChoice("Close") {},
            ))
        }
    }, onMenu = { rows.getOrNull(cursor.item?.toIntOrNull() ?: -1)?.let { menu(it) } })
    Column(Modifier.fillMaxSize()) {
        TvPageHeading("Downloads", buildList {
            add(if (rows.isEmpty()) "Nothing downloaded" else "${list.size} titles")
            used?.let { add("${fileSize(it)} used") }
        }.joinToString(" · "))
        if (rows.isEmpty()) {
            TvNotice(if (headers is Resource.Loading) "Loading downloads…" else "No downloads yet", "Downloads you start from a title page appear here.")
        } else {
            LazyColumn(state = state, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = TvGutter, vertical = 4.dp)) {
                itemsIndexed(ids, key = { _, id -> id }) { index, id ->
                    val row = rows.getOrNull(index) ?: return@itemsIndexed
                    val focused by remember(cursor, id) { derivedStateOf { active && cursor.isAt("dl:$index", id) } }
                    val c = Fluent.colors
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 2.dp).height(if (row.folder) 54.dp else 44.dp).tvFocus(focused, RoundedCornerShape(8.dp), 1.02f).clip(RoundedCornerShape(8.dp))
                            .background(if (focused) Color(0xFF2C2C2C) else if (row.folder) Color(0xFF1B1B1B) else Color(0xFF171717))
                            .padding(start = if (row.folder) 14.dp else 34.dp, end = 14.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        TvText(if (row.folder) (if (openHeader == row.headerId) "▾" else "▸") else "▸", size = 14f, color = c.textSecondary, maxLines = 1, modifier = Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            TvText(row.title, size = 14.5f, weight = if (focused || row.folder) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, color = if (focused) Color.White else Color(0xE6FFFFFF))
                            row.hint?.let { TvText(it, size = 11f, color = c.textTertiary, maxLines = 1) }
                        }
                        if (!row.folder) TvText("Menu: delete", size = 10.5f, color = c.textTertiary, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

private fun fileSize(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> "%.1f GB".format(bytes / 1_000_000_000.0)
    bytes >= 1_000_000L -> "%.0f MB".format(bytes / 1_000_000.0)
    bytes >= 1_000L -> "%.0f KB".format(bytes / 1_000.0)
    else -> "$bytes B"
}

// ---------------------------------------------------------------------------------------------
// Extensions and repositories
