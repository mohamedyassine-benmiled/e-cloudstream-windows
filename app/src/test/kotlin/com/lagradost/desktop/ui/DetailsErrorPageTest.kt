package com.lagradost.desktop.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.iptv.IptvPlaylist
import com.lagradost.desktop.iptv.IptvPlaylists
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.screens.details.FailurePage
import java.io.File
import org.junit.Rule
import org.junit.Test

/** Finding 9: the details error page must not offer the browser for an address that holds an IPTV login */
class DetailsErrorPageTest {
    @get:Rule
    val compose = createComposeRule()

    private fun ensureBootstrapped() {
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
            val dir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir
            else File.createTempFile("details-error-test", "").also { it.delete(); it.mkdirs(); it.deleteOnExit() }
            DesktopBootstrap.init(dir)
        }
    }

    @Test
    fun errorPageOffersTheBrowserForOrdinaryAddressesOnly() {
        ensureBootstrapped()
        IptvPlaylists.load()
        val guard = IptvPlaylist("error-page-guard", "Guard", "http://127.0.0.1:9", "guardUser1", "guardPass1")
        IptvPlaylists.playlists.add(guard)
        try {
            var route by mutableStateOf(
                Route.Details(url = "http://127.0.0.1:9/live/guardUser1/guardPass1/101.m3u8", apiName = "Guard", name = "News 24"),
            )
            compose.setContent {
                FluentTheme {
                    Box(Modifier.fillMaxSize()) {
                        FailurePage(route, "The server did not answer.", {})
                    }
                }
            }
            compose.waitForIdle()
            // an address holding the login of the saved source is never handed to the browser (or to a share link)
            compose.onNodeWithText("Open in browser").assertDoesNotExist()
            compose.onNodeWithText("Try again").assertExists()
            compose.onNodeWithText("Back").assertExists()

            // an ordinary title's address on another host is still openable
            compose.runOnIdle {
                route = Route.Details(url = "https://example.com/series/breaking-bad/season-1/3", apiName = "Some extension", name = "Breaking Bad")
            }
            compose.waitForIdle()
            compose.onNodeWithText("Open in browser").assertExists()
        } finally {
            IptvPlaylists.playlists.remove(guard)
        }
    }
}
