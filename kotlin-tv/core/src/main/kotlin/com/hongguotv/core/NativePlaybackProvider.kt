// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.File
import java.io.IOException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Android TV and phone share the Wasm resolver. OkHttp and the existing device session stay local. */
object NativePlaybackProvider {
    const val MAX_PACKAGE_BYTES = 2 * 1024 * 1024
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
    private const val MAX_REQUESTS = 8

    @Volatile private var directory: String? = null

    fun configure(files: File) {
        directory = File(files, "playback-provider").absolutePath
    }

    fun registrationEpoch(): Long = directory?.let { RustPlaybackCore.providerRegistrationEpoch(it) } ?: 1

    /** Reads verified local state. Call off the UI thread. */
    fun revision(): Long = directory?.let { RustPlaybackCore.providerRevision(it) } ?: 0L

    data class Status(val active: Long, val previous: Long, val highest: Long, val selected: Long?)

    fun status(): Status? {
        val root = directory ?: return null
        val json = JSONObject(RustPlaybackCore.providerStatus(root) ?: return null)
        return Status(json.optLong("active_revision"), json.optLong("previous_revision"),
            json.optLong("highest_revision"), if (json.isNull("selected_revision")) null else json.getLong("selected_revision"))
    }

    /** -1 follows the channel, 0 uses built-in rules, positive values must match the retained backup. */
    fun select(revision: Long): Boolean = directory?.let { RustPlaybackCore.selectProvider(it, revision) } ?: false

    fun feed(): String? = if (directory != null) RustPlaybackCore.providerFeed() else null

    /** Positive is a staged revision, zero is a replay, negative is a rejected package. */
    fun stage(artifact: ByteArray): Long =
        directory?.let { RustPlaybackCore.stageProvider(it, artifact) } ?: -1

    private val failures = RuleFailures()

    internal fun ladder(
        id: String,
        profile: PlaybackDeviceSession.Profile,
        http: OkHttpClient,
        speculative: Boolean,
        onPrimaryEmpty: (() -> Unit)?,
    ): StreamLadder? {
        val root = directory ?: return null
        val revision = RustPlaybackCore.providerAcquire(root)
        if (revision <= 0) return null
        var pending: ((Boolean) -> Unit)? = null
        try {
            val input = JSONObject()
                .put("episode", id)
                .put("identity", JSONObject()
                    .put("device_id", profile.values.getValue("device_id"))
                    .put("install_id", profile.values.getValue("iid"))
                    .put("cdid", profile.values.getValue("cdid")))
                .put("primary_only", speculative)
            val transport = http.newBuilder()
                .cookieJar(CookieJar.NO_COOKIES)
                .followSslRedirects(false)
                .followRedirects(false)
                .build()
            var primaryEmpty = false
            for (sent in 0..MAX_REQUESTS) {
                RequestScope.ensureActive()
                val output = RustPlaybackCore.providerStep(root, revision, input.toString().toByteArray(Charsets.UTF_8))
                RequestScope.ensureActive()
                if (output == null) {
                    if (sent == 0) return null
                    throw IOException("取流插件执行失败，再次播放时将使用备用版本")
                }
                val result = JSONObject(output.toString(Charsets.UTF_8))
                when (result.getString("action")) {
                    "ready" -> {
                        if (!primaryEmpty) profile.recordPlayablePrimaryModel()
                        val ladder = renditions(result)
                        if (ladder.renditions.isEmpty()) throw org.json.JSONException("empty ready result")
                        failures.valid(revision)
                        pending?.invoke(true)
                        return ladder
                    }
                    "failed" -> throw failure(result.getJSONObject("error"), primaryEmpty && sent > 1)
                    "request" -> {
                        if (sent == MAX_REQUESTS) {
                            RustPlaybackCore.rejectProvider(root, revision)
                            throw IOException("取流插件已达到请求上限，再次播放时将使用备用版本")
                        }
                        val request = result.getJSONObject("request")
                        pending?.invoke(false)
                        pending = profile.routes.metrics.begin(request.getString("url").toHttpUrlOrNull()?.host.orEmpty(), id)
                        val bytes = execute(transport, request)
                        if (sent == 0 && bytes.all { it == 32.toByte() || it.toInt() in 9..13 }) {
                            primaryEmpty = true
                            profile.recordEmptyPrimaryModel(System.currentTimeMillis())
                            if (!speculative) onPrimaryEmpty?.invoke()
                        }
                        input.put("response", JSONObject()
                            .put("continuation", request.getString("continuation"))
                            .put("status", 200)
                            .put("retry_after", false)
                            .put("body", bytes.base64()))
                    }
                    else -> throw org.json.JSONException("unknown action")
                }
            }
            error("Invalid provider decision")
        } catch (invalid: org.json.JSONException) {
            RequestScope.ensureActive()
            if (!speculative && failures.malformed(revision, id) &&
                status()?.let { it.active == revision && it.selected == null } == true) {
                RustPlaybackCore.rejectProvider(root, revision)
                throw IOException("连续多集规则输出异常，已停用该版本，请重试", invalid)
            }
            throw IOException("取流规则输出异常", invalid)
        } catch (failure: IOException) {
            RequestScope.ensureActive()
            pending?.invoke(false)
            throw failure
        } finally { RustPlaybackCore.providerRelease(root, revision) }
    }

