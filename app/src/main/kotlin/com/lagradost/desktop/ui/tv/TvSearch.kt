package com.lagradost.desktop.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.rememberCoroutineScope
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.search.SearchViewModel
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.core.appVm
import com.lagradost.desktop.core.observeAsState
import com.lagradost.desktop.core.rememberEntryState
import com.lagradost.desktop.tv.TvCursor
import com.lagradost.desktop.tv.TvInput
import com.lagradost.desktop.tv.TvKey
import com.lagradost.desktop.tv.TvLayer
import com.lagradost.desktop.tv.TvLine
import com.lagradost.desktop.tv.TvMove
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.screens.home.openCard
import com.lagradost.desktop.ui.screens.home.playCard
import kotlinx.coroutines.ensureActive

/** The results of a search: every extension's list, one after another, the same title once */
internal fun tvFlattenSearch(lists: List<Pair<String, List<SearchResponse>>>): List<SearchResponse> {
    val seen = HashSet<String>()
    val out = ArrayList<SearchResponse>()
    for ((_, items) in lists) for (card in items) {
        if (seen.add(card.url + "|" + card.apiName)) out += card
    }
    return out
}

/** The search page without its data: the search box, then the results as a grid of posters (or what is happening instead) */
@Composable
internal fun TvSearchContent(
    query: String,
    submitted: String,
    results: List<SearchResponse>,
    loading: Boolean,
    failed: String?,
    cursor: TvCursor,
    active: Boolean,
    onCard: (SearchResponse) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Fluent.colors
    val columns = tvColumns(112.dp)
    val ids = remember(results) { tvSearchIds(results) }
    val lines = remember(ids, query) { listOf(TvLine("field", listOf("query"))) + gridLines("results", ids, columns) }
    SideEffect { cursor.sync(lines) }
    Column(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = TvGutter, vertical = 4.dp)) {
            TvText("Search", size = 26f, heading = true, weight = FontWeight.Bold, maxLines = 1, lineHeight = 32f)
            Box(Modifier.fillMaxWidth(0.62f).height(44.dp).padding(top = 6.dp), contentAlignment = Alignment.CenterStart) {}
            // the box: OK opens the on-screen keyboard, the same box shows what was typed with a real keyboard
            val fieldFocused by remember(cursor, active) { derivedStateOf { active && cursor.isAt("field", "query") } }
            Row(
                Modifier.fillMaxWidth(0.7f).height(42.dp).tvFocus(fieldFocused, RoundedCornerShape(8.dp), 1.02f).clip(RoundedCornerShape(8.dp))
                    .background(if (fieldFocused) Color(0xFF2A2A2A) else Color(0xFF1E1E1E))
                    .then(if (fieldFocused) Modifier.border(2.dp, c.accent, RoundedCornerShape(8.dp)) else Modifier)
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TvText("⌕", size = 18f, color = if (fieldFocused) Color.White else c.textSecondary, maxLines = 1)
                if (query.isEmpty()) TvText("Titles, genres, people…", size = 16f, color = c.textTertiary, maxLines = 1, modifier = Modifier.weight(1f))
                else TvText(query, size = 17f, weight = FontWeight.Medium, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (fieldFocused) TvText("OK to type", size = 11f, color = c.textTertiary, maxLines = 1, softWrap = false)
            }
            TvText(
                when {
                    loading -> "Searching all extensions…"
                    submitted.isNotBlank() && failed == null -> "${results.size} results for “$submitted”"
                    submitted.isNotBlank() -> "Search failed"
                    else -> "Searches every extension you have installed."
                },
                size = 12f, color = c.textSecondary, maxLines = 1, modifier = Modifier.padding(top = 6.dp),
            )
        }
        when {
            loading && results.isEmpty() -> TvNotice("Searching…", "Looking for “$submitted” in your extensions.")
            failed != null && results.isEmpty() -> TvNotice("Search failed", failed)
            submitted.isNotBlank() && results.isEmpty() && !loading -> TvNotice("No results for “$submitted”", "Check the spelling, or try a shorter name.")
            results.isEmpty() -> TvNotice("Find something to watch", "Press OK on the search box and type with the remote's on-screen keyboard.")
            else -> TvGrid(cursor, "results", ids, columns, active, contentPadding = PaddingValues(start = TvGutter, end = TvGutter, top = 4.dp, bottom = 20.dp)) { index, _, focused ->
                results.getOrNull(index)?.let { TvPosterGridCard(it, focused) }
            }
        }
    }
}

