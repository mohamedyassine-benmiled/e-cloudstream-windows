package com.lagradost.desktop.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.ui.result.getRealPosition
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.result.ACTION_CLICK_DEFAULT
import com.lagradost.cloudstream3.ui.result.ACTION_MARK_AS_WATCHED
import com.lagradost.cloudstream3.ui.result.ACTION_MARK_WATCHED_UP_TO_THIS_EPISODE
import com.lagradost.cloudstream3.ui.result.ACTION_RELOAD_EPISODE
import com.lagradost.cloudstream3.ui.result.AutoResume
import com.lagradost.cloudstream3.ui.result.EpisodeClickEvent
import com.lagradost.cloudstream3.ui.result.ResultData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.ResultFragment
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.AppContextUtils.getApiDubstatusSettings
import com.lagradost.cloudstream3.utils.UiText
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.core.observeAsState
import com.lagradost.desktop.core.rememberEntryState
import com.lagradost.desktop.tv.TvCursor
import com.lagradost.desktop.tv.TvEpisodes
import com.lagradost.desktop.tv.TvInput
import com.lagradost.desktop.tv.TvKey
import com.lagradost.desktop.tv.TvLayer
import com.lagradost.desktop.tv.TvLine
import com.lagradost.desktop.tv.TvMove
import com.lagradost.desktop.ui.components.RemoteImage
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.watchedFraction
import com.lagradost.desktop.ui.screens.details.isSeasonPack
import com.lagradost.desktop.ui.screens.details.openEpisodeIds
import com.lagradost.desktop.ui.screens.details.playTrailer
import com.lagradost.desktop.ui.screens.details.showSelectPopup
import com.lagradost.desktop.ui.screens.home.openCard
import com.lagradost.desktop.ui.screens.home.playCard
import com.lagradost.desktop.ui.screens.player.StartOver
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive


/** A button of the title page: Resume/Play, Trailer, Library, Watched */
internal class TvDetailAction(val id: String, val label: String, val icon: String, val primary: Boolean = false, val active: Boolean = false)

internal class TvEpisodeModel(
    val key: String, val code: String, val title: String, val still: String?, val progress: Float, val watched: Boolean, val current: Boolean,
    /** an episode ahead of the viewer while spoilers are hidden: its still is covered and its description put away (the title too with hideSpoilerTitles) */
    val spoiler: Boolean = false,
    /** the viewer chose "Show spoiler" for this episode */
    val revealed: Boolean = false,
    /** the headers of the still (the show's own when the still is on the show's host), and the show's artwork under an episode without a still */
    val stillHeaders: Map<String, String>? = null,
    val fallback: String? = null,
    val fallbackHeaders: Map<String, String>? = null,
    /** the episode number shown large when there is no still */
    val number: Int = 0,
) {
    val covered: Boolean get() = spoiler && !revealed
}

internal class TvCastModel(val key: String, val name: String, val role: String?, val image: String?)

/** A dub or sub edition of the title when it has more than one */
internal class TvDubModel(val id: String, val label: String, val status: DubStatus)

/** Everything the title page shows, taken from the result view model once and drawn without it */
internal class TvDetailsModel(
    val title: String,
    val logo: String?,
    val backdrop: String?,
    val facts: List<String>,
    val plot: String?,
    val actions: List<TvDetailAction>,
    val dubs: List<TvDubModel> = emptyList(),
    val selectedDubIndex: Int = 0,
    val seasons: List<Pair<String, Int>>,
    val selectedSeasonIndex: Int,
    val ranges: List<String>,
    val selectedRangeIndex: Int,
    /** For 100+ episodes: the chip that jumps to the current or next episode */
    val jumpLabel: String?,
    /** the episode the episodes row starts on while the user has not been there yet */
    val nextEpisodeKey: String?,
    val episodes: List<TvEpisodeModel>,
    val cast: List<TvCastModel>,
    val similar: List<com.lagradost.cloudstream3.SearchResponse>,
    val episodesNote: String? = null,
    /** the episodes are still loading: the episodes row stands in its place as a placeholder (then the note is "Loading episodes…") */
    val episodePlaceholder: Boolean = false,
    /** the portrait poster when the title has one (shown whole at the right of the header when there is no wide backdrop to fill the page) */
    val poster: String? = null,
    /** the title's artwork headers: given to its pictures on the same host only */
    val posterHeaders: Map<String, String>? = null,
    /** the address of the title's main artwork: the host [posterHeaders] belong to */
    val artSource: String? = null,
)

/** The title's headers for a picture on the same host as its main artwork (the desktop rule for episode stills, logo and cast); null otherwise */
internal fun sameHostHeaders(url: String?, source: String?, headers: Map<String, String>?): Map<String, String>? {
    if (headers.isNullOrEmpty() || url.isNullOrBlank() || source.isNullOrBlank()) return null
    fun host(u: String) = runCatching { java.net.URI(u.trim()).host?.lowercase() }.getOrNull()
    val h = host(url) ?: return null
    return headers.takeIf { h == host(source) }
}

internal fun tvEpisodeKey(ep: ResultEpisode): String = ep.id?.toString() ?: "${ep.season ?: 0}:${ep.episode}:${ep.headerName.orEmpty()}"

/** Row keys and LazyColumn keys must be unique per list: titles, similar titles or episodes with the same address/name would crash the list */
internal fun tvSeasonLabel(text: String?, n: Int): String = text?.replace(Regex("^Season\\s+"), "S") ?: "S$n"

internal fun tvUniqueIds(keys: List<String>): List<String> {
    val seen = HashMap<String, Int>()
    return keys.map { k ->
        val n = seen[k] ?: 0
        seen[k] = n + 1
        if (n == 0) k else "$k#$n"
    }
}
private fun ResultEpisode.isWatched(): Boolean {
    val p = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
    return videoWatchState == VideoWatchState.Watched || p > 0.95f
}

private fun ResultEpisode.progressFraction(): Float = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f

/**
 * What the Play button of a title page plays: the episode left half watched, a film's (or live channel's) single playable item when the page has
 * no episode list, else the first episode with saved progress or the first one. A film or live channel only has its item in the movie slot of
 * the result model (episodes is empty there), so it is part of the choice too.
 */
internal fun tvPlayTarget(resumeTarget: ResultEpisode?, movieEpisode: ResultEpisode?, eps: List<ResultEpisode>): ResultEpisode? =
    resumeTarget ?: movieEpisode ?: eps.firstOrNull { it.getRealPosition() > 0 } ?: eps.firstOrNull()

/**
 * The episodes whose stills are open with spoilers hidden: null when spoilers are shown; otherwise the desktop rule of the title page
 * (every episode up to the furthest watched or started, or for the account's cloud progress what it knows better; see openEpisodeIds).
 */
/**
 * Everything the title page's model is rebuilt from (the keys of its remember). [openIds] is one of them: it is not only a function of the
 * episodes (hide spoilers, the cloud progress that says how far the account watched), so it has to be named here on its own.
 */
