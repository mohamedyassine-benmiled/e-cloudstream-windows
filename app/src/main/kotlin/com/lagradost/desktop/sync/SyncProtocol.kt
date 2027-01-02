package com.lagradost.desktop.sync

/**
 * Pure parts of the E-Cloudstream Sync settings integration: the server address shown on the owner page, the
 * launcher's CLI answers and the words the page shows for them. Nothing here starts a process or
 * reads a file, so every rule can be tested on its own.
 */

/** Server address as typed on the settings page. Only the host and port ever reach the launcher. */
data class SyncServerTarget(val host: String, val port: Int) {
    val hostPart: String get() = if (host.contains(':')) "[$host]" else host

    /** Argument for `launcher.mjs connect`: host[:port] without scheme, path or spaces. */
    val cliTarget: String get() = "$hostPart:$port"

    /** Address of the owner web page in the browser. */
    val browserUrl: String get() = "https://$hostPart" + if (port == 443) "" else ":$port"

    companion object {
        const val DEFAULT_PORT = 8444

        /**
         * Accepts what a person pastes into the server box: `host`, `host:port` or the `https://`
         * address of the owner page (a trailing slash is fine). It is checked with the same rules as
         * `parseConnectTarget` in e-cloudstream-sync/src/connect.mjs, so a value that passes here is
         * never refused for its shape by the launcher.
         */
        fun parse(input: String): SyncServerTarget? {
            var text = input.trim()
            if (text.isEmpty()) return null
            if (text.startsWith("https://", ignoreCase = true)) text = text.substring("https://".length)
            while (text.endsWith("/")) text = text.dropLast(1)
            if (text.isEmpty() || text.contains("://")) return null
            if (text.any { it.isWhitespace() || it == '/' || it == '\\' || it == '@' || it == '?' || it == '#' }) return null
            if (text.length > 300) return null

            var host: String
            var port = DEFAULT_PORT
            val bracketed = BRACKETED.matchEntire(text)
            if (bracketed != null) {
                host = bracketed.groupValues[1]
                if (!isIpv6(host)) return null
                val portText = bracketed.groupValues[2]
                if (portText.isNotEmpty()) port = portText.toIntOrNull() ?: return null
            } else {
                val plain = PLAIN.matchEntire(text) ?: return null
                host = plain.groupValues[1]
                val portText = plain.groupValues[2]
                if (portText.isNotEmpty()) port = portText.toIntOrNull() ?: return null
                val hostname = HOSTNAME.matchEntire(host) != null && !host.contains("..") && host.length <= 253
                if (!hostname) return null
            }
            if (port !in 1..65535) return null
            return SyncServerTarget(host, port)
        }

        private val BRACKETED = Regex("^\\[([0-9A-Fa-f:.]+)\\](?::([0-9]{1,5}))?$")
        private val PLAIN = Regex("^([^:\\[\\]]+)(?::([0-9]{1,5}))?$")
        private val HOSTNAME = Regex("^[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?$")

        private fun isIpv4(s: String): Boolean {
            val parts = s.split('.')
            if (parts.size != 4) return false
            return parts.all { p ->
                p.isNotEmpty() && p.length <= 3 && p.all { it.isDigit() } &&
                    (p == "0" || !p.startsWith('0')) && (p.toIntOrNull() ?: 256) in 0..255
            }
        }

        private fun isIpv6(s: String): Boolean {
            if (s.length < 2 || s.count { it == ':' } < 2) return false
            if (!s.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return false
            val sides = s.split("::")
            if (sides.size > 2) return false
            val compressed = sides.size == 2

            fun groups(part: String): List<String>? {
                if (part.isEmpty()) return emptyList()
                val out = part.split(':')
                return if (out.any { it.isEmpty() }) null else out
            }

            fun count(part: String, allowV4: Boolean): Int? {
                val out = groups(part) ?: return null
                var total = 0
                for ((i, g) in out.withIndex()) {
                    if (g.contains('.')) {
                        if (!allowV4 || i != out.lastIndex || !isIpv4(g)) return null
                        total += 2
                    } else {
                        if (g.length !in 1..4) return null
                        total += 1
                    }
                }
                return total
            }

            val left = count(sides[0], allowV4 = !compressed) ?: return false
            val right = if (compressed) (count(sides[1], allowV4 = true) ?: return false) else 0
            val total = left + right
            return if (compressed) total < 8 else total == 8
        }
    }
}

/** A profile managed by E-Cloudstream Sync. It has its own data folder; Default is never one of these. */
data class SyncProfile(val id: String, val name: String, val port: Int)

/** One JSON object printed by `launcher.mjs connect <target> --json`. */
sealed interface SyncConnectEvent {
    data object NeedCode : SyncConnectEvent
    data class CheckNumber(val number: String) : SyncConnectEvent
    data object Waiting : SyncConnectEvent
    data object Done : SyncConnectEvent
    data class Error(val code: String) : SyncConnectEvent
}

/** JSON lines printed by `launcher.mjs open <profile> --after-exit <pid> --json`. */
sealed interface SyncHandoffEvent {
    /** Validation passed; the launcher waits for `proceed` on stdin. */
    data object Ready : SyncHandoffEvent
    data class Error(val code: String) : SyncHandoffEvent
}

internal sealed interface SyncListResult {
    data class Success(val profiles: List<SyncProfile>) : SyncListResult
    data class Failure(val code: String) : SyncListResult
}

internal data class SyncOpResult(val ok: Boolean, val errorCode: String? = null)

internal data class SyncConnectEnd(val exitCode: Int?, val errorCode: String?, val done: Boolean)
internal data class SyncOpenEnd(val exitCode: Int?, val errorCode: String?)

/** Reading the launcher's plain and JSON output. Values are refused rather than guessed. */
internal object SyncParse {
    const val NO_PROFILES = "No profiles yet."
    private val PROFILE_LINE = Regex("^(.+)  ([A-Za-z0-9][A-Za-z0-9_-]{2,63})  port ([0-9]{1,5})$")
    private val ERROR_LINE = Regex("^Error \\(([A-Z0-9_]+)\\):")
    private val CODE = Regex("^[A-Z0-9_]{1,64}$")
    private val CHECK_NUMBER = Regex("^[0-9]{6}$")
    private val JSON_EVENT = Regex("\"event\"\\s*:\\s*\"([^\"]*)\"")
    private val JSON_CODE = Regex("\"code\"\\s*:\\s*\"([^\"]*)\"")
    private val JSON_NUMBER = Regex("\"number\"\\s*:\\s*\"([^\"]*)\"")

