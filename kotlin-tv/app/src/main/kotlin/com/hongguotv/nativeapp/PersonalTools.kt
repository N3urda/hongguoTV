// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.view.View
import com.hongguotv.core.Series
import org.json.JSONObject

internal class PersonalTools(
    private val library: Library,
    private val ui: TvTools,
    private val refresh: () -> Unit,
    private val actors: (Series, View, (String, List<String>) -> Unit) -> Unit,
) {
    private val data get() = library.insights

    fun tracking(anchor: View, open: (Series) -> Unit) {
        val additions = data.additions(System.currentTimeMillis())
        val rows = (library.history().map { it.series } + library.favorites()).distinctBy { it.id }
        val groups = listOf("正在追", "今日更新", "等待更新", "等待下一季", "尚未开始", "已追完")
        val buckets = groups.map { mutableListOf<Series>() }
        rows.forEach { s ->
            val p = library.progress(s.id)
            val total = if (p == null) 0 else library.total(s)
            val caughtUp = p != null && data.caughtUp(s.id, total)
            if (s.id in additions && library.favorite(s.id)) buckets[1].add(s)
            val index = when {
                data.season(s.id) -> 3
                library.watched(s.id) || (caughtUp && "全" in s.badge) -> 5
                p == null -> 4
                caughtUp || (total > 0 && p.completed && p.episodeIndex + 1 == total) -> 2
                else -> 0
            }
            buckets[index].add(s)
        }
        ui.choose("追剧中心 · 本机收藏和历史", groups.mapIndexed { i, label -> "$label  ·  ${buckets[i].size}" }, anchor, { i ->
            val items = buckets[i]
            if (items.isEmpty()) ui.info(groups[i], when (i) {
                1 -> "今天尚未检测到收藏新增集数"
                3 -> "长按剧集卡片，选择「等待下一季」"
                else -> "暂无剧集"
            }, anchor)
            else ui.chooseTracked(groups[i], items.size, anchor, { index ->
                val s = items[index]
                val p = library.progress(s.id)
                val note = when {
                    i == 1 -> "今日检测到新增 ${additions[s.id]} 集"
                    p == null -> library.favoriteLabel(s.id)
                    else -> "第 ${p.episodeIndex + 1} 集" + if (p.completed) " 已看" else " 续看"
                }
                "${s.title}  ·  $note"
            }, { open(items[it]) }, onBack = { tracking(anchor, open) })
        })
    }

    fun preferences(s: Series?, anchor: View) {
        val rules = data.rules
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        fun edit(block: JSONObject.() -> Unit) {
            data.change(block)
            refresh()
        }
        if (s != null) {
            actions += "不感兴趣，减少同类" to { data.signal(s, "less"); refresh() }
            actions += "不再推荐《${s.title}》" to { edit { put("剧:" + s.id, s.title) } }
            actions += "屏蔽本剧演员" to {
                actors(s, anchor) { name, ids ->
                    edit { put("演员:$name", JSONObject().apply { ids.forEach { put(it, true) } }) }
                }
            }
        }
        actions += "屏蔽关键词" to { ui.keyword(anchor) { word -> edit { put("词:$word", true) } } }
        val hide = rules.optBoolean("hideFinished", true)
        actions += ("过滤已追完  ·  " + if (hide) "开" else "关") to { edit { put("hideFinished", !hide) } }
        actions += "优先推荐  ·  ${rules.optString("prefer").ifBlank { "不限" }}" to {
            val options = listOf("不限", "真人", "漫剧", "AI")
            ui.choose("优先推荐", options, anchor, { edit { put("prefer", if (it == 0) "" else options[it]) } })
        }
        val keys = rules.keys().asSequence().filter { ':' in it }.toList()
        if (keys.isNotEmpty()) actions += "管理屏蔽  ·  ${keys.size}" to {
            ui.chooseMultiple("解除屏蔽", keys.map { if (it.startsWith("剧:")) "剧 · " + rules.optString(it) else it },
                anchor, "解除") { indices -> edit { indices.forEach { remove(keys[it]) } } }
        }
        actions += "重置推荐偏好" to {
            ui.confirm("重置推荐偏好", "清除随心看屏蔽、反馈和类型偏好，保留收藏与观看记录。", anchor) {
                edit { keys().asSequence().toList().forEach { remove(it) } }
            }
        }
        ui.choose("随心看推荐偏好", actions.map { it.first }, anchor, { actions[it].second() })
    }
}
