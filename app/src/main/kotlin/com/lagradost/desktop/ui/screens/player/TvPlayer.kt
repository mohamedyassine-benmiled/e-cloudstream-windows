package com.lagradost.desktop.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.ui.player.VideoGenerator
import com.lagradost.cloudstream3.ui.player.CSPlayerLoading
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import com.lagradost.desktop.AppInfo
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.tv.TvCursor
import com.lagradost.desktop.tv.TvInput
import com.lagradost.desktop.tv.TvKey
import com.lagradost.desktop.tv.TvLayer
import com.lagradost.desktop.tv.TvLine
import com.lagradost.desktop.tv.TvPlayerBar
import com.lagradost.desktop.tv.TvPlayerButton
import com.lagradost.desktop.tv.TvPlayerCmd
import com.lagradost.desktop.tv.TvPlayerKeys
import com.lagradost.desktop.tv.TvPress
import com.lagradost.desktop.tv.TvSeek
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.shell.ShellState
import com.lagradost.desktop.ui.tv.TvText
import com.lagradost.desktop.ui.tv.tvFocus
import com.lagradost.desktop.ui.tv.verticalLines
import com.lagradost.desktop.ui.tv.rememberListRowKeeper
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** TV mode's player page: the same session as the desktop player, with the remote's controls over the picture */
@Composable
fun TvPlayerScreen(entry: Entry, route: Route.Player) {
    val session = remember(entry.id) {
        PlayerSession(
            vm = entry.vms.get<PlayerGeneratorViewModel>(),
            generator = route.generator,
            index = route.index,
            sync = entry.vms.get<SyncViewModel>(),
            syncData = route.syncData,
            exit = { Navigator.back() },
            nativeResume = route.nativeResume,
        )
    }
    // automatic subtitle timing (when it is on): the same tick as the desktop player
    LaunchedEffect(session, SubtitleSync.automatic) {
        if (!SubtitleSync.automatic) return@LaunchedEffect
        while (true) {
            val minimized = com.lagradost.desktop.DesktopLifecycle.windowMinimized
            delay(if (minimized) 5000L else 1500L)
            if (!com.lagradost.desktop.DesktopLifecycle.windowMinimized) SubtitleSync.tick(session)
        }
    }
    DisposableEffect(session) {
        com.lagradost.desktop.platform.DesktopMemoryTrim.onEnterPlayer()
        com.lagradost.desktop.platform.WinMedia.startMediaKeys()
        com.lagradost.desktop.platform.WinMedia.handler = { key ->
            when (key) {
                com.lagradost.desktop.platform.WinMedia.Key.PlayPause -> session.togglePlay()
                com.lagradost.desktop.platform.WinMedia.Key.Next -> session.nextEpisode()
                com.lagradost.desktop.platform.WinMedia.Key.Previous -> session.prevEpisode()
                com.lagradost.desktop.platform.WinMedia.Key.Stop -> Navigator.back()
            }
        }
        onDispose {
            com.lagradost.desktop.platform.WinMedia.handler = null
            com.lagradost.desktop.platform.WinMedia.keepAwake(false)
            ShellState.windowTitle = AppInfo.productName
            if (session.pip) session.setPip(false)
            session.release()
        }
    }
    LaunchedEffect(session, session.status != CSPlayerLoading.IsPaused) {
        com.lagradost.desktop.platform.WinMedia.keepAwake(session.status != CSPlayerLoading.IsPaused)
    }
    LaunchedEffect(session.title, session.episodeLabel) {
        if (session.title.isNotBlank()) ShellState.windowTitle = listOfNotNull(session.title, session.episodeLabel).joinToString(" · ") + " — CloudStream"
    }
    TvPlayerContent(session)
}

/** What a menu of the player lists: subtitles, audio tracks, sources (quality) or episodes */
private enum class TvPlayerMenu(val title: String, val button: TvPlayerButton) {
    Subtitles("Subtitles", TvPlayerButton.Subtitles), Audio("Audio", TvPlayerButton.Audio),
    Sources("Quality and source", TvPlayerButton.Sources), Episodes("Episodes", TvPlayerButton.Episodes),
}

private class TvPlayerMenuItem(val id: String, val label: String, val hint: String? = null, val checked: Boolean = false, val enabled: Boolean = true, val action: (() -> Unit)? = null)

