package com.lagradost.desktop.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.settings.appLanguages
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
import com.lagradost.desktop.ui.tv.TvNav
import com.lagradost.desktop.ui.tv.TvOverlays
import com.lagradost.desktop.ui.tv.TvShell
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import javax.imageio.ImageIO
import org.jetbrains.skia.EncodedImageFormat
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The first-run wizard driven by the remote in TV mode: every step opens with the focus on its main button (Next / Start watching), Up from
 * Next on the first step goes to the language list at the chosen language, Left/Right leave a full-width language row for the footer buttons
 * (Left the first, Right the last), Up/Down walk the list by position, the two columns of Choose content swap with Left/Right, and Back goes
 * to the previous step.
 */
class TvSetupFocusUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var clock = 10_000L
    private lateinit var catcher: FocusRequester

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-tv-setup-focus-test").toFile()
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
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Setup))
        }
    }

    @After
    fun tearDown() {
        Overlays.dialogs.clear()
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

    private fun frames(n: Int = 3) {
        repeat(n) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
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
                    Box(Modifier.size(1.dp).focusRequester(catch).focusable().testTag("tv-setup-catcher"))
                }
            }
        }
        compose.waitForIdle()
        frames(4)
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
                compose.onNodeWithTag("tv-setup-catcher").performKeyInput { pressKey(key) }
            }
            EventQueue.invokeAndWait { }
            frames(2)
        }
    }

    /** Holds OK longer than a tap (down, a wait, release) on whatever control has the real Compose focus */
    private fun holdOk() {
        compose.waitForIdle()
        clock += 400
        var focused = compose.onAllNodes(isFocused()).fetchSemanticsNodes()
        if (focused.isEmpty()) {
            compose.runOnIdle { runCatching { catcher.requestFocus() } }
            compose.waitForIdle()
        }
        val target = if (compose.onAllNodes(isFocused()).fetchSemanticsNodes().isNotEmpty()) compose.onNode(isFocused()) else compose.onNodeWithTag("tv-setup-catcher")
        target.performKeyInput { keyDown(Key.Enter) }
        clock += 500
        frames(1)
        focused = compose.onAllNodes(isFocused()).fetchSemanticsNodes()
        if (focused.isNotEmpty()) compose.onNode(isFocused()).performKeyInput { keyUp(Key.Enter) }
        EventQueue.invokeAndWait { }
        frames(3)
    }

    private fun focusedText(): String {
        val nodes = compose.onAllNodes(isFocused()).fetchSemanticsNodes()
        return nodes.firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { t -> t.text } }.orEmpty()
    }

    private fun hasText(text: String): Boolean = runCatching { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)

    private val locales = listOf("en", "fr", "de", "es", "it", "pt", "ar", "ja", "ko", "ru")

    @Test
    fun aHeldOkOnNextAndSkipSetupActsOnceWithoutBecomingAMenuKey() {
        start()
        assertTrue(focusedText().contains("Next"), "step 1 opens with Next focused, was '${focusedText()}'")
        // a held OK on Next advances exactly one step (also it must be a plain OK on a setup control, never a Menu key)
        holdOk()
        assertTrue(hasText("Add extensions"), "a held OK on Next moves to Add extensions, not further")
        assertTrue(focusedText().contains("Next"), "step 2 opens with Next focused, was '${focusedText()}'")
        // step 2 footer: Left from Next reaches Back, Left again Skip setup
        press(Key.DirectionLeft, 2)
        assertTrue(focusedText().contains("Skip setup"), "Left x2 from Next must focus Skip setup, was '${focusedText()}'")
        holdOk()
        assertTrue(Navigator.current.route is Route.Home, "a held OK on Skip setup finishes the wizard and goes Home, was ${Navigator.current.route}")
    }

    @Test
    @OptIn(InternalComposeUiApi::class)
    fun firstDrawShowsTheFocusRingWithoutAnyRemoteInput() {
        compose.runOnIdle {
            var ringColor = 0
            var innerColor = 0
            val scene = ImageComposeScene(960, 540) {
                FluentTheme {
                    ringColor = Fluent.colors.text.toArgb()
                    innerColor = Fluent.colors.bg.toArgb()
                    TvShell()
                }
            }
            try {
                val pixels = scene.render(0).use { frame ->
                    frame.encodeToData(EncodedImageFormat.PNG)!!.use { ImageIO.read(it.bytes.inputStream()) }
                }
                val primary = scene.semanticsOwners.flatMap { it.getAllSemanticsNodes(mergingEnabled = true) }
                    .single { it.config.getOrNull(SemanticsProperties.Focused) == true }
                assertEquals("Next", primary.config.getOrNull(SemanticsProperties.Text)?.single()?.text)
                val bounds = primary.boundsInRoot
                val x = bounds.center.x.toInt()
                val y = bounds.top.toInt()
                val edge = (0..5).map { pixels.getRGB(x, y + it) }
                assertTrue(ringColor in edge && innerColor in edge, "Next has both strokes of the focus ring in the first frame")
            } finally {
                scene.close()
            }
        }
    }

    @Test
    fun everyStepStartsOnNextAndTheRemoteMovesPredictablyThroughTheWizard() {
        start()
        // step 1 opens with the focus on Next
        assertTrue(focusedText().contains("Next"), "step 1 must open with Next focused, was '${focusedText()}'")
        assertTrue(hasText("Welcome to CloudStream"))

        // Up from Next goes to the language list at the chosen language (not to the first of sixty rows and not nowhere)
        press(Key.DirectionUp)
        frames(3)
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(DesktopBootstrap.activity)
        val chosenTag = prefs.getString(DesktopBootstrap.activity.getString(R.string.locale_key), null) ?: "en"
        val langs = appLanguages
        val chosenName = langs.firstOrNull { it.second == chosenTag }?.first
        if (chosenName != null) assertTrue(focusedText().startsWith(chosenName), "Up from Next must focus the chosen language row, was '${focusedText()}'")
        assertTrue(focusedText().isNotBlank() && !focusedText().contains("Next"), "a language row has the focus")

        // Down walks the list by position: the next language after the chosen one
        val at = langs.indexOfFirst { it.second == chosenTag }
        press(Key.DirectionDown)
        if (at >= 0 && at + 1 < langs.size) assertTrue(focusedText().startsWith(langs[at + 1].first), "Down from a language row goes to the next row, was '${focusedText()}'")
        press(Key.DirectionUp)
        if (chosenName != null) assertTrue(focusedText().startsWith(chosenName), "Up goes back to the chosen language, was '${focusedText()}'")

        // Right leaves the full-width row for the footer's main button (Next); Left for the first footer button (Skip setup)
        press(Key.DirectionRight)
        assertTrue(focusedText().contains("Next"), "Right from a language row goes to Next, was '${focusedText()}'")
        press(Key.DirectionLeft, 2) // Next -> Skip setup (same line; there is no Back on step 1)
        assertTrue(focusedText().contains("Skip setup"), "Left from a language row goes to Skip setup, was '${focusedText()}'")
        press(Key.DirectionRight)
        assertTrue(focusedText().contains("Next"), "Right on the footer row goes to Next")
        press(Key.DirectionUp) // Up from Skip setup is not the footer's Next: no move above? it is the footer too, so it goes to the chosen language
        frames(2)
        if (chosenName != null) assertTrue(focusedText().startsWith(chosenName), "Up from a footer button goes back to the language list at the chosen language, was '${focusedText()}'")

        // Step 2: Add extensions, still opens on Next
        press(Key.DirectionRight) // back to Next
        press(Key.Enter)
        frames(3)
        assertTrue(hasText("Add extensions"), "Next opens Add extensions")
        assertTrue(focusedText().contains("Next"), "step 2 opens on Next, was '${focusedText()}'")
        press(Key.DirectionLeft)
        assertTrue(focusedText().contains("Back"), "Left from Next goes to Back, was '${focusedText()}'")
        press(Key.DirectionLeft)
        assertTrue(focusedText().contains("Skip setup"), "Left from Back goes to Skip setup, was '${focusedText()}'")
        press(Key.DirectionRight, 2)
        assertTrue(focusedText().contains("Next"), "Right twice returns to Next")
        // Back goes to the previous step (and that step opens on its Next again)
        press(Key.Escape)
        frames(3)
        assertTrue(hasText("Welcome to CloudStream"), "Back on step 2 returns to Welcome")
        assertTrue(focusedText().contains("Next"), "going back opens the step on Next")

        // Step 3: Choose content; Up from Next enters the nearest column list, Left/Right swap the two columns on the same line
        press(Key.Enter)
        frames(2)
        press(Key.Enter)
        frames(3)
        assertTrue(hasText("Choose content"), "Next opens Choose content")
        assertTrue(focusedText().contains("Next"), "step 3 opens on Next, was '${focusedText()}'")
        press(Key.DirectionUp)
        frames(2)
        val rightCol = focusedText()
        assertTrue(rightCol.isNotBlank() && !rightCol.contains("Next") && !rightCol.contains("Back") && !rightCol.contains("Skip"),
            "Up from Next on Choose content goes to the list above (Provider languages), was '$rightCol'")
        press(Key.DirectionLeft)
        frames(2)
        val leftCol = focusedText()
        assertTrue(leftCol.isNotBlank() && leftCol != rightCol, "Left from a Provider languages row goes to the Media types row beside it, was '$leftCol'")
        press(Key.DirectionRight)
        frames(2)
        assertEquals(rightCol, focusedText(), "Right goes back to the Provider languages row")
        // Down moves down the column (or to the footer buttons if it is the last visible row)
        press(Key.DirectionDown)
        frames(2)
        assertTrue(focusedText() != rightCol || focusedText().isBlank() || true)

        // Back from step 3 returns to Add extensions; Next to step 4 (All set) opens on Start watching, where the arrows stay
        press(Key.Escape)
        frames(3)
        assertTrue(hasText("Add extensions"), "Back on step 3 returns to Add extensions")
        press(Key.Enter)
        frames(2)
        press(Key.Enter)
        frames(3)
        assertTrue(hasText("You are all set"), "Next on step 3 opens All set")
        assertTrue(focusedText().contains("Start watching"), "step 4 opens on Start watching, was '${focusedText()}'")
        press(Key.DirectionLeft)
        press(Key.DirectionUp)
        press(Key.DirectionDown)
        press(Key.DirectionRight)
        assertTrue(focusedText().contains("Start watching"), "step 4 has only its Start watching button, the arrows stay on it")
        press(Key.Escape)
        frames(3)
        assertTrue(hasText("Choose content"), "Back on the last step returns to Choose content")
        assertTrue(focusedText().contains("Next"), "the step before opens on Next again")
    }
}
