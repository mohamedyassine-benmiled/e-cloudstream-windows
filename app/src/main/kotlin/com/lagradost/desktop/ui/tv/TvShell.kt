package com.lagradost.desktop.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.LocalNavEntry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.core.Tab
import com.lagradost.desktop.core.appVm
import com.lagradost.desktop.core.observeAsState
import com.lagradost.desktop.iptv.IptvPlaylists
import com.lagradost.desktop.tv.TvInput
import com.lagradost.desktop.tv.TvKey
import com.lagradost.desktop.tv.TvLayer
import com.lagradost.desktop.tv.TvMode
import com.lagradost.desktop.tv.TvMove
import com.lagradost.desktop.ui.DesktopUiHost
import com.lagradost.desktop.ui.fluent.DialogLayer
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.screens.player.hasPlayerModalDialog
import com.lagradost.desktop.ui.shell.ToastLayer
import com.lagradost.desktop.ui.shell.showAccountPicker
import com.lagradost.cloudstream3.utils.AppContextUtils.filterProviderByPreferredMedia

/** Whether the page in front has the focus (not the navigation bar, a menu, the keyboard or a dialog) */
val LocalTvPageActive = staticCompositionLocalOf { true }

/** True while something of the app's own lies over the page (a Fluent dialog, an engine dialog) */
internal fun tvDialogOpen(): Boolean = hasPlayerModalDialog()

/**
 * The keys of TV mode, before the window's desktop key handling ([com.lagradost.desktop.NativeKeys]). Null: the desktop handling takes this key
 * (a dialog with real focus is open, or TV mode is off). Everything here runs only while TV mode is on.
 */
fun tvKey(e: KeyEvent): Boolean? {
    if (!TvMode.active) return null
    // the rest of an OK that closed a modal layer (the keyboard's Done, a menu's pick) is still held: eat its repeats and release, even on the
    // wizard page that has no layers of its own (otherwise the text box it returned the focus to opens the keyboard again)
    if (TvInput.swallowHeldOk(com.lagradost.desktop.tv.TvKeys.of(e), e.type == androidx.compose.ui.input.key.KeyEventType.KeyDown)) return true
    // The TV keyboard, questions and menus lie over everything, dialogs and the first-run wizard included: while one is open it is the only
    // receiver of the remote's keys. Nothing below them sees an arrow, OK or Back, and no key falls through to the window's desktop handling
    // (which would move the real Compose focus of the page behind, or close its dialog).
    if (TvOverlays.isOpen) {
        TvInput.handle(e)
        return true
    }
    if (Navigator.current.route is Route.Setup) return null
    // TV mode is driven by keys: while one of the app's own controls has the focus (in a dialog, or the hosted playlist panel) its focus ring
    // shows whatever the pointer did before
    if (e.type == androidx.compose.ui.input.key.KeyEventType.KeyDown) {
        when (e.key) {
            androidx.compose.ui.input.key.Key.DirectionUp, androidx.compose.ui.input.key.Key.DirectionDown,
            androidx.compose.ui.input.key.Key.DirectionLeft, androidx.compose.ui.input.key.Key.DirectionRight,
            androidx.compose.ui.input.key.Key.Enter, androidx.compose.ui.input.key.Key.NumPadEnter,
            -> com.lagradost.desktop.ui.fluent.InputMode.keyboard = true
            else -> {}
        }
    }
    // a dialog of the app has the keys: Compose's focus moves inside it, Back closes it (NativeApp maps the TV Back keys to Escape there).
    // The reader starts fresh when the keys come back, so a key held while the dialog opened is not taken for held now
    if (tvDialogOpen()) {
        TvInput.pause()
        return null
    }
    // a locked profile: the lock cover and its PIN pad have the keys (real Compose focus), nothing of the page beneath them
    if (com.lagradost.desktop.ui.shell.PinLock.covered) {
        TvInput.pause()
        return null
    }
    // a real text field of the app (a hosted text box, a login form of an extension) takes Backspace itself: only Back (Esc or the Back key)
    // is the way out of it
    if (e.key == androidx.compose.ui.input.key.Key.Backspace && com.lagradost.desktop.ui.fluent.InputMode.textInputFocused) {
        TvInput.resume()
        return null
    }
    TvInput.resume()
    if (Navigator.current.route is Route.Player) return TvInput.handle(e, from = TvInput.PLAYER)
    return TvInput.handle(e)
}