private fun barButtonLabel(b: TvPlayerButton): String = when (b) {
    TvPlayerButton.PlayPause -> "Play / Pause"
    TvPlayerButton.Skip -> "Skip intro"
    TvPlayerButton.Rewind -> "Back 10 s"
    TvPlayerButton.Forward -> "Forward 10 s"
    TvPlayerButton.Subtitles -> "Subtitles"
    TvPlayerButton.Audio -> "Audio"
    TvPlayerButton.Sources -> "Quality"
    TvPlayerButton.Episodes -> "Episodes"
    TvPlayerButton.Next -> "Next episode"
}

@Composable
private fun barButtonIcon(b: TvPlayerButton, playing: Boolean): String = when (b) {
    TvPlayerButton.PlayPause -> if (playing) Icons.Pause else Icons.Play
    TvPlayerButton.Skip -> Icons.FastForward
    TvPlayerButton.Rewind -> Icons.Rewind
    TvPlayerButton.Forward -> Icons.FastForward
    TvPlayerButton.Subtitles -> Icons.Subtitles
    TvPlayerButton.Audio -> Icons.Audio
    TvPlayerButton.Sources -> Icons.Video
    TvPlayerButton.Episodes -> Icons.List
    TvPlayerButton.Next -> Icons.Next
}

/** The progress of the video (time, bar, length). It is a leaf of its own: the four ticks a second of the position redraw only this */
@Composable
private fun TvPlayerProgress(s: PlayerSession, previewTarget: Long?) {
    val c = Fluent.colors
    val pos = previewTarget ?: s.positionMs
    val dur = s.durationMs
    val live = s.live
    val fraction = if (dur > 0) (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f) else 0f
    Row(Modifier.fillMaxWidth().padding(horizontal = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TvText(fmt(pos), size = 13f, weight = FontWeight.Medium, color = if (previewTarget != null) c.accent else Color.White, maxLines = 1, softWrap = false)
        Box(Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(3.dp)).background(Color(0x4DFFFFFF))) {
            Box(Modifier.fillMaxWidth(fraction).height(6.dp).background(if (previewTarget != null) c.accent else Color.White))
        }
        TvText(if (live && dur <= 0) "Live" else fmt(dur), size = 13f, color = Color(0xCCFFFFFF), maxLines = 1, softWrap = false)
    }
}

