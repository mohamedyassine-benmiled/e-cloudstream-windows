package com.lagradost.desktop.tv

import android.app.Dialog
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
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
import com.lagradost.desktop.ui.AndroidViewFocus
import com.lagradost.desktop.ui.DesktopUiHost
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.TextBox
import com.lagradost.desktop.ui.shell.PinLock
import com.lagradost.desktop.ui.tv.TvFocus
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlay
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.TvShell
import com.lagradost.desktop.ui.tv.TvTextInputBridge
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.awt.EventQueue
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * One rule, every place a text box or key pad opens over the TV page: while the TV keyboard is open it is the only receiver of the remote's
 * arrows, OK and Back. The page or dialog below never moves, OK types on the keyboard, Back closes the keyboard only, and the control that
 * opened it is the focused one again afterwards. Runs over the first-run wizard, the IPTV panel, Extensions > Add repository, an app dialog,
 * an extension dialog (Android views), the lock screen's PIN pad and Search, with the real key routing of the window.
 */
@RunWith(Parameterized::class)
class TvKeyboardHostsUiTest(private val host: Host) {
    enum class Host { SETUP, IPTV, EXT_ADD_REPO, APP_DIALOG, EXTENSION_DIALOG, LOCK, SEARCH }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun hosts(): List<Array<Any>> = Host.entries.map { arrayOf<Any>(it) }
    }

    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester
    private lateinit var oldHost: com.lagradost.desktop.runtime.UiHost
    private var extDialog: Dialog? = null
    private lateinit var extField: EditText
    private var pinAnswer: String? = "unset"

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-kb-hosts-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        oldHost = AndroidRuntime.host
        AndroidRuntime.host = DesktopUiHost()
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        Overlays.dialogs.clear()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        pinAnswer = "unset"
        PinLock.covered = false
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
    }

    @After
    fun tearDown() {
        EventQueue.invokeAndWait {
            runCatching { extDialog?.dismiss() }
            DesktopUiHost.androidDialogs.toList().forEach { runCatching { it.dismiss() } }
        }
        Overlays.dialogs.clear()
        PinLock.covered = false
        TvMode.setForTest(false)
        TvOverlays.reset()
        TvInput.resetForTest()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
        AndroidRuntime.host = oldHost
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
    }

    private fun flushEdt() {
        if (!EventQueue.isDispatchThread()) repeat(2) { EventQueue.invokeAndWait { } }
    }

    private fun setStack(vararg routes: Route) {
        flushEdt()
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            routes.forEach { Navigator.stack.add(Entry(it)) }
        }
    }

    private fun frames(n: Int = 3) {
        repeat(n) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    private fun waitFor(timeoutMs: Long = 6_000L, what: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            flushEdt()
            frames(1)
            if (what()) return
            Thread.sleep(20)
        }
        assertTrue(what(), "timed out after ${timeoutMs}ms")
    }

    private fun startShell(vararg routes: Route) {
        setStack(*routes)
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
                    TvTextInputBridge()
                    TvShell()
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-kb-catcher"))
                }
            }
        }
        compose.waitForIdle()
        frames(3)
        if (compose.onAllNodes(isFocused()).fetchSemanticsNodes().isEmpty()) compose.runOnIdle { runCatching { catcher.requestFocus() } }
        frames(2)
    }

    private fun press(key: Key, times: Int = 1) {
        repeat(times) {
            compose.waitForIdle()
            clock += 400
            val focused = compose.onAllNodes(isFocused()).fetchSemanticsNodes()
            if (focused.isNotEmpty()) compose.onNode(isFocused()).performKeyInput { pressKey(key) }
            else {
                compose.runOnIdle { runCatching { catcher.requestFocus() } }
                compose.waitForIdle()
                compose.onNodeWithTag("tv-kb-catcher").performKeyInput { pressKey(key) }
            }
            flushEdt()
            frames(2)
        }
    }

    private fun hasText(text: String): Boolean = runCatching { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun hasTag(tag: String): Boolean = runCatching { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun selectedKey(id: String) {
        compose.onNodeWithTag("tv-key-$id").assertIsSelected()
    }
    private fun keyboardText(): String = compose.onAllNodesWithTag("tv-keyboard-text").fetchSemanticsNodes().firstOrNull()
        ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    private fun isTextFieldFocused(): Boolean {
        val focused = compose.onAllNodes(isFocused()).fetchSemanticsNodes().map { it.id }.toSet()
        return compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().any { it.id in focused }
    }

    /** What lies behind the keyboard: the route and its pages, the cursor of a TV page, the real focus and bounds of a control, open dialogs */
    private fun behind(): String {
        val route = "route=${Navigator.current.route::class.simpleName}#${Navigator.stack.size}"
        if (host == Host.LOCK) {
            val cur = Navigator.current.uiState.peek("tv.cursor") as? TvCursor
            return "$route covered=${PinLock.covered} cursor=${cur?.row}/${cur?.item}"
        }
        val focused = compose.onAllNodes(isFocused()).fetchSemanticsNodes().joinToString("|") { n ->
            val text = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
            val edit = n.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
            "f[$text;$edit]"
        }
        val bounds = TvFocus.focusedBounds()?.let { "${it.left.toInt()},${it.top.toInt()},${it.right.toInt()},${it.bottom.toInt()}" }.orEmpty()
        val cur = Navigator.current.uiState.peek("tv.cursor") as? TvCursor
        val query = (Navigator.current.uiState.peek("tvsearch:query") as? String).orEmpty()
        val decor = AndroidViewFocus.topDialogDecor()
        val androidFocus = decor?.let { d -> AndroidViewFocus.focusableViews(d).indexOfFirst { it.isFocused() } } ?: -1
        return "$route dialogs=${Overlays.dialogs.size} android=${DesktopUiHost.androidDialogs.size} focus=$focused bounds=$bounds tv=${TvFocus.hasFocus()} tif=${InputMode.textInputFocused} cursor=${cur?.row}/${cur?.item} query=$query av=$androidFocus"
    }

    /** Gets to the text box (or the lock's PIN pad) that opens the TV keyboard, with the remote */
    private fun prepare() {
        when (host) {
            Host.SETUP -> {
                startShell(Route.Setup)
                waitFor { hasText("Welcome to CloudStream") }
                press(Key.Enter) // Next: step 2 Add extensions
                waitFor { hasText("Add extensions") }
                frames(3)
                var up = 0
                while (!isTextFieldFocused() && up++ < 8) press(Key.DirectionUp)
                assertTrue(isTextFieldFocused(), "Up from Next on Add extensions must reach the repository URL box")
            }
            Host.IPTV -> {
                startShell(Route.Settings())
                waitFor { hasText("TV mode") }
                press(Key.DirectionDown, 8)
                press(Key.Enter)
                waitFor { hasTag("tv-iptv-back") && InputMode.textInputFocused }
            }
            Host.EXT_ADD_REPO -> {
                startShell(Route.Extensions)
                waitFor { hasText("Extensions") && hasTag("tv-ext-tab") }
                press(Key.DirectionDown)
                var right = 0
                while (peekCursor()?.item != "addrepo" && right++ < 4) press(Key.DirectionRight)
                assertEquals("addrepo", peekCursor()?.item, "the Add repository action must have the cursor")
            }
            Host.APP_DIALOG -> {
                startShell(Route.Home)
                waitFor { hasText("CloudStream") || hasTextContaining("No source") || hasText("Open Settings") || hasTag("tv-home-rows") }
                EventQueue.invokeAndWait {
                    Overlays.dialogs.add(Overlays.Dialog(title = "Rename", close = "Cancel", width = 420.dp) { _ ->
                        var name by remember { mutableStateOf("") }
                        TextBox(name, { name = it }, Modifier.fillMaxWidth(), placeholder = "Name")
                    })
                }
                waitFor { Overlays.dialogs.isNotEmpty() && isTextFieldFocused() }
            }
            Host.EXTENSION_DIALOG -> {
                startShell(Route.Home)
                waitFor { hasText("CloudStream") || hasTextContaining("No source") || hasText("Open Settings") || hasTag("tv-home-rows") }
                val ctx = DesktopBootstrap.activity
                EventQueue.invokeAndWait {
                    val box = LinearLayout(ctx)
                    box.setOrientation(LinearLayout.VERTICAL)
                    box.setPadding(32, 32, 32, 32)
                    extField = EditText(ctx).apply { setHint("User name"); setSingleLine(true) }
                    val button = Button(ctx).apply { setText("Sign in") }
                    val full = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    box.addView(extField, full)
                    box.addView(button, full)
                    val d = Dialog(ctx)
                    d.setContentView(box)
                    d.show()
                    extDialog = d
                }
                EventQueue.invokeAndWait { }
                waitFor { extField.isFocused() }
            }
            Host.LOCK -> {
                startShell(Route.Settings())
                waitFor { hasText("TV mode") }
                frames(2)
                PinLock.covered = true
                frames(2)
                EventQueue.invokeAndWait { PinLock.ask("Enter PIN", expected = "1234") { pinAnswer = it } }
                waitFor { Overlays.dialogs.isNotEmpty() && hasTag("tv-pin-pad") && hasTag("tv-pin-dot-empty-0") }
                frames(2)
            }
            Host.SEARCH -> {
                startShell(Route.Search())
                waitFor { hasText("Search") && peekCursor()?.row == "field" }
            }
        }
    }

    private fun peekCursor(): TvCursor? = Navigator.current.uiState.peek("tv.cursor") as? TvCursor

    private fun hasTextContaining(text: String): Boolean = runCatching { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)

    @Test
    fun theTvKeyboardIsTheOnlyReceiverOfTheRemoteOnEveryHost() {
        prepare()
        if (host == Host.LOCK) {
            // the PIN pad: arrows move on its own digits and OK types into the PIN, the page behind keeps its cursor and stays locked
            val before = behind()
            assertFalse(hasTag("tv-pin-dot-filled-0"))
            press(Key.Enter)
            assertTrue(hasTag("tv-pin-dot-filled-0"), "OK on the PIN pad types a digit")
            press(Key.DirectionRight, 2)
            press(Key.DirectionDown)
            press(Key.DirectionLeft)
            press(Key.DirectionUp)
            assertEquals(before, behind(), "the page behind the PIN pad must not move")
            assertTrue(TvOverlays.current == null)
            // Back closes the PIN question only: the profile stays locked and the page is still Settings
            press(Key.Escape)
            frames(3)
            assertTrue(Overlays.dialogs.isEmpty(), "Back closes the PIN pad dialog")
            assertEquals(null, pinAnswer, "Back cancels the PIN question")
            assertTrue(PinLock.covered, "closing the PIN pad leaves the profile locked")
            assertEquals("Settings", Navigator.current.route::class.simpleName)
            return
        }

        val before = behind()
        // OK on the text box opens the TV keyboard
        press(Key.Enter)
        waitFor { TvOverlays.current is TvOverlay.Keyboard }
        assertTrue(hasTag("tv-keyboard"), "the TV keyboard is shown")
        assertEquals("", keyboardText())
        assertEquals(before, behind(), "opening the TV keyboard must not move anything behind it")

        // the arrows move on the keyboard only; the cursor starts on 'q' (row k1, first key) and wraps around the row's ends:
        // Left from 'q' wraps to 'p' (the last key), Left from 'p' moves on to 'o', Right returns to 'p', Right from 'p' wraps to 'q',
        // Up/Down keep the column (to the digit row '1' and back)
        for ((key, expected) in listOf(
            Key.DirectionLeft to "p",
            Key.DirectionLeft to "o",
            Key.DirectionRight to "p",
            Key.DirectionRight to "q",
            Key.DirectionUp to "1",
            Key.DirectionDown to "q",
        )) {
            press(key)
            selectedKey(expected)
            assertTrue(TvOverlays.current is TvOverlay.Keyboard, "arrow $key must leave the keyboard open")
            assertEquals(before, behind(), "arrow $key must not move the page behind the keyboard (host $host)")
            assertEquals("", keyboardText(), "an arrow types nothing on the keyboard")
        }
        // OK types on the keyboard (the cursor is back on 'q')
        press(Key.Enter)
        assertEquals("q", keyboardText(), "OK on a key of the TV keyboard types its letter")
        assertEquals(before, behind(), "typing on the keyboard must not move anything behind it")
        press(Key.DirectionRight, 2)
        press(Key.Enter)
        assertEquals("qe", keyboardText(), "Right moves on the keyboard and OK types")
        assertEquals(before, behind())

        // Back closes the keyboard only: the page / dialog below is still there and the same control has the focus again
        press(Key.Escape)
        frames(3)
        assertNull(TvOverlays.current, "Back closes the TV keyboard")
        assertFalse(hasTag("tv-keyboard"), "the keyboard is gone")
        assertEquals(before, behind(), "Back closes the keyboard only: nothing behind it moved or closed (host $host)")
        if (host == Host.APP_DIALOG) assertEquals(1, Overlays.dialogs.size, "the app dialog stays open under the keyboard")
        if (host == Host.EXTENSION_DIALOG) assertTrue(extDialog?.isShowing() == true, "the extension dialog stays open under the keyboard")
    }
}
