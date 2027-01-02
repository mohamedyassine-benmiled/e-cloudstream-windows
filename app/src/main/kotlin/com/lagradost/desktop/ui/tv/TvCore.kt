package com.lagradost.desktop.ui.tv

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lagradost.desktop.tv.TvCursor
import com.lagradost.desktop.tv.TvInput
import com.lagradost.desktop.tv.TvKeyboardKeys
import com.lagradost.desktop.tv.TvPhoneBridge
import com.lagradost.desktop.tv.TvKeyboardModel
import com.lagradost.desktop.tv.TvKey
import com.lagradost.desktop.tv.TvLayer
import com.lagradost.desktop.tv.TvLine
import com.lagradost.desktop.tv.TvMetrics
import com.lagradost.desktop.tv.TvMove
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentFonts
import com.lagradost.desktop.ui.fluent.Motion

/** Margins of TV mode: the edge an old TV may cut off, and the rows of the page */
val TvGutter: Dp = TvMetrics.EDGE_X.dp
val TvEdgeTop: Dp = TvMetrics.EDGE_Y.dp
val TvCardShape = RoundedCornerShape(10.dp)
val TvFocusColor = TvTokens.Ring

/** Text of TV mode: the app's fonts, a size in the 960 x 540 units of the layout */
@Composable
internal fun TvText(
    text: String,
    modifier: Modifier = Modifier,
    size: Float = 14f,
    color: Color = Color.Unspecified,
    weight: FontWeight = FontWeight.Normal,
    heading: Boolean = false,
    maxLines: Int = 2,
    lineHeight: Float = size * 1.28f,
    textAlign: TextAlign = TextAlign.Start,
    letterSpacing: Float = 0f,
    overflow: TextOverflow = TextOverflow.Ellipsis,
    softWrap: Boolean = true,
) {
    val col = if (color == Color.Unspecified) Fluent.colors.text else color
    BasicText(
        text = text,
        modifier = modifier,
        style = TextStyle(
            color = col, fontSize = size.sp, lineHeight = lineHeight.sp, fontWeight = weight,
            fontFamily = if (heading) FluentFonts.heading else FluentFonts.text,
            textAlign = textAlign, letterSpacing = letterSpacing.sp,
        ),
        overflow = overflow, softWrap = softWrap, maxLines = maxLines,
    )
}

/**
 * What a focused element looks like: a light ring outside it with a gap, a little larger and above its neighbours; the scale is read only
 * where it is drawn. [lift] adds a soft shadow under opaque elements (never in low-end mode): the ring alone marks the focus.
 */
@Composable
internal fun Modifier.tvFocus(
    focused: Boolean,
    shape: Shape = TvCardShape,
    scale: Float = TvScale.CARD,
    gap: Dp = TvRingGap,
    lift: Boolean = false,
): Modifier {
    val grow by animateFloatAsState(
        if (focused) scale else 1f,
        if (Appearance.motion == Motion.Off) tween(1) else tween(110),
        label = "tvFocusScale",
    )
    val shadow = focused && lift && !Appearance.light && !com.lagradost.desktop.platform.Graphics.isSoftwareRenderer
    return this
        .zIndex(if (focused) 1f else 0f)
        .graphicsLayer { scaleX = grow; scaleY = grow }
        .then(if (focused) Modifier.tvRing(shape, gap) else Modifier)
        .then(if (shadow) Modifier.shadow(12.dp, shape, clip = false) else Modifier)
}

