// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test

class RouteHealthTest {
    @Test fun recentSuccessThenFailuresCooldownRecoveryAndReset() {
        var time = 10L
        val metrics = RouteHealth { time }
        val hosts = listOf(PlaybackRouteTag.B, PlaybackRouteTag.HL).map { PlaybackRouteTag.resolve(it)!! }
        metrics.measure(hosts[1], "current") { time += 45; true }
        assertEquals(hosts[1], metrics.order(hosts).first())
        metrics.measure(hosts[0], "prefetch") { true }
        assertTrue(metrics.report("current").startsWith("本集最近取流 · 线路 HL"))
        assertTrue(metrics.report("current").contains("45 ms"))
        repeat(2) { metrics.begin(hosts[1], "next")(false) }
        assertEquals(hosts.take(1), metrics.order(hosts))
        metrics.reset(false)
        assertEquals(hosts, metrics.order(hosts))
        val stale = metrics.begin(hosts[0], "old")
        metrics.reset(true)
        stale(true)
        assertFalse(metrics.report("old").contains("线路 B"))
    }

    @Test fun onlyProbeOneWhenAllCooling() {
        var time = 1L
        val health = RouteHealth { time }
        val hosts = PlayRetryPlan.hosts.toList()
        hosts.forEach { host -> repeat(2) { health.begin(host, "episode")(false) }; time++ }
        assertEquals(hosts.take(1), health.order(hosts))
        time += 30001
        assertEquals(hosts, health.order(hosts))
    }

    @Test fun malformedRequiresDistinctEpisodesWithinOneRevisionAndSuccessResets() {
        val failures = RuleFailures()
        assertFalse(failures.malformed(1, "a"))
        assertFalse(failures.malformed(1, "a"))
        assertFalse(failures.malformed(2, "b"))
        failures.valid(1)
        assertFalse(failures.malformed(1, "b"))
        assertTrue(failures.malformed(1, "c"))
    }
}
