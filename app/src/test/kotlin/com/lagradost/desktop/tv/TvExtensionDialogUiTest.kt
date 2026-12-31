package com.lagradost.desktop.tv

import android.app.Dialog
import android.text.InputType
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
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
import com.lagradost.desktop.ui.DesktopUiHost
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlay
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.TvShell
import com.lagradost.desktop.ui.tv.TvTextInputBridge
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
 * An extension's sign-in dialog (Android views drawn by the runtime: two text fields, a password field, a check box and a button) driven
 * only by the remote in TV mode: the first field takes the focus when the dialog opens, OK opens the TV keyboard, Done puts the text into
 * the field and gives it the focus back, Down moves to the next field, the password opens the masked keyboard, the check box toggles and the
 * button is pressed with OK.
 */
class TvExtensionDialogUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester
    private var dialog: Dialog? = null
    private lateinit var user: EditText
    private lateinit var pass: EditText
    private lateinit var remember: CheckBox
    private lateinit var signIn: Button
    private var signInClicks = 0
    private lateinit var oldHost: com.lagradost.desktop.runtime.UiHost

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-ext-dialog-test").toFile()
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
        signInClicks = 0
        oldHost = AndroidRuntime.host
        AndroidRuntime.host = DesktopUiHost()
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
    }

    @After
    fun tearDown() {
        EventQueue.invokeAndWait {
            runCatching { dialog?.dismiss() }
            DesktopUiHost.androidDialogs.toList().forEach { runCatching { it.dismiss() } }
        }
        TvMode.setForTest(false)
        TvOverlays.reset()
        TvInput.resetForTest()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
        AndroidRuntime.host = oldHost
    }

    private fun frames(n: Int = 3) {
        repeat(n) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
    }

    private fun waitFor(timeoutMs: Long = 5_000L, what: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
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
                    TvTextInputBridge()
                    TvShell()
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-ext-catcher"))
                }
            }
        }
        compose.waitForIdle()
        frames(3)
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
                compose.onNodeWithTag("tv-ext-catcher").performKeyInput { pressKey(key) }
            }
            EventQueue.invokeAndWait { }
            frames(2)
        }
    }

    private fun showLoginDialog() {
        val ctx = DesktopBootstrap.activity
        EventQueue.invokeAndWait {
            val box = LinearLayout(ctx)
            box.setOrientation(LinearLayout.VERTICAL)
            box.setPadding(32, 32, 32, 32)
            user = EditText(ctx).apply { setHint("User name"); setSingleLine(true) }
            pass = EditText(ctx).apply { setHint("Password"); setSingleLine(true); setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD) }
            remember = CheckBox(ctx).apply { setText("Remember me") }
            signIn = Button(ctx).apply { setText("Sign in"); setOnClickListener { signInClicks++ } }
            val full = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            box.addView(user, full)
            box.addView(pass, full)
            box.addView(remember, full)
            box.addView(signIn, full)
            val d = Dialog(ctx)
            d.setContentView(box)
            d.show()
            dialog = d
        }
        EventQueue.invokeAndWait { }
    }

    /** The keys of the TV keyboard from the start position (q, row 1 column 0) to type letters and digits on the letter page */
    private class Keyboard {
        var row = 1
        var col = 0
        val keys = ArrayList<Key>()
        fun tap(targetRow: Int, targetCol: Int) {
            while (row < targetRow) { keys += Key.DirectionDown; row++ }
            while (row > targetRow) { keys += Key.DirectionUp; row-- }
            if (targetCol > col) repeat(targetCol - col) { keys += Key.DirectionRight; col++ }
            else if (targetCol < col) repeat(col - targetCol) { keys += Key.DirectionLeft; col-- }
            keys += Key.Enter
        }
        /** Down to the actions row, then Right to action [col] (0 shift, 1 symbols, 2 space, 3 delete, 4 clear, 5 cancel, 6 done), OK */
        fun action(col: Int) {
            while (row < 3) { keys += Key.DirectionDown; row++ }
            keys += Key.DirectionDown; row = 4
            repeat(col) { keys += Key.DirectionRight }
            keys += Key.Enter
        }
        fun type(text: String) {
            val letters = TvKeyboardKeys.letters
            for (ch in text) {
                val r = letters.indexOfFirst { ch.toString() in it }
                val c = letters[r].indexOf(ch.toString())
                tap(r, c)
            }
        }
        fun done() = action(6)
    }

    private fun typeOnKeyboard(text: String) {
        val kb = Keyboard()
        kb.type(text)
        kb.done()
        kb.keys.forEach { press(it) }
        frames(3)
    }

    @Test
    fun remoteFocusVisitsAClickableAndroidRowAndOpensASpinner() {
        start()
        val ctx = DesktopBootstrap.activity
        lateinit var before: Button
        lateinit var row: LinearLayout
        lateinit var spinner: Spinner
        lateinit var after: Button
        var rowClicks = 0
        EventQueue.invokeAndWait {
            val content = LinearLayout(ctx).apply { setOrientation(LinearLayout.VERTICAL) }
            before = Button(ctx).apply { setText("Before") }
            row = LinearLayout(ctx).apply {
                addView(TextView(ctx).apply { setText("A clickable Android row"); setMinimumHeight(48) })
                setOnClickListener { rowClicks++ }
            }
            spinner = Spinner(ctx).apply {
                setAdapter(ArrayAdapter(ctx, android.R.layout.simple_spinner_item, listOf("First choice", "Other choice")))
            }
            after = Button(ctx).apply { setText("After") }
            for (view in listOf(before, row, spinner, after)) {
                content.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            dialog = Dialog(ctx).apply { setContentView(content); show() }
        }
        waitFor { before.isFocused() }
        press(Key.DirectionDown)
        waitFor { row.isFocused() }
        press(Key.Enter)
        assertEquals(1, rowClicks)
        press(Key.DirectionDown)
        waitFor { spinner.isFocused() }
        press(Key.DirectionDown)
        waitFor { after.isFocused() }
        press(Key.DirectionUp)
        waitFor { spinner.isFocused() }
        // The menu items are Android TextViews drawn inside the dropdown, so they have no Compose text
        // semantics; the dropdown itself is a Compose popup with two clickable menu rows.
        val clickablesBefore = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().size
        press(Key.Enter)
        waitFor { compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().size == clickablesBefore + 2 }
    }

    @Test
    fun anExtensionLoginFormIsCompletedWithTheRemoteOnly() {
        start()
        showLoginDialog()
        // the dialog opens with the first field focused (no mouse click): OK opens the TV keyboard for it
        waitFor { user.isFocused() }
        waitFor { compose.onAllNodesWithTag("tv-dialog").fetchSemanticsNodes().isNotEmpty() || DesktopUiHost.androidDialogs.isNotEmpty() }
        assertFalse(pass.isFocused() || remember.isFocused() || signIn.isFocused())

        press(Key.Enter)
        frames(3)
        assertTrue(TvOverlays.current is TvOverlay.Keyboard, "OK on the focused field must open the TV keyboard, was ${TvOverlays.current}")
        assertFalse((TvOverlays.current as TvOverlay.Keyboard).password)
        typeOnKeyboard("alice")
        assertTrue(TvOverlays.current == null, "Done closes the keyboard")
        assertEquals("alice", user.getText().toString(), "what was typed on the TV keyboard is in the field")
        waitFor { user.isFocused() }

        // Down moves to the next field; OK opens the masked keyboard; Done puts the password in
        press(Key.DirectionDown)
        waitFor { pass.isFocused() }
        press(Key.Enter)
        frames(3)
        val overlay = TvOverlays.current
        assertTrue(overlay is TvOverlay.Keyboard && overlay.password, "the password field opens the masked TV keyboard, was $overlay")
        typeOnKeyboard("pw12")
        assertTrue(TvOverlays.current == null)
        assertEquals("pw12", pass.getText().toString())
        waitFor { pass.isFocused() }

        // Down to the check box: OK toggles it with the remote
        press(Key.DirectionDown)
        waitFor { remember.isFocused() }
        assertFalse(remember.isChecked())
        press(Key.Enter)
        frames(2)
        assertTrue(remember.isChecked(), "OK on the focused check box must toggle it")

        // Down to the button: OK presses it
        press(Key.DirectionDown)
        waitFor { signIn.isFocused() }
        press(Key.Enter)
        frames(2)
        assertEquals(1, signInClicks, "OK on the focused button must press it")
        assertTrue(dialog?.isShowing() == true)

        // Left/Right never leave the dialog: from the fields they go to the controls below, from the button they stay inside
        press(Key.DirectionRight)
        frames(2)
        assertTrue(listOf(user, pass, remember, signIn).any { it.isFocused() }, "the focus stays inside the dialog")
        press(Key.DirectionLeft)
        press(Key.DirectionUp)
        frames(2)
        assertTrue(listOf(user, pass, remember, signIn).any { it.isFocused() }, "the focus stays inside the dialog after more arrows")

        // Back closes the dialog and the keys still work on the page afterwards
        press(Key.Escape)
        frames(3)
        assertTrue(dialog?.isShowing() == false, "Back closes the extension dialog")
        assertTrue(DesktopUiHost.androidDialogs.isEmpty())
    }
}
