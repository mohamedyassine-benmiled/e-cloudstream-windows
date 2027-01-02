package com.lagradost.desktop.sync

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SyncPairStage { Idle, Starting, CheckNumber, Waiting, Cancelling, Done, Cancelled, Failed }

data class SyncPairUi(
    val stage: SyncPairStage = SyncPairStage.Idle,
    /** Six digits as printed by the launcher (`check-number`), kept with a leading zero. */
    val checkNumber: String? = null,
    val message: String? = null,
    val errorCode: String? = null,
) {
    val active: Boolean
        get() = stage == SyncPairStage.Starting || stage == SyncPairStage.CheckNumber ||
            stage == SyncPairStage.Waiting || stage == SyncPairStage.Cancelling
}

data class SyncLaunchUi(
    val profileName: String,
    val busy: Boolean = false,
    /** True once the launcher is ready and the normal app shutdown path has accepted `proceed`. */
    val closing: Boolean = false,
    val message: String? = null,
    val errorCode: String? = null,
)

/**
 * State of Settings > Sync profiles: the launcher's profiles, pairing (with graceful cancel) and the
 * confirmed close-and-switch handoff. It knows no secrets beyond the short code the person is
 * typing, which is cleared after the attempt, and never reads the launcher's config, profile keys,
 * tokens or app data.
 */
