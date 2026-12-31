package com.lagradost.desktop.ui.tv

import com.lagradost.desktop.ui.tv.tvScrollArea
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
// (onFocusChanged is used by the header chip and the panel's focus guard)
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.iptv.IptvPlaylists
import com.lagradost.desktop.tv.TvInput
import com.lagradost.desktop.tv.TvKey
import com.lagradost.desktop.tv.TvLayer
import com.lagradost.desktop.ui.DesktopUiHost
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.screens.settings.IptvCards
import androidx.compose.runtime.withFrameNanos
import com.lagradost.desktop.ui.tv.tvFocusNode

/**
 * TV Settings > IPTV and playlists. The playlist cards of the desktop settings page ([IptvCards]: add an M3U address or an Xtream login,
 * remove or switch a playlist off) are hosted here for the remote as real Compose controls:
 *  - the arrow keys move the real Compose focus from the field to the buttons and the switch of each playlist and back (the app's own arrow
 *    handling, [com.lagradost.desktop.NativeKeys], does it, because no TV layer takes these keys while the panel has the focus);
 *  - OK on a button presses it; OK on a text box opens the TV on-screen keyboard (dots for a password field, symbols page for a server URL);
 *    the arrows leave a text box to the control beside it and the keyboard gives the focus back to the box when it closes;
 *  - Back leaves a text box first (to the "Back to Settings" chip), then returns to TV Settings; with a dialog open (Remove?) it closes that first.
 *
 * The panel is drawn larger than on a desktop (1.3x) so its words and controls hold at ten feet, and it scrolls when it does not fit.
 */
@Composable
internal fun TvIptvSettings(onBack: () -> Unit, startOnXtream: Boolean = true) {
    val c = Fluent.colors
    val base = LocalDensity.current
    val focusManager = LocalFocusManager.current
    val headerFocus = remember { FocusRequester() }
    val panelFocus = remember { FocusRequester() }
    var headerFocused by remember { mutableStateOf(false) }
    var panelFocused by remember { mutableStateOf(false) }
    val dialogOpen = Overlays.dialogs.isNotEmpty() || DesktopUiHost.androidDialogs.isNotEmpty() || DesktopUiHost.popups.isNotEmpty()
    var hadDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        runCatching { IptvPlaylists.load() }
        // TV mode is driven by keys: the rings of the hosted controls show
        InputMode.keyboard = true
        withFrameNanos { }
        // the first field of the form (the playlist address box in M3U mode, the server box in Xtream mode) takes the focus: Down moves
        // among the buttons, playlists and switches from there and Up from the first control reaches the header chip. The chip is focused
        // first, so that it holds the focus if the form has no enabled field yet.
        runCatching { headerFocus.requestFocus() }
        withFrameNanos { }
        if (!runCatching { panelFocus.requestFocus() }.getOrDefault(false)) runCatching { focusManager.moveFocus(FocusDirection.Next) }
    }
    // a dialog opened from a control (the question before a playlist is removed) takes the focus while it is open; afterwards the focus came
    // back nowhere, so it is put on the header chip the remote can move on from
    LaunchedEffect(dialogOpen) {
        if (dialogOpen) hadDialog = true
        else if (hadDialog) {
            hadDialog = false
            withFrameNanos { }
            // back into the panel (its first field), or the header chip when the form has no enabled field
            if (!runCatching { panelFocus.requestFocus() }.getOrDefault(false)) runCatching { headerFocus.requestFocus() }
        }
    }
    // the focus stays inside this page: when a result cleared the control that had it (a button switched off while busy, a cleared field),
    // the panel's first field or the header chip takes it again, so the remote never stops answering
    LaunchedEffect(panelFocused, headerFocused, dialogOpen, TvOverlays.isOpen) {
        if (!com.lagradost.desktop.tv.TvMode.active) return@LaunchedEffect
        if (dialogOpen || TvOverlays.isOpen || panelFocused || headerFocused) return@LaunchedEffect
        withFrameNanos { }
        withFrameNanos { }
        if (!panelFocused && !headerFocused && !dialogOpen && !TvOverlays.isOpen) {
            if (!runCatching { panelFocus.requestFocus() }.getOrDefault(false)) runCatching { headerFocus.requestFocus() }
        }
    }
    // Back: the shell's own Back handling (the navigation) stays out of this page while it is open
    TvLayer(TvInput.SHELL + 1, enabled = true) { press ->
        if (press.key != TvKey.Back) false
        else finishIptvBack(InputMode.textInputFocused, headerFocus, onBack)
    }

    val focusScope = remember { Any() }
    CompositionLocalProvider(LocalTvFocusScope provides focusScope) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = TvGutter, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // the way back, a real focusable control: Up from the first playlist control lands here, OK or Back returns to TV Settings
            Row(
                Modifier.heightIn(min = 34.dp)
                    .border(if (headerFocused) 2.dp else 1.dp, if (headerFocused) Color.White else Color(0xFF3A3A3A), RoundedCornerShape(8.dp))
                    .background(if (headerFocused) Color(0xFF2E2E2E) else Color(0xFF1A1A1A), RoundedCornerShape(8.dp))
                    .focusRequester(headerFocus)
                    .tvFocusNode(group = "header")
                    .onFocusChanged { headerFocused = it.isFocused }
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onBack() }
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .testTag("tv-iptv-back"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TvText("‹  Back to Settings", size = 13.5f, weight = if (headerFocused) FontWeight.Bold else FontWeight.Medium, color = Color.White, maxLines = 1, softWrap = false)
            }
            Column(Modifier.weight(1f)) {
                TvText("IPTV and playlists", size = 24f, heading = true, weight = FontWeight.Bold, maxLines = 1, lineHeight = 28f)
                TvText("OK on a field opens the keyboard; arrows move between the controls; Back leaves.", size = 11.5f, color = c.textSecondary, maxLines = 1)
            }
        }
        // the hosted playlist cards, larger for the sofa; real Compose focus and scrolling do the rest
        Box(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = TvGutter, vertical = 4.dp)
                .background(Color(0xFF151515), RoundedCornerShape(12.dp)).border(1.dp, Color(0xFF2B2B2B), RoundedCornerShape(12.dp))
                .onFocusChanged { panelFocused = it.hasFocus },
        ) {
            CompositionLocalProvider(LocalDensity provides Density(base.density * 1.3f, base.fontScale)) {
                val scroll = rememberScrollState()
                val scrollArea = com.lagradost.desktop.ui.tv.rememberTvScrollArea(scroll)
                // the panel scrolls with the remote: controls below the visible part (the second and third playlist) are reached by
                // scrolling the panel a step and looking again, not by leaving it
                CompositionLocalProvider(com.lagradost.desktop.ui.tv.LocalTvScrollArea provides scrollArea) {
                Column(
                    Modifier.fillMaxSize().tvScrollArea(scrollArea).verticalScroll(scroll).padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    IptvCards(initialFocus = panelFocus, startOnXtream = startOnXtream)
                }
                }
            }
        }
    }
    }
}

/**
 * Back in the hosted playlist panel: while a text box has the keyboard focus the first Back only leaves the box (the focus goes to the header
 * chip, [headerFocus]); otherwise the page closes ([onBack]). Returns true when it handled the key (always: Back belongs to the panel here).
 */
internal fun finishIptvBack(textInputFocused: Boolean, headerFocus: FocusRequester, onBack: () -> Unit): Boolean {
    return if (textInputFocused) {
        runCatching { headerFocus.requestFocus() }
        true
    } else {
        onBack()
        true
    }
}
