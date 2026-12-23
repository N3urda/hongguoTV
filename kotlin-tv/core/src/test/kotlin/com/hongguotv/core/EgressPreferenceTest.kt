// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EgressPreferenceTest {
    private val v4 = InetAddress.getByName("192.0.2.1")
    private val v6 = InetAddress.getByName("2001:db8::1")
    private fun fixed(addresses: List<InetAddress>): Dns =
        object : Dns {
            override fun lookup(hostname: String) = addresses
        }
    private val mixed = EgressPreference.wrap(fixed(listOf(v6, v4)))

    @After fun restoreAuto() {
        EgressPreference.mode = EgressMode.AUTO
    }

    @Test fun autoPreservesSystemOrderIncludingIpv6First() {
        EgressPreference.mode = EgressMode.AUTO
        assertEquals(listOf(v6, v4), mixed.lookup("example.invalid"))
    }

    @Test fun ipv4DropsAaaaAndKeepsARecords() {
        EgressPreference.mode = EgressMode.IPV4
        assertEquals(listOf(v4), mixed.lookup("example.invalid"))
    }

    @Test fun ipv6OnlyHostFailsWithUnknownHostInsteadOfBlackhole() {
        EgressPreference.mode = EgressMode.IPV4
        val v6Only = EgressPreference.wrap(fixed(listOf(v6)))
        try {
            v6Only.lookup("example.invalid")
            fail("IPv6-only resolution must surface UnknownHostException")
        } catch (expected: UnknownHostException) {
            assertTrue(PlayRetryPlan.temporary(expected))
        }
    }

    @Test fun literalIpv4PassesThroughUnderIpv4Mode() {
        EgressPreference.mode = EgressMode.IPV4
        val literal = EgressPreference.dns.lookup("192.0.2.7")
        assertEquals(1, literal.size)
        assertEquals("192.0.2.7", literal[0].hostAddress)
    }

    @Test fun switchingModeTakesEffectOnTheSameDnsInstance() {
        EgressPreference.mode = EgressMode.IPV4
        assertEquals(listOf(v4), mixed.lookup("example.invalid"))
        EgressPreference.mode = EgressMode.AUTO
        assertEquals(listOf(v6, v4), mixed.lookup("example.invalid"))
    }

    @Test fun labelsMatchSettingsPicker() {
        assertEquals("自动", EgressMode.AUTO.label)
        assertEquals("仅 IPv4", EgressMode.IPV4.label)
        assertEquals(EgressMode.AUTO, EgressMode.entries.first())
    }
}
