package com.lagradost.desktop.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.ui.result.START_ACTION_LOAD_EP
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.core.Kids
import com.lagradost.desktop.core.LocalNavEntry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.core.Tab
import com.lagradost.desktop.core.appVm
import com.lagradost.desktop.core.observeAsState
import com.lagradost.desktop.core.rememberEntryState
import com.lagradost.desktop.tv.TvCursor
import com.lagradost.desktop.tv.TvInput
import com.lagradost.desktop.tv.TvKey
import com.lagradost.desktop.tv.TvLayer
import com.lagradost.desktop.tv.TvLine
import com.lagradost.desktop.tv.TvMove
import com.lagradost.desktop.tmdb.Tmdb
import com.lagradost.desktop.tmdb.TmdbInfo
import com.lagradost.desktop.ui.components.RemoteImage
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.typeLabel
import com.lagradost.desktop.ui.fluent.watchedFraction
import com.lagradost.desktop.ui.screens.home.HomeLayout
import com.lagradost.desktop.ui.screens.home.oneCardPerTitle
import com.lagradost.desktop.ui.screens.home.openCard
import com.lagradost.desktop.ui.screens.home.playCard
import com.lagradost.desktop.ui.screens.home.resumeSubtitle
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** The area above the rows (the focused card's details or the featured slide): from the bottom of the navigation to the first row */
internal val TvHomeHeaderHeight: Dp = 170.dp

/** One row of the TV Home: cards to move along, or a message with an action (always something to focus, even while loading or after an error) */
internal sealed class TvHomeEntry {
    abstract val key: String

    class Row(override val key: String, val title: String, val cards: List<SearchResponse>, val landscape: Boolean, val seeAll: (() -> Unit)? = null) : TvHomeEntry()
    class Message(override val key: String, val title: String, val text: String? = null, val actionLabel: String? = null, val action: (() -> Unit)? = null) : TvHomeEntry()
}

internal fun tvCardKey(index: Int, card: SearchResponse): String = "$index|${card.url}|${card.apiName}"

/** Artwork behind the titles: a colour made from the name until the picture is there, so a card is never a black hole */
@Composable
internal fun TvArtwork(
    url: String?, headers: Map<String, String>?, name: String, modifier: Modifier = Modifier, contentScale: ContentScale = ContentScale.Crop,
    /** which part of the picture a crop keeps (tvCropAlignment keeps the subject at the top) */
    alignment: Alignment = Alignment.Center,
) {
    val seed = name.hashCode()
    val hue = ((seed % 360) + 360) % 360
    val top = Color.hsl(hue.toFloat(), 0.42f, 0.30f)
    val bottom = Color.hsl(((hue + 40) % 360).toFloat(), 0.48f, 0.12f)
    Box(modifier.background(Brush.linearGradient(listOf(top, bottom)))) {
        if (!url.isNullOrBlank()) {
            val made = LocalTvArtwork.current?.invoke(url)
            if (made != null) androidx.compose.foundation.Image(made, null, Modifier.fillMaxSize(), alignment = alignment, contentScale = contentScale)
            else RemoteImage(url, headers, null, Modifier.fillMaxSize(), contentScale, alignment = alignment)
        }
    }
}

/**
 * Wide backdrops already looked up for titles (the Home header asks TMDB once per focused card, 300 ms after the focus stops): a Continue
 * watching (landscape) card reuses the backdrop known for its title instead of being cropped from its still, with no network request of its
 * own on every key press. Rows and the header share it for the same title, year and type.
 */
internal object TvCardWideArt {
    private data class Key(val title: String, val year: Int?, val type: com.lagradost.cloudstream3.TvType?)
    private val wide = java.util.concurrent.ConcurrentHashMap<Key, String>()
    private fun key(card: SearchResponse) = Key(
        card.name.trim().lowercase(),
        (card as? com.lagradost.desktop.tmdb.TmdbCard)?.year ?: com.lagradost.desktop.ui.fluent.CardLibrary.yearOf(card),
        card.type,
    )
    fun get(card: SearchResponse?): String? = card?.let { wide[key(it)] }
    fun put(card: SearchResponse?, backdrop: String?) {
        if (card == null || backdrop.isNullOrBlank()) return
        if (wide.size >= 96) wide.clear()
        wide[key(card)] = backdrop
    }
    internal fun clearForTest() = wide.clear()
}

/** A card of a row: wide (16:9) or a poster (2:3), thin progress bar, title under it */
@Composable
internal fun TvCard(
    card: SearchResponse,
    focused: Boolean,
    width: Dp,
    landscape: Boolean,
    onClick: () -> Unit,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
) {
    val c = Fluent.colors
    // a wide card (Continue watching: the episode still, or the portrait poster of a title watched as a film) keeps the subject: the wide
    // backdrop when one is already known for that title, else the picture cropped from the top (about a fifth) instead of the centre
    val knownWide = if (landscape) TvCardWideArt.get(card) else null
    val thumb = knownWide ?: card.posterUrl
    val headers = if (knownWide != null) null else card.posterHeaders
    Column(modifier.width(width).padding(vertical = 3.dp)) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(if (landscape) 16f / 9f else 2f / 3f)
                .tvFocus(focused, TvCardShape, TvScale.CARD, lift = true)
                .clip(TvCardShape)
                .background(TvTokens.Panel),
        ) {
            TvArtwork(
                thumb, headers, card.name, Modifier.fillMaxSize(),
                alignment = if (landscape) tvCropAlignment(0.22f) else Alignment.Center,
            )
            card.watchedFraction()?.let { f ->
                // the bottom of the still fades into the card so the progress bar reads on any picture
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(34.dp).background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x99000000)))))
                val bar = RoundedCornerShape(2.dp)
                Box(Modifier.align(Alignment.BottomCenter).padding(horizontal = 10.dp, vertical = 8.dp).fillMaxWidth().height(3.dp).clip(bar).background(Color(0x57FFFFFF))) {
                    Box(Modifier.fillMaxWidth(f.coerceIn(0f, 1f)).height(3.dp).clip(bar).background(c.accent))
                }
            }
        }
        // the gap keeps the label clear of the focused card, its ring and its shadow (poster rows 8 dp, wide Continue watching cards 12 dp)
        Spacer(Modifier.height(if (landscape) 12.dp else 8.dp))
        TvText(
            card.name, size = 14f, maxLines = if (landscape) 1 else 2,
            weight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
            color = if (focused) c.text else c.textSecondary, lineHeight = 18f,
        )
        val sub = subtitle ?: if (landscape) null else typeLabel(card.type)
        if (!sub.isNullOrBlank()) TvText(sub, size = 12f, color = c.textTertiary, maxLines = 1, lineHeight = 16f)
    }
}