internal fun tvDetailsModelKeys(
    d: Any?,
    eps: List<ResultEpisode>,
    movieEp: Any?,
    ranges: Any?,
    selectedRangeIdx: Int?,
    seasons: Any?,
    selectedSeasonIdx: Int?,
    resume: Any?,
    recommendations: Any?,
    watch: Any?,
    trailers: Any?,
    routeName: String?,
    dubs: Any?,
    dubIdx: Int?,
    hideSpoilers: Boolean,
    hideSpoilerTitles: Boolean,
    revealed: Set<Int>,
    openIds: Set<Int>?,
    episodesState: Any? = null,
    movieState: Any? = null,
): Array<Any?> = arrayOf(
    d, eps, movieEp, ranges, selectedRangeIdx, seasons, selectedSeasonIdx, resume, recommendations, watch, trailers, routeName, dubs, dubIdx,
    hideSpoilers, hideSpoilerTitles, revealed, openIds, episodesState, movieState,
)

internal fun tvOpenEpisodeIds(eps: List<ResultEpisode>, hideSpoilers: Boolean, cloud: ((ResultEpisode) -> Boolean?)? = null): Set<Int>? = when {
    !hideSpoilers -> null
    cloud == null -> openEpisodeIds(eps)
    else -> {
        val local = openEpisodeIds(eps)
        eps.filter { cloud(it) ?: (it.id in local) }.map { it.id }.toSet()
    }
}

/** The episodes of the title page: which ones are ahead (spoilers hidden: covered still) and the titles shown (number only with hideSpoilerTitles) */
internal fun tvEpisodeModels(
    eps: List<ResultEpisode>,
    resumeKey: String?,
    resumePosition: Long,
    openIds: Set<Int>?,
    revealed: Set<Int>,
    hideSpoilerTitles: Boolean,
    fallback: String? = null,
    fallbackHeaders: Map<String, String>? = null,
): List<TvEpisodeModel> = eps.map { ep ->
    val spoiler = openIds != null && ep.id !in openIds && !isSeasonPack(ep)
    val covered = spoiler && ep.id !in revealed
    val title = if (covered && hideSpoilerTitles) "Episode ${ep.episode}" else ep.name ?: ep.headerName
    TvEpisodeModel(
        tvEpisodeKey(ep), "E${ep.episode}", title, ep.poster, ep.progressFraction(), ep.isWatched(),
        resumeKey != null && tvEpisodeKey(ep) == resumeKey && resumePosition > 0,
        spoiler = spoiler, revealed = ep.id in revealed,
        // the show's headers when the still is on the show's host (another host, TMDB for instance, does not get them); the show's artwork
        // under an episode without a still, as on the desktop title page
        stillHeaders = sameHostHeaders(ep.poster, fallback, fallbackHeaders),
        fallback = fallback, fallbackHeaders = fallbackHeaders, number = ep.episode,
    )
}

private fun UiText?.str(): String? = this?.let { runCatching { it.asStringNull(DesktopBootstrap.activity) }.getOrNull() }?.takeIf { it.isNotBlank() }

/** The facts of a title: year, type, score, certificate, length */
internal fun tvFacts(d: ResultData): List<String> = listOfNotNull(
    d.yearText.str(),
    d.typeText.str(),
    d.ratingText.str()?.let { if (it.contains("★")) it else "★ " + it },
    d.contentRatingText.str(),
    d.durationText.str(),
)


/** The big picture of the title page: full backdrop fading into the page, logo or title, facts, synopsis */
@Composable
internal fun TvDetailsHero(model: TvDetailsModel, modifier: Modifier = Modifier) {
    val c = Fluent.colors
    val hasBackdrop = !model.backdrop.isNullOrBlank()
    val poster = model.poster?.takeIf { it.isNotBlank() }
    Box(modifier.fillMaxWidth().height(196.dp)) {
        // only a portrait poster: shown whole at the right of the header (the soft enlarged copy fills the page behind it, see TvDetailsBackdrop)
        if (!hasBackdrop && poster != null) {
            TvArtImage(
                poster, Modifier.align(Alignment.TopEnd).padding(top = TvEdgeTop, end = TvGutter).height(168.dp).width(112.dp).clip(RoundedCornerShape(10.dp)).testTag("tv-details-poster"),
                ContentScale.Crop, headers = sameHostHeaders(poster, model.artSource, model.posterHeaders),
            )
        }
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth(if (!hasBackdrop && poster != null) 0.68f else 0.72f).padding(start = TvGutter, end = TvGutter, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!model.logo.isNullOrBlank() && LocalTvArtwork.current == null) {
                RemoteImage(model.logo, sameHostHeaders(model.logo, model.artSource, model.posterHeaders), model.title, Modifier.height(44.dp).width(240.dp), ContentScale.Fit, alignment = Alignment.CenterStart)
            } else {
                TvText(model.title, size = 30f, heading = true, weight = FontWeight.Bold, maxLines = 1, lineHeight = 36f)
            }
            if (model.facts.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    for ((i, f) in model.facts.withIndex()) {
                        if (i > 0) TvText("•", size = 12f, color = c.textTertiary, maxLines = 1)
                        TvText(f, size = 12.5f, color = if (f.startsWith("★")) Color(0xFFFFC53D) else c.textSecondary, weight = if (f.startsWith("★")) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, softWrap = false)
                    }
                }
            }
            model.plot?.takeIf { it.isNotBlank() }?.let { TvText(it, size = 12.5f, color = Color(0xD9FFFFFF), maxLines = 3, lineHeight = 16.5f) }
        }
    }
}

/**
 * The backdrop of a title page as the shell draws it behind the whole window (the top bar included): its wide backdrop, or with only a
 * portrait poster the poster's soft enlarged copy (the poster itself is shown whole at the right of the header, TvDetailsHero).
 */
internal fun tvDetailsBackdrop(model: TvDetailsModel): TvBackdropSpec? = when {
    !model.backdrop.isNullOrBlank() -> TvBackdropSpec(
        wide = model.backdrop, headers = sameHostHeaders(model.backdrop, model.artSource, model.posterHeaders),
    )
    !model.poster.isNullOrBlank() -> TvBackdropSpec(
        poster = model.poster, headers = sameHostHeaders(model.poster, model.artSource, model.posterHeaders),
    )
    else -> null
}

/** One of the rows (lines) of the title page: the cursor's keys and what it draws */
internal sealed class DetailRow(val line: TvLine) {
    class Actions(line: TvLine, val actions: List<TvDetailAction>) : DetailRow(line)
    class Dubs(line: TvLine, val dubs: List<TvDubModel>, val selected: Int) : DetailRow(line)
    class Seasons(line: TvLine, val seasons: List<Pair<String, Int>>, val selected: Int) : DetailRow(line)
    class Ranges(line: TvLine, val ranges: List<String>, val selected: Int, val jump: String?) : DetailRow(line)
    class Episodes(line: TvLine, val episodes: List<TvEpisodeModel>) : DetailRow(line)
    class Cast(line: TvLine, val cast: List<TvCastModel>) : DetailRow(line)
    class Similar(line: TvLine, val cards: List<com.lagradost.cloudstream3.SearchResponse>) : DetailRow(line)
}

internal class DetailLayout(val fixed: List<DetailRow>, val scroll: List<DetailRow>) {
    val all: List<DetailRow> get() = fixed + scroll

