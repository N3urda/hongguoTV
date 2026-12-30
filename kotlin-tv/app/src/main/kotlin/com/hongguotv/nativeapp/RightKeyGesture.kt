// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.os.Handler
import android.view.KeyEvent
import android.view.ViewConfiguration

/** Commit a tap only on release. A held right key never also seeks. */
internal class RightKeyGesture(
    private val handler: Handler,
    private val tap: () -> Unit,
    private val boost: () -> Unit,
    private val restore: () -> Unit,
) {
    private var pressed = false
    private var held = false
    private val timeout = ViewConfiguration.getLongPressTimeout().toLong()
    private val activate = Runnable {
        if (pressed && !held) {
            held = true
            boost()
        }
    }

    fun handle(event: KeyEvent, enabled: Boolean): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (event.action == KeyEvent.ACTION_DOWN) cancel()
            return false
        }
        if (event.action == KeyEvent.ACTION_UP) {
            if (!pressed) return false
            val seek = !event.isCanceled && !held && event.eventTime - event.downTime < timeout
            cancel()
            if (seek) tap()
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (event.repeatCount == 0) {
            cancel()
            if (!enabled) return false
            pressed = true
            handler.postAtTime(activate, event.downTime + timeout)
        } else if (pressed && (event.isLongPress || event.eventTime - event.downTime >= timeout)) {
            activate.run()
        }
        return pressed
    }

    fun cancel() {
        if (!pressed) return
        handler.removeCallbacks(activate)
        pressed = false
        if (held) restore()
        held = false
    }
}
