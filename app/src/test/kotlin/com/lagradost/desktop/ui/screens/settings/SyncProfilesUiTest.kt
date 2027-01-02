package com.lagradost.desktop.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.sync.SyncConnectEvent
import com.lagradost.desktop.sync.SyncListResult
import com.lagradost.desktop.sync.SyncMessages
import com.lagradost.desktop.sync.SyncOpenEnd
import com.lagradost.desktop.sync.SyncProfile
import com.lagradost.desktop.sync.SyncProfilesController
import com.lagradost.desktop.sync.TestHandoffExit
import com.lagradost.desktop.sync.TestSyncLauncher
import com.lagradost.desktop.sync.testSyncController
import com.lagradost.desktop.sync.testSyncEnvironment
import com.lagradost.desktop.tv.TvMode
import com.lagradost.desktop.ui.fluent.DialogLayer
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.Overlays
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Settings > Sync profiles as the desktop page shows it: owner page address with Copy and Open,
 * short code, check number, graceful Cancel, the explicit "Close and switch to <profile>"
 * confirmation, and failures that leave the app open.
 */
class SyncProfilesUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val controllers = mutableListOf<SyncProfilesController>()
    private val mom = SyncProfile("p_mom123", "Mom", 53001)
    private val dad = SyncProfile("p_dad456", "Dad", 53002)

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("ecs-sync-ui-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
        TvMode.setForTest(false)
        Overlays.dialogs.clear()
    }

    @After
    fun tearDown() {
        controllers.forEach { it.onLeaving() }
        controllers.clear()
        Overlays.dialogs.clear()
        TvMode.setForTest(false)
    }

    private fun settle() {
        repeat(3) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
    }

    private fun show(
        launcher: TestSyncLauncher,
        copied: MutableList<String> = mutableListOf(),
        opened: MutableList<String> = mutableListOf(),
        copyOk: Boolean = true,
        openOk: Boolean = true,
        exit: TestHandoffExit = TestHandoffExit(),
    ): SyncProfilesController {
        val controller = testSyncController(launcher, exit, currentPid = 4242L).also { controllers += it }
        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxWidth().height(900.dp).background(Fluent.colors.bg)) {
                    Box(Modifier.fillMaxWidth().height(900.dp).verticalScroll(rememberScrollState()).padding(20.dp)) {
                        SyncProfilesCards(
                            controller = controller,
                            tv = false,
                            copyText = { copied += it; copyOk },
                            openUrl = { opened += it; openOk },
                        )
                    }
                    DialogLayer()
                }
            }
        }
        compose.waitForIdle()
        return controller
    }

    private fun serverField() = compose.onAllNodes(hasSetTextAction()).onFirst()
    private fun codeField() = compose.onAllNodes(hasSetTextAction()).onLast()
    private fun editableField(index: Int): String =
        compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes()[index].config
            .let { it.getOrNull(SemanticsProperties.EditableText)?.text ?: "" }

    @Test
    fun ownerPageAddressCanBeCopiedAndOpenedAndPairingCanBeCancelledGracefully() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        launcher.listResult = SyncListResult.Success(listOf(mom, dad))
        val copied = mutableListOf<String>()
        val opened = mutableListOf<String>()
        val controller = show(launcher, copied, opened)

        assertEquals(1, launcher.listCalls)
        compose.onNodeWithText("Mom").assertIsDisplayed()
        compose.onNodeWithText("Dad").assertIsDisplayed()
        compose.onNodeWithText("Default is never synced or changed", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("sync-owner-hint").assertTextEquals(
            "On a phone or PC, open the owner page, sign in and choose Add device. Pick one profile, all profiles, or create a new one for this device. Then enter the server address and the short code shown there.",
        )
        compose.onNodeWithTag("sync-connect").assertIsNotEnabled()

        // An address that is not a bare host[:port] explains itself and keeps Connect off.
        serverField().performTextInput("http://192.168.50.10")
        compose.waitForIdle()
        compose.onNodeWithTag("sync-server-hint").assertIsDisplayed()
        compose.onNodeWithTag("sync-connect").assertIsNotEnabled()

        // A pasted https address is accepted; the owner page is shown as https://host:port.
        serverField().performTextReplacement("https://192.168.50.10:8444/")
        compose.waitForIdle()
        compose.onNodeWithTag("sync-browser-url").assertTextEquals("https://192.168.50.10:8444")
        compose.onNodeWithTag("sync-copy-url").performClick()
        compose.onNodeWithTag("sync-open-url").performClick()
        compose.waitForIdle()
        assertEquals(listOf("https://192.168.50.10:8444"), copied)
        assertEquals(listOf("https://192.168.50.10:8444"), opened)

        compose.onNodeWithTag("sync-connect").assertIsNotEnabled()
        codeField().performTextInput("ABCD-EFGH")
        compose.waitForIdle()
        compose.onNodeWithTag("sync-connect").assertIsEnabled()
        compose.onNodeWithTag("sync-connect").performClick()
        compose.waitForIdle()

        val call = launcher.connectCalls.single()
        assertEquals("192.168.50.10", call.target.host)
        assertEquals(8444, call.target.port)
        assertEquals("ABCD-EFGH", call.code, "the code is handed to the launcher for stdin, not shown in the UI")
        compose.onNodeWithTag("sync-connect").assertIsNotEnabled()
        compose.onNodeWithTag("sync-cancel").assertIsDisplayed()

        compose.runOnIdle { launcher.emitConnect(call, SyncConnectEvent.CheckNumber("012345")) }
        compose.runOnIdle { launcher.emitConnect(call, SyncConnectEvent.Waiting) }
        compose.waitForIdle()
        compose.onNodeWithTag("sync-check-number").assertTextEquals("012 345")
        compose.onNodeWithText("Waiting for approval…").assertIsDisplayed()
        compose.onNodeWithText("Type this number on the owner page", substring = true).assertIsDisplayed()

        // Cancel asks the launcher to cancel and waits for its terminal answer; nothing is killed immediately.
        compose.onNodeWithTag("sync-cancel").performClick()
        compose.waitForIdle()
        assertEquals(1, call.handle?.cancelRequests)
        assertFalse(call.handle?.killed ?: true)
        compose.onNodeWithTag("sync-cancel").assertTextEquals("Cancelling pairing…")
        compose.onNodeWithTag("sync-cancel-status").assertTextEquals("Cancelling pairing…")
        compose.onNodeWithTag("sync-check-number").assertTextEquals("012 345")
        assertEquals("ABCD-EFGH", controller.codeInput, "the code is cleared only once the cancel is final")

        compose.runOnIdle { launcher.emitConnect(call, SyncConnectEvent.Error("CANCELLED")) }
        compose.waitForIdle()
        compose.onNodeWithTag("sync-pair-message").assertTextEquals("Pairing cancelled. Nothing was saved on this computer.")
        compose.onNodeWithTag("sync-cancel").assertDoesNotExist()
        assertEquals("", editableField(1))
        assertEquals("", controller.codeInput)
        compose.onNodeWithTag("sync-connect").assertIsNotEnabled()
        assertFalse(call.handle?.killed ?: true, "the launcher answered and exits by itself")

        // A wrong code shows the launcher's error code as a helpful message and clears the field.
        codeField().performTextInput("WXYZ-2345")
        compose.waitForIdle()
        compose.onNodeWithTag("sync-connect").performClick()
        compose.waitForIdle()
        val second = launcher.connectCalls.last()
        compose.runOnIdle { launcher.emitConnect(second, SyncConnectEvent.Error("INVALID_CODE")) }
        compose.waitForIdle()
        compose.onNodeWithTag("sync-pair-message").assertTextEquals("The short code is wrong, expired or already used. Check the code on the owner page and try again.")
        assertEquals("", editableField(1))
        compose.onNodeWithTag("sync-cancel").assertDoesNotExist()
    }

    @Test
    fun openingAProfileAsksForExplicitConfirmationBeforeAnyCloseOrHandoff() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        launcher.listResult = SyncListResult.Success(listOf(SyncProfile("p_mom123", "Mom Smith", 53001)))
        val exit = TestHandoffExit()
        val controller = show(launcher, exit = exit)

        // Open never closes or starts a handoff by itself.
        compose.onNodeWithTag("sync-open-p_mom123").performClick()
        compose.waitForIdle()
        settle()
        compose.onNodeWithText("Close and switch to Mom Smith?").assertIsDisplayed()
        compose.onNodeWithText("Close and switch to Mom Smith").assertIsDisplayed()
        compose.onNodeWithText("e-cloudstream closes after saving", substring = true).assertIsDisplayed()
        assertEquals(0, exit.requests)
        assertTrue(launcher.openCalls.isEmpty())
        assertEquals(0, launcher.configureCalls)

        // Cancel (the safe default focus of the dialog) closes the question only.
        compose.onNodeWithTag("fluent-dialog-close").performClick()
        compose.waitForIdle()
        settle()
        compose.onNodeWithText("Close and switch to Mom Smith?").assertDoesNotExist()
        assertEquals(0, exit.requests)
        assertTrue(launcher.openCalls.isEmpty())

        // Confirming starts the launcher, but the app only asks to close after ready.
        compose.onNodeWithTag("sync-open-p_mom123").performClick()
        compose.waitForIdle()
        settle()
        compose.onNodeWithText("Close and switch to Mom Smith").performClick()
        compose.waitForIdle()
        settle()
        assertEquals(1, launcher.configureCalls)
        val open = launcher.openCalls.single()
        assertEquals("p_mom123", open.profileId)
        assertEquals(4242L, open.afterExitPid)
        assertFalse(open.tv)
        assertEquals(0, exit.requests, "no close request before the launcher reports ready")
        compose.onNodeWithTag("sync-launch-busy").performScrollTo().assertIsDisplayed()

        // Ready: the fake normal exit writes proceed once; the page shows the close in progress.
        compose.runOnIdle { launcher.emitReady(open) }
        compose.waitForIdle()
        settle()
        assertEquals(1, exit.requests)
        assertEquals(1, exit.writeProceedCalls)
        assertEquals(true, exit.lastProceedResult)
        assertEquals(1, open.handle.proceedWrites)
        assertFalse(open.handle.aborted)
        assertTrue(controller.launchState?.closing == true)
        compose.onNodeWithTag("sync-switch-closing").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Closing e-cloudstream and switching to \"Mom Smith\"…", substring = true).assertIsDisplayed()
    }

    @Test
    fun blockedExitAndFailureBeforeReadyLeaveThePageAndAppOpen() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        launcher.listResult = SyncListResult.Success(listOf(SyncProfile("p_mom123", "Mom", 53001)))
        val exit = TestHandoffExit()
        exit.mode = TestHandoffExit.Mode.Blocked
        show(launcher, exit = exit)

        compose.onNodeWithTag("sync-open-p_mom123").performClick()
        compose.waitForIdle()
        settle()
        compose.onNodeWithText("Close and switch to Mom").performClick()
        compose.waitForIdle()
        settle()
        val first = launcher.openCalls.single()
        compose.runOnIdle { launcher.emitReady(first) }
        compose.waitForIdle()
        settle()
        assertEquals(1, exit.requests)
        assertEquals(0, exit.writeProceedCalls)
        assertEquals(0, first.handle.proceedWrites)
        assertTrue(first.handle.aborted)
        compose.onNodeWithTag("sync-launch-message").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("e-cloudstream could not close cleanly", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("sync-open-p_mom123").assertIsEnabled()

        // A refusal before ready never requests a close and shows the mapped message.
        compose.onNodeWithTag("sync-open-p_mom123").performClick()
        compose.waitForIdle()
        settle()
        compose.onNodeWithText("Close and switch to Mom").performClick()
        compose.waitForIdle()
        settle()
        val second = launcher.openCalls.last()
        compose.runOnIdle { launcher.emitOpenEnd(SyncOpenEnd(1, "CALLER_NOT_RUNNING"), second) }
        compose.waitForIdle()
        settle()
        assertEquals(1, exit.requests, "the failed handoff never asked to close")
        compose.onNodeWithText("E-Cloudstream Sync could not verify this window", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("sync-open-p_mom123").assertIsEnabled()
    }

    @Test
    fun appImageDisablesSwitchingWithClearNoteAndKeepsPairingAvailable() {
        val launcher = TestSyncLauncher(testSyncEnvironment().copy(appImage = true))
        launcher.listResult = SyncListResult.Success(listOf(SyncProfile("p_mom123", "Mom", 53001)))
        val exit = TestHandoffExit()
        val controller = show(launcher, exit = exit)

        compose.onNodeWithTag("sync-appimage-note").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("sync-appimage-note").assertTextEquals(SyncMessages.APPIMAGE_NOTE)
        compose.onNodeWithText("Switching disabled in this AppImage").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("sync-open-p_mom123").assertIsNotEnabled()

        // Pairing stays available in the AppImage.
        serverField().performTextInput("192.168.50.10")
        codeField().performTextInput("ABCD-EFGH")
        compose.waitForIdle()
        compose.onNodeWithTag("sync-connect").assertIsEnabled()

        // Even a direct call is refused before config --app or any close request.
        compose.runOnIdle { controller.switchProfile(SyncProfile("p_mom123", "Mom", 53001), tv = false) }
        compose.waitForIdle()
        assertEquals(0, launcher.configureCalls)
        assertTrue(launcher.openCalls.isEmpty())
        assertEquals(0, exit.requests)
        compose.onNodeWithTag("sync-launch-message").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("sync-launch-message").assertTextEquals(SyncMessages.APPIMAGE_NOTE)
    }

    @Test
    fun missingLauncherExplainsItselfAndKeepsPairingAndProfilesOff() {
        val launcher = TestSyncLauncher(testSyncEnvironment(available = false, withAppPath = true))
        show(launcher)
        compose.onNodeWithText("Not available").assertIsDisplayed()
        compose.onNodeWithText("E-Cloudstream Sync and its bundled Node runtime were not found", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("sync-server").assertDoesNotExist()
        compose.onNodeWithTag("sync-code").assertDoesNotExist()
        compose.onNodeWithTag("sync-refresh").performClick()
        compose.waitForIdle()
        assertEquals(0, launcher.listCalls)
        assertTrue(launcher.connectCalls.isEmpty())
        assertTrue(launcher.openCalls.isEmpty())
    }

    @Test
    fun failedRefreshAndCopyProblemsAreShownWithoutLosingTheForm() {
        val launcher = TestSyncLauncher(testSyncEnvironment())
        launcher.listResult = SyncListResult.Failure("PROFILE_LIST_INVALID")
        val copied = mutableListOf<String>()
        show(launcher, copied, copyOk = false)
        compose.onNodeWithTag("sync-profiles-error").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("the launcher's answer was not understood", substring = true).assertIsDisplayed()

        serverField().performTextInput("sync.example.test")
        compose.waitForIdle()
        compose.onNodeWithTag("sync-copy-url").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Could not copy the address.").assertIsDisplayed()
        assertEquals(listOf("https://sync.example.test:8444"), copied)
        serverField().assertIsDisplayed()
    }
}