/** A chip (edition, season, episode range, watch type): plain text until it is chosen or focused; [jump] is tinted with the accent */
@Composable
internal fun TvChip(
    label: String,
    focused: Boolean,
    selected: Boolean,
    minWidth: Dp = 0.dp,
    size: Float = 14f,
    jump: Boolean = false,
    height: Dp = 30.dp,
    onClick: () -> Unit,
) {
    val c = Fluent.colors
    // a true pill at any height (30 dp and 40 dp chips alike: the ends are half circles)
    val shape = RoundedCornerShape(height / 2)
    Box(
        Modifier.height(height).widthIn(min = minWidth).tvFocus(focused, shape, TvScale.BUTTON).clip(shape)
            .background(if (focused) TvTokens.FocusFill else if (jump) c.accent.copy(alpha = 0.18f) else if (selected) TvTokens.Selected else Color.Transparent)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .padding(horizontal = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        TvText(
            label, size = size, maxLines = 1, softWrap = false,
            weight = if (focused || selected || jump) FontWeight.Bold else FontWeight.Normal,
            color = if (focused || selected) c.text else if (jump) lerp(c.accent, Color.White, 0.6f) else c.textSecondary,
        )
    }
}

/** Lines of a vertical list: one item on each */
internal fun verticalLines(prefix: String, ids: List<String>): List<TvLine> = ids.mapIndexed { i, id -> TvLine("$prefix:$i", listOf(id)) }

/**
 * runCatching for the suspending work of TV pages: a CancellationException is let through. A load cancelled because the cursor moved on or
 * the page was left is not a failed load: swallowing it would stop further loading ("no more items") or write a half answer over the next one.
 */
internal inline fun <T> tvCatching(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (t: Throwable) {
    Result.failure(t)
}

/** Lines of a grid: the items of one row share a group, so moving up and down keeps the column */
internal fun gridLines(prefix: String, ids: List<String>, columns: Int): List<TvLine> =
    ids.chunked(columns.coerceAtLeast(1)).mapIndexed { i, row -> TvLine("$prefix:$i", row, group = prefix) }

/**
 * A horizontal row of cards, scrolled by the virtual cursor. The focused card is scrolled fully into view (inside the page margins, with room
 * for its focus ring); on the first layout (initial or restored focus) and when the row's content changes it is put there at once, later moves
 * scroll smoothly and a held key retargets the running scroll from where the list is now.
 */
@Composable
internal fun TvRow(
    cursor: TvCursor,
    row: String,
    ids: List<String>,
    active: Boolean,
    itemWidth: Dp,
    modifier: Modifier = Modifier,
    spacing: Dp = 14.dp,
    state: LazyListState? = null,
    content: @Composable (index: Int, id: String, focused: Boolean) -> Unit,
) {
    val initialIndex = remember(row) {
        if (cursor.row == row) ids.indexOf(cursor.itemOf(row) ?: "").coerceAtLeast(0) else 0
    }
    val listState = state ?: remember(row) { LazyListState(initialIndex, 0) }
    val density = LocalDensity.current
    val startPad = with(density) { TvGutter.roundToPx() }
    val ring = with(density) { 8.dp.roundToPx() }
    val focusIndex by remember(cursor, row, active, ids) {
        derivedStateOf { if (active && cursor.row == row) ids.indexOf(cursor.itemOf(row) ?: "") else -1 }
    }
    var placed by remember(row) { mutableStateOf(false) }
    var lastIds by remember(row) { mutableStateOf(ids) }
    LaunchedEffect(focusIndex, ids, active) {
        val changed = ids != lastIds
        lastIds = ids
        if (focusIndex < 0 || focusIndex >= ids.size) return@LaunchedEffect
        keepHorizontal(listState, focusIndex, startPad, ring, instant = !placed || changed)
        placed = true
    }
    LazyRow(
        state = listState, modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = TvGutter),
        horizontalArrangement = Arrangement.spacedBy(spacing),
    ) {
        itemsIndexed(ids, key = { _, id -> id }) { index, id ->
            val focused by remember(cursor, row, id, active) { derivedStateOf { active && cursor.isAt(row, id) } }
            Box(Modifier.width(itemWidth).zIndex(if (focused) 1f else 0f)) { content(index, id, focused) }
        }
    }
}

/**
 * A row of chips of different widths (seasons, episode ranges) that scrolls sideways when they do not fit: the focused chip is kept fully in
 * view inside the margins, at once on the first layout and when the chips change, smoothly when the focus moves.
 */
@Composable
internal fun TvChipRow(
    cursor: TvCursor,
    row: String,
    ids: List<String>,
    active: Boolean,
    modifier: Modifier = Modifier,
    spacing: Dp = 8.dp,
    startInset: Dp = TvGutter,
    content: @Composable (index: Int, id: String, focused: Boolean) -> Unit,
) {
    val initialIndex = remember(row) {
        if (cursor.row == row) ids.indexOf(cursor.itemOf(row) ?: "").coerceAtLeast(0) else 0
    }
    val listState = remember(row) { LazyListState(initialIndex, 0) }
    val density = LocalDensity.current
    val startPad = with(density) { startInset.roundToPx() }
    val ring = with(density) { 8.dp.roundToPx() }
    val focusIndex by remember(cursor, row, active, ids) {
        derivedStateOf { if (active && cursor.row == row) ids.indexOf(cursor.itemOf(row) ?: "") else -1 }
    }
    var placed by remember(row) { mutableStateOf(false) }
    var lastIds by remember(row) { mutableStateOf(ids) }
    LaunchedEffect(focusIndex, ids, active) {
        val changed = ids != lastIds
        lastIds = ids
        if (focusIndex < 0 || focusIndex >= ids.size) return@LaunchedEffect
        keepHorizontal(listState, focusIndex, startPad, ring, instant = !placed || changed)
        placed = true
    }
    LazyRow(
        state = listState, modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = startInset, end = TvGutter),
        horizontalArrangement = Arrangement.spacedBy(spacing),
    ) {
        itemsIndexed(ids, key = { _, id -> id }) { _, id ->
            val focused by remember(cursor, row, id, active) { derivedStateOf { active && cursor.isAt(row, id) } }
            content(ids.indexOf(id), id, focused)
        }
    }
}

