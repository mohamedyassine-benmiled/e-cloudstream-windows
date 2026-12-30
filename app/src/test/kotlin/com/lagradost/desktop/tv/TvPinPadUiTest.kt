package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.shell.PinPad
import com.lagradost.desktop.ui.shell.tvPinKeyLabel
import com.lagradost.desktop.ui.shell.tvPinPadLines
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlays
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The PIN pad of TV mode (the lock, a PIN question): the arrows of a remote move on its digits, OK types, Delete, Cancel and Other work */
class TvPinPadUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private var done: String? = null
    private var cancelled = false
    private var other = false

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-pin-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        clock = 10_000L
        TvInput.resetForTest { clock }
        TvOverlays.reset()
        TvNav.reset()
        InputMode.keyboard = false
        TvMode.setForTest(true)
        done = null
        cancelled = false
        other = false
    }

    @After
    fun tearDown() {
        TvMode.setForTest(false)
        TvInput.resetForTest()
        TvOverlays.reset()
        TvNav.reset()
        NativeKeys.focusManager = null
        InputMode.keyboard = false
    }

    private fun start(expected: String?) {
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                Box(
                    Modifier.fillMaxSize().background(Fluent.colors.bg)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }.onKeyEvent { NativeKeys.onKey(it) },
                    contentAlignment = Alignment.Center,
                ) {
                    PinPad(expected, onDone = { done = it }, onCancel = { cancelled = true }, otherLabel = "Other profile", onOther = { other = true })
                }
            }
        }
        compose.waitForIdle()
        repeat(3) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
    }

    private fun press(keys: List<Key>) {
        compose.waitForIdle()
        for (key in keys) {
            clock += 400
            compose.onNodeWithTag("tv-pin-pad").performKeyInput { pressKey(key) }
            compose.waitForIdle()
        }
    }

    private fun press(key: Key) = press(listOf(key))

    @Test
    fun theRemoteMovesOnTheDigitsAndEntersThePin() {
        start("1234")
        compose.onNodeWithTag("tv-pin-pad").assertIsFocused()
        // 1 is focused: OK, Right OK, Right OK, Down (to 6) Left Left (to 4) OK -> 1234 entered
        press(listOf(Key.Enter))
        press(listOf(Key.DirectionRight, Key.Enter))
        press(listOf(Key.DirectionRight, Key.Enter))
        press(listOf(Key.DirectionDown, Key.DirectionLeft, Key.DirectionLeft, Key.Enter))
        repeat(3) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
        assertEquals("1234", done, "the four digits picked with the arrows and OK must be the PIN")
        assertTrue(!cancelled && !other)
    }

    @Test
    fun aWrongPinSaysSoAndDeleteCorrectsWhileTheArrowsOnTheKeyboardStillType() {
        start("1234")
        // four times 1 with OK: wrong
        press(listOf(Key.Enter, Key.Enter, Key.Enter, Key.Enter))
        repeat(3) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
        compose.onNodeWithText("Wrong PIN, try again").assertExists()
        assertEquals(null, done)
        // typing on a real keyboard works too: 1 2, Backspace deletes the 2
        press(listOf(Key.One, Key.Two, Key.Backspace))
        // and the pad's Delete key as well: from 1 (row 1, column 0) Down x3 to the actions row (on Delete, column 0), OK deletes the 1
        press(listOf(Key.DirectionDown, Key.DirectionDown, Key.DirectionDown, Key.Enter))
        // now nothing is typed: OK on the pad's Delete does nothing, then 1 2 3 4 with the keyboard completes
        press(listOf(Key.One, Key.Two, Key.Three, Key.Four))
        repeat(3) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
        assertEquals("1234", done, "the correct PIN after a wrong one must be accepted")
    }

    @Test
    fun cancelAndOtherProfileAreKeysOfThePad() {
        start("1234")
        // 1 is focused: Down x3 to the actions row (Delete), Right Right to Cancel, OK
        press(listOf(Key.DirectionDown, Key.DirectionDown, Key.DirectionDown, Key.DirectionRight, Key.DirectionRight, Key.Enter))
        assertTrue(cancelled, "OK on Cancel must cancel the PIN question")
        assertEquals(null, done)
        // and Other profile: Down x3, Right x3, Down (to the extra row), OK
        press(listOf(Key.DirectionDown, Key.DirectionDown, Key.DirectionDown, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight, Key.DirectionDown, Key.Enter))
        assertTrue(other, "OK on Other profile must open the profile picker / another profile")
    }

    @Test
    fun thePadLinesAndLabelsAreFixed() {
        val lines = tvPinPadLines(other = true)
        assertEquals(listOf("pin:1", "pin:2", "pin:3", "pin:actions", "pin:extra"), lines.map { it.key })
        assertEquals(listOf("1", "2", "3"), lines[0].items)
        assertEquals(listOf("delete", "0", "cancel"), lines[3].items)
        assertEquals("Other profile", tvPinKeyLabel("other", "Other profile"))
        assertEquals("Delete", tvPinKeyLabel("delete", null))
        assertEquals(4, tvPinPadLines(other = false).size)
    }
}