/**
 * The wide backdrop of the title of the focused card, looked up once (TMDB) 300 ms after the focus stops: a held key never asks for
 * pictures of the cards it passes, and an answer for one of them is dropped. A backdrop that was found is remembered for the title
 * ([TvCardWideArt]) so its Continue watching card can show it too without any request of its own. [previewInfo] is the render tests' own.
 */
@Composable
internal fun rememberTvHomeHeroInfo(card: SearchResponse?, previewInfo: TmdbInfo? = null): TmdbInfo? {
    var info by remember(card) { mutableStateOf<TmdbInfo?>(previewInfo) }
    LaunchedEffect(card, previewInfo) {
        if (previewInfo != null) return@LaunchedEffect
        info = null
        val cardNow = card ?: return@LaunchedEffect
        delay(300)
        val year = Regex("""\((19|20)\d\d\)""").find(cardNow.name)?.value?.trim('(', ')')?.toIntOrNull()
        val got = runCatching { Tmdb.info(cardNow.name, year, cardNow.type?.isMovieType() == true, emptyList()) }.getOrNull()
        val ok = got?.takeIf { Tmdb.sameTitle(cardNow.name, it.title) }
        if (ok != null) TvCardWideArt.put(cardNow, ok.backdrop)
        info = ok
    }
    return info
}

/**
 * The backdrop of the Home header for the focused card, in the Home band from the top of the screen (behind the top bar, the header and
 * down behind the first row's heading, fading out):
 *  - a wide backdrop when one is known (TMDB [info], or one already looked up for that title);
 *  - a Continue watching card's own picture is its episode still (a wide picture): cropped from the top, like the header;
 *  - only a portrait poster: its soft copy (the whole poster is shown at the right of the header, as on the featured slides);
 *  - no artwork at all: the plain header gradient (the bar keeps its over-backdrop look on every Home state).
 * Always a band, so moving between slides and rows never changes the bar's style.
 */
internal fun tvHomeHeroBackdrop(card: SearchResponse?, info: TmdbInfo?): TvBackdropSpec {
    val wide = info?.backdrop?.takeIf { it.isNotBlank() } ?: TvCardWideArt.get(card)
    val poster = card?.posterUrl?.takeIf { it.isNotBlank() }
    val still = card is DataStoreHelper.ResumeWatchingResult
    return when {
        wide != null -> TvBackdropSpec(wide = wide, bandHeight = TvHomeBackdropBand)
        still && poster != null -> TvBackdropSpec(wide = poster, headers = card.posterHeaders, bandHeight = TvHomeBackdropBand)
        poster != null -> TvBackdropSpec(poster = poster, headers = card.posterHeaders, bandHeight = TvHomeBackdropBand)
        else -> TvBackdropSpec(bandHeight = TvHomeBackdropBand, plain = true)
    }
}

