// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.qtbridge

import com.hongguotv.core.*
import java.io.File
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

internal fun items(rows: List<JSONObject>) = JSONObject().put("items",JSONArray(rows))

internal class TvServices(root: File, private val repo: ContentRepository, private val drama: (Series)->JSONObject) {
    private val account = TvAccount(root,repo,drama)
    private val inputs = TvInput()
    private val publicComments = PublicComments(repo.http)
    private val comments = AppCommentPages()
    private val timed = TimedComments()
    private val community = TvCommunity(account,drama)

    fun read(path: String, q: Map<String,String>): JSONObject? {
        val page = (q["offset"]?.toIntOrNull() ?: 0)+1
        val id = q["series_id"].orEmpty()
        val vid = q["vid"].orEmpty()
        return when(path.removePrefix("/api/v1/")) {
            "account" -> account.status()
            "library" -> account.library.read()
            "category" -> discovery(q)
            "lists/search" -> catalog(repo.searchAll(q.getValue("q").trim(),page),page)
            "search/suggestions" -> JSONObject().put("items",JSONArray(repo.searchSuggestions(q.getValue("q"))))
            "search/discovery" -> JSONObject().put("guesses",JSONArray(account.library.read().getJSONArray("entries")
                .rows().sortedByDescending { it.optLong("last_played_at") }.take(8)
                .map { JSONObject().put("title",it.getJSONObject("drama").optString("title")) }))
            "lists/rank" -> rank(q)
            "lists/new","lists/calendar","follow" -> community.list(path.substringAfterLast('/'),q)
            "lists/reservations" -> items(account.reservations(q["mode"] != "upcoming").map {
                drama(it.series).put("reserved",true).put("upcoming",!it.online)
                    .put("reservation_id",it.series.id).put("publish_text",it.publishText)
            })
            "series/seasons","series/next-season" -> seasons(id)
            "actors/works" -> items(repo.actorWorks(q.getValue("actor_id")).map(drama))
            "danmaku" -> timed.read(id,vid,q.getValue("start").toLong(),q.getValue("duration").toLong()).apply {
                put("window_end",optLong("nextMS"))
                getJSONArray("items").rows().forEach { it.put("offset_ms",it.getLong("timeMS")) }
            }
            "comments" -> episodeComments(id,vid,q["cursor"].orEmpty()).apply {
                put("next_cursor",optString("nextCursor")).put("has_more",optBoolean("hasMore"))
                getJSONArray("items").rows().forEach { it.put("text",it.optString("content")).put("comment_id",it.optString("id")) }
            }
            "replies" -> community.replies(q)
            "notifications" -> community.notifications()
            "number-input","search/phone" -> inputs.poll(q.getValue("session"))
            "radar" -> radar()
            else -> null
        }
    }

    fun write(path: String, method: String, q: Map<String,String>, b: JSONObject): JSONObject? {
        if (path in listOf("/api/v1/search/phone","/api/v1/number-input")) return when(method) {
            "POST" -> inputs.open(b.optString("kind","search"),path.endsWith("/phone"))
            "DELETE" -> inputs.close(q.getValue("session"))
            else -> null
        }
        if (method != "POST") return null
        if (path.startsWith("/api/v1/account/")) return account.action(path.removePrefix("/api/v1/account/"),b)
        return when(path) {
            "/api/v1/library" -> {
                val entry = account.change(b)
                if (q["ack"]=="1") JSONObject().put("entry",entry) else account.library.read()
            }
            "/api/v1/follow" -> community.follow(b)
            "/api/v1/reservation" -> account.reserve(b)
            "/api/v1/player/action" -> community.post(b)
            "/api/v1/notifications" -> community.mark(b)
            else -> null
        }
    }

    private fun episodeComments(id: String,vid: String,cursor: String): JSONObject {
        return try { comments.read(id,vid,cursor) } catch (error: Exception) {
            if (cursor.isNotBlank()) throw error
            publicComments.read(id,vid).getJSONObject("comments").apply {
                getJSONArray("items").rows().forEach { it.put("read_only",true) }
            }
        }
    }

