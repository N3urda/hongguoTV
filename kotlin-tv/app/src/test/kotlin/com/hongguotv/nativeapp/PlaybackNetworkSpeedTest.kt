// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackNetworkSpeedTest {
    @Test fun formatsTheRateFromElapsedTimeAndSamplesAtMostOncePerSecond() {
        val speed = PlaybackNetworkSpeed()
        assertEquals("网速 —", speed.sample(0) { 4_096L })
        assertNull(speed.sample(999) { error("Sampled too soon") })
        val next = 4_096L + 25 * 1_024
        assertEquals("网速 20 KB/s", speed.sample(1_250) { next })
        val later = next + 1_572_864
        assertEquals("网速 1.5 MB/s", speed.sample(2_250) { later })
        assertEquals("网速 0 KB/s", speed.sample(3_250) { later })
    }

    @Test fun treatsAnUnavailableOrResetCounterAsUnmeasured() {
        val speed = PlaybackNetworkSpeed()
        assertEquals("网速 —", speed.sample(0) { -1L })
        assertEquals("网速 —", speed.sample(1_000) { 3_072L })
        assertEquals("网速 —", speed.sample(2_000) { 1_024L })
        assertEquals("网速 2 KB/s", speed.sample(3_000) { 3_072L })
        speed.reset()
        assertEquals("网速 —", speed.sample(3_010) { 20_480L })
    }
}
