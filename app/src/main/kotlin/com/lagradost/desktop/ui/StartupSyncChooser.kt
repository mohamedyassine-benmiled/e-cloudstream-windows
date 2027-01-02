package com.lagradost.desktop.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusProperties
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeLinks
import com.lagradost.desktop.isTvDialogBack
import com.lagradost.desktop.platform.AppIcon
import com.lagradost.desktop.sync.DesktopHandoffExit
import com.lagradost.desktop.sync.HandoffExit
import com.lagradost.desktop.sync.StartupLaunch
import com.lagradost.desktop.sync.StartupResolution
import com.lagradost.desktop.sync.StartupSyncGate
import com.lagradost.desktop.sync.StartupSyncLaunch
import com.lagradost.desktop.sync.StartupSyncPhase
import com.lagradost.desktop.sync.SyncLauncher
import com.lagradost.desktop.sync.SyncLaunchers
import com.lagradost.desktop.sync.SyncMessages
import com.lagradost.desktop.sync.SyncProfile
import com.lagradost.desktop.tv.TvKeys
import com.lagradost.desktop.tv.TvMetrics
import com.lagradost.desktop.tv.TvMode
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.FluentFonts
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.rememberPolicyInfiniteFloat
import com.lagradost.desktop.ui.shell.AnimatedAvatarView
import com.lagradost.desktop.ui.shell.ProfileAvatar
import com.lagradost.desktop.ui.shell.animatedAvatar
import com.lagradost.desktop.ui.shell.avatarBackgrounds
import com.lagradost.desktop.ui.tv.TvScale
import com.lagradost.desktop.ui.tv.TvTokens
import com.lagradost.desktop.ui.tv.tvFocus

private const val DEFAULT_ROW_KEY = "default"
private const val PROFILE_ROW_PREFIX = "profile:"
private const val STAY_ROW_KEY = "quit:stay"
private const val QUIT_ROW_KEY = "quit:quit"

/** The characters synced profiles pick from, in the order the Android picker uses (the ninja is Default's) */
private val SYNCED_AVATARS = listOf("astronaut", "cat", "robot", "wizard", "ghost", "alien", "samurai")

/**
 * The picture of a profile, the same rule as the Android app: Default (null ID) is the ninja, and a synced profile keeps the one its ID picks.
 * String.hashCode is fixed, so the choice survives restarts and reordering.
 */
internal fun chooserAvatarId(profileId: String?): String =
    if (profileId == null) "ninja" else SYNCED_AVATARS[profileId.hashCode().mod(SYNCED_AVATARS.size)]
/** True while the normal-startup chooser owns the window, so window-wide shortcuts and TV keys stay out of it. */
internal object StartupSyncWindowState {
    @Volatile
    var chooserVisible: Boolean = false
}

internal fun clearHeldChooserKeysOnBlur(held: MutableSet<Key>) = held.clear()

/**
 * Wires the window's focus loss to [clearHeldChooserKeysOnBlur]: a key held down when the window loses focus is forgotten. Returns the
 * call that removes the listener and forgets the keys (the chooser's dispose).
 */
internal fun watchWindowBlurForHeldKeys(window: java.awt.Window?, held: MutableSet<Key>): () -> Unit {
    val listener = object : java.awt.event.WindowAdapter() {
        override fun windowLostFocus(e: java.awt.event.WindowEvent?) = clearHeldChooserKeysOnBlur(held)
    }
    window?.addWindowFocusListener(listener)
    return {
        window?.removeWindowFocusListener(listener)
        clearHeldChooserKeysOnBlur(held)
    }
}

/** A profile whose name is shared with another one (or is "Default") shows its ID, so the two tiles can be told apart */
internal fun needsProfileId(name: String, duplicateNames: Set<String>): Boolean =
    name in duplicateNames || name.trim().equals("Default", ignoreCase = true)

/**
 * The short ID shown for a profile among [among] (the IDs of the profiles that show one, including [id]): its first six characters, lengthened
 * only as far as needed to differ from every other ID in that group, so two tiles never show the same text.
 */
internal fun shortProfileId(id: String, among: Collection<String>): String {
    var length = minOf(SHORT_PROFILE_ID_LENGTH, id.length)
    while (length < id.length && among.any { other -> other != id && other.take(length) == id.take(length) }) length++
    return id.take(length)
}

