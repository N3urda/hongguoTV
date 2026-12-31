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
    private var rulesJson = "{}"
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
        rulesJson = rules.toString()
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

    private fun day(now: Long): LongRange {
        val calendar = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val start = calendar.timeInMillis
        calendar.add(Calendar.DAY_OF_MONTH, 1)
        return start until calendar.timeInMillis
    }

    fun additions(now: Long): Map<String, Int> {
        if (observed.isEmpty()) return emptyMap()
        val today = day(now)
        return observed.filterValues { it.first in today }.mapValues { it.value.second }
    }

    fun added(id: String, now: Long) = observed[id]?.takeIf { it.first in day(now) }?.second ?: 0

    fun observe(id: String, delta: Int, now: Long) {
        if (delta <= 0) return
        val today = day(now)
        observed.keys.removeAll { observed.getValue(it).first !in today }
        observed[id] = now to ((observed[id]?.second ?: 0) + delta)
        val snapshot = observed.toMap()
        write("observedEpisodes") {
            JSONObject().apply { snapshot.forEach { (k, v) -> put(k, JSONArray().put(v.first).put(v.second)) } }.toString()
        }
    }

    fun caughtUp(id: String, total: Int) = complete(marks[id], total)

    private fun complete(rows: Map<String, EpisodeMark>?, total: Int): Boolean {
        if (rows == null) return false
        if (total !in 1..rows.size) return false
        val done = rows.values.filter { it.finished }.mapTo(hashSetOf()) { it.index }
        return (0 until total).all { it in done }
    }

    fun change(action: JSONObject.() -> Unit) {
        rules.action()
        val snapshot = rules.toString()
        rulesJson = snapshot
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

    // Capture only immutable lists/maps on the UI thread. Phone swipes within a loaded
    // page never need to build a ranking model. Workers never access the live library.
    fun ranker(library: Library): (CatalogPage) -> CatalogPage {
        val snapshot = library.snapshot()
        val updates = library.updateSnapshot()
        val episodes = marks.toMap()
        val json = rulesJson
        val rank by lazy {
            val finished = snapshot.watched.toMutableSet()
            for (progress in snapshot.history) {
                val series = progress.series
                val id = series.id
                val rows = episodes[id] ?: continue
                if ("全" !in series.badge) continue
                val total = maxOf(EpisodeSummary.total(series.badge), updates[id]?.total ?: 0)
                if (complete(rows, total)) finished.add(id)
            }
            buildRanker(snapshot.favorites, snapshot.history, snapshot.hidden, finished, JSONObject(json))
        }
        return { rank(it) }
    }

    fun ranker(favorites: List<Series>, history: List<WatchProgress>, hidden: Set<String>, finished: Set<String>) =
        buildRanker(favorites, history, hidden, finished, JSONObject(rulesJson))

    private val topicCache = object : LinkedHashMap<String, Pair<Series, Set<String>>>(128, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Series, Set<String>>>) = size > 768
    }

    fun trimCache() = synchronized(topicCache) { topicCache.clear() }

    private fun cachedTopics(s: Series): Set<String> {
        synchronized(topicCache) { topicCache[s.id]?.let { if (it.first == s) return it.second } }
        val result = topics(s)
        synchronized(topicCache) { topicCache[s.id] = s to result }
        return result
    }

    private fun buildRanker(favorites: List<Series>, history: List<WatchProgress>, hidden: Set<String>,
                            finished: Set<String>, rules: JSONObject): (CatalogPage) -> CatalogPage {
        val weights = mutableMapOf<String, Int>()
        fun vote(tags: Collection<String>, value: Int) {
            tags.forEach { weights[it] = (weights[it] ?: 0) + value }
        }
        favorites.forEach { vote(cachedTopics(it), 3) }
        history.take(60).forEach { if (it.completed || it.position >= 30000) vote(cachedTopics(it.series), 1) }
        for ((key, value) in listOf("skip" to -1, "less" to -5)) {
            val group = rules.optJSONObject(key) ?: continue
            group.keys().forEach { id ->
                val tags = group.optJSONArray(id) ?: return@forEach
                vote(List(tags.length()) { tags.optString(it) }, value)
            }
        }
        val prefer = rules.optString("prefer")
        val blockedIds = hashSetOf<String>()
        val words = mutableListOf<String>()
        rules.keys().forEach { key ->
            when {
                key.startsWith("剧:") -> blockedIds.add(key.substringAfter(':'))
                key.startsWith("词:") || key.startsWith("演员:") -> {
                    words.add(key.substringAfter(':'))
                    rules.optJSONObject(key)?.keys()?.forEach { blockedIds.add(it) }
                }
            }
        }
        // Most blocked words are Chinese. Avoid a character-by-character case fold for those.
        val (folded, exact) = words.partition { word -> word.any { it.lowercaseChar() != it.uppercaseChar() } }
        val hideFinished = rules.optBoolean("hideFinished", true)
        val less = rules.optJSONObject("less")
        val skip = rules.optJSONObject("skip")
        return { page ->
            // Compute each score once. Stable sort preserves source order for ties.
            val scored = page.items.mapNotNull { s ->
                if (s.id in hidden || s.id in blockedIds || (hideFinished && s.id in finished)) return@mapNotNull null
                val text = if (words.isEmpty() && prefer.isEmpty()) "" else "${s.title} ${s.tags} ${s.description}"
                if (exact.any { text.contains(it) } || folded.any { text.contains(it, true) }) return@mapNotNull null
                val score = (if (weights.isEmpty()) 0 else cachedTopics(s).sumOf { weights[it] ?: 0 }) +
                    (if (prefer.isNotEmpty() && text.contains(prefer, true)) 8 else 0) -
                    (if (less?.has(s.id) == true) 20 else 0) -
                    (if (skip?.has(s.id) == true) 3 else 0)
                s to score
            }
            page.copy(items = scored.sortedByDescending { it.second }.map { it.first })
        }
    }
}

internal fun Library.total(s: Series) = maxOf(EpisodeSummary.total(s.badge), favoriteUpdate(s.id)?.total ?: 0)
