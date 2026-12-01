// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

/** Detect silent decoder stalls only while buffered video should be rendering. */
internal class PlaybackStallGuard(private val timeoutMs: Long = 20_000) {
    private var episode = ""
    private var lastFrameSample: Pair<Int?, Long>? = null
    private var lastProgressAt = 0L
    private var recoveries = 0

    fun suspendObservation() { lastFrameSample = null }

    fun offer(episodeId: String, now: Long, frames: Int?, eligible: Boolean, videoFrameSequence: Long = 0L): Boolean {
        if (episodeId != episode) {
            episode = episodeId
            recoveries = 0
            lastFrameSample = null
        }
        if (!eligible || episodeId.isEmpty() || (frames == null && videoFrameSequence == 0L)) {
            lastFrameSample = null
            lastProgressAt = now
            return false
        }
        val frameSample = frames to videoFrameSequence
        if (frameSample != lastFrameSample) {
            lastFrameSample = frameSample
            lastProgressAt = now
            return false
        }
        if (recoveries >= 2 || now - lastProgressAt < timeoutMs) return false
        recoveries++
        lastFrameSample = null
        lastProgressAt = now
        return true
    }
}
