package com.lagradost.desktop.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.sync.SyncFormat
import com.lagradost.desktop.sync.SyncLaunchUi
import com.lagradost.desktop.sync.SyncLauncher
import com.lagradost.desktop.sync.SyncLaunchers
import com.lagradost.desktop.sync.SyncMessages
import com.lagradost.desktop.sync.SyncPairStage
import com.lagradost.desktop.sync.SyncPairUi
import com.lagradost.desktop.sync.SyncProfile
import com.lagradost.desktop.sync.SyncProfilesController
import com.lagradost.desktop.sync.SyncServerTarget
import com.lagradost.desktop.tv.TvMode
import com.lagradost.desktop.ui.fluent.Badge
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.ProgressRing
import com.lagradost.desktop.ui.fluent.TextBox
import com.lagradost.desktop.ui.fluent.cardSurface

@Composable
internal fun rememberSyncProfilesController(launcher: SyncLauncher? = null): SyncProfilesController {
    val scope = rememberCoroutineScope()
    val actual = remember(launcher) { launcher ?: SyncLaunchers.create() }
    val controller = remember(actual, scope) { SyncProfilesController(actual, scope) }
    DisposableEffect(controller) {
        onDispose { controller.onLeaving() }
    }
    return controller
}

/** Settings > Sync profiles: the same cards are hosted by the desktop Settings page and the TV Settings panel. */
@Composable
internal fun SyncProfilesPage() {
    val controller = rememberSyncProfilesController()
    SyncProfilesCards(controller = controller, tv = false)
}

/**
 * The cards of Settings > Sync profiles. [initialFocus] is attached to the first control the remote
 * should land on: the server box while idle, Cancel while pairing, or Refresh when the launcher is
 * not available. [tv] adds `--tv` when a synced profile is opened through E-Cloudstream Sync.
 */
@Composable
internal fun SyncProfilesCards(
    controller: SyncProfilesController,
    initialFocus: FocusRequester? = null,
    tv: Boolean = TvMode.active,
    copyText: (String) -> Boolean = { DesktopPlatform.copyToClipboard(it) },
    openUrl: (String) -> Boolean = { DesktopPlatform.openExternalBrowser(it) },
) {
    val env = controller.environment
    val pair = controller.pairState
    val launch = controller.launchState
    val target = SyncServerTarget.parse(controller.serverInput)
    LaunchedEffect(controller) { controller.refresh() }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        SyncStatusCard(controller, initialFocus)
        if (env.available) {
            SyncConnectCard(controller, target, initialFocus, copyText, openUrl)
            SyncProfilesCard(controller, tv, launch)
        }
    }
}

@Composable
private fun SyncStatusCard(controller: SyncProfilesController, initialFocus: FocusRequester?) {
    val c = Fluent.colors
    val env = controller.environment
    val shape = RoundedCornerShape(FluentShapes.card)
    val status = when {
        !env.available && env.appExecutable == null ->
            "Open this page from the installed e-cloudstream app. E-Cloudstream Sync is not available in this session."
        !env.available ->
            "E-Cloudstream Sync and its bundled Node runtime were not found in this installation. They belong in the eimon-sync folder next to the e-cloudstream program."
        controller.profilesLoading && controller.profiles.isEmpty() -> "Checking synced profiles…"
        controller.setupFound -> "E-Cloudstream Sync launcher found. This computer has an E-Cloudstream Sync setup."
        else -> "E-Cloudstream Sync launcher found. No E-Cloudstream Sync setup on this computer yet."
    }
    Column(
        Modifier.fillMaxWidth().cardSurface(shape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Sync, size = 18.dp, tint = c.accent)
            FText("E-Cloudstream Sync", Modifier.weight(1f), style = Fluent.type.bodyStrong, maxLines = 1)
            Badge(if (env.available) "Launcher ready" else "Not available", accent = env.available)
            Button(
                "Refresh",
                { controller.refresh() },
                Modifier.testTag("sync-refresh").then(
                    if (!env.available && initialFocus != null) Modifier.focusRequester(initialFocus) else Modifier,
                ),
                kind = ButtonKind.Subtle,
                icon = Icons.Refresh,
                enabled = !controller.profilesLoading,
                height = 30.dp,
            )
        }
        FText(status, style = Fluent.type.caption, color = c.textSecondary, maxLines = 3, translate = false)
        FText(
            "Default is never synced or changed. Each synced profile has its own data folder. Switching closes e-cloudstream only after you confirm and E-Cloudstream Sync is ready; if it cannot close cleanly, nothing is switched.",
            style = Fluent.type.caption, color = c.textTertiary, maxLines = 4, modifier = Modifier.testTag("sync-privacy-note"),
        )
    }
}