/** The backdrop, title, facts and synopsis of the focused card, above the rows; the picture behind is the shell's backdrop band */
@Composable
internal fun TvHomeHero(card: SearchResponse?, fallbackTitle: String, fallbackText: String?, modifier: Modifier = Modifier, info: TmdbInfo? = null) {
    val c = Fluent.colors
    val poster = card?.posterUrl?.takeIf { it.isNotBlank() }
    val hasWide = !info?.backdrop.isNullOrBlank() || TvCardWideArt.get(card) != null
    val still = card is DataStoreHelper.ResumeWatchingResult
    // only a portrait poster (no wide backdrop, not an episode still): the poster whole at the right over its soft copy in the header band
    val posterRight = poster != null && !hasWide && !still
    Box(modifier.fillMaxWidth().height(TvHomeHeaderHeight)) {
        if (posterRight) {
            TvArtImage(
                poster, Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = TvGutter).height(150.dp).width(100.dp).clip(TvCardShape).testTag("tv-home-hero-poster"),
                ContentScale.Crop, headers = card?.posterHeaders,
            )
        }
        Column(
            Modifier.align(Alignment.BottomStart).padding(start = TvGutter, end = TvGutter, bottom = if (card == null) 14.dp else 20.dp).fillMaxWidth(if (posterRight) 0.68f else 0.72f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            val title = info?.title ?: card?.name ?: fallbackTitle
            TvText(title, size = 36f, heading = true, weight = FontWeight.Bold, maxLines = 1, lineHeight = 44f, modifier = Modifier.testTag("tv-home-hero-title"))
            val facts = buildList {
                val year = info?.date?.take(4)?.takeIf { it.length == 4 } ?: Regex("""\((19|20)\d\d\)""").find(card?.name.orEmpty())?.value?.trim('(', ')')
                year?.let { add(it) }
                (typeLabel(card?.type) ?: info?.let { if (it.isMovie) "Movie" else "Series" })?.let { add(it) }
                info?.rating?.let { if (it > 0) add("★ %.1f".format(it)) }
                info?.certification?.takeIf { it.isNotBlank() }?.let { add(it) }
                val runtime = info?.runtime?.takeIf { it > 0 }?.let { if (it >= 60) "${it / 60} h ${it % 60} min" else "$it min" }
                runtime?.let { add(it) }
            }
            if (facts.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    for ((i, f) in facts.withIndex()) {
                        if (i > 0) TvText("•", size = 13f, color = c.textTertiary, maxLines = 1)
                        TvText(f, size = 13f, color = if (f.startsWith("★")) TvTokens.Gold else c.textSecondary, weight = if (f.startsWith("★")) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, softWrap = false)
                    }
                }
            }
            // without a TMDB synopsis the line under the facts is not the type again ("Series" is already in the facts): a card's own
            // subtitle only when it says more than its type; with no card, the caller's fallback text
            val plot = info?.overview?.takeIf { it.isNotBlank() }
                ?: if (card == null) fallbackText else resumeSubtitle(card)?.takeIf { it != typeLabel(card.type) }
            if (!plot.isNullOrBlank()) TvText(plot, size = 14f, color = c.textSecondary, maxLines = 2, lineHeight = 20f, modifier = Modifier.widthIn(max = 440.dp))
        }
    }
}

/**
 * The backdrop of a Home featured slide for the shell: its wide backdrop, or with only a portrait poster the poster's soft copy, in a band
 * from the top of the screen (behind the top bar and the slide, down behind the first row's heading); the plain header gradient when it has
 * no art at all. The picture itself is drawn by [TvBackdropLayer] and clipped to that band; the slide draws only its text and poster.
 */
internal fun tvHomeFeaturedBackdrop(slide: LoadResponse): TvBackdropSpec {
    val poster = slide.posterUrl?.takeIf { it.isNotBlank() }
    val wide = slide.backgroundPosterUrl?.takeIf { it.isNotBlank() }
    val headers = slide.posterHeaders
    // the title's headers on its own host only (a backdrop from TMDB or another CDN does not get the site's headers)
    fun artHeaders(url: String?): Map<String, String>? = sameHostHeaders(url, poster, headers)
    return when {
        wide != null -> TvBackdropSpec(wide = wide, headers = artHeaders(wide), bandHeight = TvHomeBackdropBand)
        poster != null -> TvBackdropSpec(poster = poster, headers = artHeaders(poster), bandHeight = TvHomeBackdropBand)
        else -> TvBackdropSpec(bandHeight = TvHomeBackdropBand, plain = true)
    }
}

