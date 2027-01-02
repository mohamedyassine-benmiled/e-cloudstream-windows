package com.lagradost.desktop.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.preference.PreferenceManager
import com.lagradost.desktop.AppInfo
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.tv.TvChoice as TvModeChoice
import com.lagradost.desktop.tv.TvCursor
import com.lagradost.desktop.tv.TvInput
import com.lagradost.desktop.tv.TvKey
import com.lagradost.desktop.tv.TvLayer
import com.lagradost.desktop.tv.TvMode
import com.lagradost.desktop.tv.TvMove
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentSettings
import com.lagradost.desktop.ui.screens.settings.chooseTvMode
import com.lagradost.desktop.ui.screens.settings.setPerformanceMode
import com.lagradost.desktop.ui.shell.showAccountPicker

internal class TvSettingItem(
    val id: String,
    val title: String,
    val subtitle: String?,
    val value: String,
    /** the group heading drawn above this item (only on the first item of a group) */
    val header: String? = null,
    /** the colour dot shown before the title (the accent colour) */
    val swatch: Color? = null,
)

/** The settings page without its data: one column of settings, each with its value on the right, moved by the remote */
@Composable
internal fun TvSettingsContent(
    items: List<TvSettingItem>,
    cursor: TvCursor,
    active: Boolean,
    onPick: (TvSettingItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Fluent.colors
    val ids = remember(items) { items.map { it.id } }
    val lines = remember(ids) { verticalLines("set", ids) }
    SideEffect { cursor.sync(lines) }
    val state = rememberLazyListState()
    val keep = rememberListRowKeeper(state, "set", 1)
    LaunchedEffect(cursor.row, ids) { if (cursor.row != null) keep(cursor) }
    Column(modifier.fillMaxSize()) {
        TvPageHeading("Settings", "Everything can be changed with the arrow keys and OK")
        LazyColumn(state = state, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(start = TvGutter, end = TvGutter, bottom = 22.dp)) {
            itemsIndexed(ids, key = { _, id -> id }) { index, id ->
                val item = items.getOrNull(index) ?: return@itemsIndexed
                val focused by remember(cursor, id, active) { derivedStateOf { active && cursor.isAt("set:$index", id) } }
                Column(Modifier.fillMaxWidth()) {
                    item.header?.let { header ->
                        TvText(header.uppercase(), size = 11f, weight = FontWeight.Bold, color = c.accent, letterSpacing = 1.2f, maxLines = 1, modifier = Modifier.padding(start = 4.dp, top = 10.dp, bottom = 4.dp))
                    }
                    Row(
                        Modifier.fillMaxWidth().height(52.dp).tvFocus(focused, RoundedCornerShape(8.dp), 1.015f).clip(RoundedCornerShape(8.dp))
                            .background(if (focused) TvTokens.FocusFill else if (index % 2 == 0) TvTokens.BgLift else TvTokens.Bg)
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cursor.focus("set:$index", id); onPick(item) }
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (item.swatch != null) Box(Modifier.width(16.dp).height(16.dp).clip(RoundedCornerShape(8.dp)).background(item.swatch).border(1.dp, TvTokens.Text3, RoundedCornerShape(8.dp)))
                        Column(Modifier.weight(1f)) {
                            TvText(item.title, size = 15f, weight = if (focused) FontWeight.SemiBold else FontWeight.Medium, color = if (focused) TvTokens.Text else TvTokens.Text, maxLines = 1)
                            item.subtitle?.takeIf { it.isNotBlank() }?.let { TvText(it, size = 11.5f, color = c.textTertiary, maxLines = 1) }
                        }
                        TvText(item.value, size = 13.5f, weight = if (focused) FontWeight.SemiBold else FontWeight.Normal, color = if (focused) c.accent else TvTokens.Text2, maxLines = 1, softWrap = false)
                        TvText(if (focused) "›" else " ", size = 16f, color = if (focused) TvTokens.Text else Color.Transparent, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

/** Accent colours offered in TV Settings (the first is the Cinema skin's own blue) */
internal val TvAccents: List<Pair<String, Color?>> = listOf(
    "Blue (Cinema)" to null,
    "Cyan" to Color(0xFF14B8A6),
    "Green" to Color(0xFF22C55E),
    "Amber" to Color(0xFFF59E0B),
    "Crimson" to Color(0xFFEF4444),
    "Violet" to Color(0xFF8B5CF6),
    "Pink" to Color(0xFFEC4899),
)

/** TV mode's Settings: the same preferences as the desktop settings page (Appearance, performance, TV mode, playback, accent) */
@Composable
internal fun TvSettings(initialPage: String? = null) {
    val ctx = DesktopBootstrap.activity
    val cursor = com.lagradost.desktop.core.rememberEntryState("tv.cursor") { TvCursor() }
    // a sub page of Settings (null: the list); IPTV and Sync profiles host the cards of the desktop settings page
    var sub by com.lagradost.desktop.core.rememberEntryState("tvsettings:sub") { mutableStateOf(initialPage?.takeIf { it == "iptv" || it == "sync" }) }
    var tick by remember { mutableStateOf(0) }
    val prefs = remember { PreferenceManager.getDefaultSharedPreferences(ctx) }
    val autoplayKey = ctx.getString(com.lagradost.cloudstream3.R.string.autoplay_next_key)
    var autoplay by remember(tick) { mutableStateOf(prefs.getBoolean(autoplayKey, true)) }
    val accent = FluentSettings.accentOverride
    val accentName = TvAccents.firstOrNull { it.second == accent }?.first ?: TvAccents.first().first
    val items = listOf(
        TvSettingItem("tv", "TV mode", "On, Off, or Automatic inside a TV desktop (Plasma Bigscreen)", TvMode.choice.label + if (TvMode.decidedAtStart) " · this start" else "", header = "General"),
        TvSettingItem("accent", "Accent colour", "The one colour of buttons, bars and the chosen item", accentName, swatch = accent ?: TvTokens.Accent),
        TvSettingItem("performance", "Performance", "Light is used in TV mode unless another mode is chosen", Appearance.performance.label),
        TvSettingItem("autoplay", "Autoplay next episode", "Starts the next episode when one ends", if (autoplay) "On" else "Off", header = "Playback"),
        TvSettingItem("spoilers", "Hide spoilers in episode lists", "Stills of episodes ahead are covered and their descriptions hidden", if (Appearance.hideSpoilers) "On" else "Off"),
        TvSettingItem("spoilerTitles", "Hide titles of unreached episodes", "An episode ahead shows only its number instead of its name", if (Appearance.hideSpoilerTitles) "On" else "Off"),
        TvSettingItem("smooth", "Smooth motion", "Stops 24 and 25 fps video from juddering", if (Appearance.smoothMotion) "On" else "Off"),
        TvSettingItem("source", "Home source", "The extension whose rows fill Home", navSourceLabel(), header = "Sources and profiles"),
        TvSettingItem("iptv", "IPTV and playlists", "Manage M3U playlists, Xtream logins and live extension providers", "Open"),
        TvSettingItem("sync", "Sync profiles", "Pair this device with E-Cloudstream Sync and open synced profiles", "Open"),
        TvSettingItem("extensions", "Extensions and repositories", "Add repositories, install extensions, extension settings", "Open"),
        TvSettingItem("profiles", "Profiles", "Who is watching: choose, add or edit", navProfileLabel()),
        TvSettingItem("about", "About CloudStream", "Version", AppInfo.version, header = "About"),
    )
    fun pick(item: TvSettingItem) {
        when (item.id) {
            "tv" -> TvOverlays.menu("TV mode", "When TV mode is on", TvModeChoice.entries.map { choice ->
                TvChoice(choice.label, when (choice) {
                    TvModeChoice.Auto -> "On inside Plasma Bigscreen only"
                    TvModeChoice.On -> "Always on"
                    TvModeChoice.Off -> "Always off"
                }, checked = choice == TvMode.choice) { chooseTvMode(choice); tick++ }
            })
            "accent" -> TvOverlays.menu("Accent colour", "One colour for the whole interface", TvAccents.map { (name, color) ->
                TvChoice(name, checked = color == accent) { FluentSettings.chooseAccent(color); tick++ }
            })
            "performance" -> TvOverlays.menu("Performance", "Speed of animations and size of caches", PerformanceMode.entries.map { mode ->
                TvChoice(mode.label, if (mode == PerformanceMode.Auto) "Light look in TV mode" else null, checked = mode == Appearance.performance) { setPerformanceMode(mode); tick++ }
            })
            "autoplay" -> { autoplay = !autoplay; prefs.edit().putBoolean(autoplayKey, autoplay).apply(); tick++ }
            "spoilers" -> { Appearance.hideSpoilers = !Appearance.hideSpoilers; Appearance.save(); tick++ }
            "spoilerTitles" -> { Appearance.hideSpoilerTitles = !Appearance.hideSpoilerTitles; Appearance.save(); tick++ }
            "smooth" -> { Appearance.smoothMotion = !Appearance.smoothMotion; Appearance.save(); tick++ }
            "source" -> openSourcePicker()
            "iptv" -> sub = "iptv"
            "sync" -> sub = "sync"
            "extensions" -> Navigator.go(Route.Extensions)
            "profiles" -> runCatching { showAccountPicker() }
            "about" -> TvOverlays.menu("About", null, listOf(
                TvChoice("CloudStream ${AppInfo.version}") {},
                TvChoice("TV mode: the remote's cursor, the Cinema look", enabled = false) {},
            ))
        }
    }
    // the cursor names a setting by its id ("iptv", "accent", ...): the items of the list are found by that id
    fun activate() {
        val item = items.firstOrNull { it.id == cursor.item } ?: return
        pick(item)
    }
    fun onMenuPress() {
        val item = items.firstOrNull { it.id == cursor.item } ?: return
        if (item.id == "tv") pick(item)
    }
    // a held OK is the Menu key only on the entry that has a menu (TV mode); on any other setting a held OK is a plain OK
    TvLayer(TvInput.PAGE, enabled = LocalTvPageActive.current && sub == null, longOk = { cursor.item == "tv" }) { press ->
        when (press.key) {
            TvKey.Up, TvKey.Down, TvKey.Left, TvKey.Right -> {
                val k = press.key.move!!
                if (cursor.move(k)) true
                else if (k == TvMove.Up && cursor.rowIndex == 0) { TvNav.focus(tvNavSelected()); true }
                else false
            }
            TvKey.Ok -> { activate(); true }
            TvKey.Menu -> { onMenuPress(); true }
            else -> false
        }
    }
    Box(Modifier.fillMaxSize()) {
        if (sub == "iptv") {
            // the hosted panel is driven by real Compose focus; Back comes here (or leaves a text box first) through its own layer
            TvIptvSettings(onBack = {
                sub = null
                val at = items.indexOfFirst { it.id == "iptv" }
                if (at >= 0) cursor.focus("set:$at", "iptv")
            })
        } else if (sub == "sync") {
            // same hosted-card pattern as IPTV: real Compose focus for the remote and the TV keyboard for text boxes
            TvSyncSettings(onBack = {
                sub = null
                val at = items.indexOfFirst { it.id == "sync" }
                if (at >= 0) cursor.focus("set:$at", "sync")
            })
        } else {
            TvSettingsContent(items, cursor, LocalTvPageActive.current, onPick = { cursor.focus(cursor.row ?: "set:0", it.id); pick(it) })
        }
    }
}