/**
 * Brings item [index] of a horizontal list fully inside the margins of the page, with [ring] room on both sides for its focus ring.
 * In the coordinates of LazyListItemInfo.offset the visible box inside the margins is [startPad + viewportStartOffset,
 * viewportEndOffset + viewportStartOffset] (with 48 dp content padding on both sides of a 500 dp row: [0, 404]).
 */
internal suspend fun keepHorizontal(state: LazyListState, index: Int, startPad: Int, ring: Int, instant: Boolean) {
    val layout = state.layoutInfo
    val info = layout.visibleItemsInfo.firstOrNull { it.index == index }
    val lower = startPad + layout.viewportStartOffset + ring
    val upper = layout.viewportEndOffset + layout.viewportStartOffset - ring
    val hidden = info == null || info.offset < lower || info.offset + info.size > upper
    if (!hidden) return
    if (instant) state.scrollToItem(index) else state.animateScrollToItem(index)
}

/** The row of the focused item in a line of [prefix]:row keys, null when the focus is elsewhere */
private fun rowOf(c: TvCursor, prefix: String): Int? {
    val row = c.row ?: return null
    return if (row.startsWith("$prefix:")) row.removePrefix("$prefix:").toIntOrNull() else null
}

/**
 * Keeps the row of the focused item whole in view in a vertical list of lines: a row below the view comes up (to the top when the next row
 * would not fit), a row above comes down. A held key retargets the running scroll from where the list is now.
 */
private suspend fun keepListRow(state: LazyListState, c: TvCursor, prefix: String, columns: Int) {
    val at = rowOf(c, prefix) ?: return
    keepListIndex(state, at * columns)
}

/** Keeps the item at [index] of a vertical list whole in view: a row below the view comes up (to the top when it is taller than the room left), a row above comes down */
internal suspend fun keepListIndex(state: LazyListState, index: Int) {
    if (index < 0) return
    val layout = state.layoutInfo
    val info = layout.visibleItemsInfo.firstOrNull { it.index == index }
    val top = layout.viewportStartOffset
    val bottom = layout.viewportEndOffset
    if (info == null) {
        state.scrollToItem(index)
    } else if (info.offset < top) {
        state.animateScrollToItem(index)
    } else if (info.offset + info.size > bottom) {
        if (info.offset > top + info.size) state.animateScrollToItem(index) else state.animateScrollBy((info.offset + info.size - bottom).toFloat())
    }
}

@Composable
internal fun rememberListRowKeeper(state: LazyListState, prefix: String, columns: Int): suspend (TvCursor) -> Unit =
    remember(state, prefix, columns) { { c -> keepListRow(state, c, prefix, columns) } }

private suspend fun keepGridRow(state: androidx.compose.foundation.lazy.grid.LazyGridState, c: TvCursor, prefix: String, columns: Int) {
    val at = rowOf(c, prefix) ?: return
    val first = at * columns
    val layout = state.layoutInfo
    val info = layout.visibleItemsInfo.firstOrNull { it.index == first }
    val top = layout.viewportStartOffset
    val bottom = layout.viewportEndOffset
    if (info == null) {
        state.scrollToItem(first)
    } else if (info.offset.y < top) {
        state.animateScrollToItem(first)
    } else if (info.offset.y + info.size.height > bottom) {
        if (info.offset.y > top + info.size.height) state.animateScrollToItem(first) else state.animateScrollBy((info.offset.y + info.size.height - bottom).toFloat())
    }
}

@Composable
internal fun rememberGridRowKeeper(state: androidx.compose.foundation.lazy.grid.LazyGridState, prefix: String, columns: Int): suspend (TvCursor) -> Unit =
    remember(state, prefix, columns) { { c -> keepGridRow(state, c, prefix, columns) } }

