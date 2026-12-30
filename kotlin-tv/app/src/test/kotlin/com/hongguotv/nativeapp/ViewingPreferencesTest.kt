// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.*
import org.junit.Test

class ViewingPreferencesTest {
    @Test fun seniorModeIsOptInAndIndependentOfKidsMode() {
        assertFalse(ViewingPreferences.decode(emptyMap<String, Any>()).seniorMode)
        assertFalse(ViewingPreferences.decode(mapOf("seniorMode" to "true")).seniorMode)
        assertTrue(ViewingPreferences.decode(mapOf("seniorMode" to true)).seniorMode)
    }

    @Test fun segmentMustHaveOrderedPointsAndCanBeCleared() {
        val segment = PlaybackLoop()
        assertFalse(segment.markEnd(5000))
        segment.markStart(4000)
        assertFalse(segment.markEnd(4500))
        assertTrue(segment.markEnd(7000))
        assertNull(segment.target(6999))
        assertEquals(4000L, segment.target(7000))
        segment.markStart(1000)
        assertNull(segment.target(9000))
        assertTrue(segment.markEnd(3000))
        segment.clear()
        assertNull(segment.target(4000))
    }

    @Test fun seekStepsRestoreIndependentlyAndAccelerateAfterFourRepeats() {
        fun decode(tap: Any, hold: Any) =
            ViewingPreferences.decode(mapOf("seekTap" to tap, "seekHold" to hold)).seekSteps
        assertEquals(SeekSteps(), decode("3", -1))
        assertEquals(SeekSteps(5, 30), decode(5, 99))
        val steps = decode(3, 15)
        assertEquals(3000L, steps.millis(0))
        assertEquals(3000L, steps.millis(4))
        assertEquals(15000L, steps.millis(5))
    }

    @Test fun kidsModeRequiresExplicitOptIn() {
        assertFalse(ViewingPreferences.decode(emptyMap<String, Any>()).kidsMode)
        assertFalse(ViewingPreferences.decode(mapOf("kidsMode" to "true")).kidsMode)
        assertTrue(ViewingPreferences.decode(mapOf("kidsMode" to true)).kidsMode)
    }

    @Test fun preservesLegacySoftwareDecodingAndPrefersAnExplicitMode() {
        assertEquals(VideoDecoderMode.AUTOMATIC, ViewingPreferences.decode(emptyMap<String, Any>()).videoDecoderMode)
        assertEquals(VideoDecoderMode.SOFTWARE_ONLY, ViewingPreferences.decode(mapOf("forceSoftwareDecoding" to true)).videoDecoderMode)
        assertEquals(VideoDecoderMode.AUTOMATIC, ViewingPreferences.decode(mapOf("forceSoftwareDecoding" to "true")).videoDecoderMode)
        for (mode in VideoDecoderMode.entries) {
            val saved = mapOf("videoDecoderMode" to mode.name, "forceSoftwareDecoding" to true)
            assertEquals(mode, ViewingPreferences.decode(saved).videoDecoderMode)
        }
        val invalid = mapOf("videoDecoderMode" to "unknown", "forceSoftwareDecoding" to true)
        assertEquals(VideoDecoderMode.SOFTWARE_ONLY, ViewingPreferences.decode(invalid).videoDecoderMode)
    }

    @Test fun crossSeasonAutoplayIsOptInAndPersistsDecodedChoice() {
        assertFalse(ViewingPreferences.decode(emptyMap<String, Any>()).seasonAutoplay)
        assertTrue(ViewingPreferences.decode(mapOf("seasonAutoplay" to true)).seasonAutoplay)
        assertFalse(ViewingPreferences.decode(mapOf("seasonAutoplay" to "true")).seasonAutoplay)
    }

    @Test fun portraitPlaybackIsOptInAndRequiresABooleanChoice() {
        assertFalse(ViewingPreferences.decode(emptyMap<String, Any>()).portraitPlayback)
        assertTrue(ViewingPreferences.decode(mapOf("portraitPlayback" to true)).portraitPlayback)
        assertFalse(ViewingPreferences.decode(mapOf("portraitPlayback" to "true")).portraitPlayback)
    }

    @Test fun networkSpeedIsOptInAndRequiresABooleanChoice() {
        assertFalse(ViewingPreferences.decode(emptyMap<String, Any>()).showNetworkSpeed)
        assertTrue(ViewingPreferences.decode(mapOf("showNetworkSpeed" to true)).showNetworkSpeed)
        assertFalse(ViewingPreferences.decode(mapOf("showNetworkSpeed" to "true")).showNetworkSpeed)
    }
    @Test fun egressDefaultsToAutoAndPersistsAnExplicitIpv4Choice() {
        assertEquals(com.hongguotv.core.EgressMode.AUTO, ViewingPreferences.decode(emptyMap<String, Any>()).egressMode)
        for (mode in com.hongguotv.core.EgressMode.entries) {
            assertEquals(mode, ViewingPreferences.decode(mapOf("egressMode" to mode.name)).egressMode)
        }
        assertEquals(com.hongguotv.core.EgressMode.AUTO, ViewingPreferences.decode(mapOf("egressMode" to "IPV6")).egressMode)
        assertEquals(com.hongguotv.core.EgressMode.AUTO, ViewingPreferences.decode(mapOf("egressMode" to true)).egressMode)
    }
    @Test fun oldInstallKeepsHomeAndAutoplay() {
        val p = ViewingPreferences.decode(emptyMap<String, Any>())
        assertEquals(0, p.initialTab())
        assertTrue(p.homeAutoplay)
        assertEquals(1, p.clockMode)
    }
    @Test fun everyNavigationTabCanBeSelectedDirectly() {
        for (tab in 0..8) {
            assertEquals(tab, ViewingPreferences.decode(mapOf("startupTab" to tab)).initialTab())
        }
    }
    @Test fun previousPreviewHistoryChoiceIsPreservedAndRememberChoiceFallsBackHome() {
        assertEquals(4, ViewingPreferences.decode(mapOf("startupPage" to 1)).initialTab())
        assertEquals(0, ViewingPreferences.decode(mapOf("startupPage" to 2, "lastTab" to 3)).initialTab())
        assertEquals(1, ViewingPreferences.decode(mapOf("startupTab" to 1, "startupPage" to 1)).initialTab())
    }
    @Test fun invalidStorageFallsBackWithoutBreakingStartup() {
        val p = ViewingPreferences.decode(mapOf("startupTab" to 9, "clockMode" to -1, "homeAutoplay" to "false"))
        assertEquals(0, p.initialTab())
        assertEquals(1, p.clockMode)
        assertTrue(p.homeAutoplay)
    }
    @Test fun automaticQualityDefaultsOnButPreservesAnExplicitOffChoice() {
        assertTrue(ViewingPreferences.decode(emptyMap<String, Any>()).autoQualityDowngrade)
        assertTrue(ViewingPreferences.decode(mapOf("autoQualityDowngrade" to "false")).autoQualityDowngrade)
        assertFalse(ViewingPreferences.decode(mapOf("autoQualityDowngrade" to false)).autoQualityDowngrade)
    }

}
