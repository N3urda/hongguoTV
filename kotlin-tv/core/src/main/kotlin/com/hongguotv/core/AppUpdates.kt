// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class AppUpdate(val versionCode: Long, val versionName: String, val minSdk: Int,
                     val tag: String, val fileName: String, val size: Long, val sha256: String, val notes: String) {
    fun newerThan(installed: Long, sdk: Int) = versionCode > installed && minSdk <= sdk
    val downloadUrl get() = "$RELEASES/download/$tag/$fileName"
    companion object {
        const val REPOSITORY = "N3urda/hongguoTV"
        const val RELEASES = "https://github.com/$REPOSITORY/releases"
        const val MAX_APK_BYTES = 80L * 1024 * 1024
        fun parse(json: String, sdk: Int = 21): AppUpdate {
            val o = JSONObject(json)
            require(o.getInt("schema") == 1 && o.getString("packageName") == "com.hongguotv.nativeapp") { "更新信息不匹配" }
            val platform = if (sdk >= 23) o.optJSONObject("platformApk") else null
            val apk = platform ?: o.getJSONObject("apk")
            val update = AppUpdate(o.getLong("versionCode"), o.getString("versionName"), if (platform != null) 23 else o.getInt("minSdk"),
                o.getString("tag"), apk.getString("name"), apk.getLong("size"), apk.getString("sha256").lowercase(), o.optString("notes").take(1500))
            require(update.versionCode in 1..Int.MAX_VALUE.toLong() && update.minSdk in 21..100)
            require(update.versionName.matches(Regex("[0-9][0-9A-Za-z.+-]{0,63}")))
            require(update.tag.matches(Regex("kotlin-v[0-9][0-9A-Za-z.+-]{0,80}")))
            require(update.fileName.matches(Regex("hongguotv-kotlin-[0-9][0-9A-Za-z.+-]{0,80}-android[568]\\.apk")))
            if (platform != null) require(update.fileName.endsWith("-android6.apk"))
            require(update.size in 1..MAX_APK_BYTES && update.sha256.matches(Regex("[0-9a-f]{64}")))
            return update
        }
    }
}

/** Streaming validation also protects a cached APK from partial downloads and stale metadata. */
object UpdateFiles {
    fun verify(file: File, update: AppUpdate): Boolean {
        if (!file.isFile || file.length() != update.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buf = ByteArray(32768); while (true) { val n = input.read(buf); if (n < 0) break; digest.update(buf, 0, n) } }
        return digest.digest().joinToString("") { "%02x".format(it) } == update.sha256
    }
    fun receive(input: InputStream, destination: File, update: AppUpdate, progress: (Int) -> Unit = {}) {
        val partial = File(destination.parentFile, destination.name + ".part")
        destination.parentFile?.mkdirs()
        try {
            partial.outputStream().use { output ->
                val buffer = ByteArray(32768); var total = 0L; var last = -1
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw IOException("下载已取消")
                    val n = input.read(buffer); if (n < 0) break
                    total += n
                    if (total > update.size) throw IOException("安装包长度异常")
                    output.write(buffer, 0, n)
                    val percent = (total * 100 / update.size).toInt()
                    if (percent != last) { last = percent; progress(percent) }
                }
                output.fd.sync()
            }
            if (!verify(partial, update)) throw IOException("安装包校验未通过，请重新下载")
            if (System.getProperty("os.name").startsWith("Windows")) WindowsReplacement.move(partial, destination)
            else if (!partial.renameTo(destination)) throw IOException("无法保存安装包")
        } finally { partial.delete() }
    }
}

interface AppUpdateSource : java.io.Closeable {
    fun latest(): AppUpdate
    fun providerPackage(url: String): ByteArray? = null
    fun installProvider(url: String, stage: (ByteArray) -> Long): Long {
        val bytes = providerPackage(url) ?: throw IOException("取流规则不可用")
        return stage(bytes).also { if (it < 0) throw IOException("取流规则签名或版本校验失败") }
    }
    fun download(update: AppUpdate, file: File, progress: (Int) -> Unit)
    fun cancel()
}

enum class AppUpdateRoute(val label: String, internal val mirrorHost: String? = null) {
    AUTOMATIC("自动线路"),
    GITHUB("GitHub 直连"),
    GHFAST("ghfast.top", "ghfast.top"),
    GH_PROXY("gh-proxy.org", "gh-proxy.org");

    companion object {
        fun fromPreference(value: String?): AppUpdateRoute =
            entries.firstOrNull { it.name == value } ?: AUTOMATIC
    }
}

/** Public release files only. The updater uses its own client with no account credentials. */
internal object UpdateDownloadSources {
    private val automaticRoutes = AppUpdateRoute.entries.filter { it != AppUpdateRoute.AUTOMATIC }

    fun urls(origin: String, selection: AppUpdateRoute): List<String> =
        NativeCatalog.updateUrls(origin, selection) ?: (if (selection == AppUpdateRoute.AUTOMATIC) automaticRoutes else listOf(selection)).map { route ->
            route.mirrorHost?.let { "https://$it/$origin" } ?: origin
        }

