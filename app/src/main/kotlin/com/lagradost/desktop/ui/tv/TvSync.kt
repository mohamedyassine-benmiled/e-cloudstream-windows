package com.lagradost.desktop.ui.tv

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
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.sync.SyncProfilesController
import com.lagradost.desktop.tv.TvInput
import com.lagradost.desktop.tv.TvKey
import com.lagradost.desktop.tv.TvLayer
import com.lagradost.desktop.tv.TvMode
import com.lagradost.desktop.ui.DesktopUiHost
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.screens.settings.SyncProfilesCards
import com.lagradost.desktop.ui.screens.settings.rememberSyncProfilesController

/**
 * TV Settings > Sync profiles. The same cards as the desktop Settings page ([SyncProfilesCards]) are
 * hosted here with real Compose focus: the arrows move between the server box, the owner page
 * buttons, the short code box, Connect and the profile Open buttons; OK on a text box opens the TV
 * on-screen keyboard; while pairing, Cancel takes the focus when Connect turns off; Back leaves a
 * text box first, then returns to TV Settings.
 */
@Composable
internal fun TvSyncSettings(
    onBack: () -> Unit,
    controller: SyncProfilesController? = null,
    copyText: (String) -> Boolean = { DesktopPlatform.copyToClipboard(it) },
    openUrl: (String) -> Boolean = { DesktopPlatform.openExternalBrowser(it) },
) {
    val c = Fluent.colors
    val base = LocalDensity.current
    val focusManager = LocalFocusManager.current
    val own = if (controller == null) rememberSyncProfilesController() else null
    val actual = controller ?: own!!
    val headerFocus = remember { FocusRequester() }
    val panelFocus = remember { FocusRequester() }
    var headerFocused by remember { mutableStateOf(false) }
    var panelFocused by remember { mutableStateOf(false) }
    val dialogOpen = Overlays.dialogs.isNotEmpty() || DesktopUiHost.androidDialogs.isNotEmpty() || DesktopUiHost.popups.isNotEmpty()
    var hadDialog by remember { mutableStateOf(false) }
    val pairingActive = actual.pairState.active

    LaunchedEffect(Unit) {
        InputMode.keyboard = true
        withFrameNanos { }
        runCatching { headerFocus.requestFocus() }
        withFrameNanos { }
        if (!runCatching { panelFocus.requestFocus() }.getOrDefault(false)) runCatching { focusManager.moveFocus(FocusDirection.Next) }
    }
    LaunchedEffect(dialogOpen) {
        if (dialogOpen) hadDialog = true
        else if (hadDialog) {
            hadDialog = false
            withFrameNanos { }
            if (!runCatching { panelFocus.requestFocus() }.getOrDefault(false)) runCatching { headerFocus.requestFocus() }
        }
    }
    // A control that had the focus can disappear (Connect turns off while pairing, Cancel afterwards):
    // put the real focus on the panel's current first control so the remote never stops answering.
    LaunchedEffect(panelFocused, headerFocused, dialogOpen, TvOverlays.isOpen, pairingActive) {
        if (!TvMode.active) return@LaunchedEffect
        if (dialogOpen || TvOverlays.isOpen || panelFocused || headerFocused) return@LaunchedEffect
        withFrameNanos { }
        withFrameNanos { }
        if (!panelFocused && !headerFocused && !dialogOpen && !TvOverlays.isOpen) {
            if (!runCatching { panelFocus.requestFocus() }.getOrDefault(false)) runCatching { headerFocus.requestFocus() }
        }
    }
    TvLayer(TvInput.SHELL + 1, enabled = true) { press ->
        if (press.key != TvKey.Back) false
        else finishSyncBack(InputMode.textInputFocused, headerFocus, onBack)
    }

    CompositionLocalProvider(LocalTvFocusScope provides remember { Any() }) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = TvGutter, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.heightIn(min = 34.dp)
                        .then(if (headerFocused) Modifier.tvRing(RoundedCornerShape(8.dp)) else Modifier.border(1.dp, TvTokens.Field, RoundedCornerShape(8.dp)))
                        .background(if (headerFocused) TvTokens.FocusFill else TvTokens.BgLift, RoundedCornerShape(8.dp))
                        .focusRequester(headerFocus)
                        .tvFocusNode(group = "header")
                        .onFocusChanged { headerFocused = it.isFocused }
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onBack() }
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .testTag("tv-sync-back"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TvText("‹  Back to Settings", size = 13.5f, weight = if (headerFocused) FontWeight.Bold else FontWeight.Medium, color = TvTokens.Text, maxLines = 1, softWrap = false)
                }
                Column(Modifier.weight(1f)) {
                    TvText("Sync profiles", size = 24f, heading = true, weight = FontWeight.Bold, maxLines = 1, lineHeight = 28f)
                    TvText("OK on a field opens the keyboard; arrows move between the controls; Back leaves.", size = 11.5f, color = c.textSecondary, maxLines = 1)
                }
            }
            Box(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = TvGutter, vertical = 4.dp)
                    .background(TvTokens.Panel, RoundedCornerShape(12.dp))
                    .onFocusChanged { panelFocused = it.hasFocus },
            ) {
                CompositionLocalProvider(LocalDensity provides Density(base.density * 1.3f, base.fontScale)) {
                    val scroll = rememberScrollState()
                    val scrollArea = rememberTvScrollArea(scroll)
                    CompositionLocalProvider(LocalTvScrollArea provides scrollArea) {
                        Column(
                            Modifier.fillMaxSize().tvScrollArea(scrollArea).verticalScroll(scroll).padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            SyncProfilesCards(
                                controller = actual,
                                initialFocus = panelFocus,
                                tv = true,
                                copyText = copyText,
                                openUrl = openUrl,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Back in the hosted Sync profiles panel: while a text box has the keyboard focus the first Back
 * only leaves the box (the focus goes to the header chip, [headerFocus]); otherwise the page closes
 * ([onBack]). Always true while this page is open.
 */
internal fun finishSyncBack(textInputFocused: Boolean, headerFocus: FocusRequester, onBack: () -> Unit): Boolean {
    return if (textInputFocused) {
        runCatching { headerFocus.requestFocus() }
        true
    } else {
        onBack()
        true
    }
}
