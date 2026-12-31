package com.lagradost.desktop.tv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Settings > General > TV mode */
enum class TvChoice(val label: String) {
    Auto("Automatic"),
    On("On"),
    Off("Off"),
}

/**
 * TV mode: the app for a screen across the room, driven by a remote (arrows, OK, Back and the media keys). It has its own shell and pages
 * (package `ui.tv`) over the same view models and data as the desktop pages, the Cinema skin, and starts full screen without a title bar.
 *
 * What decides, the first that says something wins: `--tv` / `--no-tv` on the command line, `-Dcloudstream.tv=true|false`, the environment
 * variable `CLOUDSTREAM_TV=1|0`, the setting. The setting's Automatic turns it on inside a TV desktop (Plasma Bigscreen).
 */
object TvMode {
    const val ARG_ON = "--tv"
    const val ARG_OFF = "--no-tv"
    const val PROPERTY = "cloudstream.tv"
    const val ENVIRONMENT = "CLOUDSTREAM_TV"
    private const val PREF_KEY = "desktop_tv_mode"

    /** What the start of this run asked for (null: the setting decides) */
    private var forced: Boolean? = null

    /** The user's choice in Settings */
    var choice by mutableStateOf(TvChoice.Auto)
        private set

    /** TV mode is in force. State: the shell, the skin and the title bars follow it at once */
    var active by mutableStateOf(false)
        private set

    /** The command line, a property or the environment decided for this run (Settings says so) */
    val decidedAtStart: Boolean get() = forced != null

    /** Compose state may be written from any thread only inside a snapshot of its own (a second start asks for TV mode from the IPC thread) */
    private fun edit(block: () -> Unit) {
        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot(block)
    }

    /** Reads the command line; the setting follows in [load], once the preferences exist */
    fun readArguments(args: Array<String>) {
        val f = forcedBy(args, System.getProperty(PROPERTY), System.getenv(ENVIRONMENT))
        edit { forced = f; active = resolve(f, choice, System.getenv()) }
    }

    fun load() {
        val c = runCatching { TvChoice.entries.firstOrNull { it.name == prefs().getString(PREF_KEY, null) } }.getOrNull() ?: TvChoice.Auto
        edit { choice = c; active = resolve(forced, c, System.getenv()) }
    }

    /** The setting; it also ends what the start asked for, so the switch in Settings always does what it says */
    fun choose(value: TvChoice) {
        edit { choice = value; forced = null; active = resolve(null, value, System.getenv()) }
        runCatching { prefs().edit().putString(PREF_KEY, value.name).apply() }
    }

    /** `--tv` handed over by a second start while the app runs */
    fun turnOnForThisRun() {
        edit { forced = true; active = true }
    }

    /** An argument of the TV launcher, not a link or a file */
    fun isTvArgument(arg: String): Boolean = arg == ARG_ON || arg == ARG_OFF

    internal fun forcedBy(args: Array<String>, property: String?, environment: String?): Boolean? {
        args.lastOrNull(::isTvArgument)?.let { return it == ARG_ON }
        return switchValue(property) ?: switchValue(environment)
    }

    private fun switchValue(text: String?): Boolean? = when (text?.trim()?.lowercase()) {
        "1", "true", "on", "yes" -> true
        "0", "false", "off", "no" -> false
        else -> null
    }

    /** A desktop made for a TV: KDE's Plasma Bigscreen (`PLASMA_PLATFORM=mediacenter`, or its shell package) */
    internal fun isTvDesktop(environment: Map<String, String>): Boolean =
        environment["PLASMA_PLATFORM"]?.split(':')?.any { it.trim().equals("mediacenter", ignoreCase = true) } == true ||
            environment["PLASMA_DEFAULT_SHELL"]?.contains("bigscreen", ignoreCase = true) == true

    internal fun resolve(forced: Boolean?, choice: TvChoice, environment: Map<String, String>): Boolean = forced ?: when (choice) {
        TvChoice.On -> true
        TvChoice.Off -> false
        TvChoice.Auto -> isTvDesktop(environment)
    }

    /** Tests: the mode without the preferences */
    internal fun setForTest(on: Boolean) {
        forced = if (on) true else null
        choice = TvChoice.Auto
        active = on
    }

    private fun prefs() = androidx.preference.PreferenceManager.getDefaultSharedPreferences(com.lagradost.desktop.runtime.AndroidRuntime.context)
}
