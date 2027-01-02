package com.lagradost.desktop.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.shell.ShellState
import com.lagradost.desktop.ui.tv.TvText
import com.lagradost.desktop.ui.tv.TvTokens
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
    // the player page is going away: drop seek previews/holds and timers (also when the native overlay window is moved)
    DisposableEffect(ui) { onDispose { ui.dispose() } }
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
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // a made-up frame of the video (the artwork hook) so the shades and buttons are seen over a picture
        val frame = com.lagradost.desktop.ui.tv.LocalTvArtwork.current?.invoke("player:frame")
        if (frame != null) androidx.compose.foundation.Image(frame, null, Modifier.fillMaxSize(), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
        if (controlsVisible) {
            Box(Modifier.fillMaxWidth().height(tvPlayerTopScrimHeight).background(tvPlayerTopScrim))
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(tvPlayerBottomScrimHeight).background(tvPlayerBottomScrim))
            TvPlayerTitle(title, subtitle, Modifier.align(Alignment.TopStart))
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 27.dp), verticalArrangement = Arrangement.spacedBy(21.dp)) {
                if (menuTitle != null) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 48.dp), contentAlignment = Alignment.Center) {
                        Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(TvTokens.Panel).border(1.dp, TvTokens.Text.copy(alpha = 0.14f), RoundedCornerShape(14.dp)).padding(vertical = 8.dp)) {
                            TvText(menuTitle, size = 18f, heading = true, weight = FontWeight.Bold, maxLines = 1, modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp))
                            menuItems.forEachIndexed { index, (label, hint) ->
                                TvPlayerMenuRow(label, hint, checked = index == selectedMenu, focused = index == focusMenu, enabled = true)
                            }
                        }
                    }
                }
                TvPlayerBarRow(TvPlayerBar.buttons(hasNext = hasNext, hasSkip = hasSkip, live = live)) { b ->
                    TvPlayerBarButton(barButtonLabel(b), barButtonIcon(b, playing), focused = focusBar == b.id)
                }
                TvPlayerProgressBar(positionMs, previewTarget, durationMs, live)
            }
        }
        if (previewTarget != null) {
            TvSeekReadout(previewTarget, previewDelta, Modifier.align(Alignment.Center).padding(bottom = 72.dp))
        }
    }
}

/**
 * Observes physical key events for the TV player while its page is mounted: AWT delivers the key-up (and OK auto-repeats) that the shared TV
 * key layer does not forward. It never consumes an event (returns false) and only maps Left, Right and OK; all other keys and D-pad/menu
 * navigation stay with the normal TV key path. Installed and removed by [TvPlayerOverlayUi].
 */
internal class TvPlayerRawKeyObserver(private val ui: TvPlayerUi) {
    private val pressed = HashSet<Int>()
    private val dispatcher = java.awt.KeyEventDispatcher { e -> observe(e); false }

    /**
     * Feeds one physical AWT key event to the player. Modifier chords (Ctrl/Alt/Meta/AltGr) and keys while focus is lost, the PIN lock,
     * the shortcut recorder, a TV overlay or an app dialog is up are never allowed to start/continue or commit a seek; releases are still
     * delivered (with allowed=false) so physical hold state is cleared and an active hold is cancelled, never committed behind the modal.
     */
    internal fun observe(e: java.awt.event.KeyEvent): Boolean {
        if (!com.lagradost.desktop.tv.TvMode.active) return false
        if (e.id != java.awt.event.KeyEvent.KEY_PRESSED && e.id != java.awt.event.KeyEvent.KEY_RELEASED) return false
        val key = awtSeekKey(e.keyCode) ?: return false
        val down = e.id == java.awt.event.KeyEvent.KEY_PRESSED
        val allowed = !hasSeekModifiers(e) && rawInputAllowed()
        // Chord/blocked events must not leave a pressed streak behind: any later plain press is a fresh physical press
        if (!allowed) pressed.clear()
        val repeat = if (down) {
            val wasDown = pressed.contains(e.keyCode)
            pressed.add(e.keyCode)
            wasDown
        } else {
            pressed.remove(e.keyCode)
            false
        }
        runCatching { ui.rawKey(key, down = down, repeat = repeat, allowed = allowed) }
        return false
    }

    fun install() {
        runCatching { java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(dispatcher) }
        pressed.clear()
    }

    fun remove() {
        runCatching { java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(dispatcher) }
        pressed.clear()
    }

    companion object {
        /** The AWT keys that can start/hold a seek: Left, Right and OK (Enter/Numpad Enter) */
        fun awtSeekKey(keyCode: Int): com.lagradost.desktop.tv.TvKey? = when (keyCode) {
            java.awt.event.KeyEvent.VK_LEFT -> com.lagradost.desktop.tv.TvKey.Left
            java.awt.event.KeyEvent.VK_RIGHT -> com.lagradost.desktop.tv.TvKey.Right
            java.awt.event.KeyEvent.VK_ENTER -> com.lagradost.desktop.tv.TvKey.Ok
            else -> null
        }

        /** Ctrl, Alt, Meta or AltGr held: normal TV keys ignore these chords, so the raw seek observer must ignore them too */
        internal fun hasSeekModifiers(e: java.awt.event.KeyEvent): Boolean =
            e.isControlDown || e.isAltDown || e.isMetaDown ||
                (e.modifiersEx and (
                    java.awt.event.InputEvent.CTRL_DOWN_MASK or java.awt.event.InputEvent.ALT_DOWN_MASK or
                        java.awt.event.InputEvent.META_DOWN_MASK or java.awt.event.InputEvent.ALT_GRAPH_DOWN_MASK
                    )) != 0

        /** The same environment guards the normal TV key path applies before a key reaches the player */
        internal fun rawInputAllowed(): Boolean =
            com.lagradost.desktop.DesktopLifecycle.windowActive &&
                !com.lagradost.desktop.ui.shell.PinLock.covered &&
                KeyRecorder.listener == null &&
                !com.lagradost.desktop.ui.tv.TvOverlays.isOpen &&
                !hasPlayerModalDialog() &&
                !com.lagradost.desktop.tv.TvInput.coversFrom(com.lagradost.desktop.tv.TvInput.PLAYER + 1)
    }
}