    /** The row of the episodes (its key does not move when other rows come or go: a row that arrives later never takes its place) */
    val episodeRow: DetailRow.Episodes? get() = scroll.firstOrNull { it is DetailRow.Episodes } as? DetailRow.Episodes
}

/** The keys of the scrolling rows: fixed by what the row is, not by where it is in the list */
internal const val TV_ROW_EPISODES = "scroll:episodes"
internal const val TV_ROW_CAST = "scroll:cast"
internal const val TV_ROW_SIMILAR = "scroll:similar"

/** The single item of the episodes row while its episodes are loading, failed or absent: the row keeps its key and place, so the focus stays on it */
internal const val TV_EPISODES_PLACEHOLDER = "placeholder"

/**
 * The rows of the title page as cursor lines: the actions, the dub choices, the season picker and the range chips stay above (they never
 * scroll away); episodes, cast and similar titles scroll under them, so a thousand episodes are one lazy row of a hundred at a time.
 * Every row and every item has a key of its own: the rows are named by what they show (an episode row that arrives after cast and similar
 * takes no row key away from them) and repeated titles/episodes get numbered keys, which LazyRow/LazyColumn (and the cursor) need.
 */
internal fun detailRows(model: TvDetailsModel): DetailLayout {
    val fixed = ArrayList<DetailRow>()
    val scroll = ArrayList<DetailRow>()
    if (model.actions.isNotEmpty()) fixed += DetailRow.Actions(TvLine("fixed:actions", tvUniqueIds(model.actions.map { it.id })), model.actions)
    if (model.dubs.size > 1) fixed += DetailRow.Dubs(TvLine("fixed:dubs", model.dubs.indices.map { "d$it" }, first = "d${model.selectedDubIndex.coerceIn(0, model.dubs.lastIndex)}"), model.dubs, model.selectedDubIndex)
    if (model.seasons.size > 1) fixed += DetailRow.Seasons(TvLine("fixed:seasons", model.seasons.indices.map { "s$it" }, first = "s${model.selectedSeasonIndex.coerceIn(0, model.seasons.lastIndex)}"), model.seasons, model.selectedSeasonIndex)
    if (model.ranges.size > 1 || model.jumpLabel != null) {
        val ids = model.ranges.indices.map { "r$it" } + if (model.jumpLabel != null) listOf("jump") else emptyList()
        val first = model.selectedRangeIndex.takeIf { it in model.ranges.indices }?.let { "r$it" } ?: "jump"
        fixed += DetailRow.Ranges(TvLine("fixed:ranges", ids, first = first), model.ranges, model.selectedRangeIndex, model.jumpLabel)
    }
    if (model.episodes.isNotEmpty()) {
        val ids = tvUniqueIds(model.episodes.map { it.key })
        val first = model.nextEpisodeKey?.let { k -> model.episodes.indexOfFirst { it.key == k }.takeIf { it >= 0 }?.let { ids[it] } }
        scroll += DetailRow.Episodes(TvLine(TV_ROW_EPISODES, ids, first = first), model.episodes)
    } else if (model.episodePlaceholder || model.episodesNote != null) {
        // episodes still loading, failed or none: the episodes row stands in its place (before cast and similar) with one item, so the
        // note and the loading placeholder show above them and the focus stays on the episodes row when the episodes arrive
        scroll += DetailRow.Episodes(TvLine(TV_ROW_EPISODES, listOf(TV_EPISODES_PLACEHOLDER), placeholder = true), emptyList())
    }
    if (model.cast.isNotEmpty()) scroll += DetailRow.Cast(TvLine(TV_ROW_CAST, tvUniqueIds(model.cast.map { it.key })), model.cast)
    if (model.similar.isNotEmpty()) scroll += DetailRow.Similar(TvLine(TV_ROW_SIMILAR, model.similar.indices.map { "m$it" }), model.similar)
    return DetailLayout(fixed, scroll)
}