@Composable
private fun SyncConnectCard(
    controller: SyncProfilesController,
    target: SyncServerTarget?,
    initialFocus: FocusRequester?,
    copyText: (String) -> Boolean,
    openUrl: (String) -> Boolean,
) {
    val c = Fluent.colors
    val shape = RoundedCornerShape(FluentShapes.card)
    val pair = controller.pairState
    val active = pair.active
    var linkNote by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    LaunchedEffect(target?.browserUrl) { linkNote = null }
    val canConnect = !active && target != null && controller.codeInput.isNotBlank() && controller.environment.available

    Column(
        Modifier.fillMaxWidth().cardSurface(shape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FText("Connect this device", Modifier.weight(1f), style = Fluent.type.body, maxLines = 1)
            if (active) BoxProgress()
        }
        FText(
            SyncMessages.OWNER_PAGE_HINT,
            Modifier.testTag("sync-owner-hint"),
            style = Fluent.type.caption, color = c.textSecondary, maxLines = 4,
        )
        TextBox(
            controller.serverInput,
            { value -> controller.serverInput = value.filterNot { it.isISOControl() }.take(253) },
            Modifier.fillMaxWidth().testTag("sync-server").semantics { contentDescription = "Server address" },
            placeholder = "Server address, for example 192.168.50.10:8444",
            leadingIcon = Icons.Globe,
            enabled = !active,
            focusRequester = if (!active) initialFocus else null,
            onSubmit = { if (canConnect) controller.connect() },
            height = 38.dp,
        )
        if (controller.serverInput.isNotBlank() && target == null) {
            FText(SyncMessages.INVALID_SERVER_HINT, Modifier.testTag("sync-server-hint"), style = Fluent.type.caption, color = c.caution, maxLines = 3)
        }
        if (target != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    FText("Owner page", style = Fluent.type.caption, color = c.textTertiary, maxLines = 1)
                    FText(target.browserUrl, Modifier.testTag("sync-browser-url"), style = Fluent.type.body, maxLines = 1, translate = false)
                }
                Button(
                    "Copy",
                    {
                        val ok = runCatching { copyText(target.browserUrl) }.getOrDefault(false)
                        linkNote = (if (ok) "Address copied." else "Could not copy the address.") to ok
                    },
                    Modifier.testTag("sync-copy-url"), kind = ButtonKind.Subtle, icon = Icons.Copy, height = 30.dp,
                )
                Button(
                    "Open",
                    {
                        val ok = runCatching { openUrl(target.browserUrl) }.getOrDefault(false)
                        if (ok) linkNote = null else linkNote = "Could not open the browser." to false
                    },
                    Modifier.testTag("sync-open-url"), kind = ButtonKind.Subtle, icon = Icons.OpenInNewWindow, height = 30.dp,
                )
            }
            FText(
                "Open the owner page on a phone or PC. The browser may warn about the server's own certificate first.",
                style = Fluent.type.caption, color = c.textTertiary, maxLines = 2,
            )
        }
        linkNote?.let { (note, ok) ->
            FText(note, style = Fluent.type.caption, color = if (ok) c.success else c.critical, maxLines = 2, translate = false)
        }
        TextBox(
            controller.codeInput,
            { value -> controller.codeInput = value.filterNot { it.isISOControl() }.take(32) },
            Modifier.fillMaxWidth().testTag("sync-code").semantics { contentDescription = "Short code" },
            placeholder = "Short code, for example ABCD-EFGH",
            leadingIcon = Icons.Lock,
            enabled = !active,
            onSubmit = { if (canConnect) controller.connect() },
            height = 38.dp,
        )
        when (pair.stage) {
            SyncPairStage.Starting -> FText(
                "Starting pairing…", Modifier.testTag("sync-pair-message"), style = Fluent.type.caption, color = c.textSecondary, translate = false,
            )
            SyncPairStage.CheckNumber, SyncPairStage.Waiting, SyncPairStage.Cancelling -> SyncCheckNumber(pair)
            SyncPairStage.Done, SyncPairStage.Cancelled, SyncPairStage.Failed -> pair.message?.let { message ->
                FText(
                    message,
                    Modifier.testTag("sync-pair-message"),
                    style = Fluent.type.body,
                    color = when (pair.stage) {
                        SyncPairStage.Done -> c.success
                        SyncPairStage.Failed -> c.critical
                        else -> c.textSecondary
                    },
                    maxLines = 5,
                    translate = false,
                )
            }
            SyncPairStage.Idle -> Unit
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                if (active) "Connecting…" else "Connect",
                { controller.connect() },
                Modifier.testTag("sync-connect"),
                kind = ButtonKind.Accent,
                icon = Icons.Link,
                enabled = canConnect,
                height = 36.dp,
            )
            if (active) {
                val cancelling = pair.stage == SyncPairStage.Cancelling
                // While cancelling the button stays focusable (same node, same testTag) so a TV remote keeps its place.
                Button(
                    if (cancelling) SyncMessages.CANCELLING else "Cancel",
                    { controller.cancelPairing() },
                    Modifier.testTag("sync-cancel").then(if (initialFocus != null) Modifier.focusRequester(initialFocus) else Modifier),
                    icon = if (cancelling) null else Icons.Close,
                    height = 36.dp,
                )
            }
        }
        if (!active && pair.stage == SyncPairStage.Idle) {
            FText(
                "The short code works once and expires after 10 minutes. Nothing is saved on this computer until the owner approves the device.",
                style = Fluent.type.caption, color = c.textTertiary, maxLines = 2,
            )
        }
    }
}

