package com.lagradost.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.NativeLinks
import com.lagradost.desktop.sync.StartupResolution
import com.lagradost.desktop.sync.SyncLauncher
import androidx.compose.runtime.key
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.sync.StartupSyncLaunch
import com.lagradost.desktop.sync.StartupSyncPolicy
import com.lagradost.desktop.sync.SyncListResult
import com.lagradost.desktop.sync.SyncMessages
import com.lagradost.desktop.sync.SyncOpenEnd
import com.lagradost.desktop.sync.SyncProfile
import com.lagradost.desktop.sync.TestHandoffExit
import com.lagradost.desktop.sync.TestSyncLauncher
import com.lagradost.desktop.sync.testSyncEnvironment
import com.lagradost.desktop.tv.TvMode
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.shell.StartProfile
import com.lagradost.desktop.ui.shell.animatedAvatar
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Normal-startup Sync profile chooser UI: local app withheld until Default; synced selection confirms directly and uses id handoff; keyboard/D-pad/TV/AppImage. */
class StartupSyncChooserUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val mom = SyncProfile("p_mom123", "Mom", 53001)
    private val sameOne = SyncProfile("p_one123", "Same", 53002)
    private val sameTwo = SyncProfile("p_two456", "Same", 53003)
    private val optionName = SyncProfile("p_opt789", "--tv", 53004)

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("ecs-startup-sync-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        TvMode.setForTest(false)
        Overlays.dialogs.clear()
        InputMode.keyboard = false
        StartupResolution.app.resetForTest()
    }

    @After
    fun tearDown() {
        StartProfile.set(null)
        TvMode.setForTest(false)
        Overlays.dialogs.clear()
        NativeKeys.focusManager = null
        StartupSyncWindowState.chooserVisible = false
        InputMode.keyboard = false
        StartupResolution.app.resetForTest()
        NativeLinks.resetForTest()
        NativeLinks.isEngineReadyForTest = null
    }

    private fun waitFor(timeoutMs: Long = 3_000L, what: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            compose.waitForIdle()
            compose.mainClock.advanceTimeByFrame()
            if (what()) return
            Thread.sleep(10)
        }
        compose.waitForIdle()
        assertTrue(what(), "condition not reached within ${timeoutMs}ms")
    }

    private fun start(
        launcher: TestSyncLauncher,
        tv: Boolean = false,
        exit: TestHandoffExit = TestHandoffExit(),
        launch: StartupSyncLaunch = StartupSyncLaunch(),
        tvState: MutableState<Boolean>? = null,
    ): IntArray {
        val proceeded = intArrayOf(0)
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                Box(
                    Modifier.fillMaxSize().background(Fluent.colors.bg)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }
                        .onKeyEvent { NativeKeys.onKey(it) },
                ) {
                    StartupSyncHost(
                        modifier = Modifier.fillMaxSize(),
                        launcher = launcher,
                        launch = launch,
                        tv = tvState?.value ?: tv,
                        exit = exit,
                        currentPid = 4242L,
                        onProceed = { proceeded[0]++ },
                        content = { Box(Modifier.fillMaxSize().testTag("local-app")) },
                    )
                }
            }
        }
        compose.waitForIdle()
        return proceeded
    }

    private fun press(key: Key) {
        compose.waitForIdle()
        compose.onNode(isFocused()).performKeyInput { pressKey(key) }
        compose.waitForIdle()
    }

    @Test
    fun windowBlurClearsHeldActivationAndBackKeys() {
        val held = hashSetOf(Key.Enter, Key.Escape)
        clearHeldChooserKeysOnBlur(held)
        assertTrue(held.isEmpty(), "a later key-down after focus returns must not be mistaken for auto-repeat")
    }

    /** The chooser's own wiring: the window's focus loss, delivered to the real listener, forgets the held keys; disposing removes it */
    @Test
    fun theWindowsFocusLossReachesTheHeldKeysThroughTheChooserListener() {
        org.junit.Assume.assumeFalse("a window cannot be created on a headless machine", java.awt.GraphicsEnvironment.isHeadless())
        val frame = javax.swing.JFrame()
        try {
            val listenersBefore = frame.windowFocusListeners.size
            val held = hashSetOf(Key.Enter)
            val release = watchWindowBlurForHeldKeys(frame, held)
            assertEquals(listenersBefore + 1, frame.windowFocusListeners.size, "the chooser adds one focus listener to the window")

            // the toolkit is not running a focus change for an undisplayed frame, so the registered listeners get the event directly
            fun loseFocus() {
                val lost = java.awt.event.WindowEvent(frame, java.awt.event.WindowEvent.WINDOW_LOST_FOCUS)
                for (listener in frame.windowFocusListeners) listener.windowLostFocus(lost)
            }
            loseFocus()
            assertTrue(held.isEmpty(), "losing focus through the window's listener forgets the held keys")

            held += Key.Escape
            release()
            assertEquals(listenersBefore, frame.windowFocusListeners.size, "dispose removes the chooser's listener")
            assertTrue(held.isEmpty(), "dispose forgets the held keys as well")

            held += Key.Enter
            loseFocus()
            assertEquals(setOf(Key.Enter), held, "a removed listener no longer reacts to focus loss")
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun chooserOffersDefaultAndEverySyncedProfileWhileWithholdingLocalAppUntilDefaultIsChosen() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        launcher.listResult = SyncListResult.Success(listOf(mom, sameOne, sameTwo, optionName))
        val proceeded = start(launcher)
        waitFor { launcher.listCalls == 1 && runCatching { compose.onNodeWithTag("startup-sync-chooser").assertExists(); true }.getOrDefault(false) }
        compose.waitForIdle()

        compose.onNodeWithTag("startup-sync-default").assertIsDisplayed()
        compose.onNodeWithTag("startup-sync-profile-p_mom123").assertIsDisplayed()
        compose.onNodeWithTag("startup-sync-profile-p_one123").assertIsDisplayed()
        compose.onNodeWithTag("startup-sync-profile-p_two456").assertIsDisplayed()
        compose.onNodeWithTag("startup-sync-profile-p_opt789").assertIsDisplayed()
        compose.onNodeWithTag("local-app").assertDoesNotExist()
        assertEquals(0, proceeded[0], "the local engine/app is not opened before a choice")
        assertTrue(launcher.openCalls.isEmpty() && launcher.configureCalls == 0)
        // Duplicate labels stay distinguishable for users and assistive tech: each shows the first six characters of its ID, which differ.
        compose.onNodeWithText("Synced profile · ID p_one1 · its own data folder").assertExists()
        compose.onNodeWithText("Synced profile · ID p_two4 · its own data folder").assertExists()
        // The option-like display label is shown verbatim and selected by its row id, never parsed as a flag.
        compose.onNodeWithTag("startup-sync-profile-p_opt789").assertExists()

        compose.onNodeWithTag("startup-sync-default").performClick()
        waitFor { proceeded[0] == 1 }
        compose.onNodeWithTag("local-app").assertIsDisplayed()
        compose.onNodeWithTag("startup-sync-chooser").assertDoesNotExist()
        assertTrue(launcher.openCalls.isEmpty() && launcher.configureCalls == 0)
    }

    /** The same rule as the Android picker, so a synced profile has one picture on both */
    @Test
    fun everySyncedProfileKeepsTheCharacterItsIdPicksAndTheNinjaIsDefaults() {
        assertEquals("ninja", chooserAvatarId(null))
        assertEquals("robot", chooserAvatarId("p_cinema"))
        assertEquals("robot", animatedAvatar(chooserAvatarId("p_cinema"))?.id)
        assertEquals("robot", chooserAvatarId("p_mom123"))
        val synced = (0 until 500).map { chooserAvatarId("p_$it") }.toSet()
        assertEquals(setOf("astronaut", "cat", "robot", "wizard", "ghost", "alien", "samurai"), synced)
    }

    @Test
    fun savedOpenWithThisProfileLocalPreferenceDoesNotSuppressTheNormalLaunchChooser() {
        StartProfile.set(0)
        val launcher = TestSyncLauncher(testSyncEnvironment())
        launcher.listResult = SyncListResult.Success(listOf(mom))
        // The same plain-launch detection Main uses: no StartProfile preference is read or passed.
        val launch = StartupSyncPolicy.detect(
            env = emptyMap(),
            arguments = emptyList(),
            properties = emptyMap(),
            multiInstanceNumber = 1,
        )
        assertFalse(launch.explicitLocalTarget, "a saved local account preference is not an explicit local target")
        val proceeded = start(launcher, launch = launch)
        waitFor { launcher.listCalls == 1 }

        compose.onNodeWithTag("startup-sync-chooser").assertExists()
        compose.onNodeWithTag("startup-sync-profile-p_mom123").assertIsDisplayed()
        compose.onNodeWithTag("local-app").assertDoesNotExist()
        assertEquals(0, proceeded[0], "Default/local UI stays closed while the chooser is shown")

        compose.onNodeWithTag("startup-sync-default").performClick()
        waitFor { proceeded[0] == 1 }
        compose.onNodeWithTag("local-app").assertIsDisplayed()
        assertEquals(0, StartProfile.get(), "choosing Default leaves the saved local account preference for StartupNavigation")
    }

    @Test
    fun tvModeChangesAndRecompositionAfterDefaultNeverRepromptOrRequery() {
        val tvMode = mutableStateOf(false)
        val launcher = TestSyncLauncher(testSyncEnvironment())
        launcher.listResult = SyncListResult.Success(listOf(mom))
        val proceeded = start(launcher, tvState = tvMode)
        waitFor { launcher.listCalls == 1 }
        compose.onNodeWithTag("startup-sync-chooser").assertExists()

        // TV mode can change while the chooser is shown: same chooser, one launcher list query.
        compose.runOnIdle { tvMode.value = true }
        compose.waitForIdle()
        assertEquals(1, launcher.listCalls)
        compose.onNodeWithTag("startup-sync-chooser").assertExists()

        compose.onNodeWithTag("startup-sync-default").performClick()
        waitFor { proceeded[0] == 1 }
        compose.onNodeWithTag("local-app").assertIsDisplayed()

        // TV mode changes/recomposition after Default must not recreate the gate or re-prompt.
        compose.runOnIdle { tvMode.value = false }
        compose.waitForIdle()
        compose.runOnIdle { tvMode.value = true }
        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals(1, launcher.listCalls, "the launcher list is never queried again")
        assertEquals(1, proceeded[0], "the local app is not started a second time")
        compose.onNodeWithTag("local-app").assertIsDisplayed()
        compose.onNodeWithTag("startup-sync-chooser").assertDoesNotExist()
        assertTrue(launcher.openCalls.isEmpty() && launcher.configureCalls == 0)
    }

    @Test
    fun choosingSyncedProfileConfirmsDirectlyUsesIdAndNeverOpensLocalApp() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        launcher.listResult = SyncListResult.Success(listOf(sameOne, sameTwo, optionName))
        val exit = TestHandoffExit()
        val proceeded = start(launcher, exit = exit)
        waitFor { launcher.listCalls == 1 }

        compose.onNodeWithTag("startup-sync-profile-p_two456").performClick()
        waitFor { launcher.openCalls.size == 1 }
        val call = launcher.openCalls.single()
        assertEquals("p_two456", call.profileId)
        assertNull(call.profileName)
        assertFalse(call.tv)
        assertEquals(1, launcher.configureCalls)
        assertEquals(0, proceeded[0])
        compose.onNodeWithTag("local-app").assertDoesNotExist()
        compose.onNodeWithTag("startup-sync-busy").assertIsDisplayed()
        assertEquals(0, exit.requests, "nothing closes until the launcher reports ready")

        launcher.emitReady(call)
        waitFor { exit.writeProceedCalls == 1 }
        compose.onNodeWithTag("local-app").assertDoesNotExist()
        assertEquals(0, proceeded[0])
        assertEquals(true, exit.lastProceedResult)
        assertEquals(1, call.handle.proceedWrites)
    }

    @Test
    fun keyboardEnterAndTvDpadOkActivateTheFocusedProfile() {
        // Classic keyboard: initial focus lands on Default; Down reaches the synced row; Enter selects it.
        val launcher = TestSyncLauncher(testSyncEnvironment())
        launcher.listResult = SyncListResult.Success(listOf(mom))
        val proceeded = start(launcher)
        waitFor { launcher.listCalls == 1 }
        compose.onNodeWithTag("startup-sync-default").assertIsFocused()
        press(Key.DirectionDown)
        compose.onNodeWithTag("startup-sync-profile-p_mom123").assertIsFocused()
        press(Key.Enter)
        waitFor { launcher.openCalls.size == 1 }
        assertEquals("p_mom123", launcher.openCalls.single().profileId)
        assertFalse(launcher.openCalls.single().tv)
        assertEquals(0, proceeded[0])

        // TV: the same real-focus navigation with the remote's OK (DirectionCenter) and --tv handoff.
        TvMode.setForTest(true)
        val tvLauncher = TestSyncLauncher(testSyncEnvironment())
        tvLauncher.listResult = SyncListResult.Success(listOf(mom))
        val tvProceeded = intArrayOf(0)
        val exit = TestHandoffExit()
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                Box(
                    Modifier.fillMaxSize().background(Fluent.colors.bg)
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }
                        .onKeyEvent { NativeKeys.onKey(it) },
                ) {
                    StartupSyncHost(
                        modifier = Modifier.fillMaxSize(),
                        launcher = tvLauncher,
                        launch = StartupSyncLaunch(),
                        tv = true,
                        exit = exit,
                        currentPid = 4242L,
                        onProceed = { tvProceeded[0]++ },
                        content = { Box(Modifier.fillMaxSize().testTag("local-app")) },
                    )
                }
            }
        }
        compose.waitForIdle()
        waitFor { tvLauncher.listCalls == 1 }
        press(Key.DirectionDown)
        compose.onNodeWithTag("startup-sync-profile-p_mom123").assertIsFocused()
        press(Key.DirectionCenter)
        waitFor { tvLauncher.openCalls.size == 1 }
        val call = tvLauncher.openCalls.single()
        assertEquals("p_mom123", call.profileId)
        assertTrue(call.tv, "TV startup asks E-Cloudstream Sync for --tv")
        assertEquals(0, tvProceeded[0])
        compose.onNodeWithTag("local-app").assertDoesNotExist()
    }

    @Test
    fun appImageExplainsLimitationAndSyncedSelectionFailsSafelyThenDefaultStillWorks() {
        val env = testSyncEnvironment().copy(appImage = true)
        val launcher = TestSyncLauncher(env)
        launcher.listResult = SyncListResult.Success(listOf(mom))
        val exit = TestHandoffExit()
        val proceeded = start(launcher, exit = exit)
        waitFor { launcher.listCalls == 1 }
        compose.onNodeWithTag("startup-sync-appimage-note").assertIsDisplayed()
        compose.onNodeWithText(SyncMessages.APPIMAGE_NOTE).assertExists()

        compose.onNodeWithTag("startup-sync-profile-p_mom123").performClick()
        waitFor { runCatching { compose.onNodeWithTag("startup-sync-error").assertExists(); true }.getOrDefault(false) }
        compose.onNodeWithTag("startup-sync-error").assertIsDisplayed()
        assertEquals(0, launcher.configureCalls)
        assertTrue(launcher.openCalls.isEmpty())
        assertEquals(0, exit.requests)
        assertEquals(0, proceeded[0])
        compose.onNodeWithTag("local-app").assertDoesNotExist()

        compose.onNodeWithTag("startup-sync-default").performClick()
        waitFor { proceeded[0] == 1 }
        compose.onNodeWithTag("local-app").assertIsDisplayed()
    }

    private class Hosted {
        var proceeded = 0
        var quits = 0
        val notices = mutableListOf<String>()
        val generation = mutableStateOf(0)
    }

    /** The host inside a window generation, as NativeWindow composes it */
    private fun host(launcher: SyncLauncher, tv: Boolean = false): Hosted {
        val hosted = Hosted()
        compose.setContent {
            FluentTheme {
                val fm = LocalFocusManager.current
                SideEffect { NativeKeys.focusManager = fm }
                key(hosted.generation.value) {
                    Box(
                        Modifier.fillMaxSize().background(Fluent.colors.bg)
                            .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) }
                            .onKeyEvent { NativeKeys.onKey(it) },
                    ) {
                        StartupSyncHost(
                            modifier = Modifier.fillMaxSize(),
                            launcher = launcher,
                            launch = StartupSyncLaunch(),
                            tv = tv,
                            exit = TestHandoffExit(),
                            currentPid = 4242L,
                            onProceed = { hosted.proceeded++ },
                            onNotice = { hosted.notices += it },
                            onQuit = { hosted.quits++ },
                            content = { Box(Modifier.fillMaxSize().testTag("local-app")) },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        return hosted
    }

    private fun shown(tag: String) = runCatching { compose.onNodeWithTag(tag).assertExists(); true }.getOrDefault(false)

    private fun focused(tag: String) = runCatching { compose.onNodeWithTag(tag).assertIsFocused(); true }.getOrDefault(false)

    private fun offering(vararg profiles: SyncProfile) = TestSyncLauncher(testSyncEnvironment()).apply {
        listResult = SyncListResult.Success(profiles.toList())
    }

    @Test
    fun aRebuiltWindowGoesStraightBackToTheAppWithoutQueryingOrPromptingAgain() {
        val launcher = offering(mom)
        val hosted = host(launcher)
        waitFor { shown("startup-sync-chooser") }
        compose.onNodeWithTag("startup-sync-default").performClick()
        waitFor { hosted.proceeded == 1 }

        // TV error recovery: the window generation changes and everything in the window is composed again
        compose.runOnIdle { hosted.generation.value++ }
        waitFor { shown("local-app") }
        compose.onNodeWithTag("startup-sync-chooser").assertDoesNotExist()
        compose.onNodeWithTag("startup-sync-checking").assertDoesNotExist()
        assertEquals(1, launcher.listCalls, "the launcher is not asked again")
        assertEquals(1, hosted.proceeded, "the engine is not started again")
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test
    fun keysMouseBackAndDropsDoNotReachTheAppBehindWhileCheckingOrChoosing() {
        val release = java.util.concurrent.CountDownLatch(1)
        val fake = offering(mom)
        val launcher = object : SyncLauncher by fake {
            override fun listProfilesAtStartup(): SyncListResult {
                release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                return fake.listProfiles()
            }
        }
        var backs = 0
        fun assertBlocked(phase: String) {
            compose.runOnIdle {
                com.lagradost.desktop.onMouseBack { backs++ }
                assertFalse(DropOpen.accepting(), "a drop is refused while $phase")
            }
            assertEquals(0, backs, "mouse Back is ignored while $phase")
        }
        val hosted = host(launcher)
        waitFor { shown("startup-sync-checking") }
        assertBlocked("checking")
        val route = com.lagradost.desktop.core.Navigator.current.route
        for (key in listOf(Key.F11, Key.Escape, Key.Enter, Key.DirectionDown, Key.Two)) {
            val event = androidx.compose.ui.input.key.KeyEvent(key = key, type = androidx.compose.ui.input.key.KeyEventType.KeyDown, isCtrlPressed = key == Key.Two)
            assertTrue(NativeKeys.onPreviewKey(event), "$key is swallowed while checking")
            assertFalse(NativeKeys.onKey(event))
        }
        assertEquals(route, com.lagradost.desktop.core.Navigator.current.route)

        release.countDown()
        waitFor { shown("startup-sync-chooser") }
        assertBlocked("choosing")

        compose.onNodeWithTag("startup-sync-default").performClick()
        waitFor { hosted.proceeded == 1 }
        compose.runOnIdle {
            com.lagradost.desktop.onMouseBack { backs++ }
            assertTrue(DropOpen.accepting())
        }
        assertEquals(1, backs, "after Default the mouse Back button works again")
    }

    @Test
    fun aLinkReceivedWhileChoosingIsAnnouncedInTheChooser() {
        val hosted = host(offering(mom))
        waitFor { shown("startup-sync-chooser") }
        compose.onNodeWithTag("startup-sync-link-held").assertDoesNotExist()
        NativeLinks.isEngineReadyForTest = { false }
        compose.runOnIdle { NativeLinks.open("cloudstreamrepo://example.invalid/repo.json") }
        waitFor { shown("startup-sync-link-held") }
        compose.onNodeWithText(SyncMessages.LINK_HELD).assertExists()
        assertEquals(0, hosted.proceeded)
    }

    @Test
    fun aFailedListOpensDefaultAndSaysSo() {
        val launcher = TestSyncLauncher(testSyncEnvironment()).apply { listResult = SyncListResult.Failure("TIMEOUT") }
        val hosted = host(launcher)
        waitFor { hosted.proceeded == 1 }
        compose.onNodeWithTag("local-app").assertIsDisplayed()
        assertEquals(listOf(SyncMessages.STARTUP_LIST_FAILED), hosted.notices)
    }

    @Test
    fun aFailedHandoffReturnsFocusToThatProfileAndAHeldOkDoesNotChooseAgain() {
        val launcher = offering(mom, sameOne)
        val hosted = host(launcher, tv = true)
        waitFor { focused("startup-sync-default") }
        press(Key.DirectionDown)
        waitFor { focused("startup-sync-profile-p_mom123") }

        compose.onNode(isFocused()).performKeyInput { keyDown(Key.DirectionCenter) }
        waitFor { launcher.openCalls.size == 1 }
        launcher.emitOpenEnd(SyncOpenEnd(1, "OFFLINE"))
        waitFor { shown("startup-sync-error") && focused("startup-sync-profile-p_mom123") }

        // still held: the key repeats
        compose.onNode(isFocused()).performKeyInput { advanceEventTime(2_000) }
        compose.waitForIdle()
        assertEquals(1, launcher.openCalls.size, "a held OK does not start the same profile again")
        assertEquals(0, hosted.proceeded, "nor does it open Default")

        compose.onNode(isFocused()).performKeyInput { keyUp(Key.DirectionCenter) }
        press(Key.DirectionCenter)
        waitFor { launcher.openCalls.size == 2 }
        assertEquals("p_mom123", launcher.openCalls.last().profileId)
    }

    @Test
    fun backAsksToQuitWithStayFocusedAndOnlyQuitCloses() {
        TvMode.setForTest(true)
        val hosted = host(offering(mom), tv = true)
        waitFor { focused("startup-sync-default") }
        press(Key.DirectionDown)
        waitFor { focused("startup-sync-profile-p_mom123") }

        press(Key.Escape)
        waitFor { focused("startup-sync-quit-stay") }
        compose.onNodeWithTag("startup-sync-quit-confirm").assertExists()
        press(Key.DirectionCenter)
        waitFor { focused("startup-sync-profile-p_mom123") }
        assertEquals(0, hosted.quits, "OK on the default answer stays")

        press(Key.Back)
        waitFor { focused("startup-sync-quit-stay") }
        press(Key.Back)
        waitFor { focused("startup-sync-profile-p_mom123") }

        press(Key.Backspace)
        waitFor { focused("startup-sync-quit-stay") }
        press(Key.DirectionDown)
        waitFor { focused("startup-sync-quit") }
        press(Key.DirectionCenter)
        assertEquals(1, hosted.quits)
        assertEquals(0, hosted.proceeded)
    }

    @Test
    fun failedHandoffShowsErrorAndKeepsChooserUsableWithoutOpeningLocalApp() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        launcher.listResult = SyncListResult.Success(listOf(mom))
        val exit = TestHandoffExit()
        val proceeded = start(launcher, exit = exit)
        waitFor { launcher.listCalls == 1 }
        compose.onNodeWithTag("startup-sync-profile-p_mom123").performClick()
        waitFor { launcher.openCalls.size == 1 }
        launcher.emitOpenEnd(SyncOpenEnd(1, "OFFLINE"))
        waitFor { runCatching { compose.onNodeWithTag("startup-sync-error").assertExists(); true }.getOrDefault(false) }
        compose.onNodeWithTag("startup-sync-error").assertIsDisplayed()
        assertEquals(0, proceeded[0])
        assertEquals(0, exit.requests)
        compose.onNodeWithTag("local-app").assertDoesNotExist()
        compose.onNodeWithTag("startup-sync-default").assertExists()
        compose.onNodeWithTag("startup-sync-profile-p_mom123").performClick()
        waitFor { launcher.openCalls.size == 2 }
        assertEquals("p_mom123", launcher.openCalls.last().profileId)
    }
}