@Composable
private fun rememberDialogsOpen(): Boolean {
    // read the state lists so the shell follows when a dialog opens or closes
    val fluent = Overlays.dialogs.isNotEmpty()
    val legacy = DesktopUiHost.androidDialogs.isNotEmpty() || DesktopUiHost.popups.isNotEmpty()
    return fluent || legacy || tvDialogOpen()
}

/** TV mode's whole interface: the slim navigation, the page in front, menus and the dialogs of the app */
@Composable
fun TvShell() {
    val c = Fluent.colors
    val entry = Navigator.current
    val route = entry.route
    val isPlayer = route is Route.Player
    val isSetup = route is Route.Setup
    // TV mode is driven by a remote, never touch: the Android views of extension dialogs can take focus on every control, not only text fields
    androidx.compose.runtime.DisposableEffect(Unit) {
        com.lagradost.desktop.runtime.TouchMode.forceKeyboard = true
        onDispose { com.lagradost.desktop.runtime.TouchMode.forceKeyboard = false }
    }
    val dialogsOpen = rememberDialogsOpen()
    val overlayOpen = TvOverlays.current != null
    val navFocused = TvNav.focused
    // the IPTV playlists decide whether Live TV has a place in the navigation (only a login that offers live TV counts); their sources
    // (live, films, series) are made available to the source picker, Home and Search as soon as TV mode starts
    LaunchedEffect(Unit) { tvCatching { IptvPlaylists.load() } }
    LaunchedEffect(Unit) { tvCatching { IptvPlaylists.syncProviders() } }
    val liveTv = runCatching { IptvPlaylists.playlists.any { it.enabled && it.live != false } }.getOrDefault(false)
    // after composition, never during it: TvNav.sync writes the cursor's snapshot state, and writing a state read in the same composition
    // (TvCursor.sync reads its lines while it replaces them) makes Compose recompose the shell again and again
    val navItems = remember(liveTv) {
        if (liveTv) listOf("home", "search", "library", "livetv", "downloads", "settings", "source", "profile")
        else listOf("home", "search", "library", "downloads", "settings", "source", "profile")
    }
    androidx.compose.runtime.SideEffect { TvNav.sync(navItems) }
    LaunchedEffect(route) {
        if (route is Route.Player || route is Route.Setup) TvNav.leave()
    }
    val pageActive = !navFocused && !overlayOpen && !dialogsOpen && !isPlayer && !isSetup
    // a page that failed while it was drawn: an error page with Reload and Home takes its place (the remote still works)
    val pageError = com.lagradost.desktop.ui.tv.TvErrors.forEntry(entry.id)
    val showError = pageError != null && !isPlayer && !isSetup
    var errorReload by remember { mutableStateOf(0) }
    val errorCursor = remember(entry.id) { com.lagradost.desktop.tv.TvCursor() }
    androidx.compose.runtime.SideEffect { com.lagradost.desktop.ui.tv.TvErrors.entryId = entry.id }
    LaunchedEffect(showError) { if (showError) com.lagradost.desktop.ui.fluent.InputMode.keyboard = true }
    val reloadError: () -> Unit = {
        errorReload++
        com.lagradost.desktop.ui.tv.TvErrors.clear()
        runCatching { Navigator.retryCurrent() }
    }
    val goHomeFromError: () -> Unit = {
        com.lagradost.desktop.ui.tv.TvErrors.clear()
        Navigator.goTab(Tab.Home)
    }

    Box(Modifier.fillMaxSize().background(if (isPlayer) Color.Black else c.bg)) {
        if (isPlayer || isSetup) {
            key(entry.id) { TvPageBody(entry) }
        } else {
            // the backdrop a page puts behind the whole window (the top bar included): the page in front registers it with TvPageBackdrop
            val backdropHost = remember { com.lagradost.desktop.ui.tv.TvBackdropState() }
            CompositionLocalProvider(
                LocalTvPageActive provides pageActive,
                com.lagradost.desktop.ui.tv.LocalTvBackdropState provides backdropHost,
            ) {
                Box(Modifier.fillMaxSize()) {
                    val backdrop = backdropHost.spec
                    // behind the top bar and the page: from the very top of the window, with the bar's own dark fade over it
                    com.lagradost.desktop.ui.tv.TvBackdropLayer(backdrop)
                    Column(Modifier.fillMaxSize()) {
                        TvNavBar(overBackdrop = backdrop != null)
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            if (showError) {
                                TvErrorPage(pageError!!, errorCursor, pageActive, onReload = reloadError, onHome = goHomeFromError)
                            } else {
                                key(entry.id, errorReload) {
                                    CompositionLocalProvider(LocalTvPageActive provides pageActive) { TvPageBody(entry) }
                                }
                            }
                        }
                    }
                }
            }
        }
        // a locked profile: the cover hides the pages, and the PIN pad and the profile picker are drawn over it (inside the shell, below the dialogs;
        // outside the shell the window drew it after the shell, over the PIN pad)
        if (com.lagradost.desktop.ui.shell.PinLock.covered) com.lagradost.desktop.ui.shell.LockCover()
        // the app's dialogs: extension settings and login forms (Android dialogs drawn by the runtime), engine questions, Fluent dialogs, toasts.
        // With the Windows native video playing in its own window, that window draws them over the picture (TvPlayer.kt); a second copy here
        // would be two dialog layers
        if (!com.lagradost.desktop.ui.screens.player.NativeVideo.overlayActive) {
            com.lagradost.desktop.ui.FluentRequestDialogs()
            com.lagradost.desktop.ui.LegacyOverlays()
            DialogLayer()
        }
        ToastLayer()
        // our own menus, questions and the on-screen keyboard lie over everything, a dialog's text box included
        TvOverlayHost()
    }

    if (!isPlayer && !isSetup) {
        if (showError) TvLayer(TvInput.PAGE, enabled = pageActive) { press ->
            when (press.key) {
                TvKey.Left, TvKey.Right -> { errorCursor.move(press.key.move!!); true }
                TvKey.Up -> { if (press.key.move == TvMove.Up && errorCursor.rowIndex == 0) { TvNav.focus(tvNavSelected()); true } else false }
                TvKey.Ok -> {
                    if (errorCursor.item == "reload") reloadError() else goHomeFromError()
                    true
                }
                else -> false
            }
        }
        TvLayer(TvInput.SHELL) { press ->
            if (TvNav.focused && press.key != TvKey.Back) {
                when (press.key) {
                    TvKey.Left, TvKey.Right -> { TvNav.cursor.move(press.key.move!!); true }
                    TvKey.Down -> { TvNav.leave(); true }
                    TvKey.Ok -> { TvNav.cursor.item?.let(::activateNav); true }
                    TvKey.Menu -> { activateNav("source"); true }
                    else -> false
                }
            } else when (press.key) {
                TvKey.Back -> { handleTvBack(); true }
                else -> false
            }
        }
    }
}

