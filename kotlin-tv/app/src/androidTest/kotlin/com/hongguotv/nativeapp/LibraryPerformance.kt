// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.*

/** Isolated synthetic data. No network, user storage or absolute timing assertions. */
internal object LibraryPerformance {
    fun run(): String {
        val genres = listOf("都市", "武侠", "重生", "悬疑", "古装")
        fun series(i: Int) = Series("$i", "剧集 $i", tags = genres[i % 5],
            description = "一段关于家庭和职场的故事".repeat(6), badge = "全 80 集")
        val favorites = List(500, ::series)
        val history = List(200) { WatchProgress(series(it), "e1", 0, 35000, 70000, false, it.toLong()) }
        val index = LibraryIndex(LibraryDisk.decode(emptyMap<String, String>()).snapshot().copy(
            favorites = favorites, history = history))
        val viewing = Viewing { _, _ -> }
        viewing.change {
            put("prefer", "漫剧")
            repeat(12) { put("词:排除$it", true) }
        }
        val page = CatalogPage(List(60) { series(500 + it) }, true)
        var stamp = 1000L
        fun measure(name: String, batch: Int, action: () -> Unit): String {
            repeat(8) { repeat(batch) { action() } }
            val times = List(41) {
                val start = System.nanoTime()
                repeat(batch) { action() }
                (System.nanoTime() - start) / batch
            }.sorted()
            return "$name median=${times[20]}ns p95=${times[38]}ns"
        }
        val ranking = measure("rank", 1) {
            val sorted = viewing.ranker(favorites, history, emptySet(), emptySet())(page)
            check(sorted.items.size == 60 && sorted.items.first().id == "500")
        }
        val progress = measure("save", 100) {
            check(index.save(history.last().copy(position = stamp, updatedAt = stamp++)))
        }
        val counts = measure("counts", 1) { check(favorites.sumOf { EpisodeSummary.total(it.badge) } == 40000) }
        return "$ranking\n$progress\n$counts\n"
    }
}