    val hosts = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com", "raw.githubusercontent.com") +
        automaticRoutes.mapNotNull { it.mirrorHost }
}

class AppUpdateRepository internal constructor(
    private val http: OkHttpClient,
    private val sdk: Int = 21,
    private val route: () -> AppUpdateRoute = { AppUpdateRoute.AUTOMATIC },
) : AppUpdateSource {
    constructor(sdk: Int = 21, route: () -> AppUpdateRoute = { AppUpdateRoute.AUTOMATIC }) : this(
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.MINUTES)
            .followSslRedirects(false)
            .dns(EgressPreference.dns)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val url = request.url
                // Restrict redirects as well as initial requests to known HTTPS download hosts.
                if (url.scheme != "https" || url.host !in UpdateDownloadSources.hosts)
                    throw IOException("更新下载地址不受支持")
                chain.proceed(request)
            }
            .build(),
        sdk,
        route,
    )

    private val cancellation = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val activeCalls = java.util.concurrent.ConcurrentHashMap.newKeySet<okhttp3.Call>()
    private val generation = java.util.concurrent.atomic.AtomicLong()
    private fun request(url: String) = Request.Builder().url(url).header("User-Agent", "HongguoTV-Updater")
        .header("Cache-Control", "no-cache").build()

    private fun <T> fromSources(
        origin: String,
        seconds: Long,
        useApkRoute: Boolean = true,
        action: (okhttp3.Response) -> T,
    ): T {
        val ticket = generation.get()
        var failure: IOException? = null
        val urls = if (useApkRoute) UpdateDownloadSources.urls(origin, route()) else listOf(origin)
        for (url in urls) {
            if (Thread.currentThread().isInterrupted || generation.get() != ticket) throw IOException("下载已取消")
            val call = http.newCall(request(url))
            call.timeout().timeout(seconds, TimeUnit.SECONDS)
            activeCalls.add(call)
            try {
                if (generation.get() != ticket || Thread.currentThread().isInterrupted) throw IOException("下载已取消")
                return call.execute().use { response ->
                    if (generation.get() != ticket || Thread.currentThread().isInterrupted) throw IOException("下载已取消")
                    if (!response.isSuccessful) throw IOException("更新源暂不可用，请稍后重试")
                    action(response)
                }
            } catch (error: IOException) {
                if (generation.get() != ticket || Thread.currentThread().isInterrupted) throw error
                failure = error
            } finally {
                activeCalls.remove(call)
            }
        }
        throw failure ?: IOException("更新源暂不可用，请稍后重试")
    }

    override fun latest(): AppUpdate = fromSources("${AppUpdate.RELEASES}/latest/download/update.json", 15) { response ->
        val bytes = response.body?.byteStream()?.use { input ->
            val out = ByteArrayOutputStream(); val buffer = ByteArray(4096)
            while (true) { val n = input.read(buffer); if (n < 0) break; if (out.size() + n > 65536) throw IOException("更新信息过大"); out.write(buffer, 0, n) }
            out.toByteArray()
        } ?: throw IOException("更新信息为空")
        try { AppUpdate.parse(bytes.toString(Charsets.UTF_8), sdk) } catch (_: Exception) { throw IOException("更新信息格式不正确") }
    }

    private fun providerBytes(response: okhttp3.Response): ByteArray {
        val source = response.body?.source() ?: throw IOException("取流规则为空")
        source.request(NativePlaybackProvider.MAX_PACKAGE_BYTES + 1L)
        if (source.buffer.size > NativePlaybackProvider.MAX_PACKAGE_BYTES)
            throw IOException("取流规则文件过大")
        return source.readByteArray()
    }

    override fun providerPackage(url: String): ByteArray = fromSources(url, 12, action = ::providerBytes)

    override fun installProvider(url: String, stage: (ByteArray) -> Long): Long = fromSources(url, 12) { response ->
        stage(providerBytes(response)).also { if (it < 0) throw IOException("取流规则签名或版本校验失败") }
    }

    override fun download(update: AppUpdate, file: File, progress: (Int) -> Unit) {
        if (UpdateFiles.verify(file, update)) return
        fromSources(update.downloadUrl, 300) { response ->
            val body = response.body ?: throw IOException("安装包为空")
            if (body.contentLength() >= 0 && body.contentLength() != update.size) throw IOException("安装包长度异常")
            progress(0)
            body.byteStream().use { UpdateFiles.receive(it, file, update, progress) }
        }
    }
    override fun cancel() {
        generation.incrementAndGet()
        // Snapshot before dispatch: a delayed cancellation must not cancel a new request.
        // Socket/TLS teardown can block, so never perform it on the UI thread.
        val calls = activeCalls.toList()
        if (calls.isNotEmpty()) cancellation.execute { calls.forEach { it.cancel() } }
    }
    override fun close() {
        cancel()
        cancellation.shutdown()
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
    }
}

/** Kept in a separate class: Android API 21 retains rename(2), without loading NIO Files. */
private object WindowsReplacement {
    fun move(source: File, target: File) {
        java.nio.file.Files.move(source.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
}