@Composable
private fun BoxProgress() {
    androidx.compose.foundation.layout.Box(Modifier.size(18.dp)) {
        ProgressRing(Modifier.size(18.dp), size = 18.dp, strokeWidth = 2.dp)
    }
}

@Composable
private fun SyncCheckNumber(pair: SyncPairUi) {
    val c = Fluent.colors
    Column(
        Modifier.fillMaxWidth().background(c.control, RoundedCornerShape(10.dp)).padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FText("Check number", style = Fluent.type.caption, color = c.textSecondary, maxLines = 1)
        val number = pair.checkNumber
        if (number != null) {
            FText(
                SyncFormat.checkNumber(number),
                Modifier.testTag("sync-check-number"),
                style = Fluent.type.titleLarge,
                color = c.text,
                maxLines = 1,
                softWrap = false,
                translate = false,
            )
        }
        FText(
            SyncMessages.CHECK_NUMBER_HINT,
            style = Fluent.type.body,
            color = c.textSecondary,
            maxLines = 3,
            textAlign = TextAlign.Center,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ProgressRing(Modifier.size(16.dp), size = 16.dp, strokeWidth = 2.dp)
            FText(
                if (pair.stage == SyncPairStage.Cancelling) SyncMessages.CANCELLING else SyncMessages.WAITING,
                Modifier.testTag("sync-cancel-status"),
                style = Fluent.type.caption, color = c.accent, maxLines = 1, translate = false,
            )
        }
    }
}

