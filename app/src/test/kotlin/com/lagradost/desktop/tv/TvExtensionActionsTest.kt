package com.lagradost.desktop.tv

import android.content.Context
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.screens.extensions.ALL_REPOS
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.desktop.ui.tv.TV_EXT_INSTALLED
import com.lagradost.desktop.ui.tv.TvExtPrimary
import com.lagradost.desktop.ui.tv.openTvExtensionSettings
import com.lagradost.desktop.ui.tv.tvExtensionPrimary
import com.lagradost.desktop.ui.tv.tvExtensionTabs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The actions of TV mode's Extensions page: the tabs, what OK does on a card, and opening an extension's settings (its sign-in form) */
class TvExtensionActionsTest {
    /** An extension loaded in the app that registered a settings dialog, as AniKoto registers its sign-in form */
    private class SettingsPlugin(private val onOpen: (Context) -> Unit) : Plugin() {
        init { openSettings = { ctx -> onOpen(ctx) } }
    }

    private class FailingPlugin : Plugin() {
        init { openSettings = { error("settings failed") } }
    }

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = java.nio.file.Files.createTempDirectory("cs3d-tv-ext-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        ctx = DesktopBootstrap.activity
    }

    @After
    fun tearDown() {
        // nothing global was changed
    }

    private fun tabs() = tvExtensionTabs(listOf(RepositoryData("Repo A", "https://a.test/repo.json"), RepositoryData("  ", "https://b.test/repo.json")))

    @Test
    fun theTabsAreInstalledAllRepositoriesAndEachConfiguredRepository() {
        val tabs = tabs()
        assertEquals(listOf(TV_EXT_INSTALLED, ALL_REPOS, "https://a.test/repo.json", "https://b.test/repo.json"), tabs.map { it.id })
        assertEquals(listOf("Installed", "All repositories", "Repo A", "https://b.test/repo.json"), tabs.map { it.label }, "a repository without a name shows its address")
    }

    @Test
    fun okOnACardInstallsOpensSettingsOrRemoves() {
        // not installed: OK installs it (settings count only once the extension is there)
        assertEquals(TvExtPrimary.Install, tvExtensionPrimary(downloaded = false, hasSettings = false))
        assertEquals(TvExtPrimary.Install, tvExtensionPrimary(downloaded = false, hasSettings = true))
        // installed with settings: OK opens the settings (sign in)
        assertEquals(TvExtPrimary.Settings, tvExtensionPrimary(downloaded = true, hasSettings = true))
        // installed without settings: OK removes it; installing & removing is in the menu of every card
        assertEquals(TvExtPrimary.Uninstall, tvExtensionPrimary(downloaded = true, hasSettings = false))
    }

    @Test
    fun okOnAnInstalledExtensionOpensItsOwnSettingsDialogLikeAniKotosSignIn() {
        var opened = 0
        val plugin = SettingsPlugin { opened++ }
        var lookedUp: String? = null
        val toasts = ArrayList<String>()
        val ok = openTvExtensionSettings(
            hasSettings = true, url = "https://anikoto.test/plugin.cs3", sandboxedPath = null, ctx = ctx, scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            findInstance = { path -> lookedUp = path; plugin },
            openSandboxed = { _, _ -> error("the settings are in the app, not sandboxed") },
            toast = { m, _ -> toasts += m },
        )
        assertTrue(ok)
        assertEquals("https://anikoto.test/plugin.cs3", lookedUp)
        assertEquals(1, opened, "the plugin's own openSettings dialog must be what opens")
        assertTrue(toasts.isEmpty())
    }

    @Test
    fun anExtensionWithOnlySandboxedSettingsUsesTheSandboxedDialog() {
        var sandboxedPath: String? = null
        val toasts = ArrayList<String>()
        val ok = openTvExtensionSettings(
            hasSettings = true, url = "https://ext.test/p.cs3", sandboxedPath = "/sandbox/p.cs3", ctx = ctx, scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            findInstance = { null },
            openSandboxed = { _, p -> sandboxedPath = p; true },
            toast = { m, _ -> toasts += m },
        )
        assertTrue(ok)
        assertEquals("/sandbox/p.cs3", sandboxedPath)
        assertTrue(toasts.isEmpty())
    }

    @Test
    fun aSandboxedDialogThatCouldNotOpenSaysSo() {
        val toasts = ArrayList<String>()
        openTvExtensionSettings(
            hasSettings = true, url = "https://ext.test/p.cs3", sandboxedPath = "/sandbox/p.cs3", ctx = ctx, scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            findInstance = { null }, openSandboxed = { _, _ -> false }, toast = { m, _ -> toasts += m },
        )
        assertEquals(listOf("Could not open the settings of this extension"), toasts)
    }

    @Test
    fun anExtensionWithoutSettingsSaysSoAndOpensNothing() {
        var called = false
        val toasts = ArrayList<String>()
        val ok = openTvExtensionSettings(
            hasSettings = false, url = "https://ext.test/p.cs3", sandboxedPath = null, ctx = ctx, scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            findInstance = { error("must not be looked up") }, openSandboxed = { _, _ -> called = true; true }, toast = { m, _ -> toasts += m },
        )
        assertFalse(ok)
        assertFalse(called)
        assertEquals(listOf("This extension has no settings"), toasts)
    }

    @Test
    fun aSettingsDialogThatThrowsIsReported() {
        val toasts = ArrayList<Pair<String, Boolean>>()
        val ok = openTvExtensionSettings(
            hasSettings = true, url = "https://ext.test/p.cs3", sandboxedPath = null, ctx = ctx, scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            findInstance = { FailingPlugin() }, openSandboxed = { _, _ -> false }, toast = { m, e -> toasts.add(m to e) },
        )
        assertFalse(ok)
        assertEquals(listOf("Could not open settings" to true), toasts)
    }
}