private const val SHORT_PROFILE_ID_LENGTH = 6

private fun toastAfterReveal(text: String) {
    // a toast under the start screen would be over before anyone sees it
    com.lagradost.desktop.core.ioTask {
        Startup.awaitRevealed()
        Toasts.show(text, true)
    }
}

/** The normal close of the window, as the close button does it */
private fun closeMainWindow() {
    val window = DesktopUiHost.window ?: return
    window.dispatchEvent(java.awt.event.WindowEvent(window, java.awt.event.WindowEvent.WINDOW_CLOSING))
}

/**
 * Hosts the normal-startup Sync profile chooser in front of the app. While checking or choosing it
 * does not compose [content]; the engine is only started through [onProceed] once the launch needs
 * no chooser, the launcher fails or lists nothing, or Default is chosen. Synced profiles go through
 * the verified shutdown handoff and never start the local engine first.
 */
@Composable
internal fun StartupSyncHost(
    modifier: Modifier = Modifier,
    launcher: SyncLauncher? = null,
    launch: StartupSyncLaunch? = StartupLaunch.launch,
    tv: Boolean = TvMode.active,
    exit: HandoffExit = DesktopHandoffExit,
    currentPid: Long = ProcessHandle.current().pid(),
    readyTimeoutMs: Long = 90_000L,
    onProceed: () -> Unit = {
        com.lagradost.desktop.Warmups.startWindow(com.lagradost.desktop.ui.fluent.Appearance.light)
        DesktopBootstrap.startEngineAsync()
    },
    onLog: (String) -> Unit = { message -> runCatching { android.util.Log.w("StartupSync", message) } },
    onNotice: (String) -> Unit = ::toastAfterReveal,
    onQuit: () -> Unit = ::closeMainWindow,
    content: @Composable () -> Unit,
) {
    val resolution = StartupResolution.app
    // Decided when this host is first composed: a window rebuilt after a TV page error goes straight back to the app,
    // without asking the launcher or the person again.
    val alreadyResolved = remember { resolution.resolved }
    if (alreadyResolved) {
        content()
        return
    }
    remember { resolution.begin() }
    val scope = rememberCoroutineScope()
    val actualLauncher = remember(launcher) { launcher ?: SyncLaunchers.create() }
    // A process without launch facts (for example a bare preview) must never be held in the chooser.
    val actualLaunch = launch ?: StartupSyncLaunch(explicitLocalTarget = true)
    val proceed by rememberUpdatedState(onProceed)
    val log by rememberUpdatedState(onLog)
    val notice by rememberUpdatedState(onNotice)
    val currentTv by rememberUpdatedState(tv)
    // tv is read live by the gate and is intentionally NOT a remember key: a TV mode change or any
    // recomposition must not recreate the gate, re-query the launcher, or re-prompt after Default.
    val gate = remember(actualLauncher, scope, actualLaunch, exit, currentPid) {
        StartupSyncGate(
            launcher = actualLauncher,
            scope = scope,
            launch = actualLaunch,
            tv = { currentTv },
            exit = exit,
            currentPid = currentPid,
            readyTimeoutMs = readyTimeoutMs,
            onProceed = {
                resolution.resolve()
                proceed()
            },
            onLog = { message -> log(message) },
            onListFailed = { notice(SyncMessages.STARTUP_LIST_FAILED) },
        )
    }
    DisposableEffect(gate) {
        onDispose {
            StartupSyncWindowState.chooserVisible = false
            gate.onLeaving()
        }
    }
    LaunchedEffect(gate) { gate.start() }
    StartupSyncWindowState.chooserVisible = gate.phase == StartupSyncPhase.Choosing
    when (gate.phase) {
        StartupSyncPhase.Checking -> PickerScale(tv) { StartupSyncChecking(modifier) }
        StartupSyncPhase.Choosing -> PickerScale(tv) { StartupSyncChooser(gate, tv, modifier, onQuit) }
        StartupSyncPhase.Skipped -> content()
    }
}

/** TV mode draws the picker on the same 960 x 540 units as the rest of TV mode (it is composed outside the pages' own scaling) */
@Composable
private fun PickerScale(tv: Boolean, content: @Composable () -> Unit) {
    val base = LocalDensity.current
    val window = LocalWindowInfo.current.containerSize
    val density = if (tv) remember(window) { Density(TvMetrics.density(window.width, window.height, Appearance.uiScale), 1f) } else base
    CompositionLocalProvider(LocalDensity provides density, content = content)
}