    fun profileList(stdout: String): SyncListResult {
        val lines = stdout.lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return SyncListResult.Success(emptyList())
        if (lines.size == 1 && lines[0].trim() == NO_PROFILES) return SyncListResult.Success(emptyList())
        val profiles = ArrayList<SyncProfile>(lines.size)
        val seenIds = HashSet<String>()
        val seenPorts = HashSet<Int>()
        for (line in lines) {
            val m = PROFILE_LINE.matchEntire(line) ?: return SyncListResult.Failure("PROFILE_LIST_INVALID")
            val name = m.groupValues[1]
            val id = m.groupValues[2]
            val port = m.groupValues[3].toIntOrNull()
            if (name.isBlank() || port == null || port !in 53000..53999 || !seenIds.add(id) || !seenPorts.add(port)) {
                return SyncListResult.Failure("PROFILE_LIST_INVALID")
            }
            profiles += SyncProfile(id, name, port)
        }
        return SyncListResult.Success(profiles)
    }

    /** `Error (CODE): message` printed by the launcher CLI on standard error. */
    fun errorCode(line: String): String? =
        ERROR_LINE.find(line.trim().removePrefix("\uFEFF"))?.groupValues?.get(1)

    fun connectEvent(line: String): SyncConnectEvent? {
        val text = line.trim()
        if (!text.startsWith("{") || !text.endsWith("}")) return null
        val event = JSON_EVENT.find(text)?.groupValues?.get(1) ?: return null
        return when (event) {
            "need-code" -> SyncConnectEvent.NeedCode
            "waiting" -> SyncConnectEvent.Waiting
            "done" -> SyncConnectEvent.Done
            "check-number" -> JSON_NUMBER.find(text)?.groupValues?.get(1)
                ?.takeIf { CHECK_NUMBER.matches(it) }?.let { SyncConnectEvent.CheckNumber(it) }
            "error" -> JSON_CODE.find(text)?.groupValues?.get(1)
                ?.takeIf { CODE.matches(it) }?.let { SyncConnectEvent.Error(it) }
            else -> null
        }
    }

