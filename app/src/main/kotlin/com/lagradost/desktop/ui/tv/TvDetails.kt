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
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.watchedFraction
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
)

internal class TvCastModel(val key: String, val name: String, val role: String?, val image: String?)

/** Everything the title page shows, taken from the result view model once and drawn without it */
internal class TvDetailsModel(
    val title: String,
    val logo: String?,
    val backdrop: String?,
    val facts: List<String>,
    val plot: String?,
    val actions: List<TvDetailAction>,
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
)

internal fun tvEpisodeKey(ep: ResultEpisode): String = ep.id?.toString() ?: "${ep.season ?: 0}:${ep.episode}:${ep.headerName.orEmpty()}"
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
    Box(modifier.fillMaxWidth().height(196.dp)) {
        if (!model.backdrop.isNullOrBlank()) {
            TvArtImage(model.backdrop, Modifier.fillMaxSize(), ContentScale.Crop, alpha = 0.6f)
        } else {
            Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFF1A2E3B), Color(0xFF101010)))))
        }
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color(0x26101010), 0.45f to Color(0xA6101010), 1f to c.bg)))
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Color(0xD9101010), 0.5f to Color(0x80101010), 1f to Color.Transparent)))
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth(0.72f).padding(start = TvGutter, end = TvGutter, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!model.logo.isNullOrBlank() && LocalTvArtwork.current == null) {
                RemoteImage(model.logo, null, model.title, Modifier.height(44.dp).width(240.dp), ContentScale.Fit, alignment = Alignment.CenterStart)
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

/** One of the rows (lines) of the title page: the cursor's keys and what it draws */
private sealed class DetailRow(val line: TvLine) {
    class Actions(line: TvLine, val actions: List<TvDetailAction>) : DetailRow(line)
    class Seasons(line: TvLine, val seasons: List<Pair<String, Int>>, val selected: Int) : DetailRow(line)
    class Ranges(line: TvLine, val ranges: List<String>, val selected: Int, val jump: String?) : DetailRow(line)
    class Episodes(line: TvLine, val episodes: List<TvEpisodeModel>) : DetailRow(line)
    class Cast(line: TvLine, val cast: List<TvCastModel>) : DetailRow(line)
    class Similar(line: TvLine, val cards: List<com.lagradost.cloudstream3.SearchResponse>) : DetailRow(line)
}
private class DetailLayout(val fixed: List<DetailRow>, val scroll: List<DetailRow>) {
    val all: List<DetailRow> get() = fixed + scroll
}

/**
 * The rows of the title page as cursor lines: the actions, the season picker and the range chips stay above (they never scroll away);
 * episodes, cast and similar titles scroll under them, so a thousand episodes are one lazy row of a hundred at a time.
 */
private fun detailRows(model: TvDetailsModel): DetailLayout {
    val fixed = ArrayList<DetailRow>()
    val scroll = ArrayList<DetailRow>()
    if (model.actions.isNotEmpty()) fixed += DetailRow.Actions(TvLine("fixed:actions", model.actions.map { it.id }), model.actions)
    if (model.seasons.size > 1) fixed += DetailRow.Seasons(TvLine("fixed:seasons", model.seasons.indices.map { "s$it" }, first = "s${model.selectedSeasonIndex.coerceAtLeast(0)}"), model.seasons, model.selectedSeasonIndex)
    if (model.ranges.size > 1 || model.jumpLabel != null) {
        val ids = model.ranges.indices.map { "r$it" } + if (model.jumpLabel != null) listOf("jump") else emptyList()
        val first = model.selectedRangeIndex.takeIf { it in model.ranges.indices }?.let { "r$it" } ?: "jump"
        fixed += DetailRow.Ranges(TvLine("fixed:ranges", ids, first = first), model.ranges, model.selectedRangeIndex, model.jumpLabel)
    }
    if (model.episodes.isNotEmpty()) {
        val first = model.nextEpisodeKey?.takeIf { k -> model.episodes.any { it.key == k } }
        scroll += DetailRow.Episodes(TvLine("scroll:${scroll.size}", model.episodes.map { it.key }, first = first), model.episodes)
    }
    if (model.cast.isNotEmpty()) scroll += DetailRow.Cast(TvLine("scroll:${scroll.size}", model.cast.map { it.key }), model.cast)
    if (model.similar.isNotEmpty()) scroll += DetailRow.Similar(TvLine("scroll:${scroll.size}", model.similar.indices.map { "m|${model.similar[it].url}|${model.similar[it].apiName}" }), model.similar)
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

        is DetailRow.Seasons -> Row(
            Modifier.fillMaxWidth().padding(horizontal = TvGutter, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            TvText("Season", size = 12f, color = c.textSecondary, maxLines = 1, softWrap = false, modifier = Modifier.padding(end = 4.dp))
            for ((i, season) in row.seasons.withIndex()) {
                val id = "s$i"
                val focused by remember(cursor, rowKey, id) { derivedStateOf { active && cursor.isAt(rowKey, id) } }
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
        }

        is DetailRow.Ranges -> Row(
            Modifier.fillMaxWidth().padding(horizontal = TvGutter, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            // the heading right below names the row: the chips get the whole width (ten ranges and the jump button fit at 960 units)
            for ((i, range) in row.ranges.withIndex()) {
                val id = "r$i"
                val focused by remember(cursor, rowKey, id) { derivedStateOf { active && cursor.isAt(rowKey, id) } }
                val selected = i == row.selected
                Box(
                    Modifier.height(28.dp).tvFocus(focused, RoundedCornerShape(14.dp), 1.07f).clip(RoundedCornerShape(14.dp))
                        .background(if (focused) c.accent else if (selected) Color(0xFF3A3A3A) else Color(0xFF202020))
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus(rowKey, id); onRange(id, i) }
                        .padding(horizontal = 9.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    TvText(range, size = 11.5f, maxLines = 1, softWrap = false, weight = if (focused || selected) FontWeight.SemiBold else FontWeight.Normal, color = if (focused || selected) Color.White else Color(0xB3FFFFFF))
                }
            }
            row.jump?.let { label ->
                val id = "jump"
                val focused by remember(cursor, rowKey, id) { derivedStateOf { active && cursor.isAt(rowKey, id) } }
                Box(
                    Modifier.height(28.dp).padding(start = 2.dp).tvFocus(focused, RoundedCornerShape(14.dp), 1.07f).clip(RoundedCornerShape(14.dp))
                        .background(if (focused) c.accent else Color(0xFF16384A))
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus(rowKey, id); onJump() }
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    TvText(label, size = 11.5f, maxLines = 1, softWrap = false, weight = if (focused) FontWeight.Bold else FontWeight.SemiBold, color = Color.White)
                }
            }
        }

        is DetailRow.Episodes -> Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = TvGutter, vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                TvText("Episodes", size = 15f, heading = true, weight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.weight(1f))
                model.episodesNote?.let { TvText(it, size = 11.5f, color = c.textSecondary, maxLines = 1, softWrap = false) }
            }
            val rowWidth = 196.dp
            TvRow(cursor, rowKey, row.line.items, active, itemWidth = rowWidth, spacing = 12.dp) { _, id, focused ->
                val ep = row.episodes.firstOrNull { it.key == id } ?: return@TvRow
                Box(Modifier.padding(vertical = 3.dp).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus(rowKey, id); onEpisode(ep) }) {
                    Column(Modifier.width(rowWidth)) {
                        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).tvFocus(focused, TvCardShape, 1.05f).clip(TvCardShape).background(if (focused) Color(0xFF2E2E2E) else Color(0xFF1B1B1B))) {
                            TvArtwork(ep.still, null, ep.title.ifBlank { model.title + " " + ep.code }, Modifier.fillMaxSize())
                            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x99000000)))))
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

        is DetailRow.Cast -> Column(Modifier.fillMaxWidth().padding(bottom = 2.dp)) {
            TvText("Cast", size = 15f, heading = true, weight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.padding(horizontal = TvGutter, vertical = 1.dp))
            TvRow(cursor, rowKey, row.line.items, active, itemWidth = 132.dp, spacing = 12.dp) { _, id, focused ->
                val person = row.cast.firstOrNull { it.key == id } ?: return@TvRow
                Row(Modifier.padding(vertical = 4.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(46.dp).tvFocus(focused, CircleShape, 1.08f).clip(CircleShape).background(Color(0xFF2A2A2A)), contentAlignment = Alignment.Center) {
                        if (!person.image.isNullOrBlank()) TvArtImage(person.image, Modifier.fillMaxSize(), ContentScale.Crop)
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
    val keep = rememberListRowKeeper(state, "scroll", 1)
    LaunchedEffect(cursor.row, lines) { if (cursor.row?.startsWith("scroll:") == true) keep(cursor) }
    Column(modifier.fillMaxSize()) {
        TvDetailsHero(model)
        for (row in layout.fixed) {
            DetailRowView(row, model, cursor, active, onAction, onSeason, onRange, onJump, onEpisode, onEpisodeMenu, onSimilar)
        }
        if (layout.scroll.isEmpty()) {
            model.episodesNote?.let { TvText(it, size = 12.5f, color = c.textSecondary, maxLines = 1, modifier = Modifier.padding(horizontal = TvGutter, vertical = 8.dp)) }
        } else {
            LazyColumn(
                state = state, modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(top = 2.dp, bottom = 14.dp),
            ) {
                itemsIndexed(layout.scroll, key = { _, r -> r.line.key }) { _, row ->
                    DetailRowView(row, model, cursor, active, onAction, onSeason, onRange, onJump, onEpisode, onEpisodeMenu, onSimilar)
                }
            }
        }
    }
}

private val ColorsWhite = Color.White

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
            runCatching { sync.updateUserData() }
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
            runCatching { sync.addFromUrl(url) }
            return@LaunchedEffect
        }
        val start = if (route.startAction != 0 && !entry.autoStartDone) AutoResume(season = null, episode = null, id = route.startValue, startAction = route.startAction) else null
        entry.autoStartDone = true
        vm.load(ctx, route.url, route.apiName, fillers, dub, start)
        runCatching { sync.addFromUrl(route.url) }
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
    val active = LocalTvPageActive.current
    val reload: () -> Unit = {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val fillers = prefs.getBoolean(ctx.getString(com.lagradost.cloudstream3.R.string.show_fillers_key), false)
        val dub = if (ctx.getApiDubstatusSettings().contains(DubStatus.Dubbed)) DubStatus.Dubbed else DubStatus.Subbed
        vm.load(ctx, route.url, route.apiName, fillers, dub, null)
        reloadTick++
    }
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
    val playEp = tvPlayTarget(resumeTarget, movieEp, eps)
    val playModel = playEp?.let { ep ->
        TvEpisodeModel(tvEpisodeKey(ep), "E${ep.episode}", ep.name ?: ep.headerName, ep.poster, ep.progressFraction(), ep.isWatched(), false)
    }
    val nextKey: String? = if (playEp != null && (eps.size > 1 || TvEpisodes.chips(eps.size) != null)) tvEpisodeKey(playEp) else null
    val model: TvDetailsModel? = remember(d, eps, movieEp, ranges, selectedRangeIdx, seasons, selectedSeasonIdx, resume, recommendations, watch, trailers, route.name) {
        d?.let { data ->
            val epModels = eps.map { ep ->
                TvEpisodeModel(tvEpisodeKey(ep), "E${ep.episode}", ep.name ?: ep.headerName, ep.poster, ep.progressFraction(), ep.isWatched(), resumeTarget?.let { tvEpisodeKey(it) == tvEpisodeKey(ep) && it.position > 0 } == true)
            }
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
            val episodesNote = if (epModels.isNotEmpty()) buildString {
                append("${epModels.size} shown")
                if (eps.any { it.isWatched() }) append(" · ${eps.count { it.isWatched() }} watched")
                if (eps.any { !it.isWatched() }) append(" · ${eps.count { !it.isWatched() }} unwatched")
            } else if (episodesRes is Resource.Loading) "Loading episodes…" else null
            TvDetailsModel(
                title = data.title.ifBlank { route.name },
                logo = data.logoUrl,
                backdrop = data.backgroundPosterUrl ?: data.posterBackgroundImage ?: data.posterImage ?: route.poster,
                facts = tvFacts(data),
                plot = data.plotText.str(),
                actions = actions,
                seasons = seasons.orEmpty().map { (text, n) -> (text.str()?.replace(Regex("^Season\\\\s+"), "S") ?: "S$n") to n },
                selectedSeasonIndex = selectedSeasonIdx ?: 0,
                ranges = rangeLabels,
                selectedRangeIndex = selectedRangeIdx ?: -1,
                jumpLabel = jumpLabel,
                nextEpisodeKey = nextKey,
                episodes = epModels,
                cast = data.actors.orEmpty().mapIndexed { i, a -> TvCastModel("cast:$i", a.actor.name, a.roleString, a.actor.image) }.filter { it.name.isNotBlank() },
                similar = recommendations.orEmpty(),
                episodesNote = episodesNote,
            )
        }
    }
    val episodeRowKey: String? = remember(model) { model?.let { m -> detailRows(m).scroll.firstOrNull { it is DetailRow.Episodes }?.line?.key } }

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
        if (eps.any { tvEpisodeKey(it) == key }) {
            cursor.focus(row, key)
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
        val real = eps.firstOrNull { tvEpisodeKey(it) == ep.key } ?: return
        TvOverlays.menu("${ep.code} · ${ep.title}", ep.synopsis(real), listOf(
            TvChoice("Play") { vm.handleAction(EpisodeClickEvent(ACTION_CLICK_DEFAULT, real)) },
            TvChoice("Start from the beginning") { StartOver.request(real.id); vm.handleAction(EpisodeClickEvent(ACTION_CLICK_DEFAULT, real)) },
            TvChoice(if (ep.watched) "Mark as unwatched" else "Mark as watched") { vm.handleAction(EpisodeClickEvent(ACTION_MARK_AS_WATCHED, real)) },
            TvChoice("Mark all up to here as watched") { vm.handleAction(EpisodeClickEvent(ACTION_MARK_WATCHED_UP_TO_THIS_EPISODE, real)) },
            TvChoice("Reload sources") { vm.handleAction(EpisodeClickEvent(ACTION_RELOAD_EPISODE, real)) },
        ))
    }
    Box(Modifier.fillMaxSize()) {
        when {
            d != null && model != null -> {
                val layout = remember(model) { detailRows(model) }
                val rows = layout.all
                // Jump and menu of the title page: handled in the same layer as the cursor
                TvLayer(TvInput.PAGE, enabled = active, longOk = { true }) { press ->
                    val row = rows.firstOrNull { it.line.key == cursor.row }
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
                                is DetailRow.Actions -> row.actions.firstOrNull { it.id == cursor.item }?.let(::onAction)
                                is DetailRow.Seasons -> cursor.item?.let { id -> row.seasons.getOrNull(id.removePrefix("s").toIntOrNull() ?: -1)?.let { (_, n) -> vm.changeSeason(n); cursor.forget("episodes") } }
                                is DetailRow.Ranges -> cursor.item?.let { id -> chooseRange(id, id.removePrefix("r").toIntOrNull()) }
                                is DetailRow.Episodes -> row.episodes.firstOrNull { it.key == cursor.item }?.let { ep -> vm.handleAction(EpisodeClickEvent(ACTION_CLICK_DEFAULT, eps.first { tvEpisodeKey(it) == ep.key })) }
                                is DetailRow.Cast -> {}
                                is DetailRow.Similar -> cursor.item?.let { id -> row.line.items.indexOf(id).let { row.cards.getOrNull(it)?.let { openCard(it) } } }
                                null -> {}
                            }
                            true
                        }
                        TvKey.Menu -> {
                            when (row) {
                                is DetailRow.Episodes -> row.episodes.firstOrNull { it.key == cursor.item }?.let(::epMenu)
                                is DetailRow.Similar -> cursor.item?.let { id -> row.line.items.indexOf(id).let { row.cards.getOrNull(it)?.let { card ->
                                    TvOverlays.menu(card.name, null, listOf(
                                        TvChoice("Play", "Start or resume right away") { playCard(card) },
                                        TvChoice("Open title page") { openCard(card) },
                                    ))
                                } } }
                                else -> {}
                            }
                            true
                        }
                        else -> false
                    }
                }
                TvDetailsContent(
                    model, cursor, active,
                    onAction = ::onAction,
                    onSeason = { _, n -> vm.changeSeason(n); episodeRowKey?.let { cursor.forget(it) } },
                    onRange = { id, idx -> chooseRange(id, idx) },
                    onJump = { playEp?.let { jumpToEpisode(it) } },
                    onEpisode = { ep -> eps.firstOrNull { tvEpisodeKey(it) == ep.key }?.let { vm.handleAction(EpisodeClickEvent(ACTION_CLICK_DEFAULT, it)) } },
                    onEpisodeMenu = ::epMenu,
                    onSimilar = { openCard(it) },
                    onSimilarMenu = { card -> TvOverlays.menu(card.name, null, listOf(TvChoice("Play") { playCard(card) }, TvChoice("Open title page") { openCard(card) })) },
                )
            }
            page is Resource.Failure -> {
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
                Box(Modifier.fillMaxSize()) {
                    if (!route.poster.isNullOrBlank()) RemoteImage(route.poster, null, null, Modifier.fillMaxSize(), ContentScale.Crop, alpha = 0.22f)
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