    private fun catalog(data: CatalogPage,page: Int) = items(data.items.map { s ->
        drama(s).apply {
            data.trialHints[s.id]?.let { put("vid",it.episodeId).put("episode_count",it.episodeCount) }
        }
    }).put("has_more",data.hasMore).put("next_offset",page)

    private fun discovery(q: Map<String,String>): JSONObject {
        val selected = DiscoverySelection(q.filter { it.key in DiscoverySelection.labels && it.value.isNotBlank() })
        val cursor = q["session_id"]?.let { DiscoveryCursor(q.getValue("offset").toInt(),it,q.getValue("cursor").toInt()) }
        val data = repo.filteredDiscovery(selected,cursor)
        val filters = data.groups.map { g ->
            JSONObject().put("type",g.type).put("label",g.label).put("options",JSONArray(g.options.map {
                option(it.id,it.label)
            }))
        }
        return items(data.items.map(drama)).put("filters",JSONArray(filters)).put("has_more",data.next!=null).apply {
            data.next?.let { put("session_id",it.session).put("next_offset",it.offset).put("next_cursor",it.page.toString()) }
        }
    }

    private fun option(id: String,label: String) = JSONObject().put("id",id).put("label",label)

    private val ranks = mutableMapOf<RankBoard,Pair<Long,RankSnapshot>>()
    private fun rank(q: Map<String,String>): JSONObject {
        val board = RankBoard.entries.firstOrNull { it.key == q["rank"] } ?: RankBoard.ALL
        val now = System.nanoTime()
        val cached = synchronized(ranks) { ranks[board] }
        val snapshot = if (!q["rank_sub"].isNullOrBlank() && cached != null && now-cached.first in 0..45_000_000_000L)
            cached.second else repo.rankSnapshot(board).also { synchronized(ranks) { ranks[board] = now to it } }
        val panel = JSONObject().put("label","名次").put("type","rank_panel").put("options",
            JSONArray(listOf(option("","全部"),option("10","前 10"),option("30","前 30"),option("50","前 50"))))
        val topics = (listOf(option("","全部")) + snapshot.topics.map { option(it,it) })
            .onEach { it.put("panels",JSONArray().put(panel)) }
        val groups = RankBoard.entries.map {
            option(it.key,it.label).put("children",JSONArray(if(it==board) topics else listOf(option("","全部"))))
        }
        return items(snapshot.filtered(q["rank_sub"].orEmpty()).take(q["rank_panel"]?.toIntOrNull()?.coerceIn(1,100) ?: 100).map { s ->
            val pos = snapshot.ranking.positions[s.id]
            drama(s).put("rank",pos?.rank).put("heat",pos?.heat)
        }).put("ranks",JSONArray(groups))
    }

    private fun seasons(id: String): JSONObject {
        val rows = repo.related(id).filter { it.seasonIndex>0 }
        if (rows.isEmpty()) return items(emptyList())
        val current = repo.detail(id).series
        val next = RelatedWorks.nextSeason(current,rows) { repo.related(it) }
        val index = RelatedWorks.seasonIndex(current)
        val matched = rows.filter { it == next || RelatedWorks.sameSeries(current,it) }
        if (matched.isEmpty()) return items(emptyList())
        val list = matched.map { work ->
            drama(work.series).put("season_index",work.seasonIndex).put("upcoming",work.upcoming)
                .put("playable",!work.upcoming).put("reservation_id",work.series.id).apply {
                    if (work==next) {
                        val eps = repo.detail(work.series.id).episodes
                        put("vid",eps.firstOrNull()).put("episode_count",eps.size)
                    }
                }
        } + drama(current).put("season_index",index)
        return items(list.sortedBy { it.optInt("season_index") }).put("current_season",index)
    }

    private fun radar(): JSONObject {
        fun load(kind: String): JSONObject {
            val url = "https://raw.githubusercontent.com/2252399314-cyber/hongguo-radar/main/data/derived/${kind}_latest.json"
            return repo.http.newCall(Request.Builder().url(url).build()).execute().use {
                check(it.isSuccessful)
                JSONObject(it.body!!.string())
            }
        }
        return JSONObject().put("ranks",load("ranks")).put("growth",load("growth"))
    }
}