/** A grid of cards: only the cards in view are composed, and the focused row is kept whole in view */
@Composable
internal fun TvGrid(
    cursor: TvCursor,
    prefix: String,
    ids: List<String>,
    columns: Int,
    active: Boolean,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = TvGutter, vertical = 6.dp),
    spacing: Dp = 14.dp,
    content: @Composable (index: Int, id: String, focused: Boolean) -> Unit,
) {
    val state = rememberLazyGridState()
    val focusIndex by remember(cursor, prefix, ids, active) {
        derivedStateOf {
            val r = cursor.row
            if (active && r != null && r.startsWith("$prefix:")) ids.indexOf(cursor.item ?: "") else -1
        }
    }
    val keep = rememberGridRowKeeper(state, prefix, columns)
    LaunchedEffect(focusIndex, ids, active) { if (focusIndex >= 0) keep(cursor) }
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns), state = state, modifier = modifier.fillMaxSize(),
        contentPadding = contentPadding,
        horizontalArrangement = Arrangement.spacedBy(spacing), verticalArrangement = Arrangement.spacedBy(spacing),
    ) {
        itemsIndexed(ids, key = { _, id -> id }) { index, id ->
            val focused by remember(cursor, prefix, id, active) { derivedStateOf { active && cursor.isAt(cursor.row ?: "", id) } }
            content(index, id, focused)
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Navigation bar and layers above the page
// ---------------------------------------------------------------------------------------------

/** The slim top navigation: whether it has the focus, what it can be on, and which item is focused */
object TvNav {
    const val ROW = "nav"
    var focused by mutableStateOf(false)
    val cursor = TvCursor()
    var items by mutableStateOf(listOf("home", "search", "library", "downloads", "settings", "source", "profile"))

    fun sync(next: List<String>) {
        if (items != next) items = next
        cursor.sync(listOf(TvLine(ROW, items)))
    }

    /** Back came to the navigation (or Down from the first row of a page): the item of the page in front gets the focus */
    fun focus(item: String? = null) {
        focused = true
        cursor.sync(listOf(TvLine(ROW, items)))
        cursor.focus(ROW, item ?: items.firstOrNull() ?: return)
    }

    fun leave() { focused = false }

    fun reset() {
        focused = false
        cursor.reset()
    }
}

/** An entry of a [TvOverlay.Menu] */
class TvChoice(val label: String, val hint: String? = null, val checked: Boolean = false, val enabled: Boolean = true, val onSelect: () -> Unit)

/** What lies over the page: a menu, a question, or the on-screen keyboard */
sealed class TvOverlay {
    abstract val title: String?

    class Menu(override val title: String?, val subtitle: String? = null, val items: List<TvChoice>, val onDismiss: () -> Unit = {}) : TvOverlay()

    class Confirm(override val title: String, val text: String, val confirmLabel: String, val cancelLabel: String = "Cancel", val onConfirm: () -> Unit, val onCancel: () -> Unit = {}) : TvOverlay()

    class Keyboard(
        override val title: String, val initial: String, val hint: String? = null, val password: Boolean = false,
        val doneLabel: String = "Done", val onChange: ((String) -> Unit)? = null, val onDone: (String) -> Unit, val onCancel: () -> Unit = {},
        /** The IME action the phone typing bridge shows for this field: "search", "done" or "next" */
        val action: String = "done",
    ) : TvOverlay()
}

object TvOverlays {
    var current by mutableStateOf<TvOverlay?>(null)
        internal set

    val isOpen: Boolean get() = current != null

    fun menu(title: String?, subtitle: String? = null, items: List<TvChoice>, onDismiss: () -> Unit = {}) {
        current = TvOverlay.Menu(title, subtitle, items, onDismiss)
    }

    fun confirm(title: String, text: String, confirmLabel: String, cancelLabel: String = "Cancel", onConfirm: () -> Unit, onCancel: () -> Unit = {}) {
        current = TvOverlay.Confirm(title, text, confirmLabel, cancelLabel, onConfirm, onCancel)
    }

    fun keyboard(title: String, initial: String, hint: String? = null, password: Boolean = false, doneLabel: String = "Done", onChange: ((String) -> Unit)? = null, onDone: (String) -> Unit, onCancel: () -> Unit = {}, action: String = "done") {
        current = TvOverlay.Keyboard(title, initial, hint, password, doneLabel, onChange, onDone, onCancel, action)
    }

    /** Picks an entry: the menu closes first, so the action may open the next one (a keyboard, another menu) */
    internal fun pick(item: TvChoice) {
        if (item.enabled) { current = null; item.onSelect() }
    }

    /** Back: closes what is on top and tells it why */
    fun cancel() {
        val c = current ?: return
        current = null
        when (c) {
            is TvOverlay.Menu -> c.onDismiss()
            is TvOverlay.Confirm -> c.onCancel()
            is TvOverlay.Keyboard -> c.onCancel()
        }
    }

    fun reset() { current = null }
}

@Composable
internal fun TvOverlayHost() {
    val overlay = TvOverlays.current ?: return
    key(overlay) {
        Box(Modifier.fillMaxSize().background(TvTokens.Scrim)) {
            when (overlay) {
                is TvOverlay.Menu -> TvMenuOverlay(overlay)
                is TvOverlay.Confirm -> TvConfirmOverlay(overlay)
                is TvOverlay.Keyboard -> TvKeyboardOverlay(overlay)
            }
        }
    }
}

@Composable
private fun TvMenuOverlay(o: TvOverlay.Menu) {
    val c = Fluent.colors
    val cursor = remember { TvCursor() }
    val ids = remember(o.items) { o.items.indices.map { it.toString() } }
    val lines = remember(ids) { verticalLines("menu", ids) }
    SideEffect { cursor.sync(lines) }
    TvLayer(TvInput.MENU, modal = true) { press ->
        when (press.key) {
            TvKey.Up -> { cursor.move(TvMove.Up); true }
            TvKey.Down -> { cursor.move(TvMove.Down); true }
            TvKey.Ok -> { cursor.item?.toIntOrNull()?.let { o.items.getOrNull(it)?.let(TvOverlays::pick) }; true }
            TvKey.Back -> { TvOverlays.cancel(); true }
            else -> true
        }
    }
    val state = rememberLazyListState()
    val keep = rememberListRowKeeper(state, "menu", 1)
    LaunchedEffect(cursor.row) { if (cursor.row != null) keep(cursor) }
    Column(Modifier.fillMaxSize().padding(horizontal = TvGutter, vertical = TvEdgeTop * 2), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.weight(1f))
        Box(Modifier.widthIn(max = 620.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.flyout).border(1.dp, c.strokeStrong, RoundedCornerShape(14.dp)).padding(vertical = 8.dp)) {
            Column {
                if (!o.title.isNullOrBlank() || !o.subtitle.isNullOrBlank()) {
                    Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                        o.title?.takeIf { it.isNotBlank() }?.let { TvText(it, size = 18f, heading = true, weight = FontWeight.SemiBold, maxLines = 1) }
                        o.subtitle?.takeIf { it.isNotBlank() }?.let { TvText(it, size = 12f, color = c.textSecondary, maxLines = 2) }
                    }
                }
                LazyColumn(state = state, modifier = Modifier.fillMaxWidth().heightIn(max = 340.dp), contentPadding = PaddingValues(vertical = 5.dp)) {
                    itemsIndexed(ids, key = { _, id -> id }) { index, id ->
                        val focused by remember(cursor, id) { derivedStateOf { cursor.isAt("menu:$index", id) } }
                        val item = o.items[index]
                        val bg = if (focused) TvTokens.FocusFill else Color.Transparent
                        val fg = if (!item.enabled) c.textDisabled else if (focused) c.text else c.textSecondary
                        val shape = RoundedCornerShape(10.dp)
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp).height(38.dp).tvFocus(focused, shape, 1f, gap = TvKeyRingGap).clip(shape).background(bg)
                                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                                    if (item.enabled) { cursor.focus("menu:$index", id); TvOverlays.pick(item) }
                                }.padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (item.checked) TvText("✓", size = 14f, color = c.accent, weight = FontWeight.Bold, modifier = Modifier.width(20.dp), maxLines = 1)
                            else Spacer(Modifier.width(20.dp))
                            Column(Modifier.weight(1f)) {
                                TvText(item.label, size = 14f, color = fg, weight = if (focused) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, softWrap = false)
                                item.hint?.let { TvText(it, size = 11f, color = c.textTertiary, maxLines = 1) }
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.weight(1f))
    }
}

@Composable
private fun TvConfirmOverlay(o: TvOverlay.Confirm) {
    val c = Fluent.colors
    val cursor = remember { TvCursor() }
    val ids = remember { listOf("cancel", "confirm") }
    // the focus starts on Cancel once; a recomposition of the question (something behind it changed) must not pull it back from Confirm
    var placed by remember { mutableStateOf(false) }
    SideEffect {
        cursor.sync(listOf(TvLine("buttons", ids)))
        if (!placed) {
            placed = true
            cursor.focus("buttons", "cancel")
        }
    }
    fun pick(id: String) {
        if (id == "confirm") { TvOverlays.current = null; o.onConfirm() } else TvOverlays.cancel()
    }
    TvLayer(TvInput.MENU, modal = true) { press ->
        when (press.key) {
            TvKey.Left -> { cursor.move(TvMove.Left); true }
            TvKey.Right -> { cursor.move(TvMove.Right); true }
            TvKey.Ok -> { cursor.item?.let(::pick); true }
            TvKey.Back -> { TvOverlays.cancel(); true }
            else -> true
        }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 520.dp).clip(RoundedCornerShape(14.dp)).background(c.flyout).border(1.dp, c.strokeStrong, RoundedCornerShape(14.dp)).padding(horizontal = 26.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TvText(o.title, size = 20f, heading = true, weight = FontWeight.Bold, maxLines = 2, textAlign = TextAlign.Center)
            TvText(o.text, size = 14f, color = c.textSecondary, maxLines = 4, textAlign = TextAlign.Center)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                for (id in ids) {
                    val focused by remember(cursor, id) { derivedStateOf { cursor.isAt("buttons", id) } }
                    val primary = id == "confirm"
                    val label = if (primary) o.confirmLabel else o.cancelLabel
                    Box(
                        Modifier.width(180.dp).height(40.dp).tvFocus(focused, RoundedCornerShape(20.dp), TvScale.BUTTON, lift = primary)
                            .clip(RoundedCornerShape(20.dp))
                            .background(if (primary) c.button else if (focused) TvTokens.FocusFill else TvTokens.Tonal)
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus("buttons", id); pick(id) },
                        contentAlignment = Alignment.Center,
                    ) {
                        TvText(label, size = 14f, weight = FontWeight.SemiBold, color = if (primary) c.onButton else c.text, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// On-screen keyboard
// ---------------------------------------------------------------------------------------------

@Composable
private fun TvKeyboardOverlay(o: TvOverlay.Keyboard) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        TvKeyboardPanel(
            title = o.title, initial = o.initial, hint = o.hint, password = o.password, doneLabel = o.doneLabel, action = o.action,
            onChange = o.onChange, onDone = o.onDone, onCancel = o.onCancel,
        )
    }
}

/**
 * The on-screen keyboard of TV mode: the text being typed and a grid of keys the remote moves on, while a real keyboard types into it too.
 * A password field shows one dot per character ([password]); the symbols page (the "#+=" key) has the punctuation of a server URL. It shows
 * with [TvOverlays.keyboard] over the page, or inside a page as part of it.
 *
 * While it is open it is the field of the phone typing bridge (TV mode on Linux, when the bridge runs; [TvPhoneBridge]): the phone's
 * keyboard types the whole text at once, shown here the same way as remote typing (passwords masked), its Done/Search does what the Done key
 * does, and what the remote types goes back to the phone. The remote's keys keep working while the phone types. The hint that one can type
 * on the phone shows only while the bridge is connected.
 */
@Composable
internal fun TvKeyboardPanel(
    title: String,
    initial: String,
    modifier: Modifier = Modifier,
    hint: String? = null,
    password: Boolean = false,
    doneLabel: String = "Done",
    onChange: ((String) -> Unit)? = null,
    onDone: (String) -> Unit,
    onCancel: () -> Unit,
    /** The IME action the phone typing bridge shows for this field: "search", "done" or "next" */
    action: String = "done",
) {
    val c = Fluent.colors
    val model = remember { TvKeyboardModel(initial) }
    var revision by remember { mutableStateOf(0) }
    val cursor = remember { TvCursor() }
    val lines = remember(revision) { model.lines() }
    val token = remember { Any() }
    val alive = remember { java.util.concurrent.atomic.AtomicBoolean(true) }
    val currentOnChange = rememberUpdatedState(onChange)
    val currentOnDone = rememberUpdatedState(onDone)
    val currentOnCancel = rememberUpdatedState(onCancel)
    fun changed() {
        revision++
        currentOnChange.value?.invoke(model.text)
        TvPhoneBridge.updateValue(token, model.text)
    }
    fun finish(done: Boolean) {
        if (!alive.compareAndSet(true, false)) return
        val text = model.text
        // the bridge hears first that the field is gone (before onDone may open the next keyboard)
        TvPhoneBridge.blur(token)
        // a keyboard that was opened as an overlay closes itself first, then the caller gets its text (or its cancel)
        if (TvOverlays.current is TvOverlay.Keyboard) TvOverlays.current = null
        if (done) currentOnDone.value(text) else currentOnCancel.value()
    }
    DisposableEffect(token) {
        alive.set(true)
        TvPhoneBridge.focus(
            token, label = title, value = model.text, password = password, action = action,
            onText = { text ->
                // on the UI thread while this keyboard is the bridge's field: the phone typed the whole text
                if (alive.get()) {
                    model.replace(text)
                    revision++
                    currentOnChange.value?.invoke(model.text)
                    // the bridge already knows this text; updateValue ignores the same text (nothing is echoed back to the phone)
                    TvPhoneBridge.updateValue(token, model.text)
                }
            },
            onAction = { if (alive.get()) finish(true) },
        )
        onDispose {
            alive.set(false)
            TvPhoneBridge.blur(token)
        }
    }
    fun type(key: String) {
        when (key) {
            TvKeyboardKeys.CANCEL -> finish(false)
            TvKeyboardKeys.DONE -> finish(true)
            TvKeyboardKeys.BACKSPACE, TvKeyboardKeys.CLEAR, TvKeyboardKeys.SPACE -> { model.press(key); changed() }
            TvKeyboardKeys.SHIFT, TvKeyboardKeys.SYMBOLS -> { model.press(key); revision++ }
            else -> if (model.press(key) != null) changed()
        }
    }
    // the cursor follows the layout when shift or symbols changed; it starts on the first letter row (k1: q w e r t y ...)
    var placed by remember { mutableStateOf(false) }
    SideEffect {
        cursor.sync(lines)
        if (!placed) {
            placed = true
            cursor.focus("k1", lines[1].items.first())
        }
    }
    TvLayer(
        TvInput.KEYBOARD, modal = true,
        onText = { typed -> model.type(typed); changed(); true },
        onBackspace = { model.backspace(); changed(); true },
    ) { press ->
        when (press.key) {
            TvKey.Up, TvKey.Down, TvKey.Left, TvKey.Right -> { cursor.move(press.key.move!!); true }
            TvKey.Ok -> { cursor.item?.let(::type); true }
            TvKey.Back -> { finish(false); true }
            else -> true
        }
    }
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)).background(TvTokens.Panel)
            .padding(start = TvGutter, end = TvGutter, top = 14.dp, bottom = 37.dp).testTag("tv-keyboard"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TvText(title, size = 18f, heading = true, weight = FontWeight.Bold, maxLines = 1, modifier = Modifier.weight(1f))
            val bridgeConnected by TvPhoneBridge.connected.collectAsState()
            if (bridgeConnected) {
                TvText(
                    "You can type on your phone", size = 11f, color = c.accent, weight = FontWeight.SemiBold, maxLines = 1, softWrap = false,
                    modifier = Modifier.testTag("tv-keyboard-phone"),
                )
                Spacer(Modifier.width(10.dp))
            }
            TvText(if (password) "Hidden while you type" else "Type here or on a keyboard", size = 12f, color = c.textTertiary, maxLines = 1, softWrap = false)
        }
        val shown = model.display(password)
        Box(
            Modifier.fillMaxWidth().height(42.dp).clip(RoundedCornerShape(12.dp)).background(TvTokens.Field)
                .border(1.5.dp, c.accent.copy(alpha = 0.6f), RoundedCornerShape(12.dp)).padding(horizontal = 16.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (shown.isEmpty() && hint != null) TvText(hint, size = 17f, color = c.textTertiary, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically) {
                TvText(shown, size = 18f, weight = FontWeight.Medium, maxLines = 1, softWrap = false, overflow = TextOverflow.Clip, modifier = Modifier.weight(1f, fill = false).testTag("tv-keyboard-text"))
                Box(Modifier.width(2.dp).height(22.dp).background(c.accent))
            }
        }
        // The QWERTY grid (and its action row) is always laid out left to right, also in a right-to-left interface: the cursor's Left and Right
        // then always move the same way as the focus moves on the screen, whatever the language.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(Modifier.fillMaxWidth().padding(top = 2.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                for (line in lines) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (id in line.items) {
                            val focused by remember(cursor, line.key, id) { derivedStateOf { cursor.isAt(line.key, id) } }
                            val isAction = line.key == "actions"
                            val label = model.label(id, doneLabel)
                            val lit = (id == TvKeyboardKeys.SHIFT && model.shift) || (id == TvKeyboardKeys.SYMBOLS && model.symbols)
                            val weight = when {
                                !isAction -> 1f
                                id == TvKeyboardKeys.SPACE -> 2.2f
                                id == TvKeyboardKeys.SHIFT || id == TvKeyboardKeys.SYMBOLS || id == TvKeyboardKeys.BACKSPACE -> 1.25f
                                else -> 1f
                            }
                            val done = id == TvKeyboardKeys.DONE && isAction
                            val shape = RoundedCornerShape(10.dp)
                            // no shadow on keys: it would dim the keys next to the focused one
                            Box(
                                Modifier.weight(weight).height(36.dp)
                                    .tvFocus(focused, shape, TvScale.BUTTON, gap = TvKeyRingGap)
                                    .clip(shape)
                                    .background(if (focused) TvTokens.FocusFill else if (done) c.accent.copy(alpha = 0.18f) else if (lit) TvTokens.Selected else if (isAction) TvTokens.Tonal else TvTokens.KeyRest)
                                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus(line.key, id); type(id) }
                                    .semantics { selected = focused }
                                    .testTag("tv-key-$id"),
                                contentAlignment = Alignment.Center,
                            ) {
                                TvText(
                                    label, size = if (isAction) 13f else 17f,
                                    weight = if (focused || done) FontWeight.Bold else if (isAction) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (done && !focused) lerp(c.accent, Color.White, 0.65f) else c.text, maxLines = 1, softWrap = false, overflow = TextOverflow.Clip,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A notice on a page: what happened, and what can be done about it */
@Composable
internal fun TvNotice(title: String, text: String? = null, modifier: Modifier = Modifier) {
    val c = Fluent.colors
    Column(modifier.padding(horizontal = TvGutter, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        TvText(title, size = 20f, heading = true, weight = FontWeight.Bold, maxLines = 2)
        text?.let { TvText(it, size = 14f, color = c.textSecondary, maxLines = 4) }
    }
}

/** Height of the top navigation bar (its items sit inside the top overscan margin) */
val TvNavHeight: Dp = 52.dp

/** Tests and screenshots draw generated pictures here instead of loading the addresses (null in the app: the pictures are loaded) */
val LocalTvArtwork = androidx.compose.runtime.staticCompositionLocalOf<((String?) -> androidx.compose.ui.graphics.ImageBitmap?)?> { null }

/** A picture of a card, backdrop or still: loaded from its address (with the title's headers when it is on the title's host), or one made for a screenshot */
@Composable
internal fun TvArtImage(
    url: String?,
    modifier: Modifier,
    contentScale: androidx.compose.ui.layout.ContentScale = androidx.compose.ui.layout.ContentScale.Crop,
    alpha: Float = 1f,
    headers: Map<String, String>? = null,
    /** which part of the picture a crop keeps (Alignment.TopCenter / tvCropAlignment keep the subject at the top) */
    alignment: androidx.compose.ui.Alignment = androidx.compose.ui.Alignment.Center,
) {
    val made = LocalTvArtwork.current?.invoke(url)
    if (made != null) {
        androidx.compose.foundation.Image(made, null, modifier, alignment = alignment, contentScale = contentScale, alpha = alpha)
    } else if (!url.isNullOrBlank()) {
        com.lagradost.desktop.ui.components.RemoteImage(url, headers, null, modifier, contentScale, alpha, alignment = alignment)
    }
}

/** A soft (or tiny stretched) picture behind text, a covered spoiler or an episode without a still: made art in tests/renders, else SoftImage */
@Composable
internal fun TvSoftImage(url: String?, headers: Map<String, String>?, modifier: Modifier, alpha: Float = 1f, tiny: Boolean = false) {
    val made = LocalTvArtwork.current?.invoke(url)
    if (made != null) {
        androidx.compose.foundation.Image(made, null, modifier, contentScale = androidx.compose.ui.layout.ContentScale.Crop, alpha = alpha)
    } else if (!url.isNullOrBlank()) {
        com.lagradost.desktop.ui.components.SoftImage(url, headers, modifier, alpha = alpha, tiny = tiny)
    }
}