/**
 * The featured title of Home (one of the source's random preview slides, as in the desktop carousel): a large area of its own above the rows,
 * its text over the backdrop band the shell draws behind the whole window (from the top of the screen, behind the top bar), with only a
 * portrait poster the poster whole at the right (rounded like the cards) over its soft copy, title, facts, synopsis and the position dots.
 * Focused, a focus sign ("OK: open", framed) sits inside the safe area beside the dots instead of a frame along the screen edges that TV
 * overscan would cut off. Only this slide's pictures are drawn: moving through the slides never loads more than the one now shown.
 */
@Composable
internal fun TvHomeFeatured(slide: LoadResponse, index: Int, count: Int, focused: Boolean, modifier: Modifier = Modifier) {
    val c = Fluent.colors
    val poster = slide.posterUrl?.takeIf { it.isNotBlank() }
    val backdrop = slide.backgroundPosterUrl?.takeIf { it.isNotBlank() }
    val headers = slide.posterHeaders
    // the title's headers on its own host only (a backdrop from TMDB or another CDN does not get the site's headers)
    fun artHeaders(url: String?): Map<String, String>? = sameHostHeaders(url, poster, headers)
    Box(modifier.fillMaxWidth().height(TvHomeHeaderHeight).testTag("tv-featured")) {
        if (backdrop == null && poster != null) {
            TvArtImage(
                poster, Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = TvGutter).height(150.dp).width(100.dp).clip(TvCardShape).testTag("tv-featured-poster"),
                ContentScale.Crop, headers = artHeaders(poster),
            )
        }
        Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth(if (backdrop == null && poster != null) 0.68f else 0.72f).padding(start = TvGutter, end = TvGutter, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            TvText(slide.name, size = 36f, heading = true, weight = FontWeight.Bold, maxLines = 1, lineHeight = 44f, modifier = Modifier.testTag("tv-home-hero-title"))
            val facts = buildList {
                slide.year?.let { add(it.toString()) }
                typeLabel(slide.type)?.let { add(it) }
                slide.score?.let { s -> if (s.toDouble() > 0) add("★ %.1f".format(s.toDouble())) }
                slide.duration?.takeIf { it > 0 }?.let { add("$it min") }
            }
            if (facts.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    for ((i, f) in facts.withIndex()) {
                        if (i > 0) TvText("•", size = 13f, color = c.textTertiary, maxLines = 1)
                        TvText(f, size = 13f, color = if (f.startsWith("★")) TvTokens.Gold else c.textSecondary, weight = if (f.startsWith("★")) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, softWrap = false)
                    }
                }
            }
            slide.plot?.takeIf { it.isNotBlank() }?.let { TvText(it, size = 14f, color = c.textSecondary, maxLines = 2, lineHeight = 20f, modifier = Modifier.widthIn(max = 440.dp)) }
            if (count > 0 || focused) {
                Row(Modifier.padding(top = 5.dp).height(28.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (focused) {
                        // the focus sign of the slide, inside the safe area: a ringed "OK: open" button in the accent colour beside the dots
                        val pill = RoundedCornerShape(14.dp)
                        Box(
                            Modifier.height(28.dp).tvFocus(true, pill, TvScale.BUTTON, lift = true).clip(pill).background(c.accent).padding(horizontal = 14.dp).testTag("tv-featured-open"),
                            contentAlignment = Alignment.Center,
                        ) {
                            TvText("OK: open", size = 12f, weight = FontWeight.Bold, color = c.onAccent, maxLines = 1, softWrap = false)
                        }
                        Spacer(Modifier.width(12.dp))
                    }
                    for (i in 0 until count) {
                        val current = i == index
                        Box(
                            Modifier.height(6.dp).width(if (current) 18.dp else 6.dp).clip(androidx.compose.foundation.shape.CircleShape)
                                .background(if (current) c.accent else TvTokens.Text.copy(alpha = 0.45f)).semantics { selected = current }.testTag("tv-featured-dot-$i"),
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    TvText("Featured", size = 12f, color = c.textTertiary, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

/** The rows under the backdrop */
@Composable
internal fun TvHomeRows(
    cursor: TvCursor,
    entries: List<TvHomeEntry>,
    active: Boolean,
    modifier: Modifier = Modifier,
    onCard: (TvHomeEntry.Row, Int, SearchResponse) -> Unit,
) {
    val c = Fluent.colors
    // Restored or initial focus: the list starts on the focused row, so the first frame already has it at the top of the rows area (title,
    // cards, labels and the focus ring inside the area). Later moves scroll smoothly; a refreshed list jumps at once, so the focused item is
    // never left half below the edge.
    val initialIndex = remember { entries.indexOfFirst { it.key == cursor.row }.coerceAtLeast(0) }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex)
    var placed by remember { mutableStateOf(false) }
    var lastEntries by remember { mutableStateOf(entries) }
    LaunchedEffect(cursor.row, entries) {
        val at = entries.indexOfFirst { it.key == cursor.row }
        if (at < 0) return@LaunchedEffect
        val entriesChanged = entries !== lastEntries
        lastEntries = entries
        val instant = !placed || entriesChanged
        placed = true
        if (listState.firstVisibleItemIndex == at && listState.firstVisibleItemScrollOffset == 0) return@LaunchedEffect
        if (instant) listState.scrollToItem(at) else listState.animateScrollToItem(at)
    }
    LazyColumn(state = listState, modifier = modifier.fillMaxSize().testTag("tv-home-rows"), contentPadding = androidx.compose.foundation.layout.PaddingValues(top = 4.dp, bottom = 24.dp)) {
        itemsIndexed(entries, key = { _, e -> e.key }) { _, entry ->
            when (entry) {
                is TvHomeEntry.Row -> {
                    val ids = remember(entry.cards) { entry.cards.indices.map { tvCardKey(it, entry.cards[it]) } }
                    val width = if (entry.landscape) 196.dp else 112.dp
                    // poster rows end 16 dp above the next row (wide rows keep 22 dp)
                    Column(Modifier.fillMaxWidth().padding(bottom = if (entry.landscape) 22.dp else 16.dp)) {
                        Row(Modifier.fillMaxWidth().padding(start = TvGutter, end = TvGutter, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                            TvText(entry.title, size = 18f, heading = true, weight = FontWeight.Bold, maxLines = 1, lineHeight = 24f, modifier = Modifier.weight(1f))
                            entry.seeAll?.let { TvText("See all ›", size = 13f, color = c.textSecondary, maxLines = 1, softWrap = false) }
                        }
                        TvRow(cursor, entry.key, ids, active, itemWidth = width, spacing = if (entry.landscape) 18.dp else 16.dp) { index, _, focused ->
                            val card = entry.cards[index]
                            TvCard(
                                card, focused, width, entry.landscape,
                                onClick = { onCard(entry, index, card) },
                                subtitle = if (entry.key == "continue") resumeSubtitle(card) else null,
                                modifier = Modifier.testTag("tv-card-${entry.key}-${card.name}"),
                            )
                        }
                    }
                }
                is TvHomeEntry.Message -> {
                    val id = "action"
                    val focused by remember(cursor, entry.key, active) { derivedStateOf { active && cursor.isAt(entry.key, id) } }
                    Row(Modifier.fillMaxWidth().padding(horizontal = TvGutter, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            TvText(entry.title, size = 18f, heading = true, weight = FontWeight.SemiBold, maxLines = 2)
                            entry.text?.takeIf { it.isNotBlank() }?.let { TvText(it, size = 12.5f, color = c.textSecondary, maxLines = 2) }
                        }
                        if (entry.action != null && entry.actionLabel != null) {
                            Box(
                                Modifier.height(40.dp).tvFocus(focused, RoundedCornerShape(20.dp), TvScale.BUTTON, lift = true).clip(RoundedCornerShape(20.dp))
                                    .background(if (focused) c.button else TvTokens.Panel)
                                    .padding(horizontal = 18.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                TvText(entry.actionLabel, size = 14f, weight = FontWeight.SemiBold, color = if (focused) c.onButton else c.text, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Builds the rows of the TV Home from the same sources as the desktop Home: continue watching, the account's lists, the source's rows */
@Composable
internal fun rememberTvHomeEntries(): List<TvHomeEntry> {
    val vm = appVm<HomeViewModel>()
    val page by vm.page.observeAsState()
    val resume by vm.resumeWatching.observeAsState()
    val bookmarks by vm.bookmarks.observeAsState()
    val apiName by vm.apiName.observeAsState()
    val mixedSources = HomeLayout.mixed()
    val kidsVersion = Kids.version
    val initialMixed = if (page is Resource.Success && mixedSources.isNotEmpty()) HomeLayout.cachedMixedRows(apiName) else emptyList()
    val mixedRows by produceState(initialMixed, apiName, mixedSources, kidsVersion, page is Resource.Success) {
        if (page is Resource.Success && mixedSources.isNotEmpty()) {
            val cached = HomeLayout.cachedMixedRows(apiName)
            value = cached
            if (cached.isEmpty()) {
                val got = tvCatching { HomeLayout.loadMixedRows(apiName) }.getOrDefault(emptyList())
                ensureActive()
                value = got
            }
        } else value = emptyList()
    }
    val successPage = page as? Resource.Success
    val layoutHidden = if (successPage != null) HomeLayout.hidden(apiName.orEmpty()) else emptySet()
    val layoutOrder = if (successPage != null) HomeLayout.order(apiName.orEmpty()) else emptyList()
    return remember(page, resume, bookmarks, mixedRows, apiName, layoutHidden, layoutOrder) {
        val out = ArrayList<TvHomeEntry>()
        val resumeList = oneCardPerTitle(resume.orEmpty())
        if (resumeList.isNotEmpty()) {
            out += TvHomeEntry.Row("continue", "Continue watching", resumeList, landscape = true, seeAll = { Navigator.go(Route.History) })
        }
        val saved = bookmarks?.second.orEmpty()
        if (saved.isNotEmpty()) {
            // "See all" opens the Library, where the same saved titles are listed (the source of this row, TvLibraryModel)
            out += TvHomeEntry.Row("mylist", "My list", saved, landscape = false, seeAll = { Navigator.go(Route.Library) })
        }
        when (val res = page) {
            null, is Resource.Loading -> out += TvHomeEntry.Message(
                "loading", "Loading your home page…", apiName?.takeIf { it.isNotBlank() }?.let { "Getting the rows from $it" },
                actionLabel = "Reload",
                action = { HomeLayout.clearMixedCache(); vm.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = true, fromUI = false) },
            )
            is Resource.Failure -> out += TvHomeEntry.Message(
                "error", "Could not load ${apiName?.takeIf { it.isNotBlank() } ?: "this source"}", res.errorString,
                actionLabel = "Try again",
                action = { HomeLayout.clearMixedCache(); vm.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = true, fromUI = false) },
            )
            is Resource.Success -> {
                val own = HomeLayout.rowsFor(apiName.orEmpty(), res.value.entries.filter { it.value.list.list.isNotEmpty() }.map { it.key to it.value })
                val ownNames = own.mapTo(HashSet(own.size)) { it.first }
                // every mixed row carries the request it came from (source, request and list name); own rows have none
                val rows: List<Triple<String, com.lagradost.cloudstream3.ui.home.HomeViewModel.ExpandableHomepageList, HomeLayout.MixedRowRequest?>> =
                    own.map { Triple(it.first, it.second, null) } +
                        mixedRows.filter { it.displayName !in ownNames }.map { Triple(it.displayName, it.row, it.request) }
                if (rows.isEmpty()) {
                    val noSource = apiName.isNullOrBlank() || apiName.equals("none", ignoreCase = true)
                    out += TvHomeEntry.Message(
                        "empty",
                        if (noSource) "No source is chosen yet" else "Nothing to show from $apiName yet",
                        if (noSource) "Pick a source at the top right, or install an extension in Settings." else "Pick another source at the top right, or try again later.",
                        actionLabel = if (noSource) "Open Settings" else "Reload",
                        action = {
                            if (noSource) Navigator.goTab(Tab.Settings)
                            else { HomeLayout.clearMixedCache(); vm.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = true, fromUI = false) }
                        },
                    )
                }
                for ((name, row, request) in rows) {
                    val list = row.list.list
                    // a row of a mixed-in source ("Row · Source") pages on with the request it came from (its source, request and list name);
                    // the source's row keeps its first-page request, so paging works even when the rows it lists have changed since
                    val mixed = if (row.hasNext) null else request
                    val more: (suspend () -> Pair<List<SearchResponse>, Boolean>)? = when {
                        mixed != null -> tvMixedRowMore(mixed, list)
                        row.hasNext -> ({
                            val expanded = vm.expandAndReturn(name)
                            (expanded?.list?.list ?: row.list.list).toList() to (expanded?.hasNext ?: true)
                        })
                        else -> null
                    }
                    out += TvHomeEntry.Row(
                        "row:$name", name, list, landscape = row.list.isHorizontalImages,
                        seeAll = {
                            Navigator.go(Route.Section(name, list.toList(), more))
                        },
                    )
                }
            }
        }
        out
    }
}

/**
 * "See all" for a row of a mixed-in source: pages on with that source's own next pages, starting after the preview page already shown.
 * [preview] is that first page; each call answers everything shown so far and whether the source says another page follows.
 */
internal fun tvMixedRowMore(req: HomeLayout.MixedRowRequest, preview: List<SearchResponse>): suspend () -> Pair<List<SearchResponse>, Boolean> {
    var page = 1
    var all = preview.toList()
    var more = true
    return more@{
        if (!more) return@more all to false
        val api = com.lagradost.cloudstream3.APIHolder.getApiFromNameNull(req.apiName)
        if (api == null) {
            more = false
            return@more all to false
        }
        val nextPage = page + 1
        // the request runs on an IO thread (the section asks for the next page while it draws its cards); a failure is passed on to the caller,
        // which keeps "more" so that moving at the end asks again instead of giving up for good
        val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.withTimeoutOrNull(60_000L) {
                api.getMainPage(nextPage, com.lagradost.cloudstream3.MainPageRequest(req.name, req.data, req.horizontal))
            }
        } ?: throw java.io.IOException("The source did not answer the next page")
        val fresh = res.items.flatMap { it.list }.filter { n -> all.none { it.url == n.url && it.apiName == n.apiName } }
        // a source that says there is more but only repeats titles already shown stops here (TvSection would stop for the same reason)
        if (fresh.isEmpty()) {
            more = false
            return@more all to false
        }
        all = all + fresh
        page = nextPage
        more = res.hasNext
        all to res.hasNext
    }
}

/** The card of [row] the cursor names ([TvCursor.item] is a card key, not an index), null when it is not a card of that row */
internal fun tvHomeCardAt(row: TvHomeEntry.Row, item: String?): Int? {
    if (item == null) return null
    return row.cards.indices.firstOrNull { tvCardKey(it, row.cards[it]) == item }
}

/** The card under the cursor: its row and the card of it, null on a message row or an empty page */
internal fun tvHomeFocused(entries: List<TvHomeEntry>, cursor: TvCursor): Pair<TvHomeEntry.Row, Int>? {
    val row = entries.firstOrNull { it.key == cursor.row } as? TvHomeEntry.Row ?: return null
    val at = tvHomeCardAt(row, cursor.item) ?: return null
    return row to at
}

/** The cursor lines of Home: the cards of every row (messages have their one action), in the order of the rows */
internal fun cursorLines(entries: List<TvHomeEntry>): List<TvLine> =
    entries.map { e ->
        when (e) {
            is TvHomeEntry.Row -> TvLine(e.key, e.cards.indices.map { tvCardKey(it, e.cards[it]) })
            is TvHomeEntry.Message -> TvLine(e.key, if (e.action != null) listOf("action") else emptyList())
        }
    }

/** The cursor row of the featured area of Home (the source's random preview slides above the rows) */
internal const val TV_HOME_FEATURED = "featured"

/** The cursor lines of Home: the featured area first (when the source supplied featured titles), then the rows */
internal fun tvHomeLines(entries: List<TvHomeEntry>, featured: List<LoadResponse>): List<TvLine> {
    val rows = cursorLines(entries)
    return if (featured.isEmpty()) rows else listOf(TvLine(TV_HOME_FEATURED, featured.indices.map { "f$it" })) + rows
}

/** The featured title the cursor is on (clamped inside the list) */
internal fun tvFeaturedIndex(cursor: TvCursor, count: Int): Int =
    (cursor.item?.removePrefix("f")?.toIntOrNull() ?: 0).coerceIn(0, (count - 1).coerceAtLeast(0))

/** TV mode's Home */
@Composable
internal fun TvHome() {
    val vm = appVm<HomeViewModel>()
    val cursor = rememberEntryState("tv.cursor") { TvCursor() }
    LaunchedEffect(Unit) {
        vm.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = false)
        // saved titles (the My list row): all watch types when nothing was chosen yet, so the row is there on a fresh install too
        tvLoadSaved(vm)
    }
    androidx.compose.runtime.DisposableEffect(Route.Home) {
        val unregister = Navigator.registerRetryHandler(Route.Home) {
            HomeLayout.clearMixedCache()
            vm.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = true, fromUI = false)
        }
        onDispose { unregister() }
    }
    // the source's featured titles: the same preview slides the desktop Home carousel shows (they are not part of any row)
    val preview by vm.preview.observeAsState()
    val featured = remember(preview) { (preview as? Resource.Success)?.value?.second.orEmpty() }
    val entries = rememberTvHomeEntries()
    val lines = remember(entries, featured) { tvHomeLines(entries, featured) }
    SideEffect { cursor.sync(lines) }
    val active = LocalTvPageActive.current
    val focusedCard by remember(cursor, entries) {
        derivedStateOf { tvHomeFocused(entries, cursor)?.let { (row, at) -> row.cards[at] } }
    }
    val focusedRow = entries.firstOrNull { it.key == cursor.row }
    val onFeatured = cursor.row == TV_HOME_FEATURED && featured.isNotEmpty()
    val featuredIndex = if (onFeatured) tvFeaturedIndex(cursor, featured.size) else 0
    // the focused card's wide backdrop (TMDB, 300 ms after the focus stops; remembered for its title), shared with the header band
    val heroInfo = rememberTvHomeHeroInfo(focusedCard)
    // the backdrop behind the whole window (the top bar included): the slide's or the focused card's picture in the Home band from the top
    // of the screen, in the same band on both so moving between slides and rows never changes the bar's style
    val homeBackdrop: TvBackdropSpec = if (onFeatured) tvHomeFeaturedBackdrop(featured[featuredIndex]) else tvHomeHeroBackdrop(focusedCard, heroInfo)
    TvPageBackdrop(homeBackdrop)
    val reload: () -> Unit = { HomeLayout.clearMixedCache(); vm.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = true, fromUI = false) }
    fun activateCard(row: TvHomeEntry.Row, index: Int) {
        row.cards.getOrNull(index)?.let { openCard(it) }
    }
    fun openFeatured(slide: LoadResponse) {
        Navigator.go(Route.Details(slide.url, slide.apiName, slide.name, slide.posterUrl))
    }
    fun playFeatured(slide: LoadResponse) {
        Navigator.go(Route.Details(slide.url, slide.apiName, slide.name, slide.posterUrl, com.lagradost.cloudstream3.ui.result.START_ACTION_RESUME_LATEST))
    }
    fun menuForFeatured(slide: LoadResponse) {
        TvOverlays.menu(slide.name, slide.plot?.take(160), listOf(
            TvChoice("Play", "Start or resume right away") { playFeatured(slide) },
            TvChoice("Open title page") { openFeatured(slide) },
        ))
    }
    fun menuFor(row: TvHomeEntry.Row, index: Int, card: SearchResponse) {
        val r = card as? DataStoreHelper.ResumeWatchingResult
        val items = buildList {
            add(TvChoice("Play", "Start or resume right away") { if (row.key == "continue") openCard(card) else playCard(card) })
            add(TvChoice("Open title page") { if (row.key == "continue") Navigator.openDetails(card) else openCard(card) })
            if (r != null) add(TvChoice("Remove from Continue watching") {
                if (!r.isFromDownload && r.id != null) DataStoreHelper.removeLastWatched(r.parentId)
                vm.loadResumeWatching()
            })
            row.seeAll?.let { seeAll -> add(TvChoice("See all in ${row.title}") { seeAll() }) }
        }
        TvOverlays.menu(card.name, null, items)
    }
    TvLayer(TvInput.PAGE, enabled = active, longOk = { cursor.item != null && (cursor.row == TV_HOME_FEATURED || focusedRow is TvHomeEntry.Row) }) { press ->
        when (press.key) {
            TvKey.Up, TvKey.Down, TvKey.Left, TvKey.Right -> {
                val k = press.key.move!!
                if (cursor.row == TV_HOME_FEATURED && (k == TvMove.Left || k == TvMove.Right)) {
                    // Left/Right go through the featured titles (round the end), without leaving the featured area
                    val n = featured.size
                    if (n > 0) {
                        val at = tvFeaturedIndex(cursor, n)
                        val next = if (k == TvMove.Left) (at - 1 + n) % n else (at + 1) % n
                        cursor.focus(TV_HOME_FEATURED, "f$next")
                    }
                    true
                } else if (cursor.move(k)) true
                else if (k == TvMove.Up) { TvNav.focus(tvNavSelected()); true }
                else false
            }
            TvKey.Ok -> {
                if (cursor.row == TV_HOME_FEATURED) featured.getOrNull(featuredIndex)?.let(::openFeatured)
                else {
                    val card = tvHomeFocused(entries, cursor)
                    if (card != null) activateCard(card.first, card.second)
                    else if (focusedRow is TvHomeEntry.Message) focusedRow.action?.invoke()
                }
                true
            }
            TvKey.Menu -> {
                if (cursor.row == TV_HOME_FEATURED) featured.getOrNull(featuredIndex)?.let(::menuForFeatured)
                else {
                    val card = tvHomeFocused(entries, cursor)
                    if (card != null) menuFor(card.first, card.second, card.first.cards[card.second])
                }
                true
            }
            else -> false
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (onFeatured) {
            // focus on the featured area: its title (the slide the cursor is on); a card in a row shows that card's details as before
            TvHomeFeatured(featured[featuredIndex], featuredIndex, featured.size, active)
        } else {
            TvHomeHero(
                focusedCard,
                fallbackTitle = "CloudStream",
                fallbackText = if (focusedRow is TvHomeEntry.Message) focusedRow.text else "Pick something to watch",
                info = heroInfo,
            )
        }
        TvHomeRows(cursor, entries, active, Modifier.weight(1f)) { row, index, _ -> activateCard(row, index) }
    }
}