    internal fun register(http: OkHttpClient): DeviceRegister.Registered? {
        val root = directory ?: return null
        val revision = RustPlaybackCore.providerAcquire(root)
        if (revision <= 0) return null
        try {
            val input = JSONObject().put("context", JSONObject(VendorConstants.device.filterKeys { it in setOf("channel", "os_version", "os_api", "device_type", "device_brand", "host_abi", "dpi", "resolution", "rom_version", "dragon_device_type") }))
            val cookies = linkedMapOf<String, String>()
            val transport = http.newBuilder().cookieJar(CookieJar.NO_COOKIES)
                .followRedirects(false).followSslRedirects(false).build()
            for (sent in 0..MAX_REQUESTS) {
                RequestScope.ensureActive()
                val output = RustPlaybackCore.providerRegisterStep(root, revision, input.toString().toByteArray(Charsets.UTF_8))
                RequestScope.ensureActive()
                if (output == null) {
                    if (sent == 0) return null
                    throw IOException("注册规则执行失败，再次播放时将使用备用版本")
                }
                val result = JSONObject(output.toString(Charsets.UTF_8))
                when (result.getString("action")) {
                    "ready" -> return DeviceRegister.Registered(result.getString("device_id"), result.getString("install_id"), cookies = cookies, registrationEpoch = RustPlaybackCore.providerRegistrationEpoch(root, revision))
                    "failed" -> throw failure(result.getJSONObject("error"), false)
                    "request" -> {
                        if (sent == MAX_REQUESTS) {
                            RustPlaybackCore.rejectProvider(root, revision)
                            throw IOException("注册规则达到请求上限")
                        }
                        val request = result.getJSONObject("request")
                        val bytes = execute(transport, request) { headers ->
                            for (header in headers) {
                                val pair = header.substringBefore(';').split('=', limit = 2)
                                if (pair.size == 2 && pair[0] in setOf("install_id", "ttreq", "store-region", "store-region-src"))
                                    cookies[pair[0]] = pair[1]
                            }
                        }
                        input.put("response", JSONObject().put("continuation", request.getString("continuation"))
                            .put("status", 200).put("retry_after", false).put("body", bytes.base64()))
                    }
                }
            }
            error("Invalid registration rule decision")
        } finally { RustPlaybackCore.providerRelease(root, revision) }
    }

    private fun execute(http: OkHttpClient, spec: JSONObject, cookies: ((List<String>) -> Unit)? = null): ByteArray {
        val request = Request.Builder().url(spec.getString("url"))
        val headers = spec.getJSONObject("headers")
        for (name in headers.keys()) request.header(name, headers.getString(name))
        if (spec.has("body")) request.post(decode64(spec.getString("body")).toRequestBody())
        return RequestScope.execute(http.newCall(request.build())) responseBlock@ { response ->
            if (!response.isSuccessful)
                throw PlaybackSourceException(PlaybackSourceException.Reason.HTTP_REJECTED, response.code)
            if (response.header("Retry-After") != null) throw PlaybackServiceBackoffException()
            cookies?.invoke(response.headers("Set-Cookie"))
            val source = response.body?.source() ?: return@responseBlock ByteArray(0)
            source.request(MAX_RESPONSE_BYTES + 1L)
            if (source.buffer.size > MAX_RESPONSE_BYTES) throw IOException("取流插件响应超过大小限制")
            source.readByteArray()
        }
    }

    private fun renditions(result: JSONObject): StreamLadder {
        val variants = result.getJSONArray("variants")
        return StreamLadder(List(variants.length()) { index ->
            val row = variants.getJSONObject(index)
            val key = row.optJSONArray("key")
            Rendition(
                row.getInt("quality"),
                row.getString("codec"),
                row.optInt("width").takeIf { it > 0 },
                row.optInt("height").takeIf { it > 0 },
                row.getString("url"),
                key?.let { ByteArray(it.length()) { i -> it.getInt(i).toByte() } },
                row.optString("backup_url").takeUnless { row.isNull("backup_url") },
            )
        })
    }

    private fun failure(error: JSONObject, allEmpty: Boolean): IOException = when (error.getString("reason")) {
        "empty" -> EmptyPlaybackResponseException("stage=provider", allPlaybackModelsEmpty = allEmpty)
        "retry_later" -> PlaybackServiceBackoffException()
        "http" -> PlaybackSourceException(PlaybackSourceException.Reason.HTTP_REJECTED, error.getInt("detail"))
        "response_too_large" -> IOException("取流插件响应超过大小限制")
        "model" -> when (val detail = error.opt("detail")) {
            "no_playable_source", "episode_missing" -> PlaybackSourceException(PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE)
            is JSONObject -> PlaybackSourceException(PlaybackSourceException.Reason.REJECTED, detail.optInt("rejected"))
            else -> PlaybackSourceException(PlaybackSourceException.Reason.INVALID_RESPONSE)
        }
        else -> IOException("取流插件无法准备请求")
    }
}
