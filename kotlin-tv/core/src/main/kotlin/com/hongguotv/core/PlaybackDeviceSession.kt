// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID
import okhttp3.CookieJar
import okhttp3.OkHttpClient

class PlaybackDeviceRegistrationException(cause: Throwable? = null) :
    IOException("播放设备注册失败，请稍后重试", cause)

/** Anonymous playback identity. Register once, then keep the same identity across repositories. */
class PlaybackDeviceSession(
    private val registrationEpoch: () -> Long = NativePlaybackProvider::registrationEpoch,
    private val register: (OkHttpClient) -> DeviceRegister.Registered? = { http ->
        NativePlaybackProvider.register(http) ?: run {
        val request = DeviceRegister.request(VendorConstants.device)
        // Registration has no account cookies. Cancellation belongs to the requesting work scope.
        val transport = http.newBuilder().cookieJar(CookieJar.NO_COOKIES).build()
        RequestScope.execute(transport.newCall(request)) { response ->
            if (!response.isSuccessful) throw ContentHttpException(response.code)
            val text = try { cloudResponse(response) } catch (empty: EmptyAccountResponseException) {
                throw EmptyPlaybackResponseException("register-empty ${empty.detail}")
            }
            DeviceRegister.parse(text, response.headers("Set-Cookie"))
        }
        }
    }
) {
    companion object {
        val shared = PlaybackDeviceSession()
        private const val EMPTY_MODEL_PREFETCH_PAUSE_MILLIS = 5_000L
        private val EMPTY_MODEL_RECOVERY_COOLDOWN_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(30)
    }

    internal data class Profile(
        val values: Map<String, String>,
        val cookie: String,
        val routes: PlaybackRoutes = PlaybackRoutes(),
        val registrationEpoch: Long = 1,
    ) {
        private var playbackSigner: Signer? = null
        private var recommendationSigner: Signer? = null
        private data class Model(val entry: org.json.JSONObject, val owner: Any, val savedAt: Long)
        private val models = linkedMapOf<String, Model>()
        // Background prefetch reads only the primary model endpoint.
        @Volatile private var emptyPrimaryModelAt: Long? = null
        @Volatile var hasPlayableModel: Boolean = false
            private set

        fun recordPlayableModel() { hasPlayableModel = true }

        fun recordEmptyPrimaryModel(now: Long) { emptyPrimaryModelAt = now }

        fun recordPlayablePrimaryModel() { emptyPrimaryModelAt = null }

        fun shouldDeferPlaybackPrefetch(now: Long): Boolean =
            emptyPrimaryModelAt?.let { now - it in 0 until EMPTY_MODEL_PREFETCH_PAUSE_MILLIS } == true

        // 首页进入全集可一次性交接刚取得的模型；同仓库主动重试始终重新读取，不复用旧地址。
        @Synchronized
        fun takeModel(id: String, owner: Any, now: Long): org.json.JSONObject? {
            models.entries.removeAll { now - it.value.savedAt !in 0..15_000 }
            val model = models.remove(id) ?: return null
            return if (model.owner === owner) null else org.json.JSONObject(model.entry.toString())
        }

        @Synchronized
        fun offerModel(id: String, entry: org.json.JSONObject, owner: Any, now: Long) {
            val encoded = entry.toString()
            if (encoded.toByteArray(Charsets.UTF_8).size > 256 * 1024) return
            models.entries.removeAll { now - it.value.savedAt !in 0..15_000 }
            models[id] = Model(org.json.JSONObject(encoded), owner, now)
            while (models.size > 6) models.remove(models.keys.first())
        }


        // 同一注册会话的进程 nonce 与启动时间保持一致，跨仓库实例也不重新生成。
        @Synchronized
        fun signer(clock: () -> Long, values: Map<String, String>): Signer =
            playbackSigner ?: Signer(clock, values).also { playbackSigner = it }

        // 推荐使用另一版本请求上下文，不能借用已绑定播放器版本的签名器。
        @Synchronized
        fun recommendationSigner(clock: () -> Long, values: Map<String, String>): Signer =
            recommendationSigner ?: Signer(clock, values).also { recommendationSigner = it }
    }

    private var cdid = UUID.randomUUID().toString()
    @Volatile private var ready: Profile? = null
    private var emptyModelRecoveryAt: Long? = null
    private var epochRefreshAt: Long? = null

    @Synchronized
    internal fun profile(http: OkHttpClient): Profile {
        RequestScope.ensureActive()
        ready?.let { current ->
            if (current.registrationEpoch != registrationEpoch()) {
                val now = System.nanoTime()
                if (epochRefreshAt?.let { now - it < EMPTY_MODEL_RECOVERY_COOLDOWN_NANOS } != true) {
                    epochRefreshAt = now
                    // Keep live users of the previous Profile intact; only future calls get the new identity.
                    if (rotate(http, current)) return checkNotNull(ready)
                }
            }
            return current
        }
        return toProfile(registerDevice(http)).also { ready = it }
    }

    internal fun shouldDeferPlaybackPrefetch(now: Long): Boolean =
        ready?.shouldDeferPlaybackPrefetch(now) == true

    @Synchronized
    internal fun existing(): Profile? = ready

    /** 未观测到结果的线路返回 null。 */
    fun routeReport(id: String) = ready?.routes?.metrics?.report(id) ?: "暂无取流记录"
    fun resetRoutes(clear: Boolean = true) { ready?.routes?.reset(clear) }

    fun routeHealthy(tag: PlaybackRouteTag): Boolean? =
        ready?.routes?.healthy(tag, System.currentTimeMillis())

    @Synchronized
    internal fun takeModel(id: String, owner: Any, now: Long) = ready?.takeModel(id, owner, now)

    /** Recover a previously usable session only after both foreground model endpoints are empty.
     * Empty responses alone do not establish expiry. Keep fresh sessions and failed registrations,
     * and share the recovery cooldown across homepage/fullscreen repositories.
     */
    @Synchronized
    internal fun recoverEmptyModels(
        http: OkHttpClient,
        expected: Profile,
        nowNanos: Long = System.nanoTime(),
    ): Profile? {
        RequestScope.ensureActive()
        ready?.let { if (it !== expected) return it }
        if (!expected.hasPlayableModel) return null
        if (emptyModelRecoveryAt?.let { nowNanos - it < EMPTY_MODEL_RECOVERY_COOLDOWN_NANOS } == true)
            return null
        emptyModelRecoveryAt = nowNanos
        val replaced = rotate(http, expected)
        RequestScope.ensureActive()
        return if (replaced) ready else null
    }

    /**
     * 在调用方的失败期限制内尝试替换匿名身份，部分历史采样有效，但不保证恢复。
     * 若其他仓库实例已替换 [expected]，直接复用替代身份，不重复注册。
     * 替代身份就绪时返回 true；失败时保留原身份。
     */
    @Synchronized
    internal fun rotate(http: OkHttpClient, expected: Profile? = null): Boolean {
        if (Thread.currentThread().isInterrupted) return false
        RequestScope.ensureActive()
        // 共享会话的其他仓库实例已替换该失败身份，直接复用。
        if (expected != null && ready !== expected && ready != null) return true
        val device =
            try {
                register(http) ?: return false
            } catch (error: InterruptedIOException) {
                // 网络超时也可能使用此异常类型，不能据此把正常工作线程标为已取消。
                return false
            } catch (error: IOException) {
                return false
            }
        if (!validDevice(device)) return false
        RequestScope.ensureActive()
        cdid = UUID.randomUUID().toString()
        ready = toProfile(device)
        return true
    }

    private fun registerDevice(http: OkHttpClient): DeviceRegister.Registered {
        val device =
            try {
                register(http)
            } catch (error: InterruptedIOException) {
                throw error
            } catch (error: IOException) {
                RequestScope.ensureActive()
                throw PlaybackDeviceRegistrationException(error)
            }
        RequestScope.ensureActive()
        if (device == null || !validDevice(device)) throw PlaybackDeviceRegistrationException()
        return device
    }

    private fun validDevice(device: DeviceRegister.Registered) =
        validId.matches(device.deviceId) && validId.matches(device.installId)

    private fun toProfile(device: DeviceRegister.Registered): Profile =
        Profile(
            VendorConstants.device +
                mapOf(
                    "device_id" to device.deviceId,
                    "iid" to device.installId,
                    "cdid" to cdid,
                ),
            device.cookies
                .filterKeys {
                    it in setOf("install_id", "ttreq", "store-region", "store-region-src")
                }
                .entries
                .joinToString("; ") { (name, value) -> "$name=$value" },
            registrationEpoch = device.registrationEpoch,
        )
}

private val validId = Regex("[1-9][0-9]{0,29}")
