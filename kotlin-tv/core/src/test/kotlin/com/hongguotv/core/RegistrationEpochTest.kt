// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class RegistrationEpochTest {
    @Test fun epochChangeRefreshesNeverPlayableIdentityWhileSameEpochReusesIt() {
        var epoch = 1L
        var registrations = 0
        val session = PlaybackDeviceSession(registrationEpoch = { epoch }) {
            registrations++
            DeviceRegister.Registered("${registrations}23", "456", registrationEpoch = epoch)
        }
        val http = OkHttpClient()
        val original = session.profile(http)
        assertFalse(original.hasPlayableModel)
        assertSame(original, session.profile(http))
        assertEquals(1, registrations)
        epoch = 2
        val refreshed = session.profile(http)
        assertNotSame(original, refreshed)
        assertEquals(2L, refreshed.registrationEpoch)
        assertEquals(2, registrations)
        assertEquals("123", original.values["device_id"])
        assertSame(refreshed, session.profile(http))
        assertEquals(2, registrations)
    }

    @Test fun failedRefreshKeepsOldIdentityAndDoesNotRepeatWithinCooldown() {
        var epoch = 1L
        var attempts = 0
        val session = PlaybackDeviceSession(registrationEpoch = { epoch }) {
            attempts++
            if (epoch == 2L) throw IOException("unavailable")
            DeviceRegister.Registered("123", "456", registrationEpoch = epoch)
        }
        val http = OkHttpClient()
        val original = session.profile(http)
        epoch = 2
        assertSame(original, session.profile(http))
        assertEquals(2, attempts)
        assertSame(original, session.profile(http))
        assertEquals(2, attempts)
    }
}