/** The sizes of the picker */
private class PickerMetrics(
    val avatar: Dp, val tile: Dp, val gap: Dp, val rowGap: Dp, val name: Float, val sub: Float, val syncIcon: Float, val nameGap: Dp,
    val title: Float, val titleGap: Dp, val maxWidth: Dp,
)

private val TvPicker = PickerMetrics(136.dp, 184.dp, 28.dp, 24.dp, 18f, 13f, 14f, 20.dp, 34f, 44.dp, 864.dp)
/** TV with more profiles than fit one row: smaller pictures, so two rows are on the screen */
private val TvPickerMany = PickerMetrics(100.dp, 168.dp, 32.dp, 18.dp, 15f, 12f, 12f, 14.dp, 30f, 30.dp, 780.dp)
private val DesktopPicker = PickerMetrics(168.dp, 212.dp, 40.dp, 24.dp, 19f, 14f, 15f, 24.dp, 40f, 56.dp, 1000.dp)
private const val TV_ONE_ROW = 4

/** The soft light at the top of the page */
private fun Modifier.pickerBackground(): Modifier = drawWithCache {
    val brush = Brush.radialGradient(
        0f to TvTokens.BgLift, 0.62f to TvTokens.Bg, 1f to TvTokens.Bg,
        center = Offset(size.width / 2f, size.height * 0.2f), radius = size.width.coerceAtLeast(1f),
    )
    onDrawBehind {
        drawRect(TvTokens.Bg)
        drawRect(brush)
    }
}

private fun pickerStyle(size: Float, weight: FontWeight = FontWeight.Normal, family: FontFamily = FluentFonts.text) =
    TextStyle(fontSize = size.sp, lineHeight = (size * 1.28f).sp, fontWeight = weight, fontFamily = family)