/** TV mode's Search: a virtual on-screen keyboard for the remote (a real keyboard types into the same box) and results in a grid */
@Composable
internal fun TvSearch(route: Route.Search) {
    val vm = appVm<SearchViewModel>()
    val cursor = rememberEntryState("tv.cursor") { TvCursor() }
    var query by rememberEntryState("tvsearch:query") { mutableStateOf(route.query.orEmpty()) }
    var submitted by rememberEntryState("tvsearch:submitted") { mutableStateOf(route.query.orEmpty()) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(route.nonce) {
        route.query?.let { if (it != query) { query = it; submitted = it } }
    }
    // the query whose results the view model holds: kept with the search page's entry, so coming Back from a title does not search again
    var searched by rememberEntryState("tvsearch:searched") { mutableStateOf<String?>(null) }
    // each Done/Search of the keyboard asks again (the same words after a failed search must not be dropped by the effect key)
    var searchTick by rememberEntryState("tvsearch:tick") { mutableStateOf(0) }
    // the query the results belong to: a new one cancels the search still running; the same words are searched again when the last try failed
    LaunchedEffect(submitted, route.only, searchTick) {
        val q = submitted.trim()
        if (q.isBlank()) { vm.clearSearch(); searched = null; return@LaunchedEffect }
        if (!tvSearchNeeded(q, searched, tvSearchHasResults(vm.searchResponse.value))) return@LaunchedEffect
        searched = q
        vm.searchAndCancel(query = q, providersActive = setOfNotNull(route.only))
    }
    val response by vm.searchResponse.observeAsState()
    val grouped by vm.currentSearch.observeAsState()
    val results = remember(response, grouped) {
        val map = grouped
        if (!map.isNullOrEmpty()) tvFlattenSearch(map.map { it.key to it.value.list })
        else (response as? Resource.Success)?.value?.list.orEmpty()
    }
    val loading = response is Resource.Loading
    val failed = (response as? Resource.Failure)?.errorString
    val active = LocalTvPageActive.current
    val openKeyboard: (String) -> Unit = { initial ->
        TvOverlays.keyboard(
            title = "Search", initial = initial, hint = "Titles, genres, people…", doneLabel = "Search",
            action = "search",
            onChange = { query = it },
            onDone = { text ->
                query = text
                val q = text.trim()
                if (q.isNotBlank()) {
                    submitted = q
                    // the same words as before (a failed search): the tick makes the search run again, not only a new string
                    searchTick++
                    cursor.focus("results:0")
                } else cursor.focus("field", "query")
            },
            onCancel = { cursor.focus("field", "query") },
        )
    }
    TvLayer(
        TvInput.PAGE, enabled = active,
        onText = { typed ->
            if (cursor.row == null || cursor.row == "field") { query += typed; true }
            else false
        },
        onBackspace = {
            // Backspace on an empty search box is Back (it goes through as the Back key); with text in it, it deletes the last letter
            if (cursor.row == null || cursor.row == "field") {
                if (query.isNotEmpty()) { query = query.dropLast(1); true } else false
            } else false
        },
    ) { press ->
        when (press.key) {
            TvKey.Up, TvKey.Down, TvKey.Left, TvKey.Right -> {
                val k = press.key.move!!
                if (cursor.move(k)) true
                else if (k == TvMove.Up) { TvNav.focus(tvNavSelected()); true }
                else false
            }
            TvKey.Ok -> {
                if (cursor.row == "field") openKeyboard(query)
                else cursor.item?.let { id -> results.getOrNull(tvSearchIds(results).indexOf(id))?.let { openCard(it) } }
                true
            }
            TvKey.Menu -> {
                if (cursor.row != "field") cursor.item?.let { id ->
                    results.getOrNull(tvSearchIds(results).indexOf(id))?.let { card ->
                        TvOverlays.menu(card.name, null, listOf(
                            TvChoice("Play", "Start or resume right away") { playCard(card) },
                            TvChoice("Open title page") { openCard(card) },
                        ))
                    }
                }
                true
            }
            else -> false
        }
    }
    Box(Modifier.fillMaxSize()) {
        TvSearchContent(
            query = query, submitted = submitted.trim(), results = results, loading = loading, failed = failed,
            cursor = cursor, active = active, onCard = { openCard(it) },
        )
    }
}

/** Keys of the result cards of the search grid: numbered when two results share address, extension and name (a lazy grid needs unique keys) */
internal fun tvSearchIds(results: List<SearchResponse>): List<String> = tvUniqueIds(results.indices.map { "r|${results[it].url}|${results[it].apiName}|${results[it].name}" })

/**
 * Whether the view model has to search: a blank box only clears the results; the query whose results it still holds (coming Back from a
 * title to the same search) is not searched again, which used to cancel the running search or clear the results and fetch them all over.
 */
internal fun tvSearchNeeded(query: String, searched: String?, hasResponse: Boolean): Boolean {
    val q = query.trim()
    if (q.isBlank()) return false
    return !(q == searched && hasResponse)
}

/** True only for results the view model actually holds: a failure is not kept, so the same words search again */
internal fun tvSearchHasResults(response: Resource<*>?): Boolean = response is Resource.Success

/** The search results the desktop Search page found, flattened (for pages that hand their query over) */
@Composable
internal fun rememberSearchQuery(route: Route.Search): String? = route.query
