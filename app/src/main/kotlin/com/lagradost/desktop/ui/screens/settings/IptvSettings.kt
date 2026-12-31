package com.lagradost.desktop.ui.screens.settings

import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.i18n.Tr
import com.lagradost.desktop.iptv.IptvPlaylist
import com.lagradost.desktop.iptv.IptvPlaylists
import com.lagradost.desktop.iptv.ExtensionLiveTv
import com.lagradost.desktop.iptv.XtreamException
import com.lagradost.desktop.iptv.XtreamKind
import com.lagradost.desktop.iptv.XtreamLists
import com.lagradost.desktop.iptv.XtreamLogin
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.Chip
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.ProgressRing
import com.lagradost.desktop.ui.fluent.TextBox
import com.lagradost.desktop.ui.fluent.ToggleSwitch
import com.lagradost.desktop.ui.fluent.cardSurface
import com.lagradost.desktop.ui.tv.rememberLiveTvProviders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings > Stremio add-ons, TV playlists and torrents: the IPTV playlists, each a source of its own (see [IptvPlaylists]).
 * [initialFocus]: the first input of the form starts with the focus (TV mode); [startOnXtream]: which form is open first (the Xtream login
 * form by default; the M3U chip switches to the playlist address box).
 */
@Composable
internal fun IptvCards(initialFocus: FocusRequester? = null, startOnXtream: Boolean = true) {
    AddPlaylistCard(initialFocus, startOnXtream)
    for (p in IptvPlaylists.playlists.toList()) key(p.id) { PlaylistCard(p) }
    LiveProviderSwitches()
}

@Composable
internal fun LiveProviderSwitches() {
    val providers = rememberLiveTvProviders()
    if (providers.isEmpty()) return
    val revision by ExtensionLiveTv.settingsRevisions.collectAsState()
    val disabled = remember(revision) { ExtensionLiveTv.disabled() }
    Column(
        Modifier.fillMaxWidth().cardSurface(RoundedCornerShape(FluentShapes.card)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        FText("Live TV extension providers", style = Fluent.type.bodyStrong)
        FText("Choose which installed providers show channels in Live TV.", color = Fluent.colors.textSecondary, style = Fluent.type.caption)
        for (provider in providers) key(provider.key) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FText(provider.name, Modifier.weight(1f), maxLines = 1, translate = false)
                ToggleSwitch(
                    provider.key !in disabled, { ExtensionLiveTv.setEnabled(provider, it) },
                    Modifier.semantics { contentDescription = provider.name }.testTag("live-provider-${provider.name}"),
                )
            }
        }
    }
}

private const val SERVER_HINT = "Server address or full link. Without http:// or https://, https is used; type http:// only if your provider does not support https."
private const val FAILED = "Could not sign in. Check the details and try again."
private const val UNENCRYPTED = "Unencrypted connection: your user name and password are sent in plain text. Use https:// if your provider supports it."
private const val UNENCRYPTED_SHORT = "Not encrypted (http://)"

/** What can be said about a failed sign-in. The text of an Xtream error is made for the person; anything else could carry an address with the login in it. */
private fun reason(t: Throwable): String = when (t) {
    is XtreamException -> t.message ?: Tr.t(FAILED)
    is IllegalStateException, is IllegalArgumentException -> t.message ?: Tr.t(FAILED)
    else -> Tr.t(FAILED)
}

private enum class AddMode { Xtream, M3u }