@Composable
private fun StartupSyncChecking(modifier: Modifier) {
    val logo = remember {
        runCatching { AppIcon.logoBitmap() }.getOrNull()?.let {
            BitmapPainter(it, filterQuality = FilterQuality.Medium)
        }
    }
    Box(modifier.fillMaxSize().pickerBackground(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (logo != null) Image(logo, "CloudStream", Modifier.size(72.dp))
            FText("e-cloudstream", style = pickerStyle(24f, FontWeight.Bold, FluentFonts.heading), color = TvTokens.Text, maxLines = 1)
            FText(
                "Checking profiles…",
                Modifier.testTag("startup-sync-checking"),
                style = pickerStyle(13f),
                color = TvTokens.Text3,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun StartupSyncChooser(gate: StartupSyncGate, tv: Boolean, modifier: Modifier, onQuit: () -> Unit) {
    val profiles = gate.profiles
    val launch = gate.controller.launchState
    val busy = launch?.busy == true
    val closing = launch?.closing == true
    val appImage = gate.controller.environment.appImage
    val rowFocus = remember { HashMap<String, FocusRequester>() }
    fun focusOf(key: String) = rowFocus.getOrPut(key) { FocusRequester() }
    val rootFocus = remember { FocusRequester() }
    val scroll = rememberScrollState()
    // the row the focus goes back to: the one last chosen, or the one it was on when Back was pressed
    var returnKey by remember { mutableStateOf(DEFAULT_ROW_KEY) }
    var quitAsked by remember { mutableStateOf(false) }
    val confirmingQuit = quitAsked && !closing
    // activation and Back keys that are still down: a held OK must not choose again after a failure
    val heldKeys = remember { HashSet<Key>() }
    DisposableEffect(heldKeys) {
        onDispose(watchWindowBlurForHeldKeys(DesktopUiHost.window, heldKeys))
    }
    var focusedKey by remember { mutableStateOf<String?>(DEFAULT_ROW_KEY) }
    val duplicateNames = remember(profiles) {
        profiles.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
    }
    // the ID a profile shows when its name needs one: a short form, unique among the profiles that show one (see shortProfileId)
    val shownIds = remember(profiles, duplicateNames) {
        val needing = profiles.filter { needsProfileId(it.name, duplicateNames) }.map { it.id }
        needing.associateWith { shortProfileId(it, needing) }
    }

    fun activate(key: String?) {
        if (key == null) return
        if (confirmingQuit) {
            if (key == QUIT_ROW_KEY) onQuit() else if (key == STAY_ROW_KEY) quitAsked = false
            return
        }
        if (busy) return
        returnKey = key
        if (key == DEFAULT_ROW_KEY) {
            gate.chooseDefault()
        } else if (key.startsWith(PROFILE_ROW_PREFIX)) {
            val id = key.removePrefix(PROFILE_ROW_PREFIX)
            profiles.firstOrNull { it.id == id }?.let { gate.chooseSynced(it) }
        }
    }

    fun askToQuit() {
        if (closing) return
        if (!quitAsked) focusedKey?.let { if (it != STAY_ROW_KEY && it != QUIT_ROW_KEY) returnKey = it }
        quitAsked = !quitAsked
    }

    // The initial focus, and again whenever the rows change under it: the Quit question opens or closes, or a
    // handoff that had disabled the rows fails and the person can choose again. A focused tile scrolls itself into view.
    LaunchedEffect(confirmingQuit, busy) {
        withFrameNanos { }
        val key = when {
            confirmingQuit -> STAY_ROW_KEY
            busy -> null
            else -> returnKey
        }
        if (key == null) {
            // disabled rows hold no focus: the screen keeps it, so Back still arrives
            runCatching { rootFocus.requestFocus() }
            return@LaunchedEffect
        }
        focusedKey = key
        runCatching { focusOf(key).requestFocus() }
    }

    val failure = if (busy) null else launch?.message
    val opening = busy && launch != null
    val tileKeys = listOf(DEFAULT_ROW_KEY) + profiles.map { PROFILE_ROW_PREFIX + it.id }
    val metrics = when {
        !tv -> DesktopPicker
        tileKeys.size > TV_ONE_ROW -> TvPickerMany
        else -> TvPicker
    }
    val footerShown = !opening && failure == null && !confirmingQuit

    Box(
        modifier
            .fillMaxSize()
            .pickerBackground()
            .testTag("startup-sync-chooser")
            .onPreviewKeyEvent { event ->
                val activation = when (event.key) {
                    Key.Enter, Key.NumPadEnter, Key.DirectionCenter, Key.Spacebar -> true
                    else -> false
                }
                val back = !activation && (
                    event.key == Key.Escape || event.key == Key.Back || isTvDialogBack(
                        tv, event.key,
                        if (event.key == Key.Unknown) runCatching { TvKeys.rawCode(event) }.getOrDefault(0L) else 0L,
                        textInputFocused = false,
                    )
                    )
                if (!activation && !back) return@onPreviewKeyEvent false
                when (event.type) {
                    KeyEventType.KeyUp -> heldKeys.remove(event.key)
                    // a second key down without a key up is the repeat of a held key
                    KeyEventType.KeyDown -> if (heldKeys.add(event.key)) {
                        if (back) askToQuit() else activate(focusedKey)
                    }
                    else -> return@onPreviewKeyEvent false
                }
                true
            }
            .focusRequester(rootFocus)
            .focusTarget(),
    ) {
        BoxWithConstraints(
            Modifier.fillMaxSize().padding(horizontal = if (tv) 48.dp else 24.dp).padding(top = if (tv) 15.dp else 10.dp, bottom = if (tv) 44.dp else 40.dp),
        ) {
            val viewport = maxHeight
            val rowWidth = min(maxWidth, metrics.maxWidth)
            val perRow = ((rowWidth + metrics.gap) / (metrics.tile + metrics.gap)).toInt().coerceAtLeast(1)
            Column(
                Modifier.fillMaxWidth().verticalScroll(scroll).heightIn(min = viewport).padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                FText(
                    "Who is watching?",
                    Modifier.testTag("startup-sync-title"),
                    style = pickerStyle(metrics.title, FontWeight.Bold, FluentFonts.heading),
                    color = TvTokens.Text,
                    maxLines = 2,
                    textAlign = TextAlign.Center,
                )
                // read out after the title; the picture of the screen says it without words
                Box(
                    Modifier.testTag("startup-sync-subtitle").semantics {
                        text = AnnotatedString("Choose this computer's local Default profile or a synced profile managed by E-Cloudstream Sync.")
                    },
                )
                Spacer(Modifier.height(if ((opening || failure != null) && metrics !== TvPickerMany) 40.dp else metrics.titleGap))
                if (confirmingQuit) {
                    Column(
                        Modifier.widthIn(max = 420.dp).fillMaxWidth().testTag("startup-sync-quit-confirm"),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        for ((rowKey, choice) in listOf(
                            STAY_ROW_KEY to Triple("Stay", "Go back to the profiles.", "startup-sync-quit-stay"),
                            QUIT_ROW_KEY to Triple("Quit e-cloudstream", "Close the app without opening a profile.", "startup-sync-quit"),
                        )) {
                            key(rowKey) {
                                QuitButton(
                                    title = choice.first,
                                    subtitle = choice.second,
                                    tag = choice.third,
                                    ring = focusedKey == rowKey && (tv || InputMode.keyboard),
                                    focusRequester = focusOf(rowKey),
                                    onFocused = { focusedKey = rowKey },
                                    onClick = { activate(rowKey) },
                                )
                            }
                        }
                    }
                } else {
                    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
                    val rows = tileKeys.chunked(perRow)
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(metrics.rowGap),
                    ) {
                        rows.forEachIndexed { rowIndex, row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(metrics.gap), verticalAlignment = Alignment.Top) {
                                row.forEachIndexed { column, tileKey ->
                                    val index = rowIndex * perRow + column
                                    // The arrows follow the grid. With one row, Up and Down step through the profiles like a list.
                                    val nav: FocusProperties.() -> Unit = {
                                        val before = row.getOrNull(column - 1)?.let(::focusOf) ?: FocusRequester.Cancel
                                        val after = row.getOrNull(column + 1)?.let(::focusOf) ?: FocusRequester.Cancel
                                        left = if (rtl) after else before
                                        right = if (rtl) before else after
                                        if (rows.size == 1) {
                                            tileKeys.getOrNull(index - 1)?.let { up = focusOf(it) }
                                            tileKeys.getOrNull(index + 1)?.let { down = focusOf(it) }
                                        } else {
                                            tileKeys.getOrNull(index - perRow)?.let { up = focusOf(it) }
                                            rows.getOrNull(rowIndex + 1)?.let { next -> down = focusOf(next[column.coerceAtMost(next.lastIndex)]) }
                                        }
                                    }
                                    key(tileKey) {
                                        val profile = if (tileKey == DEFAULT_ROW_KEY) null else profiles[index - 1]
                                        val isOpening = opening && tileKey == returnKey
                                        val needsId = profile != null && needsProfileId(profile.name, duplicateNames)
                                        val shownId = profile?.let { shownIds[it.id] ?: it.id }
                                        ProfileTile(
                                            name = profile?.name ?: "Default",
                                            subtitle = when {
                                                profile == null -> "On this device"
                                                needsId -> "ID $shownId"
                                                else -> null
                                            },
                                            detail = when {
                                                profile == null -> "This computer's local profile. Opens the app as usual, without switching or syncing."
                                                appImage -> "Synced profile · switching is disabled in this Linux AppImage"
                                                needsId -> "Synced profile · ID $shownId · its own data folder"
                                                else -> "Synced profile · its own data folder"
                                            },
                                            profileId = profile?.id,
                                            tag = if (profile == null) "startup-sync-default" else "startup-sync-profile-${profile.id}",
                                            metrics = metrics,
                                            enabled = !busy,
                                            ring = focusedKey == tileKey && !busy && (tv || InputMode.keyboard),
                                            opening = isOpening,
                                            dimmed = opening && !isOpening,
                                            focusRequester = focusOf(tileKey),
                                            navigation = nav,
                                            onFocused = { focusedKey = tileKey },
                                            onClick = { activate(tileKey) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (appImage) {
                    FText(
                        SyncMessages.APPIMAGE_NOTE,
                        Modifier.padding(top = 22.dp).widthIn(max = 640.dp).testTag("startup-sync-appimage-note"),
                        style = pickerStyle(13f),
                        color = TvTokens.Warn,
                        maxLines = 5,
                        textAlign = TextAlign.Center,
                    )
                }
                if (NativeLinks.held > 0) {
                    FText(
                        SyncMessages.LINK_HELD,
                        Modifier.padding(top = 14.dp).widthIn(max = 640.dp).testTag("startup-sync-link-held"),
                        style = pickerStyle(13f),
                        color = TvTokens.Warn,
                        maxLines = 4,
                        textAlign = TextAlign.Center,
                    )
                }
                if (opening) {
                    val name = launch?.profileName.orEmpty()
                    val full = if (closing) "Closing e-cloudstream and opening \"$name\"…" else "Preparing to open \"$name\" through E-Cloudstream Sync…"
                    Column(
                        Modifier.padding(top = 30.dp).heightIn(min = 86.dp).widthIn(max = 640.dp).testTag("startup-sync-status"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        FText(
                            "Opening “$name”…",
                            Modifier.testTag(if (closing) "startup-sync-closing" else "startup-sync-busy").semantics { contentDescription = full },
                            style = pickerStyle(16f),
                            color = TvTokens.Text,
                            maxLines = 2,
                            textAlign = TextAlign.Center,
                            translate = false,
                        )
                        FText(
                            if (closing) "Closing e-cloudstream now. The app will restart." else "The app will restart.",
                            style = pickerStyle(13f),
                            color = TvTokens.Text3,
                            maxLines = 2,
                            textAlign = TextAlign.Center,
                        )
                    }
                } else if (failure != null) {
                    Column(
                        Modifier.padding(top = 30.dp).heightIn(min = 86.dp).widthIn(max = 640.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AlertGlyph(Modifier.size(18.dp))
                            FText(
                                "Couldn’t open “${launch?.profileName.orEmpty()}”",
                                style = pickerStyle(16f, FontWeight.SemiBold),
                                color = TvTokens.Error,
                                maxLines = 2,
                                translate = false,
                            )
                        }
                        FText(
                            failure,
                            Modifier.testTag("startup-sync-error"),
                            style = pickerStyle(14f),
                            color = TvTokens.Text2,
                            maxLines = 6,
                            textAlign = TextAlign.Center,
                            translate = false,
                        )
                    }
                }
            }
        }
        if (footerShown) {
            FText(
                "Switching profiles restarts the app.",
                Modifier.align(Alignment.BottomCenter).padding(start = 24.dp, end = 24.dp, bottom = if (tv) 27.dp else 30.dp)
                    .then(
                        if (tv) Modifier else Modifier.testTag("startup-sync-note").semantics {
                            contentDescription = "Choosing a synced profile closes e-cloudstream through E-Cloudstream Sync and opens it in that profile's own data folder. The local Default profile and your current data are not changed."
                        },
                    ),
                style = pickerStyle(13f),
                color = TvTokens.Text3,
                maxLines = 2,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun ProfileTile(
    name: String,
    subtitle: String?,
    detail: String,
    profileId: String?,
    tag: String,
    metrics: PickerMetrics,
    enabled: Boolean,
    ring: Boolean,
    opening: Boolean,
    dimmed: Boolean,
    focusRequester: FocusRequester,
    navigation: FocusProperties.() -> Unit,
    onFocused: () -> Unit,
    onClick: () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val marked = ring || opening
    val synced = profileId != null
    Column(
        Modifier
            .width(metrics.tile)
            .zIndex(if (marked) 1f else 0f)
            .graphicsLayer { alpha = if (dimmed) 0.38f else 1f }
            .focusRequester(focusRequester)
            .focusProperties(navigation)
            .onFocusChanged { if (it.isFocused) onFocused() }
            .clickable(interactionSource = source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(tag),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(metrics.avatar).tvFocus(marked, CircleShape, TvScale.AVATAR, lift = true)) {
            Box(Modifier.fillMaxSize().clip(CircleShape)) { PickerAvatar(profileId, metrics.avatar) }
            Box(Modifier.fillMaxSize().border(1.dp, TvTokens.Text.copy(alpha = 0.14f), CircleShape))
            if (opening) OpeningRing(Modifier.fillMaxSize())
        }
        val nameStyle = pickerStyle(metrics.name, if (marked) FontWeight.Bold else FontWeight.SemiBold)
            .copy(color = if (marked || hovered) TvTokens.Text else TvTokens.Text2, textAlign = TextAlign.Center)
        val nameModifier = Modifier.padding(top = metrics.nameGap)
        if (synced) {
            val glyph = InlineTextContent(Placeholder((metrics.syncIcon + 6f).sp, metrics.syncIcon.sp, PlaceholderVerticalAlign.TextCenter)) {
                SyncGlyph(Modifier.fillMaxSize().padding(start = 6.dp))
            }
            BasicText(
                buildAnnotatedString { append(name); appendInlineContent("sync", " ") },
                nameModifier, style = nameStyle, maxLines = 2, overflow = TextOverflow.Ellipsis,
                inlineContent = mapOf("sync" to glyph),
            )
        } else {
            BasicText(name, nameModifier, style = nameStyle, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (subtitle != null) {
            FText(
                subtitle,
                Modifier.padding(top = 2.dp),
                style = pickerStyle(metrics.sub),
                color = TvTokens.Text3,
                maxLines = 2,
                textAlign = TextAlign.Center,
                translate = !synced,
            )
        }
        // the full description, for assistive technology
        Box(Modifier.semantics { text = AnnotatedString(detail) })
    }
}

/** Default shows the picture of this device's first profile when there is one saved; synced profiles keep the character their ID picks */
@Composable
private fun PickerAvatar(profileId: String?, size: Dp) {
    val own = remember(profileId) {
        if (profileId != null) null else runCatching { DataStoreHelper.accounts.firstOrNull { it.keyIndex == 0 } }.getOrNull()
    }
    if (own != null) {
        ProfileAvatar(own, size, animated = false)
        return
    }
    val avatar = remember(profileId) { animatedAvatar(chooserAvatarId(profileId)) }
    if (avatar != null) {
        AnimatedAvatarView(avatar.id, size, avatarBackgrounds[avatar.bg], animated = false)
    }
}

/** The arc around the picture of the profile being opened; it stands still where continuous animation is off */
@Composable
private fun OpeningRing(modifier: Modifier) {
    val turn = rememberPolicyInfiniteFloat(
        0f, 360f, infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart), staticValue = 0f, label = "startupOpening",
    )
    Canvas(modifier) {
        val stroke = 3.dp.toPx()
        val out = 10.dp.toPx() - stroke / 2f
        val topLeft = Offset(-out, -out)
        val area = Size(size.width + out * 2f, size.height + out * 2f)
        drawOval(TvTokens.Text.copy(alpha = 0.14f), topLeft, area, style = Stroke(stroke))
        drawArc(TvTokens.Accent, -115f + turn.value, 180f, useCenter = false, topLeft = topLeft, size = area, style = Stroke(stroke))
    }
}

private val SYNC_GLYPH = listOf("M20 11a8 8 0 0 0-14.3-4.9L4 8", "M4 3.5V8h4.5", "M4 13a8 8 0 0 0 14.3 4.9L20 16", "M20 20.5V16h-4.5")

@Composable
private fun SyncGlyph(modifier: Modifier) {
    val paths = remember { SYNC_GLYPH.map { PathParser().parsePathString(it).toPath() } }
    Canvas(modifier.semantics { contentDescription = "Synced" }) {
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            val style = Stroke(2f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            paths.forEach { drawPath(it, TvTokens.Text3, style = style) }
        }
    }
}

@Composable
private fun AlertGlyph(modifier: Modifier) {
    Canvas(modifier) {
        val unit = size.minDimension / 24f
        val stroke = 2f * unit
        drawCircle(TvTokens.Error, 9f * unit, style = Stroke(stroke))
        drawLine(TvTokens.Error, Offset(12f * unit, 7.5f * unit), Offset(12f * unit, 13f * unit), stroke, StrokeCap.Round)
        drawCircle(TvTokens.Error, stroke * 0.6f, Offset(12f * unit, 16.5f * unit))
    }
}

@Composable
private fun QuitButton(
    title: String,
    subtitle: String,
    tag: String,
    ring: Boolean,
    focusRequester: FocusRequester,
    onFocused: () -> Unit,
    onClick: () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .focusRequester(focusRequester)
            .onFocusChanged { if (it.isFocused) onFocused() }
            .tvFocus(ring, shape, TvScale.BUTTON)
            .clip(shape)
            .background(if (ring) TvTokens.FocusFill else TvTokens.Tonal)
            .clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 14.dp)
            .testTag(tag),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        FText(title, style = pickerStyle(18f, FontWeight.SemiBold), color = TvTokens.Text, maxLines = 2, translate = false)
        FText(subtitle, style = pickerStyle(13f), color = TvTokens.Text2, maxLines = 3, translate = false)
    }
}
