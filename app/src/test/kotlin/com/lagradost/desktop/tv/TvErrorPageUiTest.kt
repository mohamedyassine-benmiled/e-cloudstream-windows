package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.tv.TvErrors
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.TvPageBody
import com.lagradost.desktop.ui.tv.TvShell
import com.lagradost.desktop.ui.tv.TvWindowRecovery
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A page of TV mode that fails while it is drawn (the window's exception handler reports it): the TV shell shows an error page with Reload
 * and Home instead of a dead page; the remote moves between them, Reload composes the page again (and calls its retry handler), Home goes
 * Home, and the keys keep working afterwards. The message shown is masked (no login in it).
 */
class TvErrorPageUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester
    private var retried = 0

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-error-page-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        Overlays.dialogs.clear()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        TvErrors.resetForTest()
        retried = 0
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
            Navigator.stack.add(Entry(Route.Settings()))
        }
    }

    @After
    fun tearDown() {
        TvErrors.resetForTest()
        TvMode.setForTest(false)
        TvOverlays.reset()
        TvInput.resetForTest()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
    }

    private fun flushEdt() {
        if (!EventQueue.isDispatchThread()) repeat(2) { EventQueue.invokeAndWait { } }
    }

    private fun frames(n: Int = 3) {
        repeat(n) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    private fun waitFor(timeoutMs: Long = 5_000L, what: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            flushEdt()
            frames(1)
            if (what()) return
            Thread.sleep(20)
        }
        assertTrue(what(), "timed out after ${timeoutMs}ms")
    }

    private fun start() {
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                val catch = remember { FocusRequester() }
                catcher = catch
                Box(
                    Modifier.requiredSize(960.dp, 540.dp).background(Fluent.colors.bg)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) },
                ) {
                    TvShell()
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-err-catcher"))
                }
            }
        }
        compose.waitForIdle()
        frames(3)
        compose.runOnIdle { runCatching { catcher.requestFocus() } }
        frames(2)
    }

    private fun press(key: Key) {
        compose.waitForIdle()
        clock += 400
        compose.onNodeWithTag("tv-err-catcher").performKeyInput { pressKey(key) }
        flushEdt()
        frames(2)
    }

    private fun hasTag(tag: String): Boolean = runCatching { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun hasText(text: String, substring: Boolean = false): Boolean = runCatching { compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun cursor(): String? = runCatching { (Navigator.current.uiState.peek("tv.cursor") as? TvCursor)?.let { "${it.row}/${it.item}" } }.getOrNull()
    private fun selectedError(): String? = listOf("reload", "home").firstOrNull { id ->
        compose.onAllNodesWithTag("tv-error-$id").fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Selected) == true
    }

    @Test
    fun aFailedPageShowsAnErrorPageReloadAndHomeWorkWithTheRemoteAndKeysStillWorkAfter() {
        start()
        waitFor { hasText("TV mode") }
        val removeRetry = Navigator.registerRetryHandler(Route.Settings()) { retried++ }
        try {
            // the page failed while it was drawn: the window's handler tells the TV shell (the message carries a login, which must not show)
            TvErrors.report(IllegalStateException("boom https://alice:hunter2@example.test/live/bob/secret/1.m3u8?username=bob&password=secret"))
            waitFor { hasTag("tv-error-page") }
            assertTrue(hasText("This page could not be shown"), "the error page says what happened")
            assertTrue(hasTag("tv-error-reload") && hasTag("tv-error-home"), "Reload and Home are there")
            assertFalse(hasText("hunter2", substring = true), "the login of a failed URL never shows on the error page")
            assertFalse(hasText("secret", substring = true), "the password of a failed URL never shows on the error page")
            assertFalse(hasText("TV mode"), "the failed page is replaced by the error page")
            assertEquals("reload", selectedError(), "the remote starts on Reload")

            // Right moves to Home and back to Reload; OK on Reload composes the page again and calls its retry handler
            press(Key.DirectionRight)
            assertEquals("home", selectedError(), "Right moves to Home")
            press(Key.DirectionLeft)
            assertEquals("reload", selectedError(), "Left moves back to Reload")
            press(Key.Enter)
            flushEdt()
            frames(3)
            waitFor { !hasTag("tv-error-page") && hasText("TV mode") }
            assertEquals(1, retried, "Reload calls the page's retry handler")
            assertTrue(TvErrors.current == null)

            // the keys still work on the page afterwards: Down moves the Settings cursor
            assertEquals("set:0/tv", cursor())
            press(Key.DirectionDown)
            assertEquals("set:1/accent", cursor(), "the remote moves on the page again after Reload")

            // a second failure: Home on the error page returns to the home page and clears the error
            TvErrors.report(IllegalStateException("another failure"))
            waitFor { hasTag("tv-error-page") }
            press(Key.DirectionRight)
            press(Key.Enter)
            flushEdt()
            frames(3)
            waitFor { Navigator.current.route is Route.Home }
            assertTrue(TvErrors.current == null, "leaving through Home clears the error")
            assertFalse(hasTag("tv-error-page"))
            // and the remote still drives the shell: Up reaches the navigation bar
            press(Key.DirectionUp)
            assertTrue(TvNav.focused, "Up on the home page reaches the navigation")
        } finally {
            removeRetry()
        }
    }

    @Test
    fun firstCompositionFailureRebuildsTheWindowAndReloadWorks() {
        recoverFromCompositionFailure(firstDraw = true)
    }

    @Test
    fun laterRecompositionFailureRebuildsTheWindowAndHomeWorks() {
        recoverFromCompositionFailure(firstDraw = false)
    }

    @OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
    private fun recoverFromCompositionFailure(firstDraw: Boolean) {
        val recovery = TvWindowRecovery()
        val crash = mutableStateOf(firstDraw)
        val entryId = Navigator.current.id
        val failure = IllegalStateException("fixture failed in Settings composition")
        val observed = mutableListOf<Throwable>()
        var disposed = 0
        var rendered = 0
        var scene: ImageComposeScene? = null
        var time = 0L

        fun frame() {
            compose.runOnIdle {
                checkNotNull(scene).render(time.also { time += 16_666_667 }).close()
            }
            flushEdt()
            compose.waitForIdle()
        }
        fun selected(tag: String): Boolean = compose.runOnIdle {
            checkNotNull(scene).semanticsOwners.any { owner ->
                owner.getAllSemanticsNodes(mergingEnabled = false).any { node ->
                    node.config.getOrNull(SemanticsProperties.TestTag) == tag &&
                        node.config.getOrNull(SemanticsProperties.Selected) == true
                }
            }
        }
        fun send(key: Key) {
            compose.runOnIdle {
                clock += 400
                val target = checkNotNull(scene)
                assertTrue(target.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown)))
                target.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
            }
            flushEdt()
            frame()
        }

        compose.setContent {
            recovery.WindowGeneration { generation ->
                DisposableEffect(Unit) {
                    val handler = recovery.handler(generation) { throw AssertionError("unexpected exhausted recovery", it) }
                    fun handle(error: Throwable) {
                        observed += error
                        handler.onException(error)
                    }
                    // Desktop's ComposeContainer hands recomposer coroutine failures to its window handler.
                    val exceptions = CoroutineExceptionHandler { _, error -> handle(error) }
                    val window = ImageComposeScene(960, 540, coroutineContext = Dispatchers.Unconfined + exceptions) {}
                    scene = window
                    try {
                        window.setContent {
                            FluentTheme {
                                val catcher = remember { FocusRequester() }
                                Box(Modifier.onPreviewKeyEvent(NativeKeys::onPreviewKey).onKeyEvent(NativeKeys::onKey)) {
                                    TvShell { entry ->
                                        if (entry.route is Route.Settings) {
                                            if (crash.value) throw failure
                                            SideEffect { rendered++ }
                                        }
                                        TvPageBody(entry)
                                    }
                                    Box(Modifier.size(1.dp).focusRequester(catcher).focusable())
                                }
                                SideEffect { catcher.requestFocus() }
                            }
                        }
                    } catch (e: Throwable) {
                        handle(e)
                    }
                    onDispose { window.close(); disposed++ }
                }
            }
        }
        if (!firstDraw) {
            frame()
            assertTrue(rendered > 0, "Settings was successfully composed before the failure")
            compose.runOnIdle { crash.value = true }
            frame()
        }
        flushEdt()
        frame()
        frame()
        assertTrue(generateSequence(observed.single()) { it.cause }.any { it === failure })
        assertEquals(1, recovery.generation)
        assertEquals(1, disposed, "the failed window scene was disposed")
        assertEquals(entryId, TvErrors.current?.entryId)
        assertTrue(selected("tv-error-reload"))

        if (firstDraw) {
            compose.runOnIdle { crash.value = false }
            send(Key.Enter)
            assertTrue(rendered > 0)
            assertEquals(entryId, Navigator.current.id)
        } else {
            send(Key.DirectionRight)
            assertTrue(selected("tv-error-home"))
            send(Key.Enter)
            assertTrue(Navigator.current.route is Route.Home)
        }
        assertEquals(null, TvErrors.current)
    }
}