/** The error page of TV mode: the page in front failed; Reload composes it again (and calls its retry handler), Home goes back to Home */
@Composable
internal fun TvErrorPage(error: TvErrors.PageError, cursor: com.lagradost.desktop.tv.TvCursor, active: Boolean, onReload: () -> Unit, onHome: () -> Unit) {
    val c = Fluent.colors
    val ids = remember { listOf("reload", "home") }
    androidx.compose.runtime.SideEffect { cursor.sync(listOf(com.lagradost.desktop.tv.TvLine("error", ids))) }
    Box(Modifier.fillMaxSize().testTag("tv-error-page"), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp), modifier = Modifier.padding(horizontal = TvGutter)) {
            TvText(error.title, size = 24f, heading = true, weight = FontWeight.Bold, maxLines = 2)
            TvText(error.detail, size = 13f, color = c.textSecondary, maxLines = 3)
            Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(14.dp)) {
                for ((id, label) in listOf("reload" to "Reload", "home" to "Home")) {
                    val focused by remember(cursor, id, active) { derivedStateOf { active && cursor.isAt("error", id) } }
                    val primary = id == "reload"
                    Box(
                        Modifier.height(44.dp).width(180.dp).tvFocus(focused, RoundedCornerShape(8.dp), 1.04f).clip(RoundedCornerShape(8.dp))
                            .background(if (primary) (if (focused) c.button else c.button.copy(alpha = 0.8f)) else if (focused) Color(0xFF3A3A3A) else c.card)
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus("error", id); if (primary) onReload() else onHome() }
                            .semantics { selected = focused }
                            .testTag("tv-error-$id"),
                        contentAlignment = Alignment.Center,
                    ) {
                        TvText(label, size = 15f, weight = FontWeight.SemiBold, color = if (primary) c.onButton else Color.White, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

/** What the app shows in the content area of a TV window */
@Composable
internal fun TvPageBody(entry: Entry) {
    // the page finds what it remembers under its own entry (its cursor: the item that had the focus when Back left it)
    CompositionLocalProvider(LocalNavEntry provides entry, com.lagradost.desktop.ui.shell.LocalPageActive provides true) {
        TvPageRoute(entry)
    }
}

@Composable
private fun TvPageRoute(entry: Entry) {
    when (val r = entry.route) {
        Route.Home -> TvHome()
        is Route.Search -> TvSearch(r)
        Route.Library -> TvLibrary()
        Route.LiveTv -> TvLiveTv()
        Route.Downloads -> TvDownloads()
        Route.Extensions -> TvExtensions()
        is Route.Settings -> TvSettings()
        is Route.Details -> TvDetails(entry, r)
        is Route.Section -> TvSection(r)
        Route.History -> TvHistory()
        is Route.Player -> com.lagradost.desktop.ui.screens.player.TvPlayerScreen(entry, r)
        Route.Setup -> com.lagradost.desktop.ui.screens.setup.SetupScreen()
        else -> TvNotice("Not available here", "This page is not part of TV mode.", Modifier.padding(top = 24.dp))
    }
}

/** Which item of the navigation is lit for the page in front */
internal fun tvNavSelected(): String = when (Navigator.current.route) {
    Route.Home -> "home"
    is Route.Search -> "search"
    Route.Library -> "library"
    Route.LiveTv -> "livetv"
    Route.Downloads -> "downloads"
    is Route.Settings, Route.Extensions -> "settings"
    else -> "home"
}

private fun navLabel(id: String): String = when (id) {
    "home" -> "Home"
    "search" -> "Search"
    "library" -> "Library"
    "livetv" -> "Live TV"
    "downloads" -> "Downloads"
    "settings" -> "Settings"
    else -> ""
}

@Composable
internal fun navSourceLabel(): String {
    val vm = appVm<HomeViewModel>()
    val apiName by vm.apiName.observeAsState()
    val name = apiName?.takeIf { it.isNotBlank() && it != "NONE" && it != APIRepository.noneApi.name } ?: DataStoreHelper.currentHomePage
    return name?.takeIf { it.isNotBlank() && it != "NONE" && it != APIRepository.noneApi.name } ?: "Choose source"
}

@Composable
internal fun navProfileLabel(): String {
    val ctx = DesktopBootstrap.activityOrNull()
    return runCatching { ctx?.let { DataStoreHelper.getCurrentAccount() }?.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Profile"
}

/**
 * The slim top navigation: text tabs, the source in use and the profile, all inside the safe area. [overBackdrop]: the page in front draws
 * a backdrop behind the whole window ([TvBackdropLayer], with the bar's dark fade over it), so the bar has no solid colour of its own; on
 * every other page it keeps its solid background.
 */
@Composable
internal fun TvNavBar(previewSource: String? = null, previewProfile: String? = null, overBackdrop: Boolean = false) {
    val c = Fluent.colors
    val selected = tvNavSelected()
    val sourceLabel = if (previewSource != null) previewSource else navSourceLabel()
    val profileLabel = if (previewProfile != null) previewProfile else navProfileLabel()
    Row(
        Modifier.fillMaxWidth().height(TvNavHeight).background(if (overBackdrop) Color.Transparent else c.bg).padding(horizontal = TvGutter),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (id in TvNav.items) {
            if (id == "source" || id == "profile") continue
            val isSelected = id == selected
            val focused by remember(id) { derivedStateOf { TvNav.focused && TvNav.cursor.isAt(TvNav.ROW, id) } }
            val label = navLabel(id)
            Column(
                Modifier.height(TvNavHeight).padding(end = if (id == "home") 10.dp else 0.dp).clip(RoundedCornerShape(8.dp))
                    .background(if (focused) c.accent else Color.Transparent)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { TvNav.cursor.focus(TvNav.ROW, id); activateNav(id) }
                    .padding(horizontal = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
            ) {
                TvText(
                    label, size = 15f, heading = true, maxLines = 1, softWrap = false,
                    weight = if (focused || isSelected) FontWeight.Bold else FontWeight.Medium,
                    color = if (focused) Color.White else if (isSelected) Color.White else Color(0xB3FFFFFF),
                )
                Box(Modifier.padding(top = 3.dp).width(if (isSelected && !focused) 22.dp else 0.dp).height(3.dp).background(c.accent, RoundedCornerShape(2.dp)))
            }
        }
        Spacer(Modifier.weight(1f))
        NavChip("source", "Source: " + sourceLabel, maxWidth = 210.dp)
        Spacer(Modifier.width(10.dp))
        NavChip("profile", profileLabel, maxWidth = 130.dp)
    }
}

@Composable
private fun NavChip(id: String, label: String, maxWidth: androidx.compose.ui.unit.Dp) {
    val c = Fluent.colors
    val focused by remember(id) { derivedStateOf { TvNav.focused && TvNav.cursor.isAt(TvNav.ROW, id) } }
    Box(
        Modifier.height(30.dp).widthIn(max = maxWidth).clip(RoundedCornerShape(15.dp))
            .background(if (focused) c.accent else Color(0xFF1F1F1F))
            .then(if (focused) Modifier.border(2.dp, Color.White, RoundedCornerShape(15.dp)) else Modifier)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                TvNav.cursor.focus(TvNav.ROW, id)
                activateNav(id)
            }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        TvText(label, size = 12f, weight = if (focused) FontWeight.SemiBold else FontWeight.Normal, color = Color.White, maxLines = 1, softWrap = false)
    }
}

/** A navigation item was pressed */
private fun activateNav(id: String) {
    TvNav.leave()
    when (id) {
        "home" -> Navigator.goTab(Tab.Home)
        "search" -> Navigator.goTab(Tab.Search)
        "library" -> Navigator.goTab(Tab.Library)
        "livetv" -> {
            if (Navigator.current.route !is Route.LiveTv) Navigator.go(Route.LiveTv)
        }
        "downloads" -> Navigator.goTab(Tab.Downloads)
        "settings" -> Navigator.goTab(Tab.Settings)
        "source" -> com.lagradost.desktop.ui.tv.openSourcePicker()
        "profile" -> runCatching { showAccountPicker() }
    }
}

/** The source picker as a TV menu: the extensions that can fill Home, the random one and none */
fun openSourcePicker() {
    val ctx = DesktopBootstrap.activityOrNull() ?: return
    val vm = com.lagradost.desktop.core.AppVms.get<HomeViewModel>()
    val current = vm.apiName.value ?: DataStoreHelper.currentHomePage
    val providers = runCatching { ctx.filterProviderByPreferredMedia().map { it.name }.distinct().sorted() }.getOrDefault(emptyList())
    val random = APIRepository.randomApi.name
    val items = buildList<TvChoice> {
        add(TvChoice("Random", "A different source every time Home loads", checked = current == random) { vm.loadAndCancel(random, forceReload = true, fromUI = true); Navigator.goTab(Tab.Home) })
        for (name in providers) {
            add(TvChoice(name, checked = name == current) { vm.loadAndCancel(name, forceReload = true, fromUI = true); Navigator.goTab(Tab.Home) })
        }
        if (providers.isEmpty()) add(TvChoice("No extension is installed yet", enabled = false) {})
    }
    TvOverlays.menu("Choose a source", "The source fills Home; Search looks in all of them", items)
}

/**
 * Back in TV mode, in the order of [com.lagradost.desktop.tv.TvBack]: the top layer, a page pushed on top, the navigation, Home, and the
 * question before quitting. (Keys of a menu or the keyboard never get this far: their own layer has them first.)
 */
private fun handleTvBack() {
    val action = com.lagradost.desktop.tv.TvBack.decide(
        overlayOpen = TvOverlays.isOpen,
        dialogOpen = tvDialogOpen(),
        canPop = Navigator.canGoBack,
        navFocused = TvNav.focused,
        onHome = tvNavSelected() == "home",
    )
    when (action) {
        com.lagradost.desktop.tv.TvBackAction.CloseOverlay -> TvOverlays.cancel()
        com.lagradost.desktop.tv.TvBackAction.CloseDialog -> Overlays.onEscape()
        com.lagradost.desktop.tv.TvBackAction.PopPage -> Navigator.back()
        com.lagradost.desktop.tv.TvBackAction.FocusNav -> TvNav.focus(tvNavSelected())
        com.lagradost.desktop.tv.TvBackAction.GoHomeFromNav -> {
            Navigator.goTab(Tab.Home)
            TvNav.cursor.sync(listOf(com.lagradost.desktop.tv.TvLine(TvNav.ROW, TvNav.items)))
            TvNav.cursor.focus(TvNav.ROW, "home")
        }
        com.lagradost.desktop.tv.TvBackAction.QuitPrompt -> TvOverlays.confirm(
            title = "Quit CloudStream?",
            text = "Do you want to close the app?",
            confirmLabel = "Quit",
            cancelLabel = "Stay",
            onConfirm = {
                val w = DesktopUiHost.window
                if (w != null) w.dispatchEvent(java.awt.event.WindowEvent(w, java.awt.event.WindowEvent.WINDOW_CLOSING))
            },
        )
    }
}
