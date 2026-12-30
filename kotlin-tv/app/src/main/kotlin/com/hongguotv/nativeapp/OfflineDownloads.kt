// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.PlaybackDeviceSession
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
    enum class State { IDLE, QUEUED, DOWNLOADING, DONE, FAILED }

    data class Status(val state: State, val bytes: Long, val total: Long, val message: String? = null) {
        val percent: Int get() = if (total > 0) (bytes * 100 / total).toInt().coerceIn(0, 100) else 0
    }

    private val directory = File(context.filesDir, "offline").apply { mkdirs() }
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "offline-download") }
    private val states = ConcurrentHashMap<String, Status>()
    private class Job(val meta: Map<String, String>, val source: () -> RemoteVideo?) {
        @Volatile var video: RemoteVideo? = null
    }
    private val active = ConcurrentHashMap<String, Job>()
    private val repository by lazy { ContentRepository(http, playbackSession = PlaybackDeviceSession.shared) }
    private val sources = PlaybackSourceCache()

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
        if (active.containsKey(id) || file(id) != null) return
        val source = video.preparedSource() ?: run {
            states[id] = Status(State.FAILED, 0, 0, "视频尚未就绪")
            return
        }
        enqueue(id, meta) { source.open(http) }
    }

    /** Resolve only when the serial worker reaches this item, so queued URLs never expire. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun queue(id: String, series: String, title: String, episode: Int, quality: Int,
              mode: VideoDecoderMode, automatic: Boolean): Boolean {
        if (!validId.matches(series) || episode < 1) return false
        val meta = mapOf("seriesId" to series, "title" to title, "episode" to episode.toString())
        return enqueue(id, meta) {
            val safety = PlaybackSafetyPolicy.from(context) { automatic }
            val scope = "$id/${mode.name}"
            openStream(http, repository, id, safety.maxQuality(quality, mode == VideoDecoderMode.SOFTWARE_ONLY),
                { !automatic || safety.accepts(it) && CodecCapabilities.supports(it, scope) }, sources,
                allowQualityFallback = automatic, preferFullHd = true) {
                acceptsPlaybackTrack(it, safety, mode, scope, automatic)
            }?.video
        }
    }

    @Synchronized
    internal fun enqueue(id: String, meta: Map<String, String>, source: () -> RemoteVideo?): Boolean {
        if (!validId.matches(id) || active.containsKey(id) || file(id) != null) return false
        // Batch requests arrive off the UI thread. Preserve pending entries for manual resume.
        if (meta.isNotEmpty() && Looper.myLooper() != Looper.getMainLooper()) {
            try { writeMeta(id, meta) } catch (_: IOException) { return false }
        }
        val job = Job(meta, source)
        active[id] = job
        states[id] = Status(State.QUEUED, part(id).length(), 0)
        worker.execute { runJob(id, job) }
        return true
    }

    private fun runJob(id: String, job: Job) {
        try {
            synchronized(this) {
                if (active[id] !== job) return
                if (job.meta.isNotEmpty() && !File(directory, "$id.json").isFile) writeMeta(id, job.meta)
                states[id] = Status(State.DOWNLOADING, part(id).length(), 0)
            }
            val video = job.source() ?: throw IOException("没有可下载的清晰度")
            job.video = video
            if (active[id] !== job) return
            val partial = part(id)
            val bytes = partial.length()
            // Different encodings can have the same length. Verify the join before appending.
            val resume = bytes > 0 && bytes <= video.total && recordedSize(id) == video.total &&
                matchingBoundary(partial, video)
            synchronized(this) {
                if (active[id] !== job) return
                if (!resume && partial.exists() && !partial.delete()) throw IOException("无法重置缓存文件")
                if (video.total - partial.length() > directory.usableSpace - 64L * 1024 * 1024)
                    throw IOException("存储空间不足")
                recordSize(id, video.total)
            }
            download(id, video)
            main.post {
                if (file(id) != null && active.isEmpty()) Toast.makeText(context, "缓存队列已结束，请在离线缓存查看结果", Toast.LENGTH_SHORT).show()
            }
        } catch (error: Exception) {
            synchronized(this) {
                if (active[id] === job) states[id] = Status(State.FAILED, part(id).length(),
                    job.video?.total ?: 0, if (error.message == "存储空间不足") "空间不足" else "下载失败")
            }
        } finally {
            active.remove(id, job)
            job.video?.close()
        }
    }

    private fun matchingBoundary(partial: File, video: RemoteVideo): Boolean {
        val count = minOf(4096L, partial.length()).toInt()
        val offset = partial.length() - count
        val previous = ByteArray(count)
        java.io.RandomAccessFile(partial, "r").use { it.seek(offset); it.readFully(previous) }
        return previous.contentEquals(video.read(offset, count))
    }

    @Synchronized
    fun cancel(id: String) {
        if (!validId.matches(id)) return
        val running = active.remove(id) ?: return
        if (states[id]?.state == State.DONE) return
        running.video?.close()
        states[id] = Status(State.IDLE, part(id).length(), 0, "已取消")
    }

    @Synchronized
    fun remove(id: String) {
        if (!validId.matches(id)) return
        active.remove(id)?.video?.close()
        File(directory, "$id.mp4").delete()
        part(id).delete()
        File(directory, "$id.size").delete()
        File(directory, "$id.json").delete()
        states[id] = Status(State.IDLE, 0, 0)
    }

    data class Entry(
        val id: String, val seriesId: String, val title: String, val episode: Int,
        val complete: Boolean, val bytes: Long, val updated: Long,
        val downloading: Boolean, val percent: Int, val queued: Boolean, val failure: String?,
    ) {
        val playable get() = complete && seriesId.isNotBlank() && episode > 0
        val label get() = title.ifBlank { id } + if (episode > 0) " · 第 $episode 集" else ""
    }

    fun entries(): List<Entry> {
        val ids = directory.listFiles().orEmpty().asSequence()
            .filter { it.extension in setOf("mp4", "part", "json") }
            .map { it.nameWithoutExtension }.plus(active.keys.asSequence())
            .filter { validId.matches(it) }.distinct()
        return ids.mapNotNull { id ->
            val metadata = File(directory, "$id.json")
            val info = active[id]?.meta?.let { JSONObject(it as Map<*, *>) }
                ?: runCatching { JSONObject(metadata.readText()) }.getOrNull()
            val media = file(id)
            val partial = part(id)
            val status = status(id)
            val running = status.state == State.DOWNLOADING || status.state == State.QUEUED
            if (media == null && !partial.isFile && !running && !metadata.isFile) return@mapNotNull null
            Entry(id, info?.optString("seriesId").orEmpty().takeIf { validId.matches(it) }.orEmpty(),
                info?.optString("title").orEmpty(), info?.optInt("episode") ?: 0,
                media != null, (media?.length() ?: 0L) + partial.length(),
                maxOf(metadata.lastModified(), media?.lastModified() ?: 0L, partial.lastModified()),
                running, status.percent, status.state == State.QUEUED, status.message.takeIf { status.state == State.FAILED })
        }.sortedWith(compareByDescending<Entry> { it.updated }.thenBy { it.id }).toList()
    }

    fun cachedEpisode(seriesId: String, preferred: String? = null): String? {
        val matches = entries().filter { it.complete && it.seriesId == seriesId }
        return (matches.find { it.id == preferred } ?: matches.firstOrNull())?.id
    }

    fun episodeNumber(id: String): Int =
        if (!validId.matches(id)) 0 else runCatching {
            JSONObject(File(directory, "$id.json").readText()).optInt("episode")
        }.getOrDefault(0)

    private fun writeMeta(id: String, meta: Map<String, String>) {
        File(directory, "$id.json").writeText(JSONObject(meta as Map<*, *>).toString())
    }

    private fun download(id: String, video: RemoteVideo) {
        if (video.total <= 0) throw IOException("视频长度未知")
        val partial = part(id)
        var position = partial.length().coerceAtMost(video.total)
        val stream = synchronized(this) {
            if (active[id]?.video !== video) return
            FileOutputStream(partial, position > 0)
        }
        stream.use { output ->
            while (position < video.total) {
                if (active[id]?.video !== video) throw IOException("下载已取消")
                val want = minOf(CHUNK.toLong(), video.total - position).toInt()
                val bytes = video.read(position, want)
                if (bytes.isEmpty()) throw IOException("视频读取意外结束")
                output.write(bytes)
                position += bytes.size
                synchronized(this) {
                    if (active[id]?.video === video) states[id] = Status(State.DOWNLOADING, position, video.total)
                }
            }
            output.fd.sync()
        }
        synchronized(this) {
            if (active[id]?.video !== video) return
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