/** The controls, menus and the seek preview drawn over the picture (inside the overlay window for the GPU player, on the page otherwise) */
@Composable
private fun BoxScopeTvOverlay(
    s: PlayerSession,
    controls: Boolean,
    menu: TvPlayerMenu?,
    menuItems: List<TvPlayerMenuItem>,
    buttons: List<TvPlayerButton>,
    cursor: TvCursor,
    previewTarget: Long?,
    previewDelta: Long,
    loading: Boolean,
    failure: String?,
    errorCursor: TvCursor,
    onBar: (TvPlayerButton) -> Unit,
    onMenuPick: (Int) -> Unit,
    onError: (String) -> Unit,
) {
    val c = Fluent.colors
    if (loading) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TvText(s.title.ifBlank { "Loading…" }, size = 22f, heading = true, weight = FontWeight.Bold, maxLines = 2)
                TvText(s.loadingText ?: "Looking for sources…", size = 13.5f, color = c.textSecondary, maxLines = 1)
                s.episodeLabel?.let { TvText(it, size = 12f, color = c.textTertiary, maxLines = 1) }
            }
        }
        return
    }
    if (failure != null) {
        Box(Modifier.fillMaxSize().background(Color(0xE6000000)), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.widthIn(max = 560.dp)) {
                TvText("Could not play this video", size = 22f, heading = true, weight = FontWeight.Bold, maxLines = 1)
                TvText(failure, size = 13.5f, color = c.textSecondary, maxLines = 3)
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(top = 8.dp)) {
                    for (id in listOf("retry", "back")) {
                        val focused by remember(errorCursor, id) { derivedStateOf { errorCursor.isAt("error", id) } }
                        Box(
                            Modifier.width(170.dp).height(44.dp).tvFocus(focused, RoundedCornerShape(8.dp), 1.04f).clip(RoundedCornerShape(8.dp))
                                .background(if (id == "retry") c.button else Color(0xFF2C2C2C))
                                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { errorCursor.focus("error", id); onError(id) },
                            contentAlignment = Alignment.Center,
                        ) { TvText(if (id == "retry") "Try again" else "Back", size = 14.5f, weight = FontWeight.SemiBold, maxLines = 1) }
                    }
                }
            }
        }
        return
    }
    // the seek preview while Left / Right is pressed with the controls hidden
    if (previewTarget != null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(Modifier.clip(RoundedCornerShape(12.dp)).background(Color(0xCC000000)).padding(horizontal = 24.dp, vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TvText(fmt(previewTarget), size = 30f, heading = true, weight = FontWeight.Bold, maxLines = 1, softWrap = false)
                val sign = if (previewDelta >= 0) "+" else "−"
                TvText("$sign${fmt(kotlin.math.abs(previewDelta))}", size = 14f, weight = FontWeight.SemiBold, color = c.accent, maxLines = 1, softWrap = false)
            }
        }
    }
    if (!controls && menu == null) return
    Box(Modifier.fillMaxSize()) {
        // shades top and bottom so the words and buttons read over any picture
        Box(Modifier.fillMaxWidth().height(110.dp).background(Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent))))
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(190.dp).background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000)))))
        // what is playing
        Column(Modifier.align(Alignment.TopStart).padding(start = 48.dp, end = 48.dp, top = 20.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            TvText(s.title.ifBlank { "Now playing" }, size = 22f, heading = true, weight = FontWeight.Bold, maxLines = 1)
            val sub = listOfNotNull(s.episodeLabel, s.sourceName, s.resolution).filter { it.isNotBlank() }.joinToString(" · ")
            if (sub.isNotBlank()) TvText(sub, size = 13f, color = Color(0xD9FFFFFF), maxLines = 1)
        }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // the open menu: a list above the buttons
            val openMenu = menu
            if (openMenu != null) {
                val listState = rememberLazyListState()
                val keep = rememberListRowKeeper(listState, "pm", 1)
                LaunchedEffect(cursor.row) { if (cursor.row != null) keep(cursor) }
                Box(Modifier.fillMaxWidth().padding(horizontal = 48.dp), contentAlignment = Alignment.Center) {
                    Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xF2202020)).border(1.dp, Color(0x40FFFFFF), RoundedCornerShape(12.dp)).padding(vertical = 8.dp)) {
                        TvText(openMenu.title, size = 15f, heading = true, weight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp))
                        if (menuItems.isEmpty()) TvText("Nothing to choose here yet", size = 13f, color = c.textSecondary, maxLines = 1, modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp))
                        LazyColumn(state = listState, modifier = Modifier.fillMaxWidth().height(if (menuItems.size <= 4) (44 * menuItems.size.coerceAtLeast(1)).dp else 220.dp)) {
                            itemsIndexed(menuItems, key = { _, it -> it.id }) { index, item ->
                                val focused by remember(cursor, item.id) { derivedStateOf { cursor.isAt("pm:$index", item.id) } }
                                val fg = if (!item.enabled) c.textDisabled else if (focused) Color.White else Color(0xE6FFFFFF)
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 1.dp).height(42.dp).clip(RoundedCornerShape(8.dp))
                                        .background(if (focused) c.accent else Color.Transparent)
                                        .then(if (focused) Modifier.border(2.dp, Color.White, RoundedCornerShape(8.dp)) else Modifier)
                                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                                            if (item.enabled) { cursor.focus("pm:$index", item.id); onMenuPick(index) }
                                        }.padding(horizontal = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    TvText(if (item.checked) "✓" else " ", size = 13f, weight = FontWeight.Bold, color = Color.White, maxLines = 1, modifier = Modifier.width(16.dp))
                                    Column(Modifier.weight(1f)) {
                                        TvText(item.label, size = 14f, weight = if (focused || item.checked) FontWeight.SemiBold else FontWeight.Normal, color = fg, maxLines = 1)
                                        item.hint?.takeIf { it.isNotBlank() }?.let { TvText(it, size = 11f, color = if (focused) Color(0xE6FFFFFF) else c.textTertiary, maxLines = 1) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            // the bar of big buttons
            Row(Modifier.fillMaxWidth().padding(horizontal = 40.dp), horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                val playing = s.showsPause
                for (b in buttons) {
                    val focused by remember(cursor, b.id) { derivedStateOf { menu == null && cursor.isAt("bar", b.id) } }
                    val important = b == TvPlayerButton.PlayPause || b == TvPlayerButton.Skip
                    Column(
                        Modifier.height(58.dp).tvFocus(focused, RoundedCornerShape(9.dp), 1.07f).clip(RoundedCornerShape(9.dp))
                            .background(if (focused) c.accent else if (important) Color(0xE6222222) else Color(0xB31A1A1A))
                            .then(if (focused) Modifier.border(2.dp, Color.White, RoundedCornerShape(9.dp)) else Modifier)
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus("bar", b.id); onBar(b) }
                            .padding(horizontal = 11.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(barButtonIcon(b, playing), size = 20.dp, tint = Color.White)
                        TvText(barButtonLabel(b), size = 10.5f, weight = if (focused || important) FontWeight.SemiBold else FontWeight.Medium, color = Color.White, maxLines = 1, softWrap = false, lineHeight = 13f)
                    }
                }
            }
            TvPlayerProgress(s, previewTarget)
        }
    }
}

