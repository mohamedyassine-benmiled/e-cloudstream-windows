package com.lagradost.desktop.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.ui.player.CSPlayerLoading
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.player.SubtitleLoadState
import com.lagradost.desktop.tv.TvInput
import com.lagradost.desktop.tv.TvLayer
import com.lagradost.desktop.tv.TvPlayerButton
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.tv.TvText
import com.lagradost.desktop.ui.tv.rememberListRowKeeper
import com.lagradost.desktop.ui.tv.tvFocus
import kotlinx.coroutines.delay

/** The app's player session as the TV controls see it */
internal class SessionTvPlayerHost(private val s: PlayerSession) : TvPlayerHost {
    override val title: String get() = s.title
    override val episodeLabel: String? get() = s.episodeLabel
    override val subtitle: String?
        get() = listOfNotNull(s.episodeLabel, s.sourceName, s.resolution).filter { it.isNotBlank() }.joinToString(" · ").takeIf { it.isNotBlank() }
    override val loadingText: String? get() = s.loadingText
    override val failure: String? get() = s.failure
    override val live: Boolean get() = s.live
    override val hasNext: Boolean get() = s.hasNext
    override val hasPrev: Boolean get() = s.hasPrev
    override val activeStamp: Any? get() = s.activeStamp
    override val stampLabel: String
        get() = s.activeStamp?.let { stamp -> runCatching { stamp.uiText.asStringNull(DesktopBootstrap.activity) }.getOrNull() }?.takeIf { it.isNotBlank() } ?: "Skip"
    override val positionMs: Long get() = s.positionMs
    override val durationMs: Long get() = s.durationMs
    override val showsPause: Boolean get() = s.showsPause
    override val playing: Boolean get() = s.status == CSPlayerLoading.IsPlaying
    override val buffering: Boolean get() = s.loadingText == null && s.failure == null && s.status == CSPlayerLoading.IsBuffering
    override val hud: Hud? get() = s.hud
    override val hasChannels: Boolean get() = s.live && runCatching { s.episodes().size > 1 }.getOrDefault(false)
    override val mediaKey: Any? get() = Triple(s.title, s.episodeLabel, s.sourceName)
    override fun clearHud(h: Hud) = s.clearHud(h)
    override fun showHud(glyph: String, text: String, fraction: Float?) = s.showHud(glyph, text, fraction)
    override fun leave() { Navigator.back() }
    override fun togglePlay(): Boolean = s.togglePlay()
    override fun play() = s.play()
    override fun pause() = s.pause()
    override fun seekTo(ms: Long) = s.seekTo(ms)
    override fun seekBy(ms: Long) = s.seekBy(ms)
    override fun nextEpisode() = s.nextEpisode()
    override fun prevEpisode() = s.prevEpisode()
    override fun skipStamp() = s.skipStamp()
    override fun stepVolume(dir: Int) = s.stepVolume(dir)
    override fun toggleMute() = s.toggleMute()
    override fun restartPlayback() = s.restartPlayback()

    override val subtitleStatus: SubtitleStatus? get() = s.subtitleStatus

