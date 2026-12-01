// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/** 每个匿名会话独立记忆路径健康度，不保存身份、请求参数或媒体地址。 */
internal class PlaybackRoutes {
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
        val available = active.filter { health.getValue(it).blockedUntil <= now }
            .sortedByDescending { health.getValue(it).success }
        if (available.isNotEmpty()) {
            if (speculative) return available.take(1)
            if (active.none { !it.single } || active.size < routes.size) return available
            // 单集接口不适用于部分内容时，仍保留一次最早冷却的批量接口探测，避免只剩单集接口可选。
            return if (available.none { !it.single }) available + listOf(active.filter { !it.single }.minBy { health.getValue(it).blockedUntil })
                else available
        }
        // 后台不探测冷却路径；前台只探测最早可恢复的一条，不再逐个撞已知空响应。
        if (speculative) return emptyList()
        return listOf(active.filter { !it.single }.minBy { health.getValue(it).blockedUntil })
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

    /** 设置界面展示：当前哪条线路最健康（非单集路径里最近成功的一条）。 */
    @Synchronized
    fun preferred(): PlaybackRouteTag =
        routes.filter { !it.single }.maxByOrNull { health.getValue(it).success }
            ?.let { PlaybackRouteTag.of(it.host) } ?: PlaybackRouteTag.AUTO

    /** 设置界面展示：线路当前是否可用（未在冷却中）。 */
    @Synchronized
    fun healthy(tag: PlaybackRouteTag, now: Long): Boolean {
        val host = PlaybackRouteTag.resolve(tag) ?: return true
        val route = routes.firstOrNull { !it.single && it.host == host } ?: return false
        return health.getValue(route).blockedUntil <= now
    }
}
