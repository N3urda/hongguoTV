// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.qtbridge

import com.hongguotv.core.Series
import org.json.JSONArray
import org.json.JSONObject

internal class TvCommunity(private val account: TvAccount,private val drama: (Series)->JSONObject) {
    private fun JSONObject.first(vararg keys: String) =
        keys.firstNotNullOfOrNull { optString(it,"").takeIf(String::isNotBlank) }.orEmpty()

    private fun card(row: JSONObject): JSONObject? {
        val o = row.optJSONObject("subscribe_data") ?: row.optJSONObject("video_data") ?: row
        val data = o.optJSONObject("common") ?: o
        val id = data.first("series_id","series_id_str","video_id","book_id").ifBlank { row.optString("item_id") }
        val title = data.first("title","series_title","series_name","name").ifBlank { row.optString("name") }
        if (id.isBlank() || title.isBlank()) return null
        return drama(Series(id,title,data.first("cover","series_cover","thumb_url").ifBlank { row.optString("cover") },
            data.first("intro","series_intro","abstract"))).apply {
            put("episode_count",data.optInt("episode_cnt",data.optInt("episode_count")))
            put("vid",data.first("first_vid","vid"))
            if(row.has("item_id")) {
                put("reservation_id",row.optString("item_id")).put("upcoming",!row.optBoolean("is_online"))
                put("reserved",row.optBoolean("has_subscribed")).put("publish_text",row.first("sub_info","expected_rec_text"))
            }
        }
    }

    fun list(kind: String, q: Map<String,String>): JSONObject {
        val offset = q["offset"] ?: "0"
        val params = mutableMapOf("offset" to offset,"session_id" to q["session_id"].orEmpty())
        val path = if (kind=="new") "/reading/bookapi/bookmall/cell/change/v1/" else "/reading/user/subscribe/list/v1/"
        when(kind) {
            "new" -> params.putAll(mapOf("change_type" to "1","selected_items" to "firstonlinetime_new",
                "client_req_type" to "1","cell_id" to "7431550523368554558","limit" to "20",
                "cell_gender" to q["gender"].orEmpty().ifBlank { "2" }))
            "calendar" -> {
                params.putAll(mapOf("tab_type" to "5","tab_style" to "2","active_panel" to "6",
                    "gender_type" to "2","need_calendar_schema" to "true"))
                q["date"]?.let { params["target_date"]=it }
                q["cursor"]?.let { params["subscribe_offset"]=it }
            }
            "follow" -> params.putAll(mapOf("cursor" to q["cursor"].orEmpty(),"count" to "20","tab_type" to "14"))
        }
        val data = account.request(path,params,guestAllowed=kind!="follow")
        val rows = data.optJSONObject("cell_view")?.optJSONArray("video_data") ?: data.optJSONArray("mix_data")
            ?: data.optJSONArray("follow_update_list") ?: data.optJSONArray("subscribe_items") ?: JSONArray()
        val loc = data.optJSONObject("calendar_loc_info") ?: data.optJSONObject("follow_list_info") ?: data
        val next = loc.first("subscribe_offset","cursor","next_cursor")
        val result = items(rows.rows().mapNotNull(::card).onEach {
            if(kind=="follow") it.put("following_update",true).put("followed",true)
        }).put("has_more",data.optBoolean("has_more") || loc.optBoolean("down_has_more") || loc.optBoolean("has_more"))
            .put("next_offset",data.optInt("next_offset",offset.toInt()+rows.length()))
            .put("session_id",data.optString("session_id")).put("next_cursor",next)
        data.optJSONObject("calendar_schema")?.let {
            result.put("calendar",it.put("dates",it.optJSONArray("date_list")))
        }
        return result
    }

    fun follow(b: JSONObject): JSONObject {
        val id = b.getString("series_id")
        return account.request("/reading/user/subscribe/delete/v",body=JSONObject().put("series_id",id)
            .put("book_id",id).put("book_type",2).put("op_type",if(b.getBoolean("enabled")) 1 else 2))
    }

    fun replies(q: Map<String,String>): JSONObject {
        val id = q.getValue("comment_id")
        val body = JSONObject().put("comment_source",504).put("server_channel",18).put("comment_id",id)
            .put("comment_type",4).put("group_id",q.getValue("vid")).put("group_type",30)
            .put("business_param",JSONObject().put("need_count",true).put("book_id",q.getValue("series_id")))
            .put("count",10).put("cursor",q["cursor"] ?: "0").put("aid",8662).put("compliance_status",0)
        val data = account.request("/novel/commentapi/reply/list/$id/v1/",body=body,guestAllowed=true)
        val info = data.getJSONObject("comment_list_info")
        return items(data.getJSONArray("reply_list").rows().map {
            val reply = it.optJSONObject("reply") ?: it
            val common = reply.optJSONObject("common") ?: reply
            JSONObject().put("comment_id",common.first("reply_id","comment_id")).put("text",common.first("text","content"))
                .put("author",reply.optJSONObject("user_info")?.optString("user_name"))
        }).put("has_more",info.optBoolean("has_more")).put("next_cursor",info.optString("cursor"))
    }

    fun post(b: JSONObject): JSONObject {
        val action = b.getString("action")
        val shark = JSONObject().put("enter_from","MainFragmentActivity").put("previous_page","").put("page_list","MainFragmentActivity")
        val business = JSONObject().put("book_id",b.getString("series_id")).put("shark_param",shark).put("ignore_urge_rule",false)
        val body = JSONObject()
        val path = when(action) {
            "comment-like" -> {
                body.put("object_id",b.getString("comment_id")).put("object_type",8).put("comment_type",4)
                    .put("action_type",if(b.getBoolean("value")) 8 else 9).put("business_param",business)
                "comment/do_action"
            }
            "comment-delete" -> {
                body.put("comment_id",b.getString("comment_id")).put("service_id",4).put("data_type",4)
                "comment/del"
            }
            "comment","reply","danmaku" -> {
                val timed = action=="danmaku"
                val text = b.getString("text").trim()
                require(text.length in 1..1000)
                business.put("offset",b.optLong("offset_ms"))
                if(timed) shark.put("type","short_play").put("aid","8662")
                else business.put("text_feature",JSONObject()).put("has_aigc_content",false).put("log_extra",JSONObject())
                body.put("commit_source",if(timed) 1500 else if(action=="reply") 9 else 3)
                    .put("group_id",b.getString("vid")).put("group_type",30).put("data_type",if(timed) 20 else 4)
                    .put("text",text).put("business_param",business).put("aid",8662)
                if(action=="reply") {
                    body.put("reply_to_comment_id",b.getString("comment_id"))
                    "reply/add"
                } else "comment/add"
            }
            else -> throw UiFailure("操作不可用")
        }
        return account.request("/novel/commentapi/$path/v1/",body=body)
    }

    fun notifications(): JSONObject {
        val read = account.library.read().optJSONArray("read_notifications")?.let { a ->
            (0 until a.length()).map { a.getString(it) }.toSet()
        }.orEmpty()
        return items(account.reservations(true).mapNotNull {
            if (it.series.id in read) null else JSONObject().put("id",it.series.id)
                .put("title",it.series.title).put("message","预约剧集已上线")
        })
    }

    fun mark(b: JSONObject): JSONObject {
        val lib = account.library
        val ids = if (b.optBoolean("all")) notifications().getJSONArray("items").rows().map { it.getString("id") }
            else listOf(b.getString("id"))
        lib.markRead(ids)
        return JSONObject()
    }
}