/** One row of the title page, drawn from the model; [rowKey] is the cursor line of the row */
@Composable
private fun DetailRowView(
    row: DetailRow,
    model: TvDetailsModel,
    cursor: TvCursor,
    active: Boolean,
    onAction: (TvDetailAction) -> Unit,
    onDub: (String, Int) -> Unit,
    onSeason: (String, Int) -> Unit,
    onRange: (String, Int?) -> Unit,
    onJump: () -> Unit,
    onEpisode: (TvEpisodeModel) -> Unit,
    onEpisodeMenu: (TvEpisodeModel) -> Unit,
    onSimilar: (com.lagradost.cloudstream3.SearchResponse) -> Unit,
) {
    val c = Fluent.colors
    val rowKey = row.line.key
    when (row) {
        is DetailRow.Actions -> Row(
            Modifier.fillMaxWidth().padding(horizontal = TvGutter, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            for (action in row.actions) {
                val focused by remember(cursor, rowKey, action.id) { derivedStateOf { active && cursor.isAt(rowKey, action.id) } }
                Row(
                    Modifier.height(42.dp).tvFocus(focused, RoundedCornerShape(8.dp), 1.05f).clip(RoundedCornerShape(8.dp))
                        .background(if (action.primary) (if (focused) c.button else c.button.copy(alpha = 0.86f)) else if (focused) Color(0xFF3A3A3A) else Color(0xFF242424))
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus(rowKey, action.id); onAction(action) }
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TvText(action.icon, size = 13f, color = if (action.primary) c.onButton else if (action.active) c.accent else Color.White, maxLines = 1, softWrap = false)
                    TvText(
                        action.label, size = 14f, maxLines = 1, softWrap = false,
                        weight = if (focused || action.primary) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (action.primary) c.onButton else Color.White,
                    )
                }
            }
        }

        // a title with both dubs and subs: OK changes the edition, like the selector of the desktop title page
        is DetailRow.Dubs -> TvChipRow(cursor, rowKey, row.line.items, active, modifier = Modifier.padding(vertical = 4.dp), spacing = 7.dp) { i, id, focused ->
            val dub = row.dubs.getOrNull(i) ?: return@TvChipRow
            val selected = i == row.selected
            Box(
                Modifier.height(30.dp).tvFocus(focused, RoundedCornerShape(15.dp), 1.07f).clip(RoundedCornerShape(15.dp))
                    .background(if (focused) c.accent else if (selected) Color(0xFF3A3A3A) else Color(0xFF202020))
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus(rowKey, id); onDub(id, i) }
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                TvText(dub.label, size = 12.5f, maxLines = 1, softWrap = false, weight = if (focused || selected) FontWeight.SemiBold else FontWeight.Normal, color = if (focused || selected) Color.White else Color(0xCCFFFFFF))
            }
        }

        // the chips of seasons and episode ranges scroll sideways when the title has many, and the focused chip is kept fully in view
        is DetailRow.Seasons -> TvChipRow(cursor, rowKey, row.line.items, active, modifier = Modifier.padding(vertical = 4.dp), spacing = 7.dp) { i, id, focused ->
            val season = row.seasons.getOrNull(i) ?: return@TvChipRow
            val selected = i == row.selected
            Box(
                Modifier.height(30.dp).tvFocus(focused, RoundedCornerShape(15.dp), 1.07f).clip(RoundedCornerShape(15.dp))
                    .background(if (focused) c.accent else if (selected) Color(0xFF3A3A3A) else Color(0xFF202020))
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus(rowKey, id); onSeason(id, season.second) }
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                TvText(season.first, size = 12.5f, maxLines = 1, softWrap = false, weight = if (focused || selected) FontWeight.SemiBold else FontWeight.Normal, color = if (focused || selected) Color.White else Color(0xCCFFFFFF))
            }
        }

        is DetailRow.Ranges -> TvChipRow(cursor, rowKey, row.line.items, active, modifier = Modifier.padding(vertical = 4.dp), spacing = 7.dp) { _, id, focused ->
            if (id == "jump") {
                val label = row.jump ?: return@TvChipRow
                Box(
                    Modifier.height(28.dp).tvFocus(focused, RoundedCornerShape(14.dp), 1.07f).clip(RoundedCornerShape(14.dp))
                        .background(if (focused) c.accent else Color(0xFF16384A))
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus(rowKey, id); onJump() }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    TvText(label, size = 12f, maxLines = 1, softWrap = false, weight = if (focused) FontWeight.Bold else FontWeight.SemiBold, color = Color.White)
                }
            } else {
                val i = id.removePrefix("r").toIntOrNull() ?: return@TvChipRow
                val range = row.ranges.getOrNull(i) ?: return@TvChipRow
                val selected = i == row.selected
                Box(
                    Modifier.height(28.dp).tvFocus(focused, RoundedCornerShape(14.dp), 1.07f).clip(RoundedCornerShape(14.dp))
                        .background(if (focused) c.accent else if (selected) Color(0xFF3A3A3A) else Color(0xFF202020))
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus(rowKey, id); onRange(id, i) }
                        .padding(horizontal = 11.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    TvText(range, size = 12f, maxLines = 1, softWrap = false, weight = if (focused || selected) FontWeight.SemiBold else FontWeight.Normal, color = if (focused || selected) Color.White else Color(0xB3FFFFFF))
                }
            }
        }

        is DetailRow.Episodes -> Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = TvGutter, vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                TvText("Episodes", size = 15f, heading = true, weight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.weight(1f))
                model.episodesNote?.let { TvText(it, size = 11.5f, color = c.textSecondary, maxLines = 1, softWrap = false) }
            }
            val rowWidth = 196.dp
            if (row.episodes.isEmpty()) {
                val itemId = row.line.items.firstOrNull().orEmpty()
                val focused by remember(cursor, rowKey, itemId) { derivedStateOf { active && cursor.isAt(rowKey, itemId) } }
                if (model.episodePlaceholder) {
                    // still loading: cards of the same size and shape in the episodes' place (no picture, a quiet block), the first one
                    // carries the focus ring, so the row is where the episodes will be and the focus does not move when they arrive
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = TvGutter, vertical = 3.dp).testTag("tv-episodes-placeholder"),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        for (i in 0 until 5) {
                            Column(Modifier.width(rowWidth)) {
                                Box(
                                    Modifier.fillMaxWidth().aspectRatio(16f / 9f).then(if (i == 0) Modifier.tvFocus(focused, TvCardShape, 1.05f) else Modifier)
                                        .clip(TvCardShape).background(Color(0xFF1D1D1D)),
                                )
                                Spacer(Modifier.height(5.dp))
                                Box(Modifier.width(46.dp).height(11.dp).clip(RoundedCornerShape(3.dp)).background(Color(0xFF232323)))
                                Spacer(Modifier.height(5.dp))
                                Box(Modifier.width(132.dp).height(10.dp).clip(RoundedCornerShape(3.dp)).background(Color(0xFF1D1D1D)))
                            }
                        }
                    }
                } else {
                    // failed or none: the note stands in the episodes' place (above cast and similar), the row itself keeps the focus
                    Row(
                        Modifier.padding(horizontal = TvGutter, vertical = 3.dp),
                    ) {
                        Row(
                            Modifier.tvFocus(focused, TvCardShape, 1.02f).clip(TvCardShape).background(Color(0xFF1B1B1B)).testTag("tv-episodes-note").padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TvText("!", size = 13f, weight = FontWeight.Bold, color = c.accent, maxLines = 1)
                            TvText(model.episodesNote.orEmpty(), size = 12.5f, color = if (focused) Color.White else c.textSecondary, maxLines = 2)
                        }
                    }
                }
            } else {
            TvRow(cursor, rowKey, row.line.items, active, itemWidth = rowWidth, spacing = 12.dp) { index, id, focused ->
                val ep = row.episodes.getOrNull(index) ?: return@TvRow
                Box(Modifier.padding(vertical = 3.dp).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus(rowKey, id); onEpisode(ep) }) {
                    Column(Modifier.width(rowWidth)) {
                        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).tvFocus(focused, TvCardShape, 1.05f).clip(TvCardShape).background(if (focused) Color(0xFF2E2E2E) else Color(0xFF1B1B1B))) {
                            when {
                                ep.covered -> {
                                    // an episode ahead of the viewer while spoilers are hidden: the desktop look, a tiny stretched smear of the still
                                    // under the dark cover and the "Spoiler — show" chip (never the sharp picture); the show's own artwork when no still
                                    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFF26323C), Color(0xFF14181C)))))
                                    val softUrl = ep.still ?: ep.fallback
                                    val softHeaders = if (ep.still != null) ep.stillHeaders else ep.fallbackHeaders
                                    if (!softUrl.isNullOrBlank()) TvSoftImage(softUrl, softHeaders, Modifier.fillMaxSize().graphicsLayer { scaleX = 1.25f; scaleY = 1.25f }, tiny = true)
                                    Box(Modifier.fillMaxSize().background(Color(0x8C000000)))
                                    Box(Modifier.align(Alignment.Center).clip(RoundedCornerShape(50)).background(Color(0xB3000000)).padding(horizontal = 10.dp, vertical = 5.dp)) {
                                        TvText("Spoiler — show", size = 10.5f, weight = FontWeight.SemiBold, color = Color.White, maxLines = 1, softWrap = false)
                                    }
                                }
                                ep.still.isNullOrBlank() -> {
                                    // no still: the show's artwork softly behind a large episode number, as on the desktop title page
                                    if (!ep.fallback.isNullOrBlank()) TvSoftImage(ep.fallback, ep.fallbackHeaders, Modifier.fillMaxSize().graphicsLayer { scaleX = 1.3f; scaleY = 1.3f }, alpha = 0.9f)
                                    Box(Modifier.fillMaxSize().background(Color(0x59000000)))
                                    TvText((if (ep.number > 0) ep.number else index + 1).toString(), size = 36f, heading = true, weight = FontWeight.Bold, color = Color(0xCCFFFFFF), maxLines = 1, modifier = Modifier.align(Alignment.Center).testTag("tv-episode-number-${ep.key}"))
                                }
                                else -> {
                                    // the still with the show's headers when it is on the show's host (a site needing its Referer showed empty cards before)
                                    TvArtwork(ep.still, ep.stillHeaders, ep.title.ifBlank { model.title + " " + ep.code }, Modifier.fillMaxSize())
                                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x99000000)))))
                                }
                            }
                            if (ep.watched) {
                                Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(20.dp).clip(CircleShape).background(Fluent.colors.accent), contentAlignment = Alignment.Center) {
                                    TvText("✓", size = 11f, color = ColorsWhite, weight = FontWeight.Bold, maxLines = 1)
                                }
                            }
                            if (ep.progress > 0.01f && !ep.watched) {
                                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(4.dp).background(Color(0x4DFFFFFF))) {
                                    Box(Modifier.fillMaxWidth(ep.progress.coerceIn(0f, 1f)).height(4.dp).background(Fluent.colors.accent))
                                }
                            }
                            if (ep.current) Box(Modifier.align(Alignment.TopStart).padding(6.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xCC000000)).padding(horizontal = 5.dp, vertical = 2.dp)) {
                                TvText("Playing", size = 9.5f, color = Color.White, weight = FontWeight.SemiBold, maxLines = 1)
                            }
                        }
                        Spacer(Modifier.height(5.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TvText(ep.code, size = 12f, heading = true, weight = FontWeight.Bold, color = if (ep.watched) c.accent else if (focused) Color.White else Color(0xCCFFFFFF), maxLines = 1, softWrap = false)
                            Spacer(Modifier.width(6.dp))
                            TvText(ep.title, size = 12f, maxLines = 1, weight = if (focused) FontWeight.SemiBold else FontWeight.Normal, color = if (focused) Color.White else Color(0xB3FFFFFF))
                        }
                    }
                }
            }
            }
        }

        is DetailRow.Cast -> Column(Modifier.fillMaxWidth().padding(bottom = 2.dp)) {
            TvText("Cast", size = 15f, heading = true, weight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.padding(horizontal = TvGutter, vertical = 1.dp))
            TvRow(cursor, rowKey, row.line.items, active, itemWidth = 132.dp, spacing = 12.dp) { _, id, focused ->
                val person = row.cast.firstOrNull { it.key == id } ?: return@TvRow
                Row(Modifier.padding(vertical = 4.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(46.dp).tvFocus(focused, CircleShape, 1.08f).clip(CircleShape).background(Color(0xFF2A2A2A)), contentAlignment = Alignment.Center) {
                        if (!person.image.isNullOrBlank()) TvArtImage(person.image, Modifier.fillMaxSize(), ContentScale.Crop, headers = sameHostHeaders(person.image, model.artSource, model.posterHeaders))
                        else TvText(person.name.split(" ").mapNotNull { it.firstOrNull()?.uppercase() }.take(2).joinToString(""), size = 14f, weight = FontWeight.SemiBold, color = Color(0xCCFFFFFF), maxLines = 1)
                    }
                    Column {
                        TvText(person.name, size = 11.5f, maxLines = 2, lineHeight = 14f, weight = if (focused) FontWeight.SemiBold else FontWeight.Normal, color = if (focused) Color.White else Color(0xE6FFFFFF))
                        person.role?.let { TvText(it, size = 10f, color = c.textTertiary, maxLines = 1, lineHeight = 12f) }
                    }
                }
            }
        }

        is DetailRow.Similar -> Column(Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 6.dp)) {
            TvText("More like this", size = 15f, heading = true, weight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.padding(horizontal = TvGutter, vertical = 1.dp))
            TvRow(cursor, rowKey, row.line.items, active, itemWidth = 96.dp, spacing = 12.dp) { index, id, focused ->
                val card = row.cards.getOrNull(index) ?: return@TvRow
                TvCard(card, focused, 96.dp, landscape = false, onClick = { cursor.focus(rowKey, id); onSimilar(card) })
            }
        }
    }
}

