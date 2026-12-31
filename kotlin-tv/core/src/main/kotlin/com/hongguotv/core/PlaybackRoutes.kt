// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/** 每个匿名会话独立记忆路径健康度，不保存身份、请求参数或媒体地址。 */
internal class PlaybackRoutes {
    val metrics = RouteHealth()

    @Synchronized fun reset(clear: Boolean) {
        health.values.forEach { it.success = Long.MIN_VALUE; it.blockedUntil = 0; it.empty = false }
        metrics.reset(clear)
    }

    data class Route(val single: Boolean, val host: String)
    private data class Health(var success: Long = Long.MIN_VALUE, var blockedUntil: Long = 0, var empty: Boolean = false)
    private val routes = listOf(Route(true, PlayRetryPlan.host(0))) +
        PlayRetryPlan.hosts.map { Route(false, it) }
    private val health = routes.associateWith { Health() }

    // 固定线路时只保留该线路对应的路径（单集快速路径 host(0) 属于线路 B）；未登记的域名回退全部。
    private fun activeRoutes(): List<Route> {
        val pinned = PlaybackRoutePreference.host() ?: return routes
        val matches = routes.filter { it.host == pinned }
        return if (matches.isEmpty()) routes else matches
    }

    @Synchronized
    fun plan(now: Long, speculative: Boolean): List<Route> {
        val active = activeRoutes()
        val batchProbe = active.filterNot { it.single }.minByOrNull { health.getValue(it).blockedUntil }
        val available = active.filter { health.getValue(it).blockedUntil <= now }
            .sortedByDescending { health.getValue(it).success }
        if (available.isNotEmpty()) {
            if (speculative) return available.take(1)
            // 单集接口不适用于部分内容时，仍保留一次同线路的批量接口探测。
            return if (available.all { it.single } && batchProbe != null) available + batchProbe else available
        }
        // 后台不探测冷却路径；前台只探测最早可恢复的一条，不再逐个撞已知空响应。
        return if (speculative) emptyList() else listOfNotNull(batchProbe)
    }

    @Synchronized
    fun exhausted(now: Long) = activeRoutes().all { health.getValue(it).let { h -> h.empty && h.blockedUntil > now } }

    @Synchronized
    fun success(route: Route, now: Long) {
        health.getValue(route).apply { success = now; blockedUntil = 0; empty = false }
    }

    @Synchronized
    fun failed(route: Route, now: Long, empty: Boolean) {
        health.getValue(route).apply {
            blockedUntil = now + if (empty) 30_000 else 5_000
            this.empty = empty
        }
    }

    @Synchronized
    fun healthy(tag: PlaybackRouteTag, now: Long): Boolean? {
        val host = PlaybackRouteTag.resolve(tag) ?: return null
        val state = health[Route(single = false, host)] ?: return null
        return when {
            state.blockedUntil > now -> false
            state.success != Long.MIN_VALUE -> true
            else -> null
        }
    }
}