    fun handoffEvent(line: String): SyncHandoffEvent? {
        val text = line.trim()
        if (!text.startsWith("{") || !text.endsWith("}")) return null
        val event = JSON_EVENT.find(text)?.groupValues?.get(1) ?: return null
        return when (event) {
            "ready" -> SyncHandoffEvent.Ready
            "error" -> JSON_CODE.find(text)?.groupValues?.get(1)
                ?.takeIf { CODE.matches(it) }?.let { SyncHandoffEvent.Error(it) }
            else -> null
        }
    }
}

/** How the check number is shown to be compared with the owner page. It stays six digits including leading zeros. */
object SyncFormat {
    fun checkNumber(number: String): String =
        if (number.length == 6 && number.all { it.isDigit() }) number.take(3) + " " + number.drop(3) else number
}

/** Everything the Sync profiles page says in its own words. Launcher messages are never shown raw. */
object SyncMessages {
    const val PAIRED = "This device is paired. Synced profiles are ready below."
    const val CANCELLED = "Pairing cancelled. Nothing was saved on this computer."
    const val CANCEL_UNCONFIRMED = "Pairing was stopped, but E-Cloudstream Sync did not confirm the cancel. This device may still have been paired: check the synced profiles and the owner page before you try again."
    const val STARTUP_LIST_FAILED = "Synced profiles could not be checked, so the local Default profile was opened. Restart e-cloudstream to try again."
    const val LINK_HELD = "A link is waiting. It opens only if you choose Default. A synced profile does not receive it: open the link again after that profile has started."
    const val CHECK_NUMBER_HINT = "Type this number on the owner page in your browser, then approve this device there. If the owner page shows a different number, press Cancel."
    const val WAITING = "Waiting for approval…"
    const val CANCELLING = "Cancelling pairing…"
    const val INVALID_SERVER_HINT = "Enter the server address only, for example 192.168.50.10 or 192.168.50.10:8444."
    const val OWNER_PAGE_HINT = "On a phone or PC, open the owner page, sign in and choose Add device. Pick one profile, all profiles, or create a new one for this device. Then enter the server address and the short code shown there."
    const val SWITCH_WARNING = "e-cloudstream closes after saving, then E-Cloudstream Sync opens this profile in its own data folder. Your current profile and Default are not changed. If e-cloudstream cannot close cleanly or E-Cloudstream Sync is not ready, nothing is switched."
    const val APPIMAGE_NOTE = "Switching profiles from inside the Linux AppImage is disabled, so the temporary AppImage mount is never saved as the app path. Pairing and your existing synced profiles and settings are unchanged. Use an installed package (.deb, .rpm or .tar.gz) to close and switch profiles."
    fun switchAction(profileName: String): String = "Close and switch to $profileName"
    fun switchTitle(profileName: String): String = "Close and switch to $profileName?"

    private fun clean(code: String): String {
        val safe = code.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' || it == '_' }.take(64)
        return safe.ifEmpty { "ERROR" }
    }

