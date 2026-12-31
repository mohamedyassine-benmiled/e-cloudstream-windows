package com.lagradost.desktop.tv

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
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.input.PasswordVisualTransformation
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
import com.lagradost.desktop.ui.fluent.TextBox
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlay
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.TvShell
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Typing on the phone through the bridge's local socket, into the real TV keyboard of TV mode (the Search page and a password box of an
 * app dialog) with the real remote keys: the open keyboard registers its focus (label, current text, password flag, action), the phone's
 * text replaces the text in the TV keyboard at once shown the same way (passwords masked), the remote keeps working and sends its new text
 * back without an echo loop, the phone's Enter/Search/Done does what the Done key does, closing sends focus:false, a restarting bridge
 * is reconnected with the focus sent again and its hint shows only while it is connected. A bridge that is not there is quiet and the
 * keyboard works from the remote alone. Text and passwords are never logged.
 */
class TvPhoneTypingUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester
    private lateinit var bridge: TvFakeBridge
    private lateinit var client: TvBridgeClient
    private val logs = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-phone-typing-test").toFile()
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
        bridge = TvFakeBridge()
        client = TvBridgeClient(
            socketPath = { "/fake/gtvbridge.sock" },
            transport = { bridge.open() },
            exists = { bridge.exists },
            main = { r -> EventQueue.invokeLater(r) },
            log = { logs += it },
            initialBackoffMs = 20,
            maxBackoffMs = 80,
        )
        TvPhoneBridge.installForTest(client)
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
    }

    @After
    fun tearDown() {
        TvPhoneBridge.installForTest(null)
        client.close()
        EventQueue.invokeAndWait { Overlays.dialogs.clear() }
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

    private fun obj(line: String): JsonObject = Json.parseToJsonElement(line).jsonObject
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content
    private fun JsonObject.bool(k: String) = this[k]?.jsonPrimitive?.boolean

    private fun flushEdt() {
        if (!EventQueue.isDispatchThread()) repeat(2) { EventQueue.invokeAndWait { } }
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
        flushEdt()
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            routes.forEach { Navigator.stack.add(Entry(it)) }
        }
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
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-phone-catcher"))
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
                compose.onNodeWithTag("tv-phone-catcher").performKeyInput { pressKey(key) }
            }
            flushEdt()
            frames(2)
        }
    }

    private fun hasText(text: String): Boolean = runCatching { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun hasTag(tag: String): Boolean = runCatching { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun hasTextContaining(text: String): Boolean = runCatching { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    private fun peekCursor(): TvCursor? = Navigator.current.uiState.peek("tv.cursor") as? TvCursor
    private fun entryValue(key: String): String? =
        (Navigator.current.uiState.peek(key) as? androidx.compose.runtime.MutableState<*>)?.value as? String
    private fun query(): String? = entryValue("tvsearch:query")
    private fun submitted(): String? = entryValue("tvsearch:submitted")
    private fun keyboardText(): String = compose.onAllNodesWithTag("tv-keyboard-text").fetchSemanticsNodes().firstOrNull()
        ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    private fun fieldValues(): List<String> = compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes()
        .map { it.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty() }
    private fun isTextFieldFocused(): Boolean {
        val focused = compose.onAllNodes(isFocused()).fetchSemanticsNodes().map { it.id }.toSet()
        return compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().any { it.id in focused }
    }

    @Test
    fun theSearchKeyboardTakesThePhonesTextAndActionSendsRemoteTypingBackAndFollowsABridgeRestart() {
        // no bridge at first: nothing is attempted, no hint, and the remote alone types into the keyboard
        bridge.exists = false
        startShell(Route.Search())
        waitFor { hasText("Search") && peekCursor()?.row == "field" }
        press(Key.Enter)
        waitFor { TvOverlays.current is TvOverlay.Keyboard }
        assertTrue(hasTag("tv-keyboard"))
        Thread.sleep(120)
        frames(2)
        assertEquals(0, bridge.opened.get(), "without a socket file nothing is opened")
        assertFalse(hasTag("tv-keyboard-phone"), "without a connected bridge the keyboard offers no phone hint")
        assertFalse(hasText("You can type on your phone"))
        // the remote types while the bridge is missing: the keyboard works as always
        press(Key.Enter)
        waitFor { keyboardText() == "q" }
        assertNull(bridge.connectionOrNull(50), "still no connection")

        // the bridge starts: the app connects and sends the focus of the open keyboard with the text it holds now
        bridge.exists = true
        val c1 = bridge.awaitConnection(3_000)
        val focus = obj(c1.next())
        assertEquals(true, focus.bool("focus"))
        assertEquals("Search", focus.str("label"))
        assertEquals("q", focus.str("value"), "the focus carries the text already typed with the remote")
        assertEquals(false, focus.bool("password"))
        assertEquals("search", focus.str("action"), "the Search page's keyboard has the search action")
        waitFor { hasTag("tv-keyboard-phone") && hasText("You can type on your phone") }

        // the phone types: the whole text replaces the keyboard's text at once and the search field behind follows
        c1.send("""{"text":"dune"}""")
        waitFor { keyboardText() == "dune" }
        waitFor { query() == "dune" }
        assertNull(c1.poll(200), "applying the phone's text does not echo a value back (no loop)")

        // the remote is still usable while the phone types: OK on the focused key ('q') adds a letter and the new whole text goes to the phone
        press(Key.Enter)
        waitFor { keyboardText() == "duneq" }
        assertEquals("duneq", obj(c1.next()).str("value"), "what the remote typed goes back as the whole new text")
        waitFor { query() == "duneq" }

        // the phone types again: the text is replaced, nothing goes back
        c1.send("""{"text":"dune part two"}""")
        waitFor { keyboardText() == "dune part two" }
        assertNull(c1.poll(200), "no echo for the phone's text")

        // the bridge restarts while the keyboard is open: the hint goes away, the app reconnects with back-off and sends its focus again
        // with the text the keyboard holds now
        c1.endFromBridge()
        waitFor { !hasTag("tv-keyboard-phone") }
        val c2 = bridge.awaitConnection(3_000)
        val focus2 = obj(c2.next())
        assertEquals(true, focus2.bool("focus"))
        assertEquals("Search", focus2.str("label"))
        assertEquals("dune part two", focus2.str("value"), "after the reconnect the focus carries the current text")
        assertEquals("search", focus2.str("action"))
        waitFor { hasTag("tv-keyboard-phone") }

        // the phone's Search does what the Done/Search key does: the keyboard closes, the query is submitted and searched
        c2.send("""{"action":true}""")
        waitFor { TvOverlays.current == null }
        assertEquals("dune part two", query(), "the query stays in the field")
        waitFor { submitted() == "dune part two" }
        // closing told the bridge the focus left and closed the socket
        assertEquals(false, obj(c2.next()).bool("focus"), "closing the keyboard sends focus:false")
        waitFor { c2.closedByApp }
        assertFalse(hasTag("tv-keyboard-phone"))
        assertTrue(logs.none { it.contains("dune") }, "typed text is never logged: $logs")
    }

    @Test
    fun aPasswordKeyboardMasksThePhonesTextNeverLogsItAndThePhoneDoneFinishesTheBox() {
        startShell(Route.Home)
        waitFor { hasText("CloudStream") || hasTextContaining("No source") || hasTag("tv-home-rows") }
        EventQueue.invokeAndWait {
            Overlays.dialogs.add(Overlays.Dialog(title = "Sign in", close = "Cancel", width = 420.dp) { _ ->
                var secret by remember { mutableStateOf("") }
                TextBox(
                    secret, { secret = it }, Modifier.fillMaxWidth(), placeholder = "Password",
                    visualTransformation = PasswordVisualTransformation(),
                )
            })
        }
        waitFor { Overlays.dialogs.isNotEmpty() && isTextFieldFocused() }
        // OK on the password box opens the TV keyboard as a hidden field
        press(Key.Enter)
        waitFor { TvOverlays.current is TvOverlay.Keyboard }
        val c = bridge.awaitConnection(3_000)
        val focus = obj(c.next())
        assertEquals(true, focus.bool("focus"))
        assertEquals("Password", focus.str("label"))
        assertEquals(true, focus.bool("password"), "the bridge is told this is a password box")
        assertEquals("", focus.str("value"), "the blank password box starts empty")
        assertEquals("done", focus.str("action"))
        waitFor { hasTag("tv-keyboard-phone") }

        // the phone types: the TV keyboard shows one dot per character, not the text
        c.send("""{"text":"s3cret"}""")
        val masked = TvKeyboardModel("s3cret").display(true)
        waitFor { keyboardText() == masked }
        assertFalse(keyboardText().contains("s3cret"), "the password is masked in the TV keyboard")
        assertFalse(keyboardText().contains("s"), "no letter of the password is shown")

        // the remote keeps working: OK on the focused key ('q') appends a character, the mask grows and the bridge gets the new whole text
        press(Key.Enter)
        waitFor { keyboardText() == TvKeyboardModel("s3cretq").display(true) }
        assertNull(c.poll(200), "the remote's password edit stays in the app")

        // the phone's Done finishes the box: the keyboard closes, the dialog's field holds the text (masked), the focus returns to the box
        c.send("""{"action":true}""")
        waitFor { TvOverlays.current == null }
        waitFor { fieldValues().any { it == TvKeyboardModel("s3cretq").display(true) } }
        assertEquals(false, obj(c.next()).bool("focus"), "closing sends focus:false")
        waitFor { c.closedByApp }
        assertEquals(1, Overlays.dialogs.size, "the dialog stays open with the value in its box")
        assertTrue(logs.none { it.contains("s3cret") }, "the password and the typed text never reach a log: $logs")
    }

    @Test
    fun thePhoneTextInTheKeyboardIsShownUnmaskedInANormalBoxAndRemoteTypingAddsToIt() {
        startShell(Route.Home)
        waitFor { hasText("CloudStream") || hasTextContaining("No source") || hasTag("tv-home-rows") }
        EventQueue.invokeAndWait {
            Overlays.dialogs.add(Overlays.Dialog(title = "Rename", close = "Cancel", width = 420.dp) { _ ->
                var name by remember { mutableStateOf("") }
                TextBox(name, { name = it }, Modifier.fillMaxWidth(), placeholder = "Name")
            })
        }
        waitFor { Overlays.dialogs.isNotEmpty() && isTextFieldFocused() }
        press(Key.Enter)
        waitFor { TvOverlays.current is TvOverlay.Keyboard }
        val c = bridge.awaitConnection(3_000)
        val focus = obj(c.next())
        assertEquals("Name", focus.str("label"))
        assertEquals(false, focus.bool("password"))
        assertEquals("done", focus.str("action"))
        // phone text shows as it is typed (not masked)
        c.send("""{"text":"Living room"}""")
        waitFor { keyboardText() == "Living room" }
        // phone Backspace/delete arrives as the new whole text; the keyboard follows
        c.send("""{"text":"Living roo"}""")
        waitFor { keyboardText() == "Living roo" }
        // the remote adds to the phone's text: OK on 'q' gives "Living rooq", which goes back to the bridge
        press(Key.Enter)
        waitFor { keyboardText() == "Living rooq" }
        assertEquals("Living rooq", obj(c.next()).str("value"))
        // Done on TV (the remote): Backspace is far away; the keyboard's own Done is reached with arrows: Down x3 to the actions row,
        // then Right x6 to Done (the last action), OK
        press(Key.DirectionDown, 3)
        press(Key.DirectionRight, 6)
        press(Key.Enter)
        waitFor { TvOverlays.current == null }
        waitFor { fieldValues().any { it == "Living rooq" } }
        assertEquals(false, obj(c.next()).bool("focus"))
        waitFor { c.closedByApp }
        assertTrue(logs.none { it.contains("Living") }, "typed text never reaches a log: $logs")
    }
}