@Composable
private fun AddPlaylistCard(initialFocus: FocusRequester?, startOnXtream: Boolean) {
    val c = Fluent.colors
    val scope = rememberCoroutineScope()
    val nameFocus = remember { FocusRequester() }
    val signInFocus = remember { FocusRequester() }
    val addFocus = remember { FocusRequester() }
    fun focusAfter(busyFrame: FocusRequester, onDone: Boolean, fallback: FocusRequester?) {
        if (!com.lagradost.desktop.tv.TvMode.active) return
        scope.launch {
            androidx.compose.runtime.withFrameNanos { }
            if (onDone) { if (fallback == null || !runCatching { fallback.requestFocus() }.getOrDefault(false)) runCatching { busyFrame.requestFocus() } }
            else runCatching { busyFrame.requestFocus() }
        }
    }
    var mode by remember { mutableStateOf(if (startOnXtream) AddMode.Xtream else AddMode.M3u) }
    var name by remember { mutableStateOf("") }
    var server by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var showPass by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    fun signIn() {
        if (busy || server.isBlank() || user.isBlank() || pass.isEmpty()) return
        busy = true
        note = null
        val (s, u, p, n) = listOf(server, user, pass, name)
        scope.launch {
            val r = withContext(Dispatchers.IO) { IptvPlaylists.signIn(s, u, p, wantedName = n) }
            busy = false
            r.onSuccess { signed ->
                name = ""; server = ""; user = ""; pass = ""; showPass = false
                note = Tr.f(
                    "Signed in to {0}. {1}. Found: {2}.", signed.playlist.name, signed.account.summary(),
                    signed.found().ifEmpty { Tr.t("nothing") },
                ) to true
                // the cleared form disables the Sign in button that had the TV remote's focus: the first field takes it again, so the
                // remote can move on to the new playlist's buttons
                if (com.lagradost.desktop.tv.TvMode.active) scope.launch { androidx.compose.runtime.withFrameNanos { }; runCatching { nameFocus.requestFocus() } }
            }.onFailure {
                note = reason(it) to false
                // busy disabled the Sign in button that had the remote's focus: it takes it again so a wrong password can be typed over
                focusAfter(signInFocus, onDone = false, fallback = null)
            }
        }
    }

    fun add(address: String) {
        if (busy || address.isBlank()) return
        busy = true
        note = null
        val wanted = name
        scope.launch {
            val r = withContext(Dispatchers.IO) { IptvPlaylists.add(address, wanted) }
            busy = false
            r.onSuccess { (p, n) ->
                text = ""; note = Tr.f("Added {0}: {1} channels. Pick it as the source on Home.", p.name, n) to true
                // the cleared form disabled the Add button: the address box takes the focus again
                focusAfter(addFocus, onDone = true, fallback = initialFocus)
            }.onFailure { note = reason(it) to false; focusAfter(addFocus, onDone = false, fallback = null) }
        }
    }

    fun pickFile() {
        val dialog = java.awt.FileDialog(com.lagradost.desktop.ui.DesktopUiHost.window, Tr.t("Choose a playlist file"), java.awt.FileDialog.LOAD)
        dialog.setFilenameFilter { _, n -> n.lowercase().let { it.endsWith(".m3u") || it.endsWith(".m3u8") } }
        dialog.isVisible = true
        dialog.file?.let { add(java.io.File(dialog.directory, it).absolutePath) }
    }

    // a full link pasted in the server box: the server, user name and password are taken out of it
    fun serverChanged(v: String) {
        val link = XtreamLogin.fromLink(v)
        if (link != null) {
            server = link.server; user = link.user; pass = link.pass; showPass = false
        } else server = v
    }

    val passwordShown = if (showPass) VisualTransformation.None else PasswordVisualTransformation()
    // only an explicit http:// the person typed or pasted makes the login travel unencrypted; a bare host is https://
    val insecure = server.trim().startsWith("http://", ignoreCase = true)

    Column(Modifier.fillMaxWidth().cardSurface(RoundedCornerShape(FluentShapes.card)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        FText("Add a TV playlist", style = Fluent.type.body)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Chip("Xtream login", mode == AddMode.Xtream, { mode = AddMode.Xtream; note = null }, icon = Icons.Lock)
            Chip("M3U playlist", mode == AddMode.M3u, { mode = AddMode.M3u; note = null }, icon = Icons.Link)
        }
        if (mode == AddMode.Xtream) {
            FText(
                "Movies and series from your provider: posters, episodes and resume. Enter your server and login, or paste the full link your provider gave you.",
                style = Fluent.type.caption, color = c.textSecondary, maxLines = 3,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextBox(name, { name = it }, Modifier.weight(1f), placeholder = "Name (optional)", leadingIcon = Icons.Edit, enabled = !busy, focusRequester = nameFocus, onSubmit = ::signIn, height = 36.dp)
                TextBox(server, ::serverChanged, Modifier.weight(2f), placeholder = SERVER_HINT, leadingIcon = Icons.Link, enabled = !busy, focusRequester = initialFocus, onSubmit = ::signIn, height = 36.dp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextBox(user, { user = it }, Modifier.weight(1f), placeholder = "User name", leadingIcon = Icons.Person, enabled = !busy, onSubmit = ::signIn, height = 36.dp)
                TextBox(pass, { pass = it }, Modifier.weight(1f), placeholder = "Password", leadingIcon = Icons.Lock, enabled = !busy, onSubmit = ::signIn, height = 36.dp, clearable = false, visualTransformation = passwordShown)
                Button(if (showPass) "Hide" else "Show", { showPass = !showPass }, kind = ButtonKind.Subtle, icon = if (showPass) Icons.Hide else Icons.Eye, height = 36.dp, enabled = !busy)
                Button(if (busy) "Signing in…" else "Sign in", ::signIn, Modifier.focusRequester(signInFocus), kind = ButtonKind.Accent, icon = Icons.Check, height = 36.dp, enabled = !busy && server.isNotBlank() && user.isNotBlank() && pass.isNotEmpty())
            }
            if (insecure) FText(UNENCRYPTED, style = Fluent.type.caption, color = c.caution, maxLines = 3)
        } else {
            FText("Paste an M3U playlist address. Its channels become a source with a TV guide.", style = Fluent.type.caption, color = c.textSecondary, maxLines = 3)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextBox(text, { text = it }, Modifier.weight(1f), placeholder = "https://…/playlist.m3u", leadingIcon = Icons.Link, enabled = !busy, focusRequester = initialFocus, onSubmit = { add(text) }, height = 36.dp)
                Button(if (busy) "Adding…" else "Add", { add(text) }, Modifier.focusRequester(addFocus), kind = ButtonKind.Accent, icon = Icons.Add, height = 36.dp, enabled = !busy && text.isNotBlank())
                // a file picker is a desktop window of its own: no use on a TV with a remote
                if (!com.lagradost.desktop.tv.TvMode.active) Button("File…", { pickFile() }, icon = Icons.Folder, height = 36.dp, enabled = !busy)
            }
        }
        note?.let { (message, ok) -> FText(message, style = Fluent.type.caption, color = if (ok) c.success else c.critical, maxLines = 4, translate = false) }
    }
}