    fun pairError(code: String): String = when (val c = clean(code)) {
        "BAD_CODE", "INVALID_CODE" -> "The short code is wrong, expired or already used. Check the code on the owner page and try again."
        "CODE_REQUIRED" -> "Enter the short code shown on the owner page."
        "BAD_ARGS", "BAD_TARGET" -> INVALID_SERVER_HINT
        "OFFLINE" -> "The sync server could not be reached. Check the server address and that the server is running."
        "TLS_ERROR" -> "A secure connection to the server could not be made."
        "CERT_CHANGED" -> "The server's certificate changed during pairing. Nothing was saved. Start again for a new code."
        "PAIR_CANCELLED" -> "Pairing was cancelled on the owner page, or the check number did not match. Nothing was saved."
        "PAIR_EXPIRED" -> "The pairing code expired before the device was approved. Start again for a new code."
        "SESSION_LOST" -> "The pairing session ended or the server restarted. Start again for a new code."
        "PAIR_FAILED" -> "The pairing could not be completed. Nothing was saved; start again for a new code."
        "BAD_BUNDLE" -> "The server's answer could not be read. Nothing was saved."
        "SERVER_ERROR" -> "The sync server gave an unexpected answer. Check that the address is the E-Cloudstream Sync server and try again."
        "SERVER_MISMATCH" -> "This computer is already paired with a different server. Nothing was changed."
        "PROFILE_EXISTS" -> "A synced profile with the same name already exists on this computer. Nothing was changed."
        "PROFILE_KEY_MISMATCH" -> "A profile with the same ID already exists on this computer with a different key. Nothing was changed."
        "CONFIG_INVALID" -> "E-Cloudstream Sync's settings on this computer could not be read. Nothing was changed."
        "UNSAFE_PATH" -> "E-Cloudstream Sync refused a folder on this computer for safety. Nothing was changed."
        "PROFILE_WRITE_FAILED" -> "The synced profile could not be saved on this computer. Nothing was changed."
        "REVOKE_FAILED" -> "The old device registration could not be removed. Nothing was changed."
        "CANCELLED" -> CANCELLED
        "ALREADY_CONNECTING" -> "Another E-Cloudstream Sync setup step is already running on this computer. Wait for it to finish, then try again."
        "CONNECT_LOCK_UNREADABLE" -> "E-Cloudstream Sync's setup lock could not be read. Restart the computer, or remove the lock only if no E-Cloudstream Sync setup is running."
        "CONNECT_PENDING" -> "A previous E-Cloudstream Sync pairing is still waiting to finish. Run E-Cloudstream Sync again to complete it before starting a new pairing."
        "CONFIRM_PENDING" -> "The sync server could not be reached to finish confirming this device. Your setup was kept and will be finished the next time E-Cloudstream Sync runs."
        "REVOKE_PENDING" -> "This device is paired, but the old registration could not be retired yet. E-Cloudstream Sync keeps the new setup and finishes retiring the old one the next time it runs."
        "DEVICE_REVOKED" -> "The new device registration is no longer active on the server. The previous working setup was restored; nothing was lost. Start pairing again."
        "RETIRE_REFUSED" -> "The server refused to retire the previous device registration. The previous working setup was restored; nothing was lost. Start pairing again."
        "PROFILE_GRANT_MISSING" -> "The owner's selection does not include every synced profile already on this computer. On the owner page select all profiles (or include the missing ones) and try again. Nothing was changed."
        "SOURCE_SESSION_INVALID" -> "E-Cloudstream Sync could not verify the previous session for this window. Nothing was changed."
        "PROFILE_INVALID", "PROFILE_NOT_FOUND", "AMBIGUOUS_NAME", "BAD_KEY" ->
            "A synced profile could not be read on this computer. Nothing was changed."
        "START_FAILED" -> "E-Cloudstream Sync could not be started from its bundled runtime."
        "LAUNCHER_MISSING" -> "E-Cloudstream Sync is not bundled in this installation. Use the installed e-cloudstream with E-Cloudstream Sync."
        "TIMEOUT" -> "E-Cloudstream Sync took too long to answer. Check that it is installed correctly and try again."
        else -> "Pairing failed ($c)."
    }