/** The title page without its data: backdrop, actions, season and range chips, episodes, cast and similar titles */
@Composable
internal fun TvDetailsContent(
    model: TvDetailsModel,
    cursor: TvCursor,
    active: Boolean,
    onAction: (TvDetailAction) -> Unit,
    onDub: (String, Int) -> Unit = { _, _ -> },
    onSeason: (String, Int) -> Unit,
    onRange: (String, Int?) -> Unit,
    onJump: () -> Unit,
    onEpisode: (TvEpisodeModel) -> Unit,
    onEpisodeMenu: (TvEpisodeModel) -> Unit,
    onSimilar: (com.lagradost.cloudstream3.SearchResponse) -> Unit,
    onSimilarMenu: (com.lagradost.cloudstream3.SearchResponse) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Fluent.colors
    val layout = remember(model) { detailRows(model) }
    val lines = remember(layout) { layout.all.map { it.line } }
    SideEffect { cursor.sync(lines) }
    val state = rememberLazyListState()
    // the scrolling rows are found by their own keys (never by their place): a row that only arrives with the late data keeps its key,
    // and the focused row is kept in view when the rows above it appear or disappear (episodes loading after cast and similar)
    val scrollKeys = remember(layout) { layout.scroll.map { it.line.key } }
    val scrollAt = scrollKeys.indexOf(cursor.row)
    LaunchedEffect(cursor.row, scrollKeys) { if (scrollAt >= 0) keepListIndex(state, scrollAt) }
    Box(modifier.fillMaxSize()) {
        // the backdrop lies behind the whole window (the top bar included), drawn by the shell from tvDetailsBackdrop(model); the rows keep their places
        Column(Modifier.fillMaxSize()) {
            TvDetailsHero(model)
            for (row in layout.fixed) {
                DetailRowView(row, model, cursor, active, onAction, onDub, onSeason, onRange, onJump, onEpisode, onEpisodeMenu, onSimilar)
            }
            if (layout.scroll.isNotEmpty()) {
                LazyColumn(
                    state = state, modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(top = 2.dp, bottom = 14.dp),
                ) {
                    itemsIndexed(layout.scroll, key = { _, r -> r.line.key }) { _, row ->
                        DetailRowView(row, model, cursor, active, onAction, onDub, onSeason, onRange, onJump, onEpisode, onEpisodeMenu, onSimilar)
                    }
                }
            }
        }
    }
}

private val ColorsWhite = Color.White

/**
 * The keys of the title page: cursor moves, OK and Menu on its rows. It is the layer of the page itself, and off-screen tests compose it
 * with [TvDetailsContent] to drive the real title page rows without a view model.
 */