@Composable
private fun PlaylistCard(p: IptvPlaylist) {
    val c = Fluent.colors
    val scope = rememberCoroutineScope()
    // the reads run on IO threads: their progress is a StateFlow collected here (not snapshot state made on a background thread)
    val readProgress by XtreamLists.progressFlow.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    fun refresh() {
        if (busy) return
        busy = true
        note = null
        scope.launch {
            val r = withContext(Dispatchers.IO) { IptvPlaylists.refresh(p.id) }
            busy = false
            r.onFailure { note = reason(it) }
        }
    }
    Row(
        Modifier.fillMaxWidth().cardSurface(RoundedCornerShape(FluentShapes.card)).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            FText(p.name, style = Fluent.type.bodyStrong, maxLines = 1, translate = false)
            if (p.xtream) {
                FText(Tr.f("Xtream login · {0}", p.user.orEmpty()), style = Fluent.type.caption, color = c.textSecondary, maxLines = 1, translate = false)
                if (p.url.startsWith("http://", ignoreCase = true)) FText(UNENCRYPTED_SHORT, style = Fluent.type.caption, color = c.caution, maxLines = 1)
                p.account?.summary()?.let { FText(it, style = Fluent.type.caption, color = c.textSecondary, maxLines = 2, translate = false) }
                for (kind in XtreamKind.entries) {
                    val some = if (kind == XtreamKind.Movies) p.movies != false else p.series != false
                    val n = readProgress[XtreamLists.key(p.id, kind)]?.takeIf { some } ?: continue
                    FText(
                        Tr.f(if (kind == XtreamKind.Movies) "Reading movies… {0} titles" else "Reading series… {0} titles", n),
                        style = Fluent.type.caption, color = c.accent, maxLines = 1,
                    )
                }
            } else FText(p.url, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1, translate = false)
            note?.let { FText(it, style = Fluent.type.caption, color = c.critical, maxLines = 3, translate = false) }
        }
        if (p.xtream) {
            Button("Refresh", ::refresh, Modifier.testTag("tv-iptv-refresh-${p.id}"), kind = ButtonKind.Subtle, icon = Icons.Refresh, height = 30.dp, enabled = !busy)
            Button("Edit", { showEditLogin(p) }, Modifier.testTag("tv-iptv-edit-${p.id}"), kind = ButtonKind.Subtle, icon = Icons.Edit, height = 30.dp, enabled = !busy)
        }
        Button("Remove", {
            Overlays.show(
                Overlays.Dialog(title = Tr.f("Remove {0}?", p.name), primary = "Remove", close = "Keep", onPrimary = { IptvPlaylists.remove(p.id) }) {
                    FText(
                        if (p.xtream) "Its channels, movies and series are no longer sources. You can add it again at any time."
                        else "Its channels are no longer a source. You can add it again at any time.",
                        color = c.textSecondary, maxLines = 3,
                    )
                },
            )
        }, Modifier.testTag("tv-iptv-remove-${p.id}"), kind = ButtonKind.Subtle, icon = Icons.Delete, height = 30.dp)
        ToggleSwitch(p.enabled, { IptvPlaylists.setEnabled(p.id, it) }, Modifier.testTag("tv-iptv-toggle-${p.id}"))
    }
}

