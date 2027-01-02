package com.lagradost.desktop.platform

import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppShutdownTest {
    @After
    fun cleanup() {
        AppShutdown.resetForTest()
    }

    @Test
    fun normalCloseWithoutHandoffAlwaysContinues() {
        AppShutdown.resetForTest()
        assertTrue(AppShutdown.beforeShutdown())
        assertFalse(AppShutdown.isShuttingDown())
    }

    @Test
    fun handoffProceedRunsInsideTheCloseGateAndMarksShutdownAccepted() {
        AppShutdown.resetForTest()
        var proceeded = 0
        val results = mutableListOf<String?>()
        AppShutdown.installPendingForTest(proceed = { proceeded++; true }, onResult = { results += it })
        assertTrue(AppShutdown.beforeShutdown())
        assertEquals(1, proceeded)
        assertEquals(listOf<String?>(null), results)
        assertTrue(AppShutdown.isShuttingDown())
        // The gate is one-shot; later close events continue the shutdown.
        assertTrue(AppShutdown.beforeShutdown())
        assertEquals(1, proceeded)
    }

    @Test
    fun failedProceedStopsTheCloseAndLeavesTheAppRunning() {
        AppShutdown.resetForTest()
        val results = mutableListOf<String?>()
        AppShutdown.installPendingForTest(proceed = { false }, onResult = { results += it })
        assertFalse(AppShutdown.beforeShutdown(), "the close must not continue when proceed was not written")
        assertEquals(listOf<String?>("PROCEED_FAILED"), results)
        assertFalse(AppShutdown.isShuttingDown())
        // A later ordinary close still works.
        assertTrue(AppShutdown.beforeShutdown())
    }

    @Test
    fun blockedExitNeverRunsProceedAndLeavesTheAppRunning() {
        AppShutdown.resetForTest()
        var proceeded = 0
        val results = mutableListOf<String?>()
        AppShutdown.exitBlocked = { true }
        AppShutdown.installPendingForTest(proceed = { proceeded++; true }, onResult = { results += it })
        assertFalse(AppShutdown.beforeShutdown())
        assertEquals(0, proceeded, "no proceed is written when the exit is blocked")
        assertEquals(listOf<String?>("EXIT_BLOCKED"), results)
        assertFalse(AppShutdown.isShuttingDown())
    }

    @Test
    fun handoffCloseWithoutADisplayableWindowIsRefusedWithoutProceed() {
        AppShutdown.resetForTest()
        AppShutdown.windowProvider = { null }
        var proceeded = 0
        val results = mutableListOf<String?>()
        AppShutdown.requestHandoffClose(proceed = { proceeded++; true }, onResult = { results += it })
        assertEquals(0, proceeded)
        assertEquals(listOf<String?>("EXIT_BLOCKED"), results)
        assertFalse(AppShutdown.isShuttingDown())
    }

    @Test
    fun handoffCloseWhileBlockedIsRefusedBeforeArmingAnything() {
        AppShutdown.resetForTest()
        AppShutdown.exitBlocked = { true }
        var proceeded = 0
        val results = mutableListOf<String?>()
        // Not even a real window is needed: the blocked check happens before dispatch.
        AppShutdown.windowProvider = { null }
        AppShutdown.requestHandoffClose(proceed = { proceeded++; true }, onResult = { results += it })
        assertEquals(0, proceeded)
        assertEquals(listOf<String?>("EXIT_BLOCKED"), results)
        // With blocked cleared and no window it is still refused.
        AppShutdown.exitBlocked = { false }
        val more = mutableListOf<String?>()
        AppShutdown.requestHandoffClose(proceed = { proceeded++; true }, onResult = { more += it })
        assertEquals(listOf<String?>("EXIT_BLOCKED"), more)
    }
}