@Composable
internal fun TvDetailsKeyLayer(
    layout: DetailLayout?,
    cursor: TvCursor,
    active: Boolean,
    episodeRowKey: String?,
    onAction: (TvDetailAction) -> Unit,
    onDub: (Int) -> Unit,
    onSeason: (Int) -> Unit,
    onRange: (String, Int?) -> Unit,
    onEpisode: (Int) -> Unit,
    onEpisodeMenu: (Int) -> Unit,
    onSimilar: (com.lagradost.cloudstream3.SearchResponse) -> Unit,
    onSimilarMenu: (com.lagradost.cloudstream3.SearchResponse) -> Unit,
) {
    val rows = layout?.all.orEmpty()
    // a held OK is the Menu key only on the rows that have a menu (episodes and similar titles); elsewhere a held OK is a plain OK
    TvLayer(TvInput.PAGE, enabled = active, longOk = {
        val focused = rows.firstOrNull { it.line.key == cursor.row }
        cursor.item != null && ((focused is DetailRow.Episodes && focused.episodes.isNotEmpty()) || focused is DetailRow.Similar)
    }) { press ->
        val row = rows.firstOrNull { it.line.key == cursor.row }
        fun itemIndex(): Int {
            val item = cursor.item ?: return -1
            return row?.line?.items?.indexOf(item) ?: -1
        }
        when (press.key) {
            TvKey.Up, TvKey.Down, TvKey.Left, TvKey.Right -> {
                val k = press.key.move!!
                val moved = cursor.move(k)
                if (moved) true
                else if (k == TvMove.Up && cursor.rowIndex == 0) { TvNav.focus(tvNavSelected()); true }
                else if (row is DetailRow.Ranges && k == TvMove.Down && episodeRowKey != null) {
                    cursor.focus(episodeRowKey, cursor.itemOf(episodeRowKey)); true
                } else false
            }
            TvKey.Ok -> {
                when (row) {
                    is DetailRow.Actions -> row.actions.firstOrNull { it.id == cursor.item }?.let(onAction)
                    is DetailRow.Dubs -> itemIndex().takeIf { it >= 0 }?.let(onDub)
                    is DetailRow.Seasons -> itemIndex().takeIf { it >= 0 }?.let(onSeason)
                    is DetailRow.Ranges -> cursor.item?.let { id -> onRange(id, id.removePrefix("r").toIntOrNull()) }
                    is DetailRow.Episodes -> itemIndex().takeIf { it >= 0 }?.let(onEpisode)
                    is DetailRow.Cast -> {}
                    is DetailRow.Similar -> row.cards.getOrNull(itemIndex())?.let(onSimilar)
                    null -> {}
                }
                true
            }
            TvKey.Menu -> {
                when (row) {
                    is DetailRow.Episodes -> itemIndex().takeIf { it >= 0 }?.let(onEpisodeMenu)
                    is DetailRow.Similar -> row.cards.getOrNull(itemIndex())?.let(onSimilarMenu)
                    else -> {}
                }
                true
            }
            else -> false
        }
    }
}

