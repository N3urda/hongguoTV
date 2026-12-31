// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException

/** Session-local model requests. No request parameters, credentials or media URLs. */
internal class RouteHealth(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private data class Stats(var count: Long = 0, var ok: Long = 0, var elapsed: Long = 0,
        var failures: Int = 0, var until: Long = 0, var lastOk: Long? = null)
    private val stats = mutableMapOf<String, Stats>()
    private val recent = linkedMapOf<String, String>()
    private var generation = 0
    private fun label(host: String) = PlaybackRouteTag.entries.find { PlaybackRouteTag.resolve(it) == host }?.label
        ?: when (host) {
            "reading.snssdk.com", "api5-normal-sinfonlinea.fqnovel.com" -> "主线路"
            else -> "规则其他线路"
        }

    @Synchronized fun reset(clear: Boolean) {
        generation++
        if (clear) { stats.clear(); recent.clear() }
        else stats.values.forEach { it.failures = 0; it.until = 0; it.lastOk = null }
    }

    @Synchronized fun order(hosts: List<String>): List<String> {
        val time = now()
        val active = hosts.filter { (stats[label(it)]?.until ?: 0) <= time }
        if (active.isEmpty()) return listOfNotNull(hosts.minByOrNull { stats[label(it)]?.until ?: 0 })
        return active.sortedByDescending { host ->
            val s = stats[label(host)] ?: return@sortedByDescending 0L
            if (s.failures != 0) -1L
            else if (s.lastOk?.let { time - it < 300_000 } == true)
                1 + (10000 * s.ok / s.count) - (s.elapsed / s.count / 50).coerceAtMost(100)
            else 0L
        }
    }

    @Synchronized fun begin(host: String, id: String): (Boolean) -> Unit {
        val start = now()
        val epoch = generation
        val name = label(host)
        return { success ->
            synchronized(this) {
                if (epoch == generation) {
                    val time = now()
                    val s = stats.getOrPut(name) { Stats() }
                    s.count++
                    s.elapsed += time - start
                    if (success) {
                        s.ok++
                        s.failures = 0
                        s.until = 0
                        s.lastOk = time
                        recent.remove(id)
                        recent[id] = name
                        if (recent.size > 80) recent.remove(recent.keys.first())
                    } else if (++s.failures >= 2) s.until = time + 30_000
                }
            }
        }
    }

    fun <T> measure(host: String, id: String, read: () -> T): T {
        val finish = begin(host, id)
        return try {
            read().also { RequestScope.ensureActive(); finish(it != null) }
        } catch (failure: IOException) {
            RequestScope.ensureActive()
            finish(false)
            throw failure
        }
    }

    @Synchronized fun report(id: String): String = buildString {
        append("本集最近取流 · " + (recent[id] ?: "暂无记录"))
        stats.forEach { (name, s) ->
            append("\n$name  ${s.ok}/${s.count} 成功  ${100 * s.ok / s.count}%  平均 ${s.elapsed / s.count} ms")
            if (s.until > now()) append("  冷却中")
        }
    }
}

internal class RuleFailures {
    private val last = mutableMapOf<Long, String>()
    @Synchronized fun valid(revision: Long) { last.remove(revision) }
    @Synchronized fun malformed(revision: Long, episode: String): Boolean {
        val previous = last.put(revision, episode)
        return previous != null && previous != episode
    }
}
