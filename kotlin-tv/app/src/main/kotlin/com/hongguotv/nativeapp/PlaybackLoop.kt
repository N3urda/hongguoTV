// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/** An episode-local interval. Never seeks while the user is scrubbing. */
internal class PlaybackLoop {
    var start: Long? = null
        private set
    var end: Long? = null
        private set

    fun markStart(position: Long) {
        start = position.coerceAtLeast(0)
        end = null
    }

    fun markEnd(position: Long): Boolean {
        val from = start ?: return false
        if (position - from < 1000) return false
        end = position
        return true
    }

    fun target(position: Long): Long? = end?.takeIf { position >= it }?.let { start }

    fun clear() {
        start = null
        end = null
    }
}
