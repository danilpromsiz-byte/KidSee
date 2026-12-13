package com.kidsee.app.ui.components

import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type

/**
 * Shared key handler for PIN screens and dialogs so physical keyboards,
 * emulators, and Android TV remotes with number pads can enter digits directly.
 */
fun handlePinKeyEvent(
    event: KeyEvent,
    onDigit: (String) -> Unit,
    onBackspace: () -> Unit,
    onClear: () -> Unit
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    val native = event.nativeKeyEvent
    val keyCode = native.keyCode

    return when (keyCode) {
        in AndroidKeyEvent.KEYCODE_0..AndroidKeyEvent.KEYCODE_9 -> {
            onDigit((keyCode - AndroidKeyEvent.KEYCODE_0).toString())
            true
        }
        in AndroidKeyEvent.KEYCODE_NUMPAD_0..AndroidKeyEvent.KEYCODE_NUMPAD_9 -> {
            onDigit((keyCode - AndroidKeyEvent.KEYCODE_NUMPAD_0).toString())
            true
        }
        AndroidKeyEvent.KEYCODE_DEL -> {
            onBackspace()
            true
        }
        AndroidKeyEvent.KEYCODE_CLEAR -> {
            onClear()
            true
        }
        else -> {
            val ch = native.unicodeChar.toChar()
            if (ch in '0'..'9') {
                onDigit(ch.toString())
                true
            } else {
                false
            }
        }
    }
}