@Composable
private fun SyncProfilesCard(
    controller: SyncProfilesController,
    tv: Boolean,
    launch: SyncLaunchUi?,
) {
    val c = Fluent.colors
    val shape = RoundedCornerShape(FluentShapes.card)
    val appImage = controller.environment.appImage
    Column(
        Modifier.fillMaxWidth().cardSurface(shape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FText("Synced profiles", Modifier.weight(1f), style = Fluent.type.body, maxLines = 1)
            if (controller.profilesLoading) BoxProgress()
        }
        FText(
            "These profiles are managed by E-Cloudstream Sync. Switching asks first, closes this window after saving, and opens the chosen profile in its own data folder; your current profile's data is not changed.",
            style = Fluent.type.caption, color = c.textSecondary, maxLines = 4,
        )
        if (appImage) {
            FText(
                SyncMessages.APPIMAGE_NOTE,
                Modifier.testTag("sync-appimage-note"),
                style = Fluent.type.body, color = c.caution, maxLines = 5,
            )
        }
        val error = controller.profilesError
        when {
            error != null -> FText(error, Modifier.testTag("sync-profiles-error"), style = Fluent.type.body, color = c.critical, maxLines = 4, translate = false)
            controller.profiles.isEmpty() && controller.profilesLoading ->
                FText("Reading synced profiles…", style = Fluent.type.caption, color = c.textSecondary, translate = false)
            controller.profiles.isEmpty() ->
                FText(
                    "No synced profiles on this computer yet. After you pair this device, the profiles chosen on the owner page appear here.",
                    Modifier.testTag("sync-profiles-empty"), style = Fluent.type.caption, color = c.textSecondary, maxLines = 3,
                )
            else -> {
                for (profile in controller.profiles) {
                    SyncProfileRow(profile, launch, switchEnabled = !appImage) { chosen -> askToSwitch(controller, chosen, tv) }
                }
            }
        }
        launch?.let { state ->
            if (state.busy) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ProgressRing(Modifier.size(16.dp), size = 16.dp, strokeWidth = 2.dp)
                    FText(
                        if (state.closing) "Closing e-cloudstream and switching to \"${state.profileName}\"…"
                        else "Preparing to close and switch to \"${state.profileName}\"…",
                        Modifier.testTag(if (state.closing) "sync-switch-closing" else "sync-launch-busy"),
                        style = Fluent.type.caption, color = c.textSecondary, maxLines = 2, translate = false,
                    )
                }
            } else {
                state.message?.let { message ->
                    FText(
                        message,
                        Modifier.testTag("sync-launch-message"),
                        style = Fluent.type.body,
                        color = c.critical,
                        maxLines = 6,
                        translate = false,
                    )
                }
            }
        }
    }
}

/**
 * The explicit confirmation before anything closes. The dialog's safe choice ("Cancel") takes the
 * focus first, so a stray click, Enter or remote OK on Open never closes the app. Only the named
 * action starts the handoff, and only after the launcher is ready does the normal close path run.
 */
private fun askToSwitch(controller: SyncProfilesController, profile: SyncProfile, tv: Boolean) {
    if (controller.launchState?.busy == true) return
    Overlays.show(
        Overlays.Dialog(
            title = SyncMessages.switchTitle(profile.name),
            primary = SyncMessages.switchAction(profile.name),
            close = "Cancel",
            onPrimary = { controller.switchProfile(profile, tv) },
        ) {
            FText(SyncMessages.SWITCH_WARNING, color = Fluent.colors.textSecondary, maxLines = 6)
        },
    )
}

@Composable
private fun SyncProfileRow(profile: SyncProfile, launch: SyncLaunchUi?, switchEnabled: Boolean, onOpen: (SyncProfile) -> Unit) {
    val c = Fluent.colors
    val busy = launch?.busy == true
    Row(
        Modifier.fillMaxWidth().background(c.control, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            FText(profile.name, Modifier.testTag("sync-profile-${profile.id}"), style = Fluent.type.bodyStrong, maxLines = 2, translate = false)
            FText(if (switchEnabled) "Its own data folder" else "Switching disabled in this AppImage", style = Fluent.type.caption, color = c.textTertiary, maxLines = 1)
        }
        Button(
            if (busy) "Switching…" else "Open",
            { onOpen(profile) },
            Modifier.testTag("sync-open-${profile.id}"),
            kind = ButtonKind.Standard,
            icon = Icons.Play,
            enabled = !busy && switchEnabled,
            height = 32.dp,
        )
    }
}