    /** Messages after the person confirmed the switch. Every failure leaves e-cloudstream running. */
    fun launchError(code: String, profileName: String): String = when (val c = clean(code)) {
        "APP_RUNNING" -> "Another e-cloudstream window is already running, so \"$profileName\" was not opened. Close it first. This window stayed open and nothing was switched."
        "ALREADY_OPEN" -> "\"$profileName\" is already open. Close that window first or switch back to it. This window stayed open."
        "PORT_IN_USE" -> "Another program is using the port for \"$profileName\". Close it and try again. This window stayed open."
        "NOT_PAIRED" -> "This computer is not paired yet. Connect it above first. This window stayed open."
        "APP_MISSING" -> "E-Cloudstream Sync does not know where e-cloudstream is installed. Run its config --app command for this installation, then try again. This window stayed open."
        "APP_PINNED" -> "This copy of e-cloudstream has fixed launch options, so E-Cloudstream Sync refused to open it. This window stayed open."
        "APP_FAILED" -> "e-cloudstream closed with an error right after starting. Nothing was synced."
        "CONFIG_INVALID" -> "E-Cloudstream Sync's settings file could not be read. Fix it in a terminal with the launcher's config --app command. This window stayed open."
        "START_FAILED" -> "E-Cloudstream Sync could not be started from its bundled runtime. This window stayed open."
        "LAUNCHER_MISSING" -> "E-Cloudstream Sync is not bundled in this installation. Use the installed e-cloudstream with E-Cloudstream Sync. This window stayed open."
        "LOCAL_EMPTY" -> "The local profile for \"$profileName\" looks empty or damaged. Restore a backup before opening it. This window stayed open."
        "STORE_UNREADABLE", "SETTINGS_INVALID" -> "The local profile for \"$profileName\" could not be read. Restore a backup before opening it. This window stayed open."
        "MASS_DELETE" -> "Sync paused because too much would be deleted at once. Nothing was lost. Ask for help before forcing it. This window stayed open."
        "PROFILE_NOT_FOUND" -> "That synced profile no longer exists on this computer. This window stayed open."
        "AMBIGUOUS_NAME" -> "More than one synced profile has that name. This window stayed open."
        "UNSAFE_PATH" -> "E-Cloudstream Sync refused a folder on this computer for safety. This window stayed open."
        "OFFLINE" -> "The sync server could not be reached. This window stayed open; nothing was switched."
        "TIMEOUT" -> "E-Cloudstream Sync was not ready in time. This window stayed open and nothing was switched."
        "APPIMAGE_UNSUPPORTED" -> APPIMAGE_NOTE
        "EXIT_BLOCKED" -> "e-cloudstream could not close cleanly, so it was left open and nothing was switched. Save any unsaved work and try again."
        "PROCEED_FAILED" -> "E-Cloudstream Sync stopped before the switch could begin. This window stayed open and nothing was switched."
        "HANDOFF_ABORTED", "ABORTED" -> "The switch did not start. This window stayed open and nothing was switched."
        "CALLER_NOT_RUNNING" -> "E-Cloudstream Sync could not verify this window, so it was not closed. Try again."
        "BAD_ARGS" -> "E-Cloudstream Sync rejected the switch request. This window stayed open and nothing was switched."
        "AFTER_EXIT_TIMEOUT" -> "E-Cloudstream Sync timed out waiting for the switch. This window stayed open."
        "ALREADY_CONNECTING" -> "Another E-Cloudstream Sync setup step is already running. Wait for it to finish, then try again. This window stayed open."
        "CONNECT_PENDING" -> "A previous E-Cloudstream Sync pairing is still waiting to finish. Run E-Cloudstream Sync again before switching profiles. This window stayed open."
        "CONFIRM_PENDING" -> "The sync server could not be reached to finish confirming this device. Your setup was kept; try again later. This window stayed open."
        "REVOKE_PENDING" -> "The old registration could not be retired yet. E-Cloudstream Sync kept the new setup and will finish it the next time it runs."
        "DEVICE_REVOKED" -> "The new device registration is no longer active on the server. The previous working setup was restored; start pairing again. This window stayed open."
        "RETIRE_REFUSED" -> "The server refused to retire the previous device registration. The previous working setup was restored; start pairing again. This window stayed open."
        "PROFILE_GRANT_MISSING" -> "The owner's selection does not include every synced profile on this computer. Select all profiles on the owner page and pair again before switching. This window stayed open."
        "SOURCE_SESSION_INVALID" -> "E-Cloudstream Sync could not verify the previous session for this window, so nothing was switched. This window stayed open. Close e-cloudstream and start the profile from E-Cloudstream Sync."
        else -> "E-Cloudstream Sync could not switch to \"$profileName\" ($c). This window stayed open."
    }

    fun listError(code: String): String = when (val c = clean(code)) {
        "START_FAILED" -> "E-Cloudstream Sync could not be started from its bundled runtime."
        "LAUNCHER_MISSING" -> "E-Cloudstream Sync is not bundled in this installation. Use the installed e-cloudstream with E-Cloudstream Sync."
        "TIMEOUT" -> "E-Cloudstream Sync took too long to list the synced profiles."
        "PROFILE_LIST_INVALID" -> "The synced profiles could not be read: the launcher's answer was not understood."
        else -> "The synced profiles could not be read ($c)."
    }
}