@Composable
private fun TvPlayerContent(s: PlayerSession) {
    val nativeRequested = remember { NativeVideo.available() }
    val native = nativeRequested && !NativeVideo.broken && !s.player.softwareFallback
    // leaving a native video page: the video core goes first, the page is taken apart after it
    DisposableEffect(s, native) {
        val hook: (() -> Unit) -> Boolean = { done ->
            if (java.awt.EventQueue.isDispatchThread()) s.closeThen(done)
            else { java.awt.EventQueue.invokeLater { if (!s.closeThen(done)) done() }; true }
        }
        if (native) com.lagradost.desktop.core.PlayerExit.hook = hook
        onDispose { if (com.lagradost.desktop.core.PlayerExit.hook === hook) com.lagradost.desktop.core.PlayerExit.hook = null }
    }
    val cursor = remember { TvCursor() }
    val errorCursor = remember { TvCursor() }
    val scope = rememberCoroutineScope()
    var controls by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf<TvPlayerMenu?>(null) }
    var menuItems by remember { mutableStateOf<List<TvPlayerMenuItem>>(emptyList()) }
    val seek = remember { TvSeek() }
    var previewTarget by remember { mutableStateOf<Long?>(null) }
    var previewDelta by remember { mutableLongStateOf(0L) }
    var seekBase by remember { mutableLongStateOf(0L) }
    var commitJob by remember { mutableStateOf<Job?>(null) }

    val hasNext = s.hasNext
    val hasPrev = s.hasPrev
    val hasSkip = s.activeStamp != null
    val live = s.live
    val loadingText = s.loadingText
    val failure = s.failure
    val buttons = TvPlayerBar.buttons(hasNext = hasNext, hasSkip = hasSkip, live = live)
    val barIds = remember(buttons) { buttons.map { it.id } }
    val barLine = remember(barIds) { TvLine("bar", barIds) }
    val menuLines = remember(menuItems) { verticalLines("pm", menuItems.indices.map { it.toString() }) }
    // the cursor follows what is on screen: the bar, or the open menu (refreshed when the bar gains or loses a button)
    SideEffect {
        if (menu == null) cursor.sync(listOf(barLine))
        else cursor.sync(menuLines)
    }

    fun leave() { Navigator.back() }

    fun showBar(focus: String? = null) {
        controls = true
        menu = null
        cursor.sync(listOf(barLine))
        cursor.focus("bar", focus ?: barIds.firstOrNull() ?: return)
    }

    fun commitSeek() {
        val target = previewTarget
        commitJob?.cancel(); commitJob = null
        seek.reset()
        previewTarget = null
        previewDelta = 0L
        if (target != null) {
            s.seekTo(target)
            s.showHud(Icons.FastForward, if (s.durationMs > 0) "${fmt(target)} / ${fmt(s.durationMs)}" else fmt(target))
        }
    }

    fun seekPreview(dir: Int) {
        if (previewTarget == null) seekBase = s.positionMs
        val signed = seek.press(dir)
        previewDelta = signed
        previewTarget = seek.target(seekBase, s.durationMs)
        commitJob?.cancel()
        commitJob = scope.launch {
            delay(TvSeek.RESET_MS)
            if (previewTarget != null) commitSeek()
        }
    }

    fun runCmd(cmd: TvPlayerCmd, hasChannels: Boolean) {
        when (cmd) {
            TvPlayerCmd.TogglePlay -> {
                val resumes = s.togglePlay()
                s.showHud(if (resumes) Icons.Play else Icons.Pause, if (resumes) "Playing" else "Paused")
            }
            TvPlayerCmd.Play -> s.play()
            TvPlayerCmd.Pause -> s.pause()
            TvPlayerCmd.SeekBack10 -> s.seekBy(-10_000)
            TvPlayerCmd.SeekForward30 -> s.seekBy(30_000)
            TvPlayerCmd.NextEpisode -> s.nextEpisode()
            TvPlayerCmd.PrevEpisode -> s.prevEpisode()
            TvPlayerCmd.ChannelUp -> if (hasChannels) s.nextEpisode()
            TvPlayerCmd.ChannelDown -> if (hasChannels) s.prevEpisode()
            TvPlayerCmd.VolumeUp -> s.stepVolume(1)
            TvPlayerCmd.VolumeDown -> s.stepVolume(-1)
            TvPlayerCmd.Mute -> s.toggleMute()
            TvPlayerCmd.Leave -> leave()
            else -> {}
        }
    }

    fun buildMenu(which: TvPlayerMenu): Pair<List<TvPlayerMenuItem>, Int> = when (which) {
        TvPlayerMenu.Subtitles -> {
            val current = runCatching { s.currentSubtitle() }.getOrNull()
            val list = buildList {
                add(TvPlayerMenuItem("off", "Off", checked = current == null) { s.selectSubtitle(null) })
                runCatching { s.subtitles() }.getOrDefault(emptyList()).forEachIndexed { i, sub ->
                    val name = runCatching { sub.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: sub.originalName.ifBlank { "Subtitle ${i + 1}" }
                    val sel = current != null && runCatching { current.getId() == sub.getId() }.getOrDefault(false)
                    add(TvPlayerMenuItem("sub$i", name + if (sub.nameSuffix.isNotBlank()) " · ${sub.nameSuffix}" else "", sub.languageCode, checked = sel) { s.selectSubtitle(sub) })
                }
            }
            list to 0
        }
        TvPlayerMenu.Audio -> {
            val current = runCatching { s.currentAudio() }.getOrNull()
            val tracks = runCatching { s.audioTracks() }.getOrDefault(emptyList())
            val list = tracks.mapIndexed { i, t ->
                TvPlayerMenuItem("audio$i", t.label ?: t.language ?: "Audio track ${i + 1}", t.language, checked = t == current) { s.selectAudio(t) }
            }.ifEmpty { listOf(TvPlayerMenuItem("none", "No audio tracks yet", enabled = false)) }
            list to 0
        }
        TvPlayerMenu.Sources -> {
            val sources = runCatching { s.sources() }.getOrDefault(emptyList())
            val list = sources.mapIndexed { i, src ->
                TvPlayerMenuItem(
                    "src$i", listOfNotNull(src.name, src.quality.takeIf { it.isNotBlank() && it != src.name }).joinToString(" · "),
                    if (src.current) "Playing" else if (src.errored) "Failed" else if (src.nonSeekable) "Live or not seekable" else null,
                    checked = src.current, enabled = src.usable,
                ) { s.selectSource(src.link) }
            }.ifEmpty { listOf(TvPlayerMenuItem("none", "No other sources found", enabled = false)) }
            list to (sources.indexOfFirst { it.current }.coerceAtLeast(0))
        }
        TvPlayerMenu.Episodes -> {
            val eps = runCatching { s.episodes() }.getOrDefault(emptyList())
            val list = eps.map { item ->
                val label = (if (item.episode.season != null) "S${item.episode.season} · " else "") + "E${item.episode.episode}" + (item.episode.name?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
                TvPlayerMenuItem("ep${item.index}", label, if (item.current) "Playing" else if (item.fraction > 0.01f) "%.0f%% watched".format(item.fraction * 100) else null, checked = item.current) { s.playEpisode(item) }
            }.ifEmpty { listOf(TvPlayerMenuItem("none", "No other episodes", enabled = false)) }
            list to eps.indexOfFirst { it.current }.coerceAtLeast(0)
        }
    }

    fun openMenu(which: TvPlayerMenu) {
        if (previewTarget != null) commitSeek()
        val (items, initial) = buildMenu(which)
        menuItems = items
        menu = which
        controls = true
        cursor.sync(verticalLines("pm", items.indices.map { it.toString() }))
        cursor.focus("pm:$initial", items.getOrNull(initial)?.id)
    }

    var menuButtonOf: TvPlayerButton? = remember { null }

    fun closeMenu(keepControls: Boolean = true) {
        menu = null
        if (keepControls) {
            controls = true
            cursor.sync(listOf(barLine))
            cursor.focus("bar", menuButtonOf?.id ?: barIds.firstOrNull())
        }
        menuButtonOf = null
    }

    fun openMenuFrom(b: TvPlayerButton) {
        val which = when (b) {
            TvPlayerButton.Subtitles -> TvPlayerMenu.Subtitles
            TvPlayerButton.Audio -> TvPlayerMenu.Audio
            TvPlayerButton.Sources -> TvPlayerMenu.Sources
            TvPlayerButton.Episodes -> TvPlayerMenu.Episodes
            else -> return
        }
        menuButtonOf = b
        openMenu(which)
    }

    fun onBar(b: TvPlayerButton) {
        if (previewTarget != null) commitSeek()
        menuButtonOf = null
        when (b) {
            TvPlayerButton.PlayPause -> runCmd(TvPlayerCmd.TogglePlay, false)
            TvPlayerButton.Skip -> if (s.activeStamp != null) s.skipStamp()
            TvPlayerButton.Rewind -> s.seekBy(-10_000)
            TvPlayerButton.Forward -> s.seekBy(10_000)
            TvPlayerButton.Next -> s.nextEpisode()
            TvPlayerButton.Subtitles, TvPlayerButton.Audio, TvPlayerButton.Sources, TvPlayerButton.Episodes -> openMenuFrom(b)
        }
    }

    fun pickMenu(index: Int) {
        val item = menuItems.getOrNull(index) ?: return
        if (!item.enabled) return
        val which = menu
        // a chosen item closes the list and does its work; the bar keeps the focus unless it started another episode
        val action = item.action
        menu = null
        action?.invoke()
        if (which == TvPlayerMenu.Episodes) {
            controls = false
            menuButtonOf = null
        } else {
            val back = menuButtonOf
            controls = true
            cursor.sync(listOf(barLine))
            cursor.focus("bar", back?.id ?: barIds.firstOrNull())
            menuButtonOf = null
        }
    }

    fun hasChannels(): Boolean = live && runCatching { s.episodes().size > 1 }.getOrDefault(false)

    /** OK while a dialog of the app is open is the dialog's; while loading, OK has nothing to do; on a failure, the cursor is on its buttons */
    fun key(press: TvPress) {
        val hasChan = hasChannels()
        if (failure != null) {
            when (press.key) {
                TvKey.Left -> { errorCursor.move(com.lagradost.desktop.tv.TvMove.Left); return }
                TvKey.Right -> { errorCursor.move(com.lagradost.desktop.tv.TvMove.Right); return }
                TvKey.Ok -> {
                    if (errorCursor.item == "retry") { s.restartPlayback() } else leave()
                    return
                }
                TvKey.Back -> { leave(); return }
                else -> {}
            }
            val media = TvPlayerKeys.media(press.key, hasNext, hasPrev, hasChan, live)
            if (media != null && media != TvPlayerCmd.None && press.key != TvKey.Stop) { runCmd(media, hasChan); return }
            return
        }
        if (loadingText != null) {
            if (press.key == TvKey.Back || press.key == TvKey.Stop) leave()
            return
        }
        if (press.key == TvKey.Back) {
            if (previewTarget != null) { commitJob?.cancel(); seek.reset(); previewTarget = null; previewDelta = 0L }
            else if (menu != null) closeMenu()
            else if (controls) { controls = false; menuButtonOf = null }
            else leave()
            return
        }
        // media keys always work, whatever is on screen
        val media = TvPlayerKeys.media(press.key, hasNext, hasPrev, hasChan, live)
        if (media != null && media != TvPlayerCmd.None) {
            if (previewTarget != null && (press.key == TvKey.Rewind || press.key == TvKey.FastForward)) commitSeek()
            runCmd(media, hasChan)
            return
        }
        // a pending seek preview: OK carries it out
        if (previewTarget != null) {
            if (press.key == TvKey.Ok) commitSeek()
            return
        }
        if (menu != null) {
            when (press.key) {
                TvKey.Up, TvKey.Down, TvKey.Left, TvKey.Right -> cursor.move(press.key.move!!)
                TvKey.Ok -> cursor.item?.toIntOrNull()?.let(::pickMenu)
                else -> {}
            }
            return
        }
        if (!controls) {
            when (TvPlayerKeys.hidden(press.key, live, hasChan)) {
                TvPlayerCmd.ShowControls -> showBar(null)
                TvPlayerCmd.SeekPreviewBack -> seekPreview(-1)
                TvPlayerCmd.SeekPreviewForward -> seekPreview(1)
                else -> {}
            }
            return
        }
        // controls are on screen: the cursor moves along the bar
        when (press.key) {
            TvKey.Left, TvKey.Right -> cursor.move(press.key.move!!)
            TvKey.Ok -> cursor.item?.let { id -> buttons.firstOrNull { it.id == id }?.let(::onBar) }
            TvKey.Down -> { controls = false; menuButtonOf = null }
            TvKey.Menu -> openMenu(TvPlayerMenu.Episodes)
            else -> {}
        }
    }

    // the newest key function for the layer
    val latestKey = androidx.compose.runtime.rememberUpdatedState<(TvPress) -> Unit> { key(it) }
    TvLayer(TvInput.PLAYER, modal = true) { press -> latestKey.value(press); true }

    val loading = loadingText != null && failure == null
    SideEffect {
        if (failure != null) {
            errorCursor.sync(listOf(TvLine("error", listOf("retry", "back"))))
            errorCursor.focus("error", "retry")
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black).testTag("tv-player")) {
        if (native) NativeVideoHost(Modifier.fillMaxSize()) else VideoSurface(s, Modifier.fillMaxSize())
        if (native) {
            NativeOverlayWindow(focusable = false) {
                Box(Modifier.fillMaxSize().background(Color(0x01000000))) {
                    BoxScopeTvOverlay(s, controls, menu, menuItems, buttons, cursor, previewTarget, previewDelta, loading, failure, errorCursor, ::onBar, ::pickMenu, { if (it == "retry") s.restartPlayback() else leave() })
                    com.lagradost.desktop.ui.FluentRequestDialogs()
                    com.lagradost.desktop.ui.LegacyOverlays()
                    com.lagradost.desktop.ui.fluent.DialogLayer()
                }
            }
        } else {
            BoxScopeTvOverlay(s, controls, menu, menuItems, buttons, cursor, previewTarget, previewDelta, loading, failure, errorCursor, ::onBar, ::pickMenu, { if (it == "retry") s.restartPlayback() else leave() })
        }
    }
}

/**
 * Tests and screenshots: the control bar, an open menu and the progress, drawn with the values given (the player draws the same shapes in
 * BoxScopeTvOverlay from the session).
 */
@Composable
internal fun TvPlayerPreview(
    controlsVisible: Boolean = true,
    menuTitle: String? = null,
    menuItems: List<Pair<String, String?>> = emptyList(),
    selectedMenu: Int = -1,
    focusMenu: Int = -1,
    focusBar: String? = "playpause",
    playing: Boolean = true,
    hasSkip: Boolean = true,
    hasNext: Boolean = true,
    live: Boolean = false,
    title: String = "",
    subtitle: String = "",
    positionMs: Long = 0L,
    durationMs: Long = 0L,
    previewTarget: Long? = null,
    previewDelta: Long = 0L,
) {
    val c = Fluent.colors
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // a made-up frame of the video (the artwork hook) so the shades and buttons are seen over a picture
        val frame = com.lagradost.desktop.ui.tv.LocalTvArtwork.current?.invoke("player:frame")
        if (frame != null) androidx.compose.foundation.Image(frame, null, Modifier.fillMaxSize(), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
        if (controlsVisible) {
            Box(Modifier.fillMaxWidth().height(110.dp).background(Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent))))
            Box(Modifier.align(Alignment.CenterStart).fillMaxWidth().height(190.dp).background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000)))))
            Column(Modifier.align(Alignment.TopStart).padding(start = 48.dp, end = 48.dp, top = 20.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                TvText(title, size = 22f, heading = true, weight = FontWeight.Bold, maxLines = 1)
                if (subtitle.isNotBlank()) TvText(subtitle, size = 13f, color = Color(0xD9FFFFFF), maxLines = 1)
            }
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (menuTitle != null) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 48.dp), contentAlignment = Alignment.Center) {
                        Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xF2202020)).border(1.dp, Color(0x40FFFFFF), RoundedCornerShape(12.dp)).padding(vertical = 8.dp)) {
                            TvText(menuTitle, size = 15f, heading = true, weight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp))
                            menuItems.forEachIndexed { index, (label, hint) ->
                                val focused = index == focusMenu
                                val checked = index == selectedMenu
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 1.dp).height(42.dp).clip(RoundedCornerShape(8.dp))
                                        .background(if (focused) c.accent else Color.Transparent)
                                        .then(if (focused) Modifier.border(2.dp, Color.White, RoundedCornerShape(8.dp)) else Modifier)
                                        .padding(horizontal = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    TvText(if (checked) "✓" else " ", size = 13f, weight = FontWeight.Bold, color = Color.White, maxLines = 1, modifier = Modifier.width(16.dp))
                                    Column(Modifier.weight(1f)) {
                                        TvText(label, size = 14f, weight = if (focused || checked) FontWeight.SemiBold else FontWeight.Normal, color = Color(0xE6FFFFFF), maxLines = 1)
                                        if (hint != null) TvText(hint, size = 11f, color = if (focused) Color(0xE6FFFFFF) else c.textTertiary, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                }
                val buttons = com.lagradost.desktop.tv.TvPlayerBar.buttons(hasNext = hasNext, hasSkip = hasSkip, live = live)
                Row(Modifier.fillMaxWidth().padding(horizontal = 40.dp), horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                    for (b in buttons) {
                        val focused = focusBar == b.id
                        val important = b == TvPlayerButton.PlayPause || b == TvPlayerButton.Skip
                        Column(
                            Modifier.height(58.dp).tvFocus(focused, RoundedCornerShape(9.dp), 1.07f).clip(RoundedCornerShape(9.dp))
                                .background(if (focused) c.accent else if (important) Color(0xE6222222) else Color(0xB31A1A1A))
                                .then(if (focused) Modifier.border(2.dp, Color.White, RoundedCornerShape(9.dp)) else Modifier)
                                .padding(horizontal = 11.dp),
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                        ) {
                            Icon(barButtonIcon(b, playing), size = 20.dp, tint = Color.White)
                            TvText(barButtonLabel(b), size = 10.5f, weight = if (focused || important) FontWeight.SemiBold else FontWeight.Medium, color = Color.White, maxLines = 1, softWrap = false, lineHeight = 13f)
                        }
                    }
                }
                val pos = previewTarget ?: positionMs
                val fraction = if (durationMs > 0) (pos.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
                Row(Modifier.fillMaxWidth().padding(horizontal = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvText(fmt(pos), size = 13f, weight = FontWeight.Medium, color = if (previewTarget != null) c.accent else Color.White, maxLines = 1, softWrap = false)
                    Box(Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(3.dp)).background(Color(0x4DFFFFFF))) {
                        Box(Modifier.fillMaxWidth(fraction).height(6.dp).background(if (previewTarget != null) c.accent else Color.White))
                    }
                    TvText(if (live && durationMs <= 0) "Live" else fmt(durationMs), size = 13f, color = Color(0xCCFFFFFF), maxLines = 1, softWrap = false)
                }
            }
        }
        if (previewTarget != null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(Modifier.clip(RoundedCornerShape(12.dp)).background(Color(0xCC000000)).padding(horizontal = 24.dp, vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TvText(fmt(previewTarget), size = 30f, heading = true, weight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    val sign = if (previewDelta >= 0) "+" else "−"
                    TvText("$sign${fmt(kotlin.math.abs(previewDelta))}", size = 14f, weight = FontWeight.SemiBold, color = c.accent, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}
