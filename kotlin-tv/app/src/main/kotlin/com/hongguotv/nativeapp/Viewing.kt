// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.*
import org.json.JSONObject
import org.json.JSONArray
import java.util.Calendar

internal data class EpisodeMark(val index: Int, val position: Long, val finished: Boolean) {
    val label get() = if (finished) "已看" else "续看"
}

internal class Viewing(private val write: (String, () -> Any?) -> Unit) {
    private val marks = mutableMapOf<String, Map<String, EpisodeMark>>()
    private val observed = mutableMapOf<String, Pair<Long, Int>>()
    private val seasons = mutableSetOf<String>()
    private val prefix = "episodeMarks."
    var rules = JSONObject()
        private set

    fun load(values: Map<String, *>) {
        values.forEach { (key, raw) ->
            if (key.startsWith(prefix)) runCatching {
                val rows = JSONObject(raw as String)
                marks[key.removePrefix(prefix)] = rows.keys().asSequence().associateWith {
                    val row = rows.getJSONArray(it)
                    EpisodeMark(row.getInt(0), row.getLong(1), row.getBoolean(2))
                }
            }
        }
        rules = runCatching { JSONObject(values["feedRules"] as String) }.getOrDefault(JSONObject())
        seasons.addAll((values["nextSeasons"] as? Set<*>)?.filterIsInstance<String>().orEmpty())
        runCatching {
            val rows = JSONObject(values["observedEpisodes"] as String)
            rows.keys().forEach { id ->
                val row = rows.getJSONArray(id)
                observed[id] = row.getLong(0) to row.getInt(1)
            }
        }
    }

    fun episode(id: String, key: String) = marks[id]?.get(key)

    fun save(p: WatchProgress) {
        val id = p.series.id
        if (p.episodeId.isBlank() || (!p.completed && p.position <= 0)) return
        val old = marks[id].orEmpty()
        val mark = EpisodeMark(p.episodeIndex, if (p.completed) 0 else p.position,
            p.completed || old[p.episodeId]?.finished == true)
        if (old[p.episodeId] == mark) return
        val snapshot = old + (p.episodeId to mark)
        marks[id] = snapshot
        write(prefix + id) {
            JSONObject().apply {
                snapshot.forEach { (key, v) -> put(key, JSONArray().put(v.index).put(v.position).put(v.finished)) }
            }.toString()
        }
    }

    fun retain(ids: Set<String>) {
        (marks.keys - ids).forEach { marks.remove(it); write(prefix + it) { null } }
    }

    fun season(id: String) = id in seasons
    fun toggleSeason(id: String) {
        if (!seasons.add(id)) seasons.remove(id)
        val snapshot = seasons.toSet()
        write("nextSeasons") { snapshot }
    }

    private fun day(now: Long) = Calendar.getInstance().apply { timeInMillis = now }.run {
        get(Calendar.YEAR) * 1000 + get(Calendar.DAY_OF_YEAR)
    }

    fun added(id: String, now: Long) = observed[id]?.takeIf { day(it.first) == day(now) }?.second ?: 0

    fun observe(id: String, delta: Int, now: Long) {
        if (delta <= 0) return
        observed[id] = now to (added(id, now) + delta)
        observed.keys.removeAll { added(it, now) == 0 }
        val snapshot = observed.toMap()
        write("observedEpisodes") {
            JSONObject().apply { snapshot.forEach { (k, v) -> put(k, JSONArray().put(v.first).put(v.second)) } }.toString()
        }
    }

    fun caughtUp(id: String, total: Int): Boolean {
        val rows = marks[id] ?: return false
        if (total !in 1..rows.size) return false
        val done = rows.values.filter { it.finished }.mapTo(hashSetOf()) { it.index }
        return (0 until total).all { it in done }
    }

    fun change(action: JSONObject.() -> Unit) {
        rules.action()
        val snapshot = rules.toString()
        write("feedRules") { snapshot }
    }

    fun signal(s: Series, kind: String) = change {
        val group = optJSONObject(kind) ?: JSONObject().also { put(kind, it) }
        group.put(s.id, JSONArray(topics(s).toList()))
        if (group.length() > 100) group.remove(group.keys().next())
    }

    private val separator = Regex("[,，、 /|#·]+")
    private val genres = listOf("古装", "穿越", "重生", "都市", "悬疑", "甜宠", "复仇", "逆袭", "仙侠", "豪门",
        "战神", "萌宝", "总裁", "校园", "家庭", "职场", "修仙", "武侠", "末世", "年代", "漫剧", "真人")
    private fun topics(s: Series): Set<String> {
        val text = s.title + " " + s.description
        return s.tags.split(separator).filter { it.length in 2..15 }.toSet() + genres.filter { it in text }
    }

    fun seasonLabel(library: Library, id: String) = when {
        season(id) -> "取消等待下一季"
        !library.favorite(id) && library.progress(id) == null -> "收藏并等待下一季"
        else -> "等待下一季"
    }

    fun ranker(library: Library): (CatalogPage) -> CatalogPage {
        val snapshot = library.snapshot()
        val finished = snapshot.watched + snapshot.history.map { it.series }.filter { library.finished(it) }.map { it.id }
        return ranker(snapshot.favorites, snapshot.history, snapshot.hidden, finished)
    }

    fun ranker(favorites: List<Series>, history: List<WatchProgress>, hidden: Set<String>, finished: Set<String>): (CatalogPage) -> CatalogPage {
        val rules = JSONObject(this.rules.toString())
        val weights = mutableMapOf<String, Int>()
        fun vote(tags: Collection<String>, value: Int) {
            tags.forEach { weights[it] = (weights[it] ?: 0) + value }
        }
        favorites.forEach { vote(topics(it), 3) }
        history.take(60).forEach { if (it.completed || it.position >= 30000) vote(topics(it.series), 1) }
        for ((key, value) in listOf("skip" to -1, "less" to -5)) {
            val group = rules.optJSONObject(key) ?: continue
            group.keys().forEach { id ->
                val tags = group.optJSONArray(id) ?: return@forEach
                vote(List(tags.length()) { tags.optString(it) }, value)
            }
        }
        val prefer = rules.optString("prefer")
        val blocks = rules.keys().asSequence().filter { it.startsWith("词:") || it.startsWith("演员:") }.toList()
        fun metadata(s: Series) = "${s.title} ${s.tags} ${s.description}"
        return { page ->
            val filtered = page.items.filterNot { s ->
                s.id in hidden || rules.has("剧:" + s.id) ||
                    (rules.optBoolean("hideFinished", true) && s.id in finished) ||
                    blocks.any { metadata(s).contains(it.substringAfter(':'), true) || rules.optJSONObject(it)?.has(s.id) == true }
            }
            page.copy(items = filtered.sortedByDescending { s ->
                topics(s).sumOf { weights[it] ?: 0 } +
                    (if (prefer.isNotEmpty() && metadata(s).contains(prefer, true)) 8 else 0) -
                    (if (rules.optJSONObject("less")?.has(s.id) == true) 20 else 0) -
                    (if (rules.optJSONObject("skip")?.has(s.id) == true) 3 else 0)
            })
        }
    }
}

internal fun Library.total(s: Series) = maxOf(EpisodeSummary.total(s.badge), favoriteUpdate(s.id)?.total ?: 0)
internal fun Library.finished(s: Series) = watched(s.id) ||
    (s.badge.contains("全") && insights.caughtUp(s.id, total(s)))