internal class SyncProfilesController(
    private val launcher: SyncLauncher,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val exit: HandoffExit = DesktopHandoffExit,
    private val currentPid: Long = ProcessHandle.current().pid(),
    private val cancelTimeoutMs: Long = DEFAULT_CANCEL_TIMEOUT_MS,
    private val readyTimeoutMs: Long = DEFAULT_READY_TIMEOUT_MS,
) {
    val environment: SyncEnvironment get() = launcher.environment

    var profiles by mutableStateOf<List<SyncProfile>>(emptyList())
        private set
    var profilesLoading by mutableStateOf(false)
        private set
    var profilesError by mutableStateOf<String?>(null)
        private set
    var setupFound by mutableStateOf(false)
        private set

    var serverInput by mutableStateOf("")
    var codeInput by mutableStateOf("")

    var pairState by mutableStateOf(SyncPairUi())
        private set
    var launchState by mutableStateOf<SyncLaunchUi?>(null)
        private set

    // also read by the [io] thread that starts the processes
    @Volatile private var closed = false
    @Volatile private var connectAttempt = 0
    @Volatile private var launchAttempt = 0
    private var refreshSeq = 0
    @Volatile private var connectHandle: SyncConnectHandle? = null

    @Volatile private var handoffHandle: SyncOpenHandle? = null
    private var handoffReady = false
    private var handoffStarting = false
    private var handoffExitRequested = false

    init {
        setupFound = runCatching { launcher.isSetupPresent() }.getOrDefault(false)
    }

    fun refresh() {
        if (closed) return
        scope.launch { refreshNow() }
    }

    private suspend fun refreshNow() {
        if (closed) return
        val seq = ++refreshSeq
        setupFound = runCatching { launcher.isSetupPresent() }.getOrDefault(false)
        if (!environment.available) {
            if (seq == refreshSeq && !closed) {
                profiles = emptyList()
                profilesError = null
                profilesLoading = false
            }
            return
        }
        profilesLoading = true
        val result = withContext(io) { launcher.listProfiles() }
        if (closed || seq != refreshSeq) return
        when (result) {
            is SyncListResult.Success -> {
                profiles = result.profiles
                profilesError = null
            }
            is SyncListResult.Failure -> {
                profilesError = SyncMessages.listError(result.code)
            }
        }
        profilesLoading = false
    }

    // ---------------------------------------------------------------- pairing

    /** Starts `connect <host[:port]> --json`; the short code travels on the child's standard input only. */
    fun connect() {
        if (closed || pairState.active || connectHandle != null) return
        val target = SyncServerTarget.parse(serverInput)
        if (target == null) {
            pairState = SyncPairUi(stage = SyncPairStage.Failed, message = SyncMessages.pairError("BAD_TARGET"), errorCode = "BAD_TARGET")
            return
        }
        val code = codeInput.trim()
        if (code.isEmpty()) {
            pairState = SyncPairUi(stage = SyncPairStage.Failed, message = SyncMessages.pairError("CODE_REQUIRED"), errorCode = "CODE_REQUIRED")
            return
        }
        if (code.length > 64 || code.any { it.isISOControl() }) {
            pairState = SyncPairUi(stage = SyncPairStage.Failed, message = SyncMessages.pairError("BAD_CODE"), errorCode = "BAD_CODE")
            return
        }
        if (!environment.available) {
            pairState = SyncPairUi(stage = SyncPairStage.Failed, message = SyncMessages.pairError("LAUNCHER_MISSING"), errorCode = "LAUNCHER_MISSING")
            return
        }
        val mine = ++connectAttempt
        connectHandle = null
        pairState = SyncPairUi(stage = SyncPairStage.Starting)
        scope.launch {
            // starting a process can take seconds (antivirus): not on the UI thread
            withContext(io) {
                val handle = launcher.connect(
                    target = target,
                    code = code,
                    onEvent = { event -> if (!closed) scope.launch { handleConnectEvent(mine, event) } },
                    onEnd = { end -> if (!closed) scope.launch { handleConnectEnd(mine, end) } },
                )
                // stored here, not after the switch back: a page that is left cancels [scope] and the process would be lost
                if (mine == connectAttempt) connectHandle = handle
                if (mine != connectAttempt || closed) {
                    // The attempt was cancelled or ended while the process was being started.
                    handle?.kill()
                    // a handle left here would keep [connect] from starting again
                    if (handle != null && connectHandle === handle) connectHandle = null
                }
            }
        }
    }

    private fun handleConnectEvent(mine: Int, event: SyncConnectEvent) {
        if (closed || mine != connectAttempt) return
        val cur = pairState
        when (event) {
            SyncConnectEvent.NeedCode -> Unit
            is SyncConnectEvent.CheckNumber -> if (cur.active && cur.stage != SyncPairStage.Cancelling) {
                pairState = cur.copy(stage = SyncPairStage.CheckNumber, checkNumber = event.number)
            }
            SyncConnectEvent.Waiting -> if (cur.active && cur.stage != SyncPairStage.Cancelling) {
                pairState = cur.copy(stage = SyncPairStage.Waiting)
            }
            SyncConnectEvent.Done -> if (cur.active) completeDone()
            is SyncConnectEvent.Error -> if (event.code == "CANCELLED") completeCancelled() else if (cur.active) failPair(event.code)
        }
    }

    private fun handleConnectEnd(mine: Int, end: SyncConnectEnd) {
        if (closed || mine != connectAttempt || !pairState.active) return
        connectHandle = null
        if (end.exitCode == 0 && end.done) {
            completeDone()
        } else if (end.errorCode == "CANCELLED") {
            completeCancelled()
        } else if (pairState.stage == SyncPairStage.Cancelling && (end.errorCode == null || end.errorCode == "PAIR_FAILED")) {
            // the process ended without saying what happened to the cancel
            completeUnconfirmedCancel()
        } else {
            failPair(end.errorCode ?: "PAIR_FAILED")
        }
    }

    private fun completeDone() {
        connectAttempt++
        connectHandle = null
        codeInput = ""
        pairState = SyncPairUi(stage = SyncPairStage.Done, message = SyncMessages.PAIRED)
        scope.launch { afterPaired() }
    }

    private fun completeCancelled() {
        connectAttempt++
        connectHandle = null
        codeInput = ""
        pairState = SyncPairUi(stage = SyncPairStage.Cancelled, message = SyncMessages.CANCELLED)
    }

    private fun completeUnconfirmedCancel() {
        connectAttempt++
        connectHandle = null
        codeInput = ""
        pairState = SyncPairUi(stage = SyncPairStage.Cancelled, message = SyncMessages.CANCEL_UNCONFIRMED, errorCode = "CANCEL_UNCONFIRMED")
        scope.launch { refreshNow() }
    }

    private fun failPair(code: String) {
        if (closed) return
        if (code == "CANCELLED") { completeCancelled(); return }
        connectAttempt++
        connectHandle = null
        codeInput = ""
        pairState = SyncPairUi(stage = SyncPairStage.Failed, message = SyncMessages.pairError(code), errorCode = code)
        // a failure can come after profiles were written (confirmation or retiring the old registration pending)
        scope.launch { refreshNow() }
    }

    private suspend fun afterPaired() {
        if (closed) return
        refreshNow()
        // The launcher wrote its config while confirming the device.
        if (!closed) setupFound = true
    }

    /**
     * Cancels pairing. After the code was sent the launcher gets the `cancel` line and is awaited for
     * its terminal answer (error CANCELLED or, if approval raced in, done); a bounded fallback kills
     * it if no answer arrives. Before the code was sent there is nothing the launcher can cancel, so
     * the process is stopped directly.
     */
    fun cancelPairing() {
        if (closed || !pairState.active || pairState.stage == SyncPairStage.Cancelling) return
        val handle = connectHandle
        if (handle != null && handle.cancel()) {
            pairState = pairState.copy(stage = SyncPairStage.Cancelling)
            val mine = connectAttempt
            scope.launch {
                delay(cancelTimeoutMs.coerceAtLeast(1L))
                if (!closed && mine == connectAttempt && pairState.stage == SyncPairStage.Cancelling) {
                    handle.kill()
                    completeUnconfirmedCancel()
                }
            }
        } else {
            connectAttempt++
            connectHandle = null
            handle?.kill()
            codeInput = ""
            pairState = SyncPairUi(stage = SyncPairStage.Cancelled, message = SyncMessages.CANCELLED)
        }
    }

    // ---------------------------------------------------------------- close-and-switch handoff

    /**
     * Starts the confirmed handoff: `config --app`, then `open-id <profile-id> --after-exit <pid> --json
     * [--tv]` (the stable id, never the display name, so duplicate or option-like labels are safe).
     * Only after the launcher prints ready does the normal app shutdown path run; inside
     * that close request `proceed` is written and the app exits. Any failure, timeout or blocked exit
     * aborts the launcher (stdin closed without proceed) and leaves this app running.
     */
    fun switchProfile(profile: SyncProfile, tv: Boolean) {
        if (closed || launchState?.busy == true) return
        // The AppImage mount/extract path is temporary and the launcher supervisor runs from it:
        // refuse before `config --app` or any close request, leaving config and pairing untouched.
        if (environment.appImage) {
            launchState = failureUi(profile.name, "APPIMAGE_UNSUPPORTED")
            return
        }
        if (!environment.available) {
            launchState = failureUi(profile.name, "LAUNCHER_MISSING")
            return
        }
        val mine = ++launchAttempt
        handoffHandle = null
        handoffReady = false
        handoffStarting = true
        handoffExitRequested = false
        launchState = SyncLaunchUi(profile.name, busy = true, closing = false)
        scope.launch {
            val config = withContext(io) { launcher.configureApp() }
            if (closed || mine != launchAttempt) {
                handoffStarting = false
                return@launch
            }
            if (!config.ok) {
                handoffStarting = false
                launchAttempt++
                launchState = failureUi(profile.name, config.errorCode ?: "CONFIG_FAILED")
                return@launch
            }
            scope.launch {
                delay(readyTimeoutMs.coerceAtLeast(1L))
                if (!closed && mine == launchAttempt && !handoffReady && !handoffExitRequested) {
                    val pending = handoffHandle
                    handoffHandle = null
                    handoffStarting = false
                    launchAttempt++
                    pending?.abort()
                    launchState = failureUi(profile.name, "TIMEOUT")
                }
            }
            var returned: SyncOpenHandle? = null
            try {
                returned = withContext(io) {
                    val handle = launcher.openHandoffById(
                        profileId = profile.id,
                        tv = tv,
                        afterExitPid = currentPid,
                        onReady = { if (!closed) scope.launch { handleHandoffReady(mine, profile.name) } },
                        onEnd = { end -> if (!closed) scope.launch { handleHandoffEnd(mine, profile.name, end) } },
                    )
                    // stored here, not only after the switch back: a page that is left cancels [scope], and onLeaving
                    // must still find the process
                    if (mine == launchAttempt) handoffHandle = handle
                    // the page may be gone or the attempt over: abort here, where the handle still is
                    if (closed || mine != launchAttempt) handle?.abort()
                    handle
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                if (!closed && mine == launchAttempt) {
                    handoffStarting = false
                    launchAttempt++
                    launchState = failureUi(profile.name, "START_FAILED")
                }
            }
            handoffStarting = false
            if (closed || mine != launchAttempt) {
                // Aborted while starting (left the page, timed out, or the attempt failed); abort() acts once.
                returned?.abort()
                return@launch
            }
            if (launchState?.busy != true || handoffExitRequested) {
                returned?.abort()
                return@launch
            }
            handoffHandle = returned
            if (handoffReady) beginExit(mine, profile.name)
        }
    }

    private fun handleHandoffReady(mine: Int, profileName: String) {
        if (closed || mine != launchAttempt || handoffExitRequested || handoffReady) return
        handoffReady = true
        if (!handoffStarting) beginExit(mine, profileName)
    }

    private fun beginExit(mine: Int, profileName: String) {
        if (closed || mine != launchAttempt || handoffExitRequested || !handoffReady) return
        val handle = handoffHandle ?: return
        if (launchState?.busy != true) return
        handoffExitRequested = true
        launchState = launchState?.copy(closing = true)
        scope.launch {
            val started = runCatching {
                exit.requestClose(
                    writeProceed = { handle.writeProceed() },
                    onResult = { errorCode -> if (!closed) scope.launch { handleExitResult(mine, profileName, errorCode) } },
                )
            }.isSuccess
            if (!started) handleExitResult(mine, profileName, "EXIT_BLOCKED")
        }
    }

    private fun handleExitResult(mine: Int, profileName: String, errorCode: String?) {
        if (closed || mine != launchAttempt) return
        // null: the close path accepted proceed and the normal shutdown is underway.
        if (errorCode == null) return
        val handle = handoffHandle
        handoffHandle = null
        handoffExitRequested = false
        handoffReady = false
        handoffStarting = false
        launchAttempt++
        // Abort the launcher (stdin closed before proceed) and leave this app running.
        handle?.abort()
        launchState = failureUi(profileName, errorCode)
    }

    private fun handleHandoffEnd(mine: Int, profileName: String, end: SyncOpenEnd) {
        if (closed || mine != launchAttempt) return
        if (launchState?.closing == true) return // normal shutdown has been accepted; nothing to roll back here
        handoffHandle = null
        handoffExitRequested = false
        handoffReady = false
        handoffStarting = false
        launchAttempt++
        launchState = failureUi(profileName, end.errorCode ?: "LAUNCH_FAILED")
    }

    private fun failureUi(profileName: String, code: String): SyncLaunchUi = SyncLaunchUi(
        profileName = profileName,
        busy = false,
        closing = false,
        message = SyncMessages.launchError(code, profileName),
        errorCode = code,
    )

    /** The page is leaving: stop pairing and any not-yet-ready handoff; a close already underway is left alone. */
    fun onLeaving() {
        if (closed) return
        closed = true
        connectAttempt++
        launchAttempt++
        val connect = connectHandle
        connectHandle = null
        connect?.kill()
        if (!handoffExitRequested) {
            val handoff = handoffHandle
            handoffHandle = null
            handoff?.abort()
        }
        handoffStarting = false
        codeInput = ""
    }

    private companion object {
        const val DEFAULT_CANCEL_TIMEOUT_MS = 6_000L
        const val DEFAULT_READY_TIMEOUT_MS = 90_000L
    }
}