/**
 * Changes the password of a login. Only the password: its id, name, server, user name and with them its place on Home, bookmarks, history and
 * lists already read stay. Another server or user name has other titles, so it is a login of its own.
 */
internal fun showEditLogin(p: IptvPlaylist) {
    Overlays.show(Overlays.Dialog(title = "Edit login", close = "Close", width = 480.dp) { dismiss -> EditLoginBody(p, dismiss) })
}

private const val EDIT_PASSWORD_ONLY =
    "Only the password can be changed. To use another server or user name, add it as a new login; this login's name, place on Home, bookmarks and history stay as they are."

@Composable
private fun EditLoginBody(p: IptvPlaylist, dismiss: () -> Unit) {
    val c = Fluent.colors
    val scope = rememberCoroutineScope()
    var pass by remember { mutableStateOf(p.pass.orEmpty()) }
    var showPass by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val server = p.url
    val user = p.user.orEmpty()
    fun submit() {
        if (busy || pass.isEmpty()) return
        busy = true
        note = null
        val pw = pass
        scope.launch {
            // server and user name go as they are saved: this login cannot move to another server or account
            val r = withContext(Dispatchers.IO) { IptvPlaylists.signIn(server, user, pw, editing = p.id) }
            busy = false
            r.onSuccess { dismiss() }.onFailure { note = reason(it) }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        FText(EDIT_PASSWORD_ONLY, style = Fluent.type.caption, color = c.textSecondary, maxLines = 4)
        // server and user name are fixed here: shown, not editable
        TextBox(server, {}, Modifier.fillMaxWidth(), placeholder = "Server", leadingIcon = Icons.Link, enabled = false, height = 36.dp)
        TextBox(user, {}, Modifier.fillMaxWidth(), placeholder = "User name", leadingIcon = Icons.Person, enabled = false, height = 36.dp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextBox(pass, { pass = it }, Modifier.weight(1f), placeholder = "Password", leadingIcon = Icons.Lock, enabled = !busy, onSubmit = ::submit, height = 36.dp, clearable = false, visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation())
            Button(if (showPass) "Hide" else "Show", { showPass = !showPass }, kind = ButtonKind.Subtle, icon = if (showPass) Icons.Hide else Icons.Eye, height = 36.dp, enabled = !busy)
        }
        if (server.trim().startsWith("http://", ignoreCase = true)) FText(UNENCRYPTED, style = Fluent.type.caption, color = c.caution, maxLines = 3)
        note?.let { FText(it, style = Fluent.type.caption, color = c.critical, maxLines = 6, translate = false) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(if (busy) "Signing in…" else "Sign in", ::submit, Modifier.weight(1f), ButtonKind.Accent, enabled = !busy && pass.isNotEmpty())
            Button("Cancel", { dismiss() }, Modifier.weight(1f), enabled = !busy)
            if (busy) Box(Modifier.size(24.dp)) { ProgressRing(size = 20.dp, strokeWidth = 2.dp) }
        }
    }
}
