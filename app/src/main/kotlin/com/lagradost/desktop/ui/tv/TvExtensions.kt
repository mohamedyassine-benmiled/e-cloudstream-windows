package com.lagradost.desktop.ui.tv

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.settings.extensions.ExtensionsViewModel
import com.lagradost.cloudstream3.ui.settings.extensions.PluginLoadState
import com.lagradost.cloudstream3.ui.settings.extensions.PluginsViewModel
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.appVm
import com.lagradost.desktop.core.ioTask
import com.lagradost.desktop.core.observeAsState
import com.lagradost.desktop.core.rememberEntryState
import com.lagradost.desktop.tv.TvCursor
import com.lagradost.desktop.tv.TvInput
import com.lagradost.desktop.tv.TvKey
import com.lagradost.desktop.tv.TvLayer
import com.lagradost.desktop.tv.TvLine
import com.lagradost.desktop.tv.TvMove
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.screens.extensions.ALL_REPOS
import com.lagradost.desktop.ui.screens.extensions.ExtensionsActionController
import com.lagradost.desktop.ui.screens.extensions.ExtensionsScreenSnapshot
import com.lagradost.desktop.ui.screens.extensions.PluginCardUiModel
import com.lagradost.desktop.ui.screens.extensions.buildExtensionsSnapshot
import com.lagradost.desktop.ui.screens.extensions.stripExtensionDisplayName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** The tab of what is installed (the desktop page's own id for it) */
internal const val TV_EXT_INSTALLED = "__installed__"

/** A tab of the TV Extensions page: what is installed, all repositories together, then one tab for each configured repository */
internal class TvExtensionTab(val id: String, val label: String)

internal fun tvExtensionTabs(repos: List<RepositoryData>): List<TvExtensionTab> = buildList {
    add(TvExtensionTab(TV_EXT_INSTALLED, "Installed"))
    add(TvExtensionTab(ALL_REPOS, "All repositories"))
    for (r in repos) add(TvExtensionTab(r.url, r.name.ifBlank { r.url }))
}

/** What OK on an extension card does */
internal enum class TvExtPrimary { Install, Settings, Uninstall }

/**
 * OK on a card does the one thing that is most likely wanted: an extension that is not installed yet is installed; an installed one that has
 * settings opens them (an extension's sign-in form, as on the desktop page); an installed one without settings is removed. Everything else
 * (remove one with settings, install again, update, install a whole repository) is in the card's Menu (a held OK).
 */
internal fun tvExtensionPrimary(downloaded: Boolean, hasSettings: Boolean): TvExtPrimary = when {
    !downloaded -> TvExtPrimary.Install
    hasSettings -> TvExtPrimary.Settings
    else -> TvExtPrimary.Uninstall
}

/**
 * Opens the settings of an extension from its card in TV mode, by the same two ways as the desktop Extensions page: the settings dialog
 * the extension itself registered in the app ([Plugin.openSettings], e.g. a sign-in form), or the sandboxed settings of the extension process.
 * Returns true when something was opened (or asked to open); a short message tells the user when the extension has no settings.
 */
internal fun openTvExtensionSettings(
    hasSettings: Boolean,
    url: String,
    sandboxedPath: String?,
    ctx: android.content.Context,
    scope: CoroutineScope,
    findInstance: (String) -> Plugin? = { path -> (PluginManager.urlPlugins[path] ?: PluginManager.plugins[path]) as? Plugin },
    openSandboxed: suspend (android.content.Context, String) -> Boolean = { c, p -> com.lagradost.desktop.isolate.Isolation.openSettings(c, p) },
    toast: (String, Boolean) -> Unit = { message, error -> com.lagradost.desktop.ui.Toasts.show(message, error) },
): Boolean {
    if (!hasSettings) {
        toast("This extension has no settings", false)
        return false
    }
    val open = runCatching { findInstance(url) }.getOrNull()?.openSettings
    if (open != null) {
        val ok = runCatching { open(ctx) }.isSuccess
        if (!ok) toast("Could not open settings", true)
        return ok
    }
    if (sandboxedPath != null) {
        scope.launch {
            val ok = runCatching { openSandboxed(ctx, sandboxedPath) }.getOrDefault(false)
            if (!ok) toast("Could not open the settings of this extension", true)
        }
        return true
    }
    toast("This extension has no settings", false)
    return false
}

/**
 * Adds the repository typed on the TV keyboard: a full address, a cloudstreamrepo:// link or a short code, all understood by
 * [RepositoryManager.parseRepoUrl] as on the settings page; the address is then read ([RepositoryManager.parseRepository]) and only a real
 * repository is added (with its name and icon). The person is told what happened: added, not an address, no repository there, or a failure.
 */
internal suspend fun addTvRepository(
    input: String,
    changed: suspend () -> Unit = {},
    toast: (String, Boolean) -> Unit = { message, error -> com.lagradost.desktop.ui.Toasts.show(message, error) },
): Boolean {
    val text = input.trim()
    if (text.isEmpty()) return false
    val parsed = tvCatching { RepositoryManager.parseRepoUrl(text) }.getOrNull()
    if (parsed.isNullOrBlank()) {
        toast("That does not look like a repository address", true)
        return false
    }
    val repository = tvCatching { RepositoryManager.parseRepository(parsed) }.getOrNull()
    if (repository == null) {
        toast("No repository was found at that address", true)
        return false
    }
    val added = tvCatching { RepositoryManager.addRepository(RepositoryData(repository.iconUrl, repository.name, parsed)) }.isSuccess
    if (added) {
        runCatching { changed() }
        toast("Added “${repository.name}”", false)
    } else toast("Could not add “${repository.name}”", true)
    return added
}

/** Actions of an extension that outlive the page (an install keeps going when the user goes back), as on the desktop page */
private val tvExtensionsScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/**
 * TV mode's Extensions: browse what is installed and what every configured repository offers, install and remove extensions, update them,
 * and open an extension's settings (its sign-in form) with OK. The tabs, the actions and the cards are moved with the virtual cursor; the
 * settings dialogs themselves belong to the app (dialogs of the runtime and of the extension), where the real Compose focus and the TV
 * keyboard take over.
 */
@Composable
internal fun TvExtensions() {
    val ctx = DesktopBootstrap.activity
    val ext = appVm<ExtensionsViewModel>()
    val plugins = appVm<PluginsViewModel>()
    val cursor = rememberEntryState("tv.cursor") { TvCursor() }
    val active = LocalTvPageActive.current
    val repos by ext.repositories.observeAsState()
    val list by plugins.filteredPlugins.observeAsState()
    val loadState by plugins.loadState.observeAsState()
    // the page opens on what is installed (like the desktop page); the tab is kept while the page is in the history
    var selected by rememberEntryState("tvext:selected") { mutableStateOf(TV_EXT_INSTALLED) }
    var tick by remember { mutableStateOf(0) }
    var snapshot by remember { mutableStateOf(ExtensionsScreenSnapshot()) }
    val repoList = remember(repos) { repos?.toList().orEmpty() }
    val tabs = remember(repoList) { tvExtensionTabs(repoList) }
    val c = Fluent.colors
    val actionController = remember {
        ExtensionsActionController(
            updateAllPlugins = { PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_manuallyReloadAndUpdatePlugins(ctx) },
            downloadAllForRepo = { repo -> PluginsViewModel.downloadAll(ctx, repo, plugins) },
            runPluginAction = { reps, wrapper, local -> plugins.handlePluginAction(ctx, reps, wrapper, local) },
            loadStats = { ext.loadStats() },
        )
    }
    LaunchedEffect(Unit) { tvCatching { ext.loadRepositories(); ext.loadStats() } }
    LaunchedEffect(repoList) { if (tabs.none { it.id == selected }) selected = TV_EXT_INSTALLED }
    // what the chosen tab lists: installed ones from the machine, a repository's (or all repositories') from their addresses
    LaunchedEffect(selected, repoList.size) {
        when (selected) {
            TV_EXT_INSTALLED -> { plugins.search(null); plugins.updatePluginListLocal() }
            ALL_REPOS -> { plugins.search(null); plugins.updatePluginList(ctx, repoList, forceRefresh = false) }
            else -> {
                val repo = repoList.firstOrNull { it.url == selected }
                if (repo != null) { plugins.search(null); plugins.updatePluginList(ctx, listOf(repo), forceRefresh = false) }
                else if (repos != null) selected = TV_EXT_INSTALLED
            }
        }
    }
    val items = list?.second.orEmpty()
    LaunchedEffect(items, selected, tick) {
        snapshot = buildExtensionsSnapshot(items = items, selected = selected, local = selected == TV_EXT_INSTALLED)
    }
    val cards = snapshot.cards
    // while an install, removal or update runs the card (and the page) say so; when it is over the list is read again
    val anyBusy = actionController.isUpdatingAll || repoList.any { actionController.isInstallingRepo(it.url) } || cards.any { actionController.isCardBusy(it.key) }
    var wasBusy by remember { mutableStateOf(false) }
    LaunchedEffect(anyBusy) {
        if (wasBusy && !anyBusy) {
            tick++
            when (selected) {
                TV_EXT_INSTALLED -> plugins.updatePluginListLocal()
                ALL_REPOS -> plugins.updatePluginList(ctx, repoList, forceRefresh = false)
                else -> repoList.firstOrNull { it.url == selected }?.let { plugins.updatePluginList(ctx, listOf(it), forceRefresh = false) }
            }
        }
        wasBusy = anyBusy
    }

    val isRepo = selected != TV_EXT_INSTALLED && selected != ALL_REPOS
    val actionIds = remember(selected, isRepo) { buildList { add("updateall"); if (isRepo) add("installall"); add("addrepo") } }
    val cardIds = remember(cards) { cards.indices.map { it.toString() } }
    val lines = remember(tabs, actionIds, cardIds) {
        listOf(TvLine("tabs", tabs.map { it.id }), TvLine("actions", actionIds)) + verticalLines("cards", cardIds)
    }
    SideEffect { cursor.sync(lines) }

    fun pickTab(id: String) {
        cursor.focus("tabs", id)
        if (selected != id) selected = id
    }
    fun openSettings(card: PluginCardUiModel) {
        openTvExtensionSettings(card.hasSettings, card.item.pluginWrapper.plugin.url, card.sandboxedPath, ctx, scope = tvExtensionsScope)
    }
    fun cardAction(card: PluginCardUiModel) {
        actionController.runCardAction(card.key, repoList, card.item.pluginWrapper, selected == TV_EXT_INSTALLED, tvExtensionsScope)
    }
    fun primary(card: PluginCardUiModel) {
        when (tvExtensionPrimary(card.item.isDownloaded, card.hasSettings)) {
            TvExtPrimary.Install -> cardAction(card)
            TvExtPrimary.Settings -> openSettings(card)
            TvExtPrimary.Uninstall -> cardAction(card)
        }
    }
    fun cardMenu(card: PluginCardUiModel) {
        val p = card.item.pluginWrapper.plugin
        val desc = listOfNotNull(
            card.about.takeIf { it.isNotBlank() }?.take(150),
            card.installedData?.let { "Installed, version ${it.version}" },
        ).joinToString(" · ").takeIf { it.isNotBlank() }
        val menu = buildList {
            if (card.item.isDownloaded) {
                if (card.hasSettings) add(TvChoice("Extension settings", "Open its settings: sign in and the like") { openSettings(card) })
                add(TvChoice("Uninstall", "Remove it from this PC") { cardAction(card) })
            } else {
                add(TvChoice("Install", "Download and load it") { cardAction(card) })
            }
            add(TvChoice("Update all installed extensions") { actionController.updateAll(tvExtensionsScope) {} })
            repoList.firstOrNull { it.url == selected }?.let { repo ->
                add(TvChoice("Install all from ${repo.name.ifBlank { repo.url }}") { actionController.installAll(repo, tvExtensionsScope) })
            }
            add(TvChoice("Refresh the list") { tick++; plugins.updatePluginList(ctx, repoList, forceRefresh = true) })
        }
        TvOverlays.menu(card.displayName, desc, menu)
    }
    fun runAction(id: String) {
        when (id) {
            "updateall" -> actionController.updateAll(tvExtensionsScope) {}
            "installall" -> repoList.firstOrNull { it.url == selected }?.let { actionController.installAll(it, tvExtensionsScope) }
            "addrepo" -> TvOverlays.keyboard("Add repository", "", hint = "https://example.com/repo.json", doneLabel = "Add", onDone = { url ->
                val text = url.trim()
                if (text.isNotEmpty()) ioTask {
                    tvCatching {
                        addTvRepository(text, changed = {
                            withContextMain {
                                tvCatching { ext.loadRepositories() }
                                tick++
                            }
                        })
                    }
                }
            })
        }
    }
    val loadProblem = (loadState as? PluginLoadState.Error)?.problem
    val loading = list == null || loadState is PluginLoadState.Loading
    val selectedTab = tabs.firstOrNull { it.id == selected }

    // a held OK is the Menu key only where there is a menu (a card or a tab); on the action buttons a held OK is a plain OK
    TvLayer(TvInput.PAGE, enabled = active, longOk = { cursor.row == "tabs" || (cursor.row?.startsWith("cards:") == true && cursor.item != null) }) { press ->
        val row = cursor.row
        val focusedCard = if (row?.startsWith("cards:") == true) cursor.item?.toIntOrNull()?.let { cards.getOrNull(it) } else null
        fun ok() {
            when {
                row == "tabs" -> cursor.item?.let { pickTab(it) }
                row == "actions" -> cursor.item?.let { runAction(it) }
                focusedCard != null -> primary(focusedCard)
            }
        }
        fun menu() {
            when {
                focusedCard != null -> cardMenu(focusedCard)
                row == "tabs" -> cursor.item?.let { id -> tabs.firstOrNull { it.id == id }?.let { tab ->
                    val cs = buildList {
                        add(TvChoice("Update all installed extensions") { actionController.updateAll(tvExtensionsScope) {} })
                        if (tab.id != TV_EXT_INSTALLED && tab.id != ALL_REPOS) {
                            repoList.firstOrNull { it.url == tab.id }?.let { repo -> add(TvChoice("Install all from ${repo.name.ifBlank { repo.url }}") { actionController.installAll(repo, tvExtensionsScope) }) }
                            repoList.firstOrNull { it.url == tab.id }?.let { repo -> add(TvChoice("Remove repository", "Its extensions stay installed") {
                                com.lagradost.desktop.ui.fluent.Overlays.message("Remove ${repo.name.ifBlank { repo.url }}?", "Its extensions are no longer updated from it.", primary = "Remove", onPrimary = {
                                    ioTask {
                                        tvCatching { RepositoryManager.removeRepository(ctx, repo) }
                                        withContextMain { tvCatching { ext.loadRepositories(); ext.loadStats() }; tick++ }
                                    }
                                })
                            }) }
                        }
                        add(TvChoice("Add repository…") { runAction("addrepo") })
                    }
                    TvOverlays.menu(tab.label, null, cs)
                } }
            }
        }
        when (press.key) {
            TvKey.Up, TvKey.Down, TvKey.Left, TvKey.Right -> {
                val k = press.key.move!!
                if (cursor.move(k)) true
                else if (k == TvMove.Up && cursor.rowIndex == 0) { TvNav.focus(tvNavSelected()); true }
                else false
            }
            TvKey.Ok -> { ok(); true }
            TvKey.Menu -> { menu(); true }
            else -> false
        }
    }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.padding(horizontal = TvGutter, vertical = 2.dp)) {
            Column {
                TvText("Extensions", size = 26f, heading = true, weight = FontWeight.Bold, maxLines = 1, lineHeight = 32f)
                TvText("OK: install, open settings, or remove · Menu (held OK): more · ${cards.size} shown", size = 12f, color = c.textSecondary, maxLines = 1)
            }
        }
        TvChipRow(cursor, "tabs", tabs.map { it.id }, active, modifier = Modifier.padding(top = 2.dp, bottom = 2.dp), spacing = 8.dp) { i, _, focused ->
            val tab = tabs.getOrNull(i) ?: return@TvChipRow
            val sel = tab.id == selected
            Box(
                Modifier.height(30.dp).tvFocus(focused, RoundedCornerShape(15.dp), 1.06f).clip(RoundedCornerShape(15.dp))
                    .background(if (focused) c.accent else if (sel) Color(0xFF3A3A3A) else Color(0xFF202020))
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { pickTab(tab.id) }
                    .padding(horizontal = 14.dp).testTag("tv-ext-tab"),
                contentAlignment = Alignment.Center,
            ) {
                TvText(tab.label, size = 12.5f, maxLines = 1, softWrap = false, weight = if (focused || sel) FontWeight.SemiBold else FontWeight.Normal, color = if (focused || sel) Color.White else Color(0xCCFFFFFF))
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = TvGutter, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            for (id in actionIds) {
                val focused by remember(cursor, id) { derivedStateOf { active && cursor.isAt("actions", id) } }
                val label = when (id) {
                    "updateall" -> if (actionController.isUpdatingAll) "Updating…" else "⟳ Update all"
                    "installall" -> if (repoList.any { actionController.isInstallingRepo(it.url) }) "Installing…" else "⇩ Install all"
                    else -> "＋ Add repository"
                }
                Box(
                    Modifier.height(34.dp).tvFocus(focused, RoundedCornerShape(8.dp), 1.05f).clip(RoundedCornerShape(8.dp))
                        .background(if (focused) c.accent else Color(0xFF242424))
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus("actions", id); runAction(id) }
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    TvText(label, size = 13f, weight = if (focused) FontWeight.Bold else FontWeight.Medium, maxLines = 1, softWrap = false, color = Color.White)
                }
            }
        }
        if (cards.isEmpty()) {
            val where = when {
                selected == TV_EXT_INSTALLED -> "No extension is installed yet. Open a repository tab above and press OK on an extension to install it."
                selected == ALL_REPOS -> "The configured repositories list no extensions, or could not be reached."
                else -> "${selectedTab?.label ?: "This repository"} lists no extensions for your language and type filters, or could not be reached."
            }
            val noticeTitle = when {
                loading -> "Loading extensions..."
                loadProblem != null && selected != TV_EXT_INSTALLED -> "Could not read the repositories"
                else -> "Nothing here"
            }
            val noticeText = when {
                loading -> "Reading " + (selectedTab?.label ?: "the list") + "."
                loadProblem != null && selected != TV_EXT_INSTALLED -> loadProblem ?: ""
                else -> where
            }
            TvNotice(noticeTitle, noticeText)
        } else {
            val state = rememberLazyListState()
            val keep = rememberListRowKeeper(state, "cards", 1)
            LaunchedEffect(cursor.row) { if (cursor.row?.startsWith("cards:") == true) keep(cursor) }
            LazyColumn(state = state, modifier = Modifier.fillMaxSize().testTag("tv-ext-list"), contentPadding = PaddingValues(start = TvGutter, end = TvGutter, top = 2.dp, bottom = 20.dp)) {
                itemsIndexed(cardIds, key = { _, id -> id }) { index, id ->
                    val card = cards.getOrNull(index) ?: return@itemsIndexed
                    val focused by remember(cursor, id) { derivedStateOf { active && cursor.isAt("cards:$index", id) } }
                    val busy = actionController.isCardBusy(card.key)
                    val primary = tvExtensionPrimary(card.item.isDownloaded, card.hasSettings)
                    val repoName = card.item.pluginWrapper.repositoryData.name
                    val meta = listOfNotNull(
                        repoName.takeIf { it.isNotBlank() && selected == ALL_REPOS },
                        card.about.replace('\n', ' ').take(110).takeIf { it.isNotBlank() },
                        card.installedData?.let { "v${it.version}" },
                    ).joinToString(" · ")
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 3.dp).heightIn(min = 56.dp).tvFocus(focused, RoundedCornerShape(9.dp), 1.02f).clip(RoundedCornerShape(9.dp))
                            .background(if (focused) Color(0xFF2E2E2E) else Color(0xFF181818))
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus("cards:$index", id); primary(card) }
                            .testTag("tv-ext-card-${card.displayName}")
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Box(Modifier.width(38.dp).height(38.dp).clip(RoundedCornerShape(8.dp)).background(if (primary == TvExtPrimary.Settings) c.accent.copy(alpha = 0.3f) else Color(0xFF2A2A2A)), contentAlignment = Alignment.Center) {
                                TvText(stripExtensionDisplayName(card.displayName).take(2).uppercase(), size = 14f, heading = true, weight = FontWeight.Bold, color = if (focused) Color.White else c.textSecondary, maxLines = 1, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            }
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TvText(card.displayName, size = 15f, heading = true, weight = FontWeight.SemiBold, maxLines = 1, color = if (focused) Color.White else Color(0xE6FFFFFF))
                                    if (card.item.isDownloaded) {
                                        Box(Modifier.clip(RoundedCornerShape(6.dp)).background(c.accent.copy(alpha = 0.22f)).padding(horizontal = 6.dp, vertical = 1.dp)) {
                                            TvText("Installed", size = 10f, weight = FontWeight.SemiBold, color = if (focused) Color.White else c.accent, maxLines = 1)
                                        }
                                    }
                                }
                                if (meta.isNotBlank()) TvText(meta, size = 11.5f, color = c.textTertiary, maxLines = 1)
                            }
                            Spacer(Modifier.width(6.dp))
                            val hint = when {
                                busy -> "Working…"
                                primary == TvExtPrimary.Install -> "OK: Install"
                                primary == TvExtPrimary.Settings -> "OK: Settings"
                                else -> "OK: Uninstall"
                            }
                            TvText(hint, size = 12f, weight = FontWeight.SemiBold, color = if (focused) c.accent else Color(0xCCFFFFFF), maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    }
}

/** Runs a step on the UI thread from an IO task */
private suspend fun withContextMain(block: () -> Unit) {
    kotlinx.coroutines.withContext(Dispatchers.Main) { block() }
}

/** Unused import guard: the keyboard mode is set by the TV shell for hosted controls */
@Suppress("unused")
private val keepInputModeImport = InputMode
