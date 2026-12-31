package com.lagradost.desktop.runtime.ui

import androidx.compose.ui.input.key.KeyEvent

/**
 * TV mode's bridge to the text fields of extension screens and dialogs (Android EditText views drawn by the runtime, such as an extension's
 * login form): the remote's OK opens the on-screen keyboard of TV mode (hidden for password fields), the arrows leave the field, and the focus
 * is reported so the shared keyboard focus handling knows text is being typed and Back leaves the field first.
 *
 * TV mode (`ui.tv.TvTextInputBridge`) sets the handler while it is on; both are null in desktop mode, where the fields take the keys themselves.
 */
object TvTextInput {
    /** A key on a field in TV mode: (key event, text in the field, is it a password field, put text into the field, give the field its focus back) */
    @Volatile
    var keyHandler: ((KeyEvent, String, Boolean, (String) -> Unit, () -> Unit) -> Boolean)? = null

    /** A field gained or lost focus (token, focused) */
    @Volatile
    var onFieldFocus: ((Any, Boolean) -> Unit)? = null

    /** An arrow key on a field of an extension dialog: direction 0 up, 1 down, 2 left, 3 right; true when TV mode moved the focus itself */
    @Volatile
    var onDirection: ((Int) -> Boolean)? = null

    fun set(
        handler: ((KeyEvent, String, Boolean, (String) -> Unit, () -> Unit) -> Boolean)?,
        focus: ((Any, Boolean) -> Unit)?,
        direction: ((Int) -> Boolean)? = null,
    ) {
        keyHandler = handler
        onFieldFocus = focus
        onDirection = direction
    }

    fun clear() {
        keyHandler = null
        onFieldFocus = null
        onDirection = null
    }
}
