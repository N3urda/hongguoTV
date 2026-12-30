// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.qtbridge

import com.hongguotv.core.*
import java.io.File
import java.util.Base64
import java.util.UUID
import org.json.JSONObject

internal class TvAccount(private val root: File, repository: ContentRepository, private val drama: (Series)->JSONObject) {
    private val cloud = CloudAccountClient(repository.http)
    private val web = WebLogin(repository.http)
    private val phone = PhoneLogin(repository.http)
    private val state = File(root,"tv-profile.json")
    private val guest = TvLibrary(root)
    private data class Profile(val store: TvLibrary, val name: String, val auth: AccountCredentials?)
    private val anonymous = Profile(guest,"",null)
    private var restoreFailed = false
    @Volatile private var current = try { restore() } catch (_: Exception) {
        restoreFailed = true
        anonymous
    }
    val library get() = current.store
    private var qr: JSONObject? = null
    private var expires = 0L
    private var retry = 0L
    private var mobile = ""
    @Volatile private var sync = "等待同步"

    private fun restore(): Profile {
        val legacy = File(root,"account.json")
        if (!state.exists() && !legacy.exists()) return anonymous
        val data = JSONObject((if (state.exists()) state else legacy).readText())
        val profile = data.optJSONObject("profile") ?: return anonymous
        val id = profile.getString("uid")
        require(id.isNotBlank())
        val session = data.optJSONObject("session")
        val auth = if (session == null) AccountCredentials.fromJson(data.getString("credentials")) else {
            val cookies = session.getJSONObject("cookies")
            AccountCredentials(cookies.keys().asSequence().joinToString("; ") { "$it=${cookies.getString(it)}" },
                session.optString("device_id"),session.optString("install_id"))
        }
        return Profile(TvLibrary(root,id),profile.optString("name"),auth)
    }

    private fun login(auth: AccountCredentials) {
        val info = cloud.profile(auth)
        val next = Profile(TvLibrary(root,info.id),info.nickname,auth)
        next.store.read()
        state.publish(JSONObject().put("credentials",auth.toJson()).put("profile",
            JSONObject().put("uid",info.id).put("name",info.nickname)))
        restoreFailed = false
        current = next
        qr = null
        mobile = ""
        sync = "等待同步"
    }

    @Synchronized fun status(poll: Boolean = true): JSONObject {
        if (poll && qr != null) {
            if (System.currentTimeMillis() >= expires) qr?.put("state","expired")
            else if (web.poll()) login(web.credentials())
        }
        val p = current
        return JSONObject().put("logged_in",p.auth != null).put("qr_login_available",true)
            .put("error",if(restoreFailed) "原登录信息不可用，请重新登录" else "")
            .put("qr_login",qr).put("retry_after",((retry-System.currentTimeMillis()+999)/1000).coerceAtLeast(0))
            .put("profile",JSONObject().put("uid",p.store.owner).put("name",p.name))
            .put("sync",JSONObject().put("state",sync))
    }

    @Synchronized fun action(action: String, b: JSONObject): JSONObject {
        val p = current
        when(action) {
            "logout" -> {
                state.publish(JSONObject())
                File(root,"account.json").delete()
                current = anonymous
                qr = null
                mobile = ""
                sync = "等待同步"
            }
            "qr/start" -> {
                val code = web.qr()
                expires = System.currentTimeMillis()+code.expiresIn*1000L
                qr = JSONObject().put("id",UUID.randomUUID().toString()).put("state","waiting")
                    .put("image","data:image/png;base64,"+Base64.getEncoder().encodeToString(code.image))
            }
            "qr/cancel","cancel" -> { web.cancel(); qr = null; mobile = "" }
            "send-code" -> {
                qr = null
                val number = PhoneLogin.format(b.getString("country_code"),b.getString("phone"))
                val sent = phone.send(number)
                mobile = number
                retry = System.currentTimeMillis()+sent.retrySeconds*1000L
            }
            "login" -> {
                if (mobile.isEmpty() || mobile != PhoneLogin.format(b.getString("country_code"),b.getString("phone")))
                    throw UiFailure("请先获取验证码")
                login(phone.verify(b.getString("code")))
            }
            "sync","import-history" -> {
                val auth = p.auth ?: throw UiFailure("请先登录红果账号")
                sync = "同步中"
                try {
                    val imported = if (action=="import-history")
                        guest.read().getJSONArray("entries").rows().filter { it.optLong("last_played_at")>0 }
                    else cloud.history(auth).map {
                        JSONObject().put("drama",drama(it.series).put("episode_count",it.episodeCount))
                            .put("episode",it.episodeIndex+1).put("video_id",it.episodeId)
                            .put("position",it.position/1000.0).put("duration",it.duration/1000.0)
                            .put("completed",it.duration>0 && it.duration-it.position<5000)
                            .put("last_played_at",it.updatedAt)
                    }
                    val favorites = if(action=="sync") cloud.favorites(auth) else emptyList()
                    p.store.edit { rows ->
                        fun row(d: JSONObject): JSONObject {
                            val r = rows.getOrPut(d.getString("series_id")) { JSONObject() }
                            if (r.optJSONObject("drama")?.optString("title").isNullOrBlank()) r.put("drama",d)
                            return r
                        }
                        favorites.forEach {
                            val r = row(drama(it.series))
                            r.put("favorite_at",maxOf(it.collectedAt,r.optLong("favorite_at"),1L))
                        }
                        imported.forEach { src ->
                            val r = row(src.getJSONObject("drama"))
                            if(src.optLong("last_played_at")>r.optLong("last_played_at"))
                                TvLibrary.progress.forEach { r.put(it,src.opt(it)) }
                        }
                    }
                    sync = "同步完成"
                } catch (e: Exception) { sync = "同步失败"; throw e }
            }
            else -> throw UiFailure("请重新登录")
        }
        return status(false)
    }

    private val uploads = LatestWriteQueue<String,Pair<Profile,CloudProgress>>("qt-progress",1500,write={ batch ->
        batch.values.forEach { (p,progress) ->
            if (p === current) cloud.upload(p.auth!!,progress,progress.episodeCount)
        }
        true
    },failed={sync="进度已保存在本机，云端上传失败"})

    fun change(b: JSONObject): JSONObject {
        val p = current
        val row = p.store.change(b)
        val auth = p.auth ?: return row
        val d = row.optJSONObject("drama") ?: return row
        val id = d.getString("series_id")
        when(b.getString("action")) {
            "progress" -> uploads.submit(mapOf(id to (p to CloudProgress(
                Series(id,d.optString("title")),row.optString("video_id"),row.getInt("episode")-1,
                (row.optDouble("position")*1000).toLong(),(row.optDouble("duration")*1000).toLong(),
                row.getLong("last_played_at"),d.optInt("episode_count")))))
            "favorite" -> runCatching { cloud.setFavorite(auth,id,b.getBoolean("value")) }
                .onFailure { sync="收藏已保存在本机，云端同步失败" }
        }
        return row
    }
    private fun auth() = current.auth ?: throw UiFailure("请先登录红果账号")
    fun request(path: String, params: Map<String,String> = emptyMap(), body: JSONObject? = null,
                guestAllowed: Boolean = false) =
        cloud.tvRequest(if (guestAllowed) current.auth else auth(),path,params,body)
    fun reservations(online: Boolean) = cloud.reservations(auth(),online)
    fun reserve(b: JSONObject): JSONObject {
        cloud.reserve(auth(),RelatedWork(Series(b.getString("item_id"),""),"",true),b.getBoolean("reserved"))
        return JSONObject().put("reserved",b.getBoolean("reserved"))
    }
}
