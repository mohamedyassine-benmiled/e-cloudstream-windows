package com.lagradost.desktop.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.ui.player.CSPlayerLoading
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import com.lagradost.desktop.AppInfo
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.tv.TvPlayerBar
import com.lagradost.desktop.tv.TvPlayerButton
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.shell.ShellState
import com.lagradost.desktop.ui.tv.TvText
import com.lagradost.desktop.ui.tv.tvFocus
import kotlinx.coroutines.delay

/**
 * Tests of the shell that drive the real pages with keys: when set and it answers true, the player route is handed over and no player session
 * (video device, native player, network) is made.
 */
internal var tvPlayerScreenForTest: ((Entry, Route.Player) -> Boolean)? = null

/** TV mode's player page: the same session as the desktop player, with the remote's controls over the picture */
@Composable
fun TvPlayerScreen(entry: Entry, route: Route.Player) {
    tvPlayerScreenForTest?.let { hook -> if (hook(entry, route)) return }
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
    // the screen stays awake only while playing or buffering (paused, ended or failed lets the TV screen sleep)
    val keepAwake = keepScreenAwakeFor(session.status)
    LaunchedEffect(session, keepAwake) {
        com.lagradost.desktop.platform.WinMedia.keepAwake(keepAwake)
    }
    LaunchedEffect(session.title, session.episodeLabel) {
        if (session.title.isNotBlank()) ShellState.windowTitle = listOfNotNull(session.title, session.episodeLabel).joinToString(" · ") + " — CloudStream"
    }
    TvPlayerContent(session)
}

internal fun barButtonLabel(b: TvPlayerButton): String = when (b) {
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

internal fun barButtonIcon(b: TvPlayerButton, playing: Boolean): String = when (b) {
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
    val host = remember(s) { SessionTvPlayerHost(s) }
    val scope = rememberCoroutineScope()
    val ui = remember(host, scope) { TvPlayerUi(host, scope) }
    Box(Modifier.fillMaxSize().background(Color.Black).testTag("tv-player")) {
        if (native) NativeVideoHost(Modifier.fillMaxSize()) else VideoSurface(s, Modifier.fillMaxSize())
        if (native) {
            NativeOverlayWindow(focusable = false) {
                Box(Modifier.fillMaxSize().background(Color(0x01000000))) {
                    TvPlayerOverlayUi(ui, host)
                    com.lagradost.desktop.ui.FluentRequestDialogs()
                    com.lagradost.desktop.ui.LegacyOverlays()
                    com.lagradost.desktop.ui.fluent.DialogLayer()
                }
            }
        } else {
            TvPlayerOverlayUi(ui, host)
        }
    }
}

/**
 * Tests and screenshots: the control bar, an open menu and the progress, drawn with the values given (the player's own overlay is
 * [TvPlayerOverlayUi]).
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
                val buttons = TvPlayerBar.buttons(hasNext = hasNext, hasSkip = hasSkip, live = live)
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