/** TV mode's title page: the same view model and actions as the desktop title page, with a cursor and a row of episodes that holds a thousand */
@Composable
internal fun TvDetails(entry: Entry, route: Route.Details) {
    val ctx = DesktopBootstrap.activity
    val vm = remember(entry.id) {
        entry.vms.get<ResultViewModel2>().also { if (it.EPISODE_RANGE_SIZE != TvEpisodes.RANGE) it.EPISODE_RANGE_SIZE = TvEpisodes.RANGE }
    }
    val sync = remember(entry.id) { entry.vms.get<SyncViewModel>() }
    val cursor = rememberEntryState("tv.cursor") { TvCursor() }
    var reloadTick by remember { mutableStateOf(0) }
    LaunchedEffect(entry.id, reloadTick) {
        if (vm.page.value is Resource.Success) {
            vm.reloadEpisodes()
            tvCatching { sync.updateUserData() }
            return@LaunchedEffect
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val fillers = prefs.getBoolean(ctx.getString(com.lagradost.cloudstream3.R.string.show_fillers_key), false)
        val dub = if (ctx.getApiDubstatusSettings().contains(DubStatus.Dubbed)) DubStatus.Dubbed else DubStatus.Subbed
        val remote = route.nativeResume?.takeIf { !entry.autoStartDone }
        if (remote != null) {
            entry.autoStartDone = true
            val result = com.lagradost.desktop.resume.NativeContinueWatching.resolve(remote)
            val resolved = (result as? com.lagradost.cloudstream3.resume.ResumeCallResult.Success)?.value
            val url = resolved?.detailUrl ?: route.url
            val loading = vm.load(ctx, url, route.apiName, fillers, dub, null)
            try { loading.join() } finally { if (!currentCoroutineContext().isActive) loading.cancel() }
            if (resolved == null || !vm.resumeRemote(remote, resolved)) {
                com.lagradost.desktop.ui.Toasts.show("The saved episode could not be resumed.", true)
            }
            tvCatching { sync.addFromUrl(url) }
            return@LaunchedEffect
        }
        val start = if (route.startAction != 0 && !entry.autoStartDone) AutoResume(season = null, episode = null, id = route.startValue, startAction = route.startAction) else null
        entry.autoStartDone = true
        vm.load(ctx, route.url, route.apiName, fillers, dub, start)
        tvCatching { sync.addFromUrl(route.url) }
    }
    DisposableEffect(entry.id) {
        val listener = { _: Int? -> runCatching { sync.updateUserData() }; vm.reloadEpisodes() }
        ResultFragment.updateUIEvent += listener
        onDispose { ResultFragment.updateUIEvent -= listener }
    }
    val page by vm.page.observeAsState()
    val popup by vm.selectPopup.observeAsState()
    LaunchedEffect(popup) { popup?.let { showSelectPopup(it) } }
    val episodesRes by vm.episodes.observeAsState()
    val movieRes by vm.movie.observeAsState()
    val ranges by vm.rangeSelections.observeAsState()
    val selectedRangeIdx by vm.selectedRangeIndex.observeAsState()
    val seasons by vm.seasonSelections.observeAsState()
    val selectedSeasonIdx by vm.selectedSeasonIndex.observeAsState()
    val resume by vm.resumeWatching.observeAsState()
    val recommendations by vm.recommendations.observeAsState()
    val watch by vm.watchStatus.observeAsState()
    val trailers by vm.trailers.observeAsState()
    val dubs by vm.dubSubSelections.observeAsState()
    val dubIdx by vm.selectedDubStatusIndex.observeAsState()
    val active = LocalTvPageActive.current
    val hideSpoilers = Appearance.hideSpoilers
    val hideSpoilerTitles = Appearance.hideSpoilerTitles
    // episodes the viewer chose to reveal from their menu ("Show spoiler") while spoilers are hidden
    var revealed by remember { mutableStateOf(setOf<Int>()) }
    // one reload at a time: bumping the tick asks the loader below to fetch the title again (calling vm.load here as well loaded it twice)
    val reload: () -> Unit = { reloadTick++ }
    DisposableEffect(route) {
        val unregister = Navigator.registerRetryHandler(route) { reload() }
        onDispose { unregister() }
    }

    val success = page as? Resource.Success
    val d = success?.value
    val eps = (episodesRes as? Resource.Success)?.value.orEmpty()
    // a film or a live channel has no episode list: its one playable item is the result model's movie slot
    val movieEp = (movieRes as? Resource.Success)?.value?.second
    val resumeTarget = resume?.result
    // a film or a live channel has no episode list: its one playable item is the result model's movie slot, so the play target takes it too
    val playEp = tvPlayTarget(resumeTarget, movieEp, eps)
    val nextKey: String? = if (playEp != null && (eps.size > 1 || TvEpisodes.chips(eps.size) != null)) tvEpisodeKey(playEp) else null
    // the spoiler rule of the desktop title page (openEpisodeIds), with the account's cloud progress when it knows better
    val openIds: Set<Int>? = tvOpenEpisodeIds(eps, hideSpoilers, if (vm.hasCloudProgress()) ({ ep -> vm.cloudEpisodeIsRevealed(ep) }) else null)
    // the open episodes come from the account's cloud progress when it is known; that progress can arrive after the episodes did (the same
    // episode list), so the open set is a key of its own: without it an episode the cloud says was reached stayed covered
    val model: TvDetailsModel? = remember(*tvDetailsModelKeys(d, eps, movieEp, ranges, selectedRangeIdx, seasons, selectedSeasonIdx, resume, recommendations, watch, trailers, route.name, dubs, dubIdx, hideSpoilers, hideSpoilerTitles, revealed, openIds, episodesRes, movieRes)) {
        d?.let { data ->
            // the show's own artwork under episodes without a still (its headers go to stills on the same host only)
            val fallbackArt = data.backgroundPosterUrl ?: data.posterImage ?: route.poster
            val epModels = tvEpisodeModels(
                eps, resumeTarget?.let { tvEpisodeKey(it) }, resumeTarget?.position ?: 0L, openIds, revealed, hideSpoilerTitles,
                fallback = fallbackArt, fallbackHeaders = data.posterHeaders,
            )
            val inLib = watch != null && watch != WatchType.NONE
            val movieLike = playEp?.let { it.tvType?.isMovieType() == true } ?: false
            val label = when {
                playEp == null -> "Play"
                movieLike -> if (playEp.getRealPosition() > 0) "Resume" else "Play"
                else -> (if (playEp.getRealPosition() > 0) "Resume " else "Play ") + (if (playEp.season != null) "S${playEp.season} · " else "") + "E${playEp.episode}"
            }
            val actions = buildList {
                add(TvDetailAction("play", label, "▶", primary = true))
                if (!trailers.isNullOrEmpty()) add(TvDetailAction("trailer", "Trailer", "◉"))
                add(TvDetailAction("library", if (inLib) "In library" else "Library", if (inLib) "✓" else "＋", active = inLib))
                if (playEp != null) add(TvDetailAction("watched", if (playEp.isWatched()) "Watched" else "Mark watched", if (playEp.isWatched()) "✓" else "◯", active = playEp.isWatched()))
            }
            val rangePairs = ranges.orEmpty()
            val rangeLabels = rangePairs.map { it.first.str() ?: "${it.second.startEpisode}–${it.second.endEpisode}" }
            val chips = TvEpisodes.chips(eps.size) != null || rangePairs.size > 1
            val jumpLabel = if (chips && playEp != null) "Jump to E${playEp.episode}" else null
            // the episodes' place in the page: while they load a placeholder row stands in it, on failure or with none the note stands
            // there (above cast and similar); films and live channels have no episode list at all
            val movieTitle = movieLike || movieRes is Resource.Success
            val noEpisodesText = data.noEpisodesFoundText.str()?.takeIf { it.isNotBlank() }
            val loadingEpisodes = !movieTitle && (episodesRes is Resource.Loading || (episodesRes == null && movieRes == null))
            val episodesNote: String? = when {
                epModels.isNotEmpty() -> buildString {
                    append("${epModels.size} shown")
                    if (eps.any { it.isWatched() }) append(" \u00B7 ${eps.count { it.isWatched() }} watched")
                    if (eps.any { !it.isWatched() }) append(" \u00B7 ${eps.count { !it.isWatched() }} unwatched")
                }
                movieTitle -> null
                loadingEpisodes -> "Loading episodes\u2026"
                episodesRes is Resource.Failure -> "The episodes could not be loaded."
                else -> noEpisodesText ?: "No episodes found."
            }
            val episodePlaceholder = !movieTitle && epModels.isEmpty() && loadingEpisodes
            TvDetailsModel(
                title = data.title.ifBlank { route.name },
                logo = data.logoUrl,
                // a wide backdrop fills the page behind the content; with only a portrait poster that poster is shown whole at the right of the header
                backdrop = data.backgroundPosterUrl ?: data.posterBackgroundImage,
                poster = data.posterImage ?: route.poster,
                posterHeaders = data.posterHeaders,
                artSource = data.backgroundPosterUrl ?: data.posterImage ?: route.poster,
                facts = tvFacts(data),
                plot = data.plotText.str(),
                actions = actions,
                dubs = dubs.orEmpty().mapIndexed { i, (text, status) -> TvDubModel("d$i", text.str() ?: status.name, status) },
                selectedDubIndex = dubIdx ?: 0,
                seasons = seasons.orEmpty().map { (text, n) -> tvSeasonLabel(text.str(), n) to n },
                selectedSeasonIndex = selectedSeasonIdx ?: 0,
                ranges = rangeLabels,
                selectedRangeIndex = selectedRangeIdx ?: -1,
                jumpLabel = jumpLabel,
                nextEpisodeKey = nextKey,
                episodes = epModels,
                cast = data.actors.orEmpty().mapIndexed { i, a -> TvCastModel("cast:$i", a.actor.name, a.roleString, a.actor.image) }.filter { it.name.isNotBlank() },
                similar = recommendations.orEmpty(),
                episodesNote = episodesNote,
                episodePlaceholder = episodePlaceholder,
            )
        }
    }
    val layout: DetailLayout? = remember(model) { model?.let(::detailRows) }
    val episodeRowKey: String? = layout?.episodeRow?.line?.key

    fun chooseDub(index: Int) {
        val pick = dubs.orEmpty().getOrNull(index) ?: return
        if ((dubIdx ?: 0) != index) {
            vm.changeDubStatus(pick.second)
            episodeRowKey?.let { cursor.forget(it) }
        }
    }
    fun onAction(a: TvDetailAction) {
        when (a.id) {
            "play" -> playEp?.let { vm.handleAction(EpisodeClickEvent(ACTION_CLICK_DEFAULT, it)) }
            "trailer" -> {
                val urls = trailers.orEmpty().flatMap { t -> t.mirros.mapNotNull { it.second } }.distinct()
                if (urls.isNotEmpty()) runCatching { playTrailer(urls) }
            }
            "library" -> TvOverlays.menu("Library", "Where to keep this title", WatchType.entries.map { t ->
                TvChoice(DesktopBootstrap.activity.getString(t.stringRes), checked = t == watch) { vm.updateWatchStatus(t, ctx) }
            })
            "watched" -> playEp?.let { vm.handleAction(EpisodeClickEvent(ACTION_MARK_AS_WATCHED, it)) }
        }
    }
    fun jumpToEpisode(ep: ResultEpisode) {
        val key = tvEpisodeKey(ep)
        val row = episodeRowKey ?: return
        val at = eps.indexOfFirst { tvEpisodeKey(it) == key }
        if (at >= 0) {
            // the item of that episode in the row (an episode key that repeats gets a numbered id)
            cursor.focus(row, layout?.episodeRow?.line?.items?.getOrNull(at) ?: key)
            return
        }
        val target = ranges.orEmpty().indexOfFirst { ep.episode in it.second.startEpisode..it.second.endEpisode }
        if (target >= 0 && target != selectedRangeIdx) {
            // the other range of episodes is loaded on the way: the cursor keeps the episode wanted for when it is there
            vm.changeRange(ranges!![target].second)
            cursor.forget(row)
            cursor.focus(row, key)
        }
    }
    fun chooseRange(id: String, index: Int?) {
        val range = ranges.orEmpty()
        when {
            id == "jump" -> playEp?.let { jumpToEpisode(it) }
            index != null && index in range.indices -> {
                val picked = range[index].second
                if (selectedRangeIdx != index) {
                    vm.changeRange(picked)
                    episodeRowKey?.let { cursor.forget(it) }
                }
            }
        }
    }
    fun epMenu(ep: TvEpisodeModel) {
        // the model's episodes are the list shown, in the same order as the loaded episodes
        val real = eps.getOrNull(model?.episodes?.indexOf(ep) ?: -1) ?: return
        val choices = buildList {
            add(TvChoice("Play") { vm.handleAction(EpisodeClickEvent(ACTION_CLICK_DEFAULT, real)) })
            add(TvChoice("Start from the beginning") { StartOver.request(real.id); vm.handleAction(EpisodeClickEvent(ACTION_CLICK_DEFAULT, real)) })
            // an episode ahead of the viewer can be shown and hidden again here, as on the desktop title page
            if (ep.spoiler) add(TvChoice(if (ep.revealed) "Hide spoiler" else "Show spoiler", if (ep.revealed) "Cover the still again" else "Reveal the still of this episode") {
                revealed = if (ep.revealed) revealed - real.id else revealed + real.id
            })
            add(TvChoice(if (ep.watched) "Mark as unwatched" else "Mark as watched") { vm.handleAction(EpisodeClickEvent(ACTION_MARK_AS_WATCHED, real)) })
            add(TvChoice("Mark all up to here as watched") { vm.handleAction(EpisodeClickEvent(ACTION_MARK_WATCHED_UP_TO_THIS_EPISODE, real)) })
            add(TvChoice("Reload sources") { vm.handleAction(EpisodeClickEvent(ACTION_RELOAD_EPISODE, real)) })
        }
        TvOverlays.menu("${ep.code} · ${if (ep.covered) "Spoiler hidden" else ep.title}", if (ep.covered) null else ep.synopsis(real), choices)
    }
    Box(Modifier.fillMaxSize()) {
        when {
            d != null && model != null -> {
                TvPageBackdrop(tvDetailsBackdrop(model))
                // jump, menu and OK of the title page: the same layer the off-screen tests compose with the content
                TvDetailsKeyLayer(
                    layout = layout, cursor = cursor, active = active, episodeRowKey = episodeRowKey,
                    onAction = ::onAction,
                    onDub = { i -> dubs.orEmpty().getOrNull(i)?.let { chooseDub(i) } },
                    onSeason = { i -> seasons.orEmpty().getOrNull(i)?.let { (_, n) -> vm.changeSeason(n); episodeRowKey?.let { cursor.forget(it) } } },
                    onRange = { id, idx -> chooseRange(id, idx) },
                    onEpisode = { i -> eps.getOrNull(i)?.let { real -> vm.handleAction(EpisodeClickEvent(ACTION_CLICK_DEFAULT, real)) } },
                    onEpisodeMenu = { i -> layout?.episodeRow?.episodes?.getOrNull(i)?.let(::epMenu) },
                    onSimilar = { openCard(it) },
                    onSimilarMenu = { card ->
                        TvOverlays.menu(card.name, null, listOf(
                            TvChoice("Play", "Start or resume right away") { playCard(card) },
                            TvChoice("Open title page") { openCard(card) },
                        ))
                    },
                )
                TvDetailsContent(
                    model, cursor, active,
                    onAction = ::onAction,
                    onDub = { _, i -> chooseDub(i) },
                    onSeason = { _, n -> vm.changeSeason(n); episodeRowKey?.let { cursor.forget(it) } },
                    onRange = { id, idx -> chooseRange(id, idx) },
                    onJump = { playEp?.let { jumpToEpisode(it) } },
                    onEpisode = { ep -> eps.getOrNull(model.episodes.indexOf(ep))?.let { vm.handleAction(EpisodeClickEvent(ACTION_CLICK_DEFAULT, it)) } },
                    onEpisodeMenu = ::epMenu,
                    onSimilar = { openCard(it) },
                    onSimilarMenu = { card -> TvOverlays.menu(card.name, null, listOf(TvChoice("Play") { playCard(card) }, TvChoice("Open title page") { openCard(card) })) },
                )
            }
            page is Resource.Failure -> {
                TvPageBackdrop(null)
                val ids = listOf("retry", "back")
                SideEffect { cursor.sync(listOf(TvLine("error", ids))) }
                val rowKey = "error"
                fun act(id: String) { if (id == "retry") reload() else Navigator.back() }
                TvLayer(TvInput.PAGE, enabled = active) { press ->
                    when (press.key) {
                        TvKey.Left -> { cursor.move(TvMove.Left); true }
                        TvKey.Right -> { cursor.move(TvMove.Right); true }
                        TvKey.Ok -> { cursor.item?.let(::act); true }
                        TvKey.Up -> { TvNav.focus(tvNavSelected()); true }
                        else -> false
                    }
                }
                Column(Modifier.fillMaxSize().padding(top = 40.dp)) {
                    TvNotice("Could not load “${route.name.ifBlank { route.apiName }}”", (page as? Resource.Failure)?.errorString)
                    Row(Modifier.padding(horizontal = TvGutter, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        for ((i, id) in ids.withIndex()) {
                            val focused by remember(cursor, rowKey, id, active) { derivedStateOf { active && cursor.isAt(rowKey, id) } }
                            TvButton(if (i == 0) "Try again" else "Back", focused, primary = i == 0) { cursor.focus(rowKey, id); act(id) }
                        }
                    }
                }
            }
            else -> {
                // loading: one focusable action so the remote is never without anything to press
                val rowKey = "loading"
                SideEffect { cursor.sync(listOf(TvLine(rowKey, listOf("reload")))) }
                val focused by remember(cursor, active) { derivedStateOf { active && cursor.isAt(rowKey, "reload") } }
                TvLayer(TvInput.PAGE, enabled = active) { press ->
                    when (press.key) {
                        TvKey.Ok -> { reload(); true }
                        TvKey.Up -> { TvNav.focus(tvNavSelected()); true }
                        else -> false
                    }
                }
                // loading: the poster's soft copy behind the whole window while the details arrive (no picture overflowing the page)
                TvPageBackdrop(route.poster?.takeIf { it.isNotBlank() }?.let { TvBackdropSpec(poster = it, alpha = 0.45f) })
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.align(Alignment.Center).padding(horizontal = TvGutter), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvText(route.name.ifBlank { "Loading…" }, size = 28f, heading = true, weight = FontWeight.Bold, maxLines = 2, lineHeight = 34f)
                        TvText("Getting the details from ${route.apiName}…", size = 13.5f, color = Fluent.colors.textSecondary, maxLines = 1)
                        Row(Modifier.padding(top = 6.dp)) {
                            TvButton("Reload", focused, primary = true) { cursor.focus(rowKey, "reload"); reload() }
                        }
                    }
                }
            }
        }
    }
}

private fun TvEpisodeModel.synopsis(ep: ResultEpisode): String? = ep.description?.takeIf { it.isNotBlank() }