    override fun subtitlesMenu(): TvPlayerMenuData {
        val current = runCatching { s.currentSubtitle() }.getOrNull()
        val status = s.subtitleStatus
        val loading = status?.state == SubtitleLoadState.Loading
        val failed = status?.state == SubtitleLoadState.Failed
        val list = buildList {
            add(TvPlayerMenuOption("off", "Off", if (loading && current == null) "Loading…" else null, checked = current == null) { s.selectSubtitle(null) })
            runCatching { s.subtitles() }.getOrDefault(emptyList()).forEachIndexed { i, sub ->
                val name = runCatching { sub.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: sub.originalName.ifBlank { "Subtitle ${i + 1}" }
                val sel = current != null && runCatching { current.getId() == sub.getId() }.getOrDefault(false)
                // the status text names the subtitle it is about ("Loading subtitles · Name", "Subtitles on · Name", "Couldn't load subtitles · Name")
                val mine = status != null && (runCatching { status.text.contains(name.trim().lineSequence().first()) }.getOrDefault(false) || (loading && sel) || (failed && sel))
                val hint = when {
                    status == null || !mine -> sub.languageCode
                    loading -> "Loading…"
                    failed -> "Couldn't load this subtitle"
                    else -> sub.languageCode
                }
                add(TvPlayerMenuOption("sub$i", name + if (sub.nameSuffix.isNotBlank()) " · ${sub.nameSuffix}" else "", hint, checked = sel) { s.selectSubtitle(sub) })
            }
        }
        val note = when {
            loading -> status?.text?.takeIf { it.isNotBlank() } ?: "Loading subtitles…"
            failed -> status?.text?.takeIf { it.isNotBlank() } ?: "Couldn't load the subtitles"
            else -> null
        }
        return TvPlayerMenuData("Subtitles", list, list.indexOfFirst { it.checked }, note)
    }

    override fun audioMenu(): TvPlayerMenuData {
        val current = runCatching { s.currentAudio() }.getOrNull()
        val tracks = runCatching { s.audioTracks() }.getOrDefault(emptyList())
        val list = tracks.mapIndexed { i, t ->
            TvPlayerMenuOption("audio$i", t.label ?: t.language ?: "Audio track ${i + 1}", t.language, checked = t == current) { s.selectAudio(t) }
        }.ifEmpty { listOf(TvPlayerMenuOption("none", "No audio tracks yet", enabled = false)) }
        return TvPlayerMenuData("Audio", list, list.indexOfFirst { it.checked })
    }

    override fun sourcesMenu(): TvPlayerMenuData {
        val sources = runCatching { s.sources() }.getOrDefault(emptyList())
        val list = sources.mapIndexed { i, src ->
            TvPlayerMenuOption(
                "src$i", listOfNotNull(src.name, src.quality.takeIf { it.isNotBlank() && it != src.name }).joinToString(" · "),
                if (src.current) "Playing" else if (src.errored) "Failed" else if (src.nonSeekable) "Live or not seekable" else null,
                checked = src.current, enabled = src.usable,
            ) { s.selectSource(src.link) }
        }.ifEmpty { listOf(TvPlayerMenuOption("none", "No other sources found", enabled = false)) }
        return TvPlayerMenuData("Quality and source", list, sources.indexOfFirst { it.current })
    }

    override fun episodesMenu(): TvPlayerMenuData {
        val eps = runCatching { s.episodes() }.getOrDefault(emptyList())
        val list = eps.map { item ->
            val label = (if (item.episode.season != null) "S${item.episode.season} · " else "") + "E${item.episode.episode}" + (item.episode.name?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
            TvPlayerMenuOption("ep${item.index}", label, if (item.current) "Playing" else if (item.fraction > 0.01f) "%.0f%% watched".format(item.fraction * 100) else null, checked = item.current) { s.playEpisode(item) }
        }.ifEmpty { listOf(TvPlayerMenuOption("none", "No other episodes", enabled = false)) }
        return TvPlayerMenuData("Episodes", list, eps.indexOfFirst { it.current })
    }
}

/** The progress of the video (time, bar, length). A leaf of its own: the ticks of the position redraw only this */
@Composable
private fun TvPlayerProgress(host: TvPlayerHost, previewTarget: Long?) {
    val c = Fluent.colors
    val pos = previewTarget ?: host.positionMs
    val dur = host.durationMs
    val live = host.live
    val fraction = if (dur > 0) (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f) else 0f
    Row(Modifier.fillMaxWidth().padding(horizontal = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TvText(fmt(pos), size = 13f, weight = FontWeight.Medium, color = if (previewTarget != null) c.accent else Color.White, maxLines = 1, softWrap = false)
        Box(Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(3.dp)).background(Color(0x4DFFFFFF))) {
            Box(Modifier.fillMaxWidth(fraction).height(6.dp).background(if (previewTarget != null) c.accent else Color.White))
        }
        TvText(if (live && dur <= 0) "Live" else fmt(dur), size = 13f, color = Color(0xCCFFFFFF), maxLines = 1, softWrap = false)
    }
}

/**
 * Everything TV mode draws over the video: the loading and failure screens, the seek preview, the HUD (volume, mute, pause, seek), the
 * buffering pill, the bar of buttons and the open menu. It registers the player's key layer and runs the timers: controls hide after a few
 * seconds of no key while playing, the HUD clears after a second, a skippable segment brings Skip under the cursor and auto-skips when the
 * setting says so.
 */
@Composable
internal fun TvPlayerOverlayUi(ui: TvPlayerUi, host: TvPlayerHost, modifier: Modifier = Modifier) {
    val c = Fluent.colors
    // the cursor follows what is on screen: the bar, the open menu, or the buttons of a failure
    SideEffect { ui.sync() }

    // a skippable segment just started: Skip under the cursor (one OK skips it)
    val stamp = host.activeStamp
    LaunchedEffect(stamp) { ui.onStampChanged(stamp) }
    // another episode or source: a pending seek preview of the old one is dropped
    LaunchedEffect(host.mediaKey) { ui.onMediaChanged() }
    // the player reported the chosen subtitle loading, loaded or failed: the open subtitle menu shows it at once (Loading…, the tick, the error)
    val subtitleStatus = host.subtitleStatus
    LaunchedEffect(subtitleStatus) { if (ui.menu != null) ui.refreshMenu() }

    // the controls go away after a few seconds without a key while the video plays (not while paused, in a menu or seeking)
    val playing = host.showsPause
    LaunchedEffect(ui.controls, ui.menu, ui.previewTarget, ui.activity, playing, host.loadingText, host.failure) {
        if (ui.controls && ui.menu == null && ui.previewTarget == null && playing && host.loadingText == null && host.failure == null) {
            delay(TV_CONTROLS_IDLE_MS)
            if (ui.controls && ui.menu == null && ui.previewTarget == null) ui.hideControls()
        }
    }

    // auto-skip: at once, or after a countdown while the video plays (the two settings of the desktop player)
    var countdown by remember { mutableIntStateOf(0) }
    LaunchedEffect(stamp, Appearance.autoSkipStamps, Appearance.autoSkipDelay5s) {
        if (stamp == null) { countdown = 0; return@LaunchedEffect }
        if (!Appearance.autoSkipStamps) { countdown = 0; return@LaunchedEffect }
        if (!Appearance.autoSkipDelay5s) { host.skipStamp(); return@LaunchedEffect }
        countdown = 5
        while (countdown > 0) {
            delay(1000L)
            if (host.playing) countdown--
        }
        if (host.activeStamp === stamp) host.skipStamp()
    }

    // the HUD: volume, mute, play/pause, seek. A second on the picture, then the session clears it
    val hud = host.hud
    LaunchedEffect(hud) {
        if (hud != null) {
            delay(TV_HUD_MS)
            host.clearHud(hud)
        }
    }

    TvLayer(TvInput.PLAYER, modal = true) { press -> ui.key(press); true }

    Box(modifier.fillMaxSize().testTag("tv-player-overlay")) {
        val loading = host.loadingText != null && host.failure == null
        val failure = host.failure
        if (loading) {
            Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TvText(host.title.ifBlank { "Loading…" }, size = 22f, heading = true, weight = FontWeight.Bold, maxLines = 2)
                    TvText(host.loadingText ?: "Looking for sources…", size = 13.5f, color = c.textSecondary, maxLines = 1)
                    host.episodeLabel?.let { TvText(it, size = 12f, color = c.textTertiary, maxLines = 1) }
                }
            }
            return@Box
        }
        if (failure != null) {
            Box(Modifier.fillMaxSize().background(Color(0xE6000000)), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.widthIn(max = 560.dp)) {
                    TvText("Could not play this video", size = 22f, heading = true, weight = FontWeight.Bold, maxLines = 1)
                    TvText(failure, size = 13.5f, color = c.textSecondary, maxLines = 3)
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(top = 8.dp)) {
                        for (id in listOf("retry", "back")) {
                            val focused by remember(ui.errorCursor, id) { derivedStateOf { ui.errorCursor.isAt("error", id) } }
                            Box(
                                Modifier.width(170.dp).height(44.dp).tvFocus(focused, RoundedCornerShape(8.dp), 1.04f).clip(RoundedCornerShape(8.dp))
                                    .background(if (id == "retry") c.button else Color(0xFF2C2C2C))
                                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { ui.errorCursor.focus("error", id); if (id == "retry") host.restartPlayback() else ui.leave() }
                                    .testTag("tv-player-error-$id"),
                                contentAlignment = Alignment.Center,
                            ) { TvText(if (id == "retry") "Try again" else "Back", size = 14.5f, weight = FontWeight.SemiBold, maxLines = 1) }
                        }
                    }
                }
            }
            return@Box
        }
        // the picture waits for data: a small pill in the corner (the first loading has its own screen above)
        if (host.buffering) {
            Row(
                Modifier.align(Alignment.TopEnd).padding(top = 18.dp, end = 48.dp).clip(RoundedCornerShape(50)).background(Color(0xCC000000)).padding(horizontal = 12.dp, vertical = 6.dp).testTag("tv-player-buffering"),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(c.accent))
                TvText("Buffering…", size = 12.5f, weight = FontWeight.SemiBold, color = Color.White, maxLines = 1, softWrap = false)
            }
        }
        // the HUD pill (volume, mute, play/pause, seek): top centre, over everything of the controls
        if (hud != null) {
            Row(
                Modifier.align(Alignment.TopCenter).padding(top = 18.dp).clip(RoundedCornerShape(50)).background(Color(0xE6202020)).border(1.dp, Color(0x40FFFFFF), RoundedCornerShape(50)).padding(start = 14.dp, end = 16.dp, top = 8.dp, bottom = 8.dp).testTag("tv-player-hud"),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(hud.glyph, size = 16.dp, tint = Color.White)
                TvText(hud.text, size = 14f, weight = FontWeight.SemiBold, color = Color.White, maxLines = 1, softWrap = false)
                hud.fraction?.let { f ->
                    Box(Modifier.width(64.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x40FFFFFF))) {
                        Box(Modifier.fillMaxWidth(f.coerceIn(0f, 1f)).height(4.dp).background(c.accent))
                    }
                }
            }
        }
        // the seek preview while Left / Right is pressed with the controls hidden
        val previewTarget = ui.previewTarget
        if (previewTarget != null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(
                    Modifier.clip(RoundedCornerShape(12.dp)).background(Color(0xCC000000)).padding(horizontal = 24.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TvText(fmt(previewTarget), size = 30f, heading = true, weight = FontWeight.Bold, maxLines = 1, softWrap = false, modifier = Modifier.testTag("tv-player-seek-target"))
                    val sign = if (ui.previewDelta >= 0) "+" else "−"
                    TvText("$sign${fmt(kotlin.math.abs(ui.previewDelta))}", size = 14f, weight = FontWeight.SemiBold, color = c.accent, maxLines = 1, softWrap = false)
                }
            }
        }
        if (!ui.controls && ui.menu == null) return@Box
        // shades top and bottom so the words and buttons read over any picture
        Box(Modifier.fillMaxWidth().height(110.dp).background(Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent))))
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(190.dp).background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000)))))
        // what is playing
        Column(Modifier.align(Alignment.TopStart).padding(start = 48.dp, end = 48.dp, top = 20.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            TvText(host.title.ifBlank { "Now playing" }, size = 22f, heading = true, weight = FontWeight.Bold, maxLines = 1)
            host.subtitle?.let { if (it.isNotBlank()) TvText(it, size = 13f, color = Color(0xD9FFFFFF), maxLines = 1) }
        }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // the open menu: a list above the buttons
            val openMenu = ui.menu
            if (openMenu != null) {
                val options = openMenu.options
                val listState = rememberLazyListState()
                val keep = rememberListRowKeeper(listState, "pm", 1)
                LaunchedEffect(ui.cursor.row) { if (ui.cursor.row != null) keep(ui.cursor) }
                Box(Modifier.fillMaxWidth().padding(horizontal = 48.dp), contentAlignment = Alignment.Center) {
                    Column(
                        Modifier.widthIn(max = 560.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xF2202020))
                            .border(1.dp, Color(0x40FFFFFF), RoundedCornerShape(12.dp)).padding(vertical = 8.dp).testTag("tv-player-menu"),
                    ) {
                        TvText(openMenu.title, size = 15f, heading = true, weight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp))
                        openMenu.note?.takeIf { it.isNotBlank() }?.let { note ->
                            val error = host.subtitleStatus?.state == SubtitleLoadState.Failed
                            TvText(
                                note, size = 12f, color = if (error) Color(0xFFFFB74D) else c.textSecondary, maxLines = 2,
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp).testTag("tv-player-menu-note"),
                            )
                        }
                        if (options.isEmpty()) TvText("Nothing to choose here yet", size = 13f, color = c.textSecondary, maxLines = 1, modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp))
                        LazyColumn(state = listState, modifier = Modifier.fillMaxWidth().height(if (options.size <= 4) (44 * options.size.coerceAtLeast(1)).dp else 220.dp)) {
                            itemsIndexed(options, key = { _, it -> it.id }) { index, item ->
                                val focused by remember(ui.cursor, item.id) { derivedStateOf { ui.cursor.isAt("pm:$index", item.id) } }
                                val fg = if (!item.enabled) c.textDisabled else if (focused) Color.White else Color(0xE6FFFFFF)
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 1.dp).height(42.dp).clip(RoundedCornerShape(8.dp))
                                        .background(if (focused) c.accent else Color.Transparent)
                                        .then(if (focused) Modifier.border(2.dp, Color.White, RoundedCornerShape(8.dp)) else Modifier)
                                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                                            if (item.enabled) { ui.cursor.focus("pm:$index", item.id); ui.pickMenu(index) }
                                        }.padding(horizontal = 12.dp).semantics { selected = focused }.testTag("tv-player-menu-item-$index"),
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
            val buttons = ui.buttons
            Row(Modifier.fillMaxWidth().padding(horizontal = 40.dp), horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                val showsPause = host.showsPause
                for (b in buttons) {
                    val focused by remember(ui.cursor, b.id) { derivedStateOf { ui.menu == null && ui.cursor.isAt("bar", b.id) } }
                    val important = b == TvPlayerButton.PlayPause || b == TvPlayerButton.Skip
                    Column(
                        Modifier.height(58.dp).tvFocus(focused, RoundedCornerShape(9.dp), 1.07f).clip(RoundedCornerShape(9.dp))
                            .background(if (focused) c.accent else if (important) Color(0xE6222222) else Color(0xB31A1A1A))
                            .then(if (focused) Modifier.border(2.dp, Color.White, RoundedCornerShape(9.dp)) else Modifier)
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { ui.cursor.focus("bar", b.id); ui.onBar(b) }
                            .padding(horizontal = 11.dp).testTag("tv-player-button-${b.id}"),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(barButtonIcon(b, showsPause), size = 20.dp, tint = Color.White)
                        val label = if (b == TvPlayerButton.Skip) host.stampLabel + if (countdown > 0) " · ${countdown}s" else "" else barButtonLabel(b)
                        TvText(label, size = 10.5f, weight = if (focused || important) FontWeight.SemiBold else FontWeight.Medium, color = Color.White, maxLines = 1, softWrap = false, lineHeight = 13f)
                    }
                }
            }
            TvPlayerProgress(host, previewTarget)
        }
    }
}
