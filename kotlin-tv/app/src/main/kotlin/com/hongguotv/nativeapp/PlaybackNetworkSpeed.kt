// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import java.util.Locale

/** Samples the app's cumulative receive counter at most once per second. */
internal class PlaybackNetworkSpeed {
    private var sampledAt: Long? = null
    private var receivedBytes = -1L

    fun reset() {
        sampledAt = null
        receivedBytes = -1L
    }

    fun sample(now: Long, readReceivedBytes: () -> Long): String? {
        val elapsed = sampledAt?.let { now - it }
        if (elapsed != null && elapsed in 0L until 1_000L) return null

        val previousBytes = receivedBytes
        receivedBytes = readReceivedBytes()
        sampledAt = now
        if (elapsed == null || elapsed <= 0L || previousBytes < 0 || receivedBytes < previousBytes) return "网速 —"

        val kilobytesPerSecond = (receivedBytes - previousBytes) * 1_000.0 / elapsed / 1_024
        return if (kilobytesPerSecond >= 1_024) {
            String.format(Locale.ROOT, "网速 %.1f MB/s", kilobytesPerSecond / 1_024)
        } else "网速 ${kilobytesPerSecond.toLong()} KB/s"
    }
}
