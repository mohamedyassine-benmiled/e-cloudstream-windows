package com.lagradost.desktop.sync

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lagradost.desktop.tv.TvMode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Why a launch must not show the normal-startup Sync profile chooser. Every field is derived from
 * the process environment, command line and startup mode only; no profile data is read here.
 */
data class StartupSyncLaunch(
    /** Launched directly by the E-Cloudstream Sync supervisor (a profile shortcut, TV tile or synced profile). */
    val supervised: Boolean = false,
    /** Explicit target arguments such as `--open-id <id>` / `open-id=<id>`. */
    val targetedArguments: Boolean = false,
    /** Older profile launches that force a data/port/downloads folder through JVM properties or env. */
    val customProfileOptions: Boolean = false,
    /** Relaunched by the app's own explicit restart path (`CLOUDSTREAM_RESTART_WAIT_PID`). */
    val explicitRestart: Boolean = false,
    /** A second or later window in the same data folder. */
    val secondaryWindow: Boolean = false,
    /** Opened with a file, media path or deep link. */
    val openTargetArgument: Boolean = false,
    /**
     * Explicitly targeted local launch or preview/harness (for example a host rendered without launch
     * facts). The saved Edit profile "Open the app with this profile" preference is NOT this: a plain
     * normal launch must still offer synced profiles, and [com.lagradost.desktop.ui.shell.StartProfile]
     * is honored later by NativeApp.StartupNavigation after Default is chosen or no chooser is shown.
     */
    val explicitLocalTarget: Boolean = false,
    /** A Linux AppImage: closing and switching is unsupported there, so there is nothing to choose. */
    val switchingUnsupported: Boolean = false,
)

internal object StartupSyncPolicy {
    private val OPEN_ID_TOKENS = Regex("^(?:--|-)?open-id(?:=.*)?$", RegexOption.IGNORE_CASE)
    private val PROFILE_PROPS = setOf("cloudstream.data", "cloudstream.ipcport", "cloudstream.downloads")
    private val PROFILE_ENV_OPTIONS = Regex("(?:^|\\s|[\"'])-Dcloudstream\\.(?:data|ipcport|downloads)(?:=|\\s|[\"']|$)", RegexOption.IGNORE_CASE)

    private fun mapValueCaseInsensitive(env: Map<String, String>, name: String): String? {
        env[name]?.let { return it }
        val key = env.keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: return null
        return env[key]
    }

    /** Same argument forms the update guard treats as a targeted open-id launch. */
    fun isTargetedOpenIdArgument(raw: String): Boolean = OPEN_ID_TOKENS.matches(raw.trim())

    /**
     * A file path, media file or deep link on the command line. TV mode switches and option flags
     * (`-`/`--`) are not open targets. Any unknown bare argument is treated as an open target so a
     * file/link launch never blocks behind the chooser.
     */
    fun isOpenTargetArgument(raw: String): Boolean {
        val token = raw.trim()
        if (token.isEmpty() || token.startsWith("-")) return false
        if (TvMode.isTvArgument(token) || isTargetedOpenIdArgument(token) || token.equals("open-id", ignoreCase = true)) return false
        return true
    }

    fun detect(
        env: Map<String, String>,
        arguments: List<String>,
        properties: Map<String, String>,
        multiInstanceNumber: Int,
        explicitLocalTarget: Boolean = false,
        switchingUnsupported: Boolean = false,
    ): StartupSyncLaunch {
        val supervised = SyncEnvNames.supervisorMarkersPresent { mapValueCaseInsensitive(env, it) != null }
        val javaOptions = listOf("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS")
            .joinToString(" ") { mapValueCaseInsensitive(env, it).orEmpty() }
        val customOptions = properties.keys.any { it in PROFILE_PROPS } || PROFILE_ENV_OPTIONS.containsMatchIn(javaOptions)
        val restart = !mapValueCaseInsensitive(env, "CLOUDSTREAM_RESTART_WAIT_PID").isNullOrBlank() ||
            !mapValueCaseInsensitive(env, "CLOUDSTREAM_RESTART_TARGET").isNullOrBlank()
        return StartupSyncLaunch(
            supervised = supervised,
            targetedArguments = arguments.any(::isTargetedOpenIdArgument),
            customProfileOptions = customOptions,
            explicitRestart = restart,
            secondaryWindow = multiInstanceNumber > 1,
            openTargetArgument = arguments.any(::isOpenTargetArgument),
            explicitLocalTarget = explicitLocalTarget,
            switchingUnsupported = switchingUnsupported,
        )
    }

