package com.lagradost.desktop.tv

/** The keys of TV mode's on-screen keyboard that do something other than typing a character */
object TvKeyboardKeys {
    const val SHIFT = "shift"
    const val SYMBOLS = "symbols"
    const val SPACE = "space"
    const val BACKSPACE = "backspace"
    const val CLEAR = "clear"
    const val CANCEL = "cancel"
    const val DONE = "done"

    /** The bottom row: shift, symbols, space, delete, clear, cancel, done */
    val actions = listOf(SHIFT, SYMBOLS, SPACE, BACKSPACE, CLEAR, CANCEL, DONE)

    /** Lower-case letter keys. `.` `/` `:` sit on this page too: an address or a server URL is typed with as few page changes as possible */
    val letters: List<List<String>> = listOf(
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", "@"),
        listOf("z", "x", "c", "v", "b", "n", "m", ".", "/", ":"),
    )

    /** The symbols page: what a URL, a server address or a password needs (`- _ : / @ # & ? = +` and more) */
    val symbols: List<List<String>> = listOf(
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        listOf("-", "_", ":", "/", "@", "#", "&", "?", "=", "+"),
        listOf("!", "$", "%", "*", "(", ")", "[", "]", "{", "}"),
        listOf(".", ",", "'", "\"", ";", "~", "^", "|", "<", ">"),
    )
}

/**
 * What the on-screen keyboard of TV mode holds while it is open: the text typed so far, upper case and the symbols page. Plain Kotlin: the
 * panel draws it and sends keys to it, tests type with it.
 */
class TvKeyboardModel(initial: String = "") {
    var text: String = initial
        private set
    var shift: Boolean = false
        private set
    var symbols: Boolean = false
        private set

    /** The key rows of the page shown now (upper case on the letter page when shift is on) */
    val rows: List<List<String>>
        get() = if (symbols) TvKeyboardKeys.symbols else TvKeyboardKeys.letters.map { row -> if (shift) row.map { it.uppercase() } else row }

    /** The keys as cursor lines: the four rows are one grid (moving up and down keeps the column), the actions a row of their own; every row wraps left and right around its own ends */
    fun lines(): List<TvLine> = rows.mapIndexed { i, keys -> TvLine("k$i", keys, group = "keys", wrap = true) } + TvLine("actions", TvKeyboardKeys.actions, wrap = true)

    /** The character a key types, null for the action keys */
    fun char(key: String): String? = when (key) {
        in TvKeyboardKeys.actions -> null
        in TvKeyboardKeys.letters.flatten() -> if (shift && !symbols) key.uppercase() else key
        else -> key
    }

    /**
     * Presses a key: the character it types (also added to [text]), or null when the key only changes the page, removes text or finishes.
     * SHIFT toggles upper case on the letter page (from the symbols page it goes back to upper-case letters); SYMBOLS toggles the symbols page.
     */
    fun press(key: String): String? = when (key) {
        TvKeyboardKeys.SHIFT -> {
            if (symbols) { symbols = false; shift = true } else shift = !shift
            null
        }
        TvKeyboardKeys.SYMBOLS -> {
            symbols = !symbols
            if (symbols) shift = false
            null
        }
        TvKeyboardKeys.SPACE -> " ".also { text += it }
        TvKeyboardKeys.BACKSPACE -> { if (text.isNotEmpty()) text = text.dropLast(1); null }
        TvKeyboardKeys.CLEAR -> { text = ""; null }
        else -> char(key)?.also { text += it }
    }

    /** A character from a real keyboard */
    fun type(hardware: String) { text += hardware }

    /** Replaces the whole text at once: the phone's keyboard typed it on the bridge (shown the same way as remote typing) */
    fun replace(next: String) { text = next }

    /** The Delete key of a real keyboard */
    fun backspace() { if (text.isNotEmpty()) text = text.dropLast(1) }

    /** What the box shows: the text, or one dot per character for a password so nothing of it is ever on the screen */
    fun display(password: Boolean): String = if (password) "•".repeat(text.length) else text

    /** The caption of a key */
    fun label(key: String, doneLabel: String): String = when (key) {
        TvKeyboardKeys.SPACE -> "Space"
        TvKeyboardKeys.BACKSPACE -> "Delete"
        TvKeyboardKeys.CLEAR -> "Clear"
        TvKeyboardKeys.CANCEL -> "Cancel"
        TvKeyboardKeys.DONE -> doneLabel
        TvKeyboardKeys.SHIFT -> if (shift) "abc" else "Shift"
        TvKeyboardKeys.SYMBOLS -> if (symbols) "ABC" else "#+="
        else -> char(key) ?: key
    }

    /** Types [wanted] with the keys of this keyboard, changing the page only when the character is not on it. Returns the keys pressed. */
    fun typeWithKeys(wanted: String): List<String> {
        val pressed = ArrayList<String>()
        fun pressKey(k: String) { press(k); pressed += k }
        fun find(s: String): String? = rows.flatten().firstOrNull { char(it) == s }
        for (ch in wanted) {
            val s = ch.toString()
            var key = find(s)
            if (key == null && !symbols) {
                // the other shift state of the letter page (upper case / lower case)
                pressKey(TvKeyboardKeys.SHIFT)
                key = find(s)
            }
            if (key == null && symbols) {
                // back to the letters: lower case for a lower-case letter, upper case otherwise
                if (s in TvKeyboardKeys.letters.flatten()) pressKey(TvKeyboardKeys.SYMBOLS) else pressKey(TvKeyboardKeys.SHIFT)
                key = find(s)
            }
            if (key == null) {
                pressKey(TvKeyboardKeys.SYMBOLS)
                key = find(s)
            }
            if (key != null) pressKey(key)
        }
        return pressed
    }
}