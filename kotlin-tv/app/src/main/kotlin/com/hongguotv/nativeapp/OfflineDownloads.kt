// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.hongguotv.core.RemoteVideo
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import okhttp3.OkHttpClient
import org.json.JSONObject

/**
 * 离线缓存：把已打开的视频按绝对偏移顺序落盘（RemoteVideo 负责解密），
 * 完成后以本地 MP4 播放，断网也能看。
 */
internal class OfflineDownloads(private val context: Context, private val http: OkHttpClient) {
    enum class State { IDLE, DOWNLOADING, DONE, FAILED }

    data class Status(val state: State, val bytes: Long, val total: Long, val message: String? = null) {
        val percent: Int get() = if (total > 0) (bytes * 100 / total).toInt().coerceIn(0, 100) else 0
    }

    private val directory = File(context.filesDir, "offline").apply { mkdirs() }
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "offline-download") }
    private val states = ConcurrentHashMap<String, Status>()
    private val active = ConcurrentHashMap<String, RemoteVideo>()

    companion object {
        private val validId = Regex("[A-Za-z0-9_-]{1,100}")
        private const val CHUNK = 512 * 1024
        private var instance: OfflineDownloads? = null

        @Synchronized
        fun shared(context: Context, http: OkHttpClient): OfflineDownloads =
            instance ?: OfflineDownloads(context.applicationContext, http).also { instance = it }
    }

    /** 已完成、可直接本地播放的文件；未下完的 .part 不算。 */
    fun file(id: String): File? = if (!validId.matches(id)) null else File(directory, "$id.mp4").takeIf { it.isFile && it.length() > 0 }

    fun status(id: String): Status =
        states[id] ?: file(id)?.let { Status(State.DONE, it.length(), it.length()) } ?: Status(State.IDLE, 0, 0)

    @Synchronized
    fun start(id: String, video: RemoteVideo, meta: Map<String, String> = emptyMap()) {
        if (!validId.matches(id)) return
        if (status(id).state in setOf(State.DOWNLOADING, State.DONE)) return
        val copy = video.preparedSource()?.open(http) ?: run {
            states[id] = Status(State.FAILED, 0, 0, "视频尚未就绪")
            return
        }
        states[id] = Status(State.DOWNLOADING, 0, copy.total)
        active[id] = copy
        worker.execute {
            try {
                synchronized(this@OfflineDownloads) {
                    if (active[id] !== copy) return@execute
                    if (meta.isNotEmpty()) writeMeta(id, meta)
                    if (recordedSize(id) != copy.total || part(id).length() > copy.total) {
                        if (part(id).exists() && !part(id).delete()) throw IOException("无法重置缓存文件")
                    }
                    recordSize(id, copy.total)
                }
                download(id, copy)
                main.post {
                    if (file(id) != null) Toast.makeText(context, "离线缓存已完成，断网也能播放", Toast.LENGTH_SHORT).show()
                }
            } catch (error: Exception) {
                synchronized(this) {
                    if (active[id] === copy) states[id] = Status(State.FAILED, part(id).length(), copy.total, error.message)
                }
            } finally {
                active.remove(id, copy)
                copy.close()
            }
        }
    }

    @Synchronized
    fun cancel(id: String) {
        if (!validId.matches(id)) return
        active.remove(id)?.close()
        states[id] = Status(State.IDLE, part(id).length(), 0, "已取消")
    }

    @Synchronized
    fun remove(id: String) {
        if (!validId.matches(id)) return
        active.remove(id)?.close()
        File(directory, "$id.mp4").delete()
        part(id).delete()
        File(directory, "$id.size").delete()
        File(directory, "$id.json").delete()
        states[id] = Status(State.IDLE, 0, 0)
    }

    /** 该系列已缓存的一集；断网打不开详情页时用它直接播放。 */
    fun cachedEpisode(seriesId: String): String? =
        directory.listFiles { file -> file.isFile && file.name.endsWith(".json") }
            ?.mapNotNull { file ->
                val id = file.name.removeSuffix(".json")
                val owner = runCatching { JSONObject(file.readText()).optString("seriesId") }.getOrNull()
                if (owner == seriesId && file(id) != null) file.lastModified() to id else null
            }
            ?.maxByOrNull { it.first }
            ?.second

    /** 下载时记录的集数；没有元数据时返回 0。 */
    fun episodeNumber(id: String): Int =
        runCatching { JSONObject(File(directory, "$id.json").readText()).optInt("episode") }.getOrDefault(0)

    private fun writeMeta(id: String, meta: Map<String, String>) {
        File(directory, "$id.json").writeText(JSONObject(meta as Map<*, *>).toString())
    }

    private fun download(id: String, video: RemoteVideo) {
        if (video.total <= 0) throw IOException("视频长度未知")
        val partial = part(id)
        var position = partial.length().coerceAtMost(video.total)
        val stream = synchronized(this) {
            if (active[id] !== video) return
            FileOutputStream(partial, position > 0)
        }
        stream.use { output ->
            while (position < video.total) {
                if (active[id] !== video) throw IOException("下载已取消")
                val want = minOf(CHUNK.toLong(), video.total - position).toInt()
                val bytes = video.read(position, want)
                if (bytes.isEmpty()) throw IOException("视频读取意外结束")
                output.write(bytes)
                position += bytes.size
                synchronized(this) {
                    if (active[id] === video) states[id] = Status(State.DOWNLOADING, position, video.total)
                }
            }
            output.fd.sync()
        }
        synchronized(this) {
            if (active[id] !== video) return
            if (partial.length() != video.total) throw IOException("离线文件长度不完整")
            if (!partial.renameTo(File(directory, "$id.mp4"))) throw IOException("无法保存离线文件")
            File(directory, "$id.size").delete()
            states[id] = Status(State.DONE, video.total, video.total)
        }
    }

    private fun part(id: String) = File(directory, "$id.part")

    private fun recordedSize(id: String) = File(directory, "$id.size").takeIf { it.isFile }
        ?.readText()?.toLongOrNull()

    private fun recordSize(id: String, total: Long) {
        File(directory, "$id.size").writeText(total.toString())
    }

}
