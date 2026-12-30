// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.qtbridge

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.json.JSONArray
import org.json.JSONObject

internal class UiFailure(message: String) : Exception(message)

internal fun File.publish(json: JSONObject) {
    parentFile!!.mkdirs()
    val tmp = File.createTempFile("write-", ".tmp", parentFile)
    try {
        FileOutputStream(tmp).use {
            it.write(json.toString().toByteArray())
            it.fd.sync()
        }
        Files.move(tmp.toPath(), toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    } finally { tmp.delete() }
}

internal fun JSONArray.rows() = (0 until length()).mapNotNull { optJSONObject(it) }

// Keep v1 on disk so existing profiles and guest records survive an in-place upgrade.
// Transactions re-read the last committed snapshot. A failed write never leaks to a reader.
internal class TvLibrary(root: File, val owner: String = "") {
    init { require(owner.matches(Regex("[0-9]{0,32}"))) }
    private val file = File(if (owner.isEmpty()) root else File(root,"accounts/$owner"),"library.json")

    @Synchronized fun read(): JSONObject {
        val data = if (file.exists()) JSONObject(file.readText()) else
            JSONObject().put("version",1).put("entries",JSONArray())
        check(data.getInt("version") == 1 && data.optString("owner_id",owner) == owner)
        if (data.has("entries") && data.isNull("entries")) data.put("entries",JSONArray())
        data.getJSONArray("entries")
        return data.put("owner_id",owner)
    }

    @Synchronized fun edit(change: (MutableMap<String,JSONObject>) -> Unit): JSONObject {
        val data = read()
        val rows = data.getJSONArray("entries").rows().associateByTo(linkedMapOf()) {
            it.getJSONObject("drama").getString("series_id")
        }
        change(rows)
        val kept = rows.values.filter { row -> timestamps.any { row.optLong(it)>0 } }
        data.put("entries",JSONArray(kept))
        file.publish(data)
        return data
    }

    @Synchronized fun markRead(ids: List<String>) {
        val data = read()
        val old = data.optJSONArray("read_notifications") ?: JSONArray()
        file.publish(data.put("read_notifications",JSONArray(((0 until old.length()).map { old.getString(it) } + ids).distinct().takeLast(1000))))
    }

    fun change(b: JSONObject): JSONObject {
        if (b.optString("owner_id") != owner) throw UiFailure("账号已切换，请刷新后重试")
        val action = b.getString("action")
        val now = System.currentTimeMillis()
        var result = JSONObject()
        edit { rows ->
            if (action == "clear" || action == "remove") {
                val kind = b.getString("kind")
                val keys = when(kind) {
                    "history" -> progress
                    "likes" -> listOf("liked_at","liked_videos")
                    "favorites" -> listOf("favorite_at")
                    else -> throw UiFailure("无效记录类型")
                }
                rows.forEach { (id,row) ->
                    if (action == "clear" || id == b.getString("series_id")) keys.forEach { row.remove(it) }
                }
            } else {
                val drama = b.getJSONObject("drama")
                val id = drama.getString("series_id")
                require(id.matches(Regex("[0-9]{1,32}")))
                val row = rows.getOrPut(id) { JSONObject() }
                val info = row.optJSONObject("drama") ?: JSONObject()
                drama.keys().forEach { if (drama.optString(it).isNotEmpty()) info.put(it,drama.get(it)) }
                row.put("drama", info)
                when(action) {
                    "progress" -> {
                        require(b.getInt("episode") > 0 && b.getDouble("position") >= 0 && b.getDouble("duration") >= 0)
                        progress.forEach { row.put(it,b.opt(it)) }
                        row.put("last_played_at",now)
                    }
                    "favorite" -> row.put("favorite_at",if (b.getBoolean("value")) now else 0L)
                    "like" -> {
                        val vid = b.getString("video_id")
                        val likes = row.optJSONArray("liked_videos")?.rows().orEmpty()
                            .filterNot { it.optString("video_id")==vid }.toMutableList()
                        if (b.getBoolean("value")) likes.add(JSONObject().put("video_id",vid)
                            .put("episode",b.optInt("episode")).put("liked_at",now))
                        row.put("liked_videos",JSONArray(likes)).put("liked_at",likes.maxOfOrNull { it.optLong("liked_at") } ?: 0L)
                    }
                    else -> throw UiFailure("无效操作")
                }
                result = row
            }
        }
        return result
    }

    companion object {
        val progress = listOf("episode","video_id","position","duration","completed","last_played_at")
        private val timestamps = listOf("last_played_at","liked_at","favorite_at")
    }
}