    /** Whether the launcher list may be queried at all for this launch. */
    fun shouldQuery(launch: StartupSyncLaunch, launcherAvailable: Boolean): Boolean =
        launcherAvailable &&
            !launch.supervised &&
            !launch.targetedArguments &&
            !launch.customProfileOptions &&
            !launch.explicitRestart &&
            !launch.secondaryWindow &&
            !launch.openTargetArgument &&
            !launch.explicitLocalTarget &&
            !launch.switchingUnsupported

    /**
     * Which profiles the chooser offers. Null means "do not show a chooser": the launcher failed,
     * was unavailable or listed no synced profiles, so the normal local startup continues unchanged.
     */
    fun offeredProfiles(launch: StartupSyncLaunch, launcherAvailable: Boolean, result: SyncListResult?): List<SyncProfile>? {
        if (!shouldQuery(launch, launcherAvailable) || result !is SyncListResult.Success) return null
        return result.profiles.takeIf { it.isNotEmpty() }
    }
}

enum class StartupSyncPhase { Checking, Choosing, Skipped }

/** Process launch facts captured in main before the window application starts. */
object StartupLaunch {
    @Volatile
    var launch: StartupSyncLaunch? = null
}

/**
 * Normal-startup gate: checks the packaged launcher's list on IO before the engine/Default UI
 * starts. No profiles or a launcher failure falls through to the normal local startup; otherwise the
 * chooser owns the window until the user picks Default (start the local app) or a synced profile
 * (the existing verified shutdown handoff by stable id). A failed handoff returns to the chooser
 * with its error; it never starts the local app on its own and never loops.
 */
internal class StartupSyncGate(
    private val launcher: SyncLauncher,
    private val scope: CoroutineScope,
    private val launch: StartupSyncLaunch,
    private val tv: () -> Boolean = { com.lagradost.desktop.tv.TvMode.active },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    exit: HandoffExit = DesktopHandoffExit,
    currentPid: Long = ProcessHandle.current().pid(),
    readyTimeoutMs: Long = DEFAULT_READY_TIMEOUT_MS,
    private val onProceed: () -> Unit = {},
    private val onLog: (String) -> Unit = {},
    /** The list could not be read and Default opens without having offered a choice. */
    private val onListFailed: (code: String) -> Unit = {},
) {
    val controller = SyncProfilesController(
        launcher = launcher,
        scope = scope,
        io = io,
        exit = exit,
        currentPid = currentPid,
        readyTimeoutMs = readyTimeoutMs,
    )

    var phase by mutableStateOf(StartupSyncPhase.Checking)
        private set
    var profiles by mutableStateOf<List<SyncProfile>>(emptyList())
        private set

    private var started = false
    private var resolved = false

    fun start() {
        if (started) return
        started = true
        if (!StartupSyncPolicy.shouldQuery(launch, launcher.environment.available)) {
            proceedNormal()
            return
        }
        scope.launch {
            val result = withContext(io) {
                runCatching {
                    // a launcher home with no profile folders has nothing to offer: do not wait for Node
                    if (!launcher.hasConfiguredProfiles()) SyncListResult.Success(emptyList())
                    else launcher.listProfilesAtStartup()
                }.getOrElse { SyncListResult.Failure("START_FAILED") }
            }
            if (resolved) return@launch
            val offered = StartupSyncPolicy.offeredProfiles(launch, launcher.environment.available, result)
            if (offered == null) {
                if (result is SyncListResult.Failure) {
                    onLog("profile list unavailable: ${result.code}")
                    onListFailed(result.code)
                }
                proceedNormal()
            } else {
                profiles = offered
                phase = StartupSyncPhase.Choosing
            }
        }
    }

    /** Default/local: the chooser confirms directly and existing local startup (setup, account picker, StartProfile) runs unchanged. */
    fun chooseDefault() {
        if (resolved || phase != StartupSyncPhase.Choosing) return
        if (controller.launchState?.busy == true) return
        controller.onLeaving()
        proceedNormal()
    }

    /** Synced profile: chooser selection confirms directly, then the verified shutdown handoff runs by id. */
    fun chooseSynced(profile: SyncProfile) {
        if (resolved || phase != StartupSyncPhase.Choosing) return
        if (controller.launchState?.busy == true) return
        val known = profiles.firstOrNull { it.id == profile.id } ?: return
        if (known != profile) return
        // Read TV mode at the moment of selection; the gate itself is never recreated by a TV mode change.
        controller.switchProfile(known, tv())
    }

    private fun proceedNormal() {
        if (resolved) return
        resolved = true
        phase = StartupSyncPhase.Skipped
        onProceed()
    }

    fun onLeaving() {
        controller.onLeaving()
    }

    private companion object {
        const val DEFAULT_READY_TIMEOUT_MS = 90_000L
    }
}
