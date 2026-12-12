// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.qtbridge

import com.hongguotv.core.ContentRepository
import com.hongguotv.core.Detail
import com.hongguotv.core.DramaCategory
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.RecommendationFeed
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.Rendition
import com.hongguotv.core.RequestScope
import com.hongguotv.core.StreamLadder
import com.hongguotv.core.VideoTracks
import com.hongguotv.core.Series
import fi.iki.elonen.NanoHTTPD
import java.io.InputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Same-process loopback adapter. The Qt shell continues to own UI and account state. */
class QtBackend private constructor(root: File) : NanoHTTPD("127.0.0.1", 0) {
    private val access = UUID.randomUUID().toString()
    private val playbackSession = PlaybackDeviceSession()
    private val repository = ContentRepository(playbackSession = playbackSession)
    private val preparation = Semaphore(3, true)
    private val full = FullMedia(File(root, "qt-full"))
    private val services = TvServices(root, repository, ::drama)
    private data class Feed(val channel: String, val loader: RecommendationFeed)
    private val diagnostics = linkedMapOf<String,JSONObject>()

    @Synchronized private fun record(vid: String?, data: JSONObject?, failure: String = "") {
        if (vid.isNullOrBlank()) return
        val summary = JSONObject().put("时间戳",System.currentTimeMillis()).put("状态",failure.ifEmpty { "已取得片源" })
        if (data != null) for (key in listOf("mode","quality","video_codec","video_width","video_height"))
            summary.put(key,data.opt(key))
        diagnostics.remove(vid)
        diagnostics[vid] = summary
        if (diagnostics.size > 16) diagnostics.remove(diagnostics.keys.first())
    }

    private val feeds = linkedMapOf<String, Feed>()
    private data class Video(val source: RemoteVideo.PreparedSource, val length: Long, val created: Long, val file: File? = null, val key: String = "", val payload: JSONObject? = null)
    private val videos = linkedMapOf<String, Video>()
    private val origin get() = "http://127.0.0.1:${listeningPort}/"

    @Synchronized private fun remember(id: String, video: Video) {
        videos[id] = video
        val expired = videos.filterValues { System.currentTimeMillis()-it.created > 30*60_000 }.keys
        val oldFull = videos.filterValues { it.file != null }.keys.toList().dropLast(3)
        for (key in expired + oldFull + videos.keys.toList().dropLast(16)) {
            val file = videos.remove(key)?.file ?: continue
            if (videos.values.none { it.file == file }) file.delete()
        }
    }

    private fun result(data: JSONObject) =
        newFixedLengthResponse(Response.Status.OK, "application/json",
            JSONObject().put("ok", true).put("data", data).toString())

    private fun error(status: Response.Status, message: String) =
        newFixedLengthResponse(status, "application/json", JSONObject().put("ok", false).put("message", message).toString())

    override fun serve(session: IHTTPSession): Response {
        val path = session.uri.removePrefix("/$access")
        if (path == session.uri || !path.startsWith("/"))
            return error(Response.Status.NOT_FOUND, "无此入口")
        if (path.startsWith(MEDIA) && session.method in setOf(Method.GET, Method.HEAD))
            return media(path.removePrefix(MEDIA), session)
        val params = session.parameters.mapValues { it.value.firstOrNull().orEmpty() }
        val playback = path == PLAY
        if (playback && !preparation.tryAcquire(if (params["prefetch"] == "1") 0L else 12L, TimeUnit.SECONDS))
            return error(Response.Status.SERVICE_UNAVAILABLE, "播放器繁忙")
        return try {
            val body = if (session.method == Method.POST) {
                val length = session.headers["content-length"]?.toIntOrNull() ?: 0
                require(length in 0..65536)
                val bytes = ByteArray(length)
                java.io.DataInputStream(session.inputStream).readFully(bytes)
                if (length == 0) JSONObject() else JSONObject(String(bytes, Charsets.UTF_8))
            } else JSONObject()
            val data = when {
                session.method != Method.GET -> services.write(path,session.method.name,params,body)
                path == RECOMMEND -> recommend(params)
                path == DETAIL -> directory(params)
                path == "/api/v1/player/diagnostics" -> synchronized(this) {
                    diagnostics[params["vid"]] ?: JSONObject().put("状态","尚无此集播放记录")
                }
                playback -> play(params).also {
                    if (params["prefetch"] != "1") record(params["vid"],it,if(it==null) "无兼容片源" else "")
                }
                else -> services.read(path,params)
            }
            if (data == null) error(Response.Status.NOT_FOUND, "暂无可用内容") else result(data)
        } catch (e: Exception) {
            if (playback && params["prefetch"] != "1") record(params["vid"],null,e.javaClass.simpleName)
            println("QtBackend: request failed (${e.javaClass.simpleName})")
            error(Response.Status.SERVICE_UNAVAILABLE, (e as? UiFailure)?.message ?:
                if(playback) "暂时无法播放，请重试" else "暂时无法加载，请重试")
        } finally { if (playback) preparation.release() }
    }

    private fun recommend(q: Map<String, String>): JSONObject? {
        val channel = q["channel"] ?: "16"
        if (channel == "45") return services.read("/api/v1/follow",q)
        val category = when (channel) {
            "16" -> null
            "36" -> DramaCategory.COMIC
            "39" -> DramaCategory.REAL
            else -> return null
        }
        val page = (q["offset"]?.toIntOrNull() ?: 0) + 1
        if (page !in 1..100) return null
        val old = q["session_id"]
        val id = if (page == 1) UUID.randomUUID().toString() else old ?: return null
        val feed = synchronized(feeds) {
            if (page != 1) feeds[id]?.takeIf { it.channel == channel }
            else {
                val value = Feed(channel, RecommendationFeed(repository.http,
                    category = category, playbackSession = playbackSession))
                feeds[id] = value
                if (feeds.size > 8) feeds.remove(feeds.keys.first())
                value
            }
        } ?: return null
        val pageResult = feed.loader.page(page)
        val items = JSONArray()
        pageResult.items.forEach { item ->
            val hint = pageResult.trialHints[item.id]
            items.put(drama(item).apply {
                if (hint != null) put("vid", hint.episodeId).put("episode_count", hint.episodeCount)
            })
        }
        return JSONObject().put("items", items).put("has_more", pageResult.hasMore)
            .put("next_offset", page).put("session_id", id)
    }

    private fun drama(s: Series) = JSONObject().put("series_id", s.id).put("title", s.title)
        .put("cover", s.cover).put("intro", s.description).put("tags", JSONArray(s.tags.split(" · ").filter { it.isNotBlank() }))
        .apply {
            coverFallback(s.cover)?.let { put("cover_fallback", it) }
            Regex("([0-9]+) *集").find(s.badge)?.groupValues?.get(1)?.toIntOrNull()?.let { put("episode_count",it) }
        }

    private fun directory(q: Map<String, String>): JSONObject? {
        val id = q["series_id"]?.takeIf { it.matches(Regex("[0-9]{1,30}")) } ?: return null
        val detail = repository.detail(id)
        return directoryPayload(detail).apply {
            val fields = drama(detail.series)
            for (key in listOf("title","intro","cover","cover_fallback","tags"))
                if (fields.optString(key).isNotBlank() && fields.optString(key)!="[]") put(key,fields.get(key))
            detail.extra?.let { extra -> extra.keys().forEach { put(it,extra.get(it)) } }
        }
    }

    private fun play(q: Map<String, String>): JSONObject? {
        require(q["mode"] in setOf(null, "range", "full", "download"))
        val vid = q["vid"]?.takeIf { it.matches(Regex("[0-9]{1,24}")) } ?: return null
        val max = q["quality"]?.trimEnd('P', 'p')?.toIntOrNull() ?: 1080
        val speculative = q["prefetch"] == "1"
        val ceiling = q["decoder_limit"]?.toIntOrNull()?.takeIf { it in 1 until FULL_HD && !speculative }
        val limit = minOf(max, ceiling ?: max)
        val acceptable: (Rendition) -> Boolean = { ceiling == null || it.quality in 1..limit }
        val complete = q["mode"] == "full"
        val key = "$vid:$limit:${q["codec_mode"]}"
        if (complete && q["fallback"] != "1") synchronized(this) {
            videos.values.lastOrNull { it.key == key && it.file?.isFile == true &&
                it.payload?.optBoolean("quality_provisional") == false }?.payload?.let { return it }
        }
        val ladder = repository.streamLadderWithCompatibility(vid, speculative = speculative,
            acceptable = acceptable,
            preferredQuality = FULL_HD.takeIf { ceiling == null && (!speculative || max >= FULL_HD) })
        val selection = chooseCompatible(ladder, limit, speculative, ceiling != null, {
            repository.decoderFallbackLadder(vid, acceptable)
        }) { rendition ->
            RemoteVideo(repository.http, rendition.toStreamInfo()).use { video ->
                video.prepare()
                if (speculative && q["preview_warm"] == "1") {
                    // Keep warming bounded; no full media download.
                    try { video.warm(1024 * 1024) } catch (_: IOException) { }
                }
                val source = video.preparedSource() ?: throw IOException("未取得播放地址")
                Prepared(Video(source, video.total, System.currentTimeMillis()), video.trackInfo())
            }
        } ?: return null
        val rendition = selection.rendition
        val id = UUID.randomUUID().toString()
        val video = selection.media
        val file = if (complete) full.download("$key:${rendition.quality}",video.length) {
            ChunkedVideo(video.source.open(repository.http),0L until video.length)
        } else null
        val payload = JSONObject().put("path", origin + access + MEDIA + id).put("mode", if(complete) "full" else "range")
            .put("decoder_recovery", true)
            .put("video_codec", rendition.codec).put("video_width", rendition.width ?: 0)
            .put("video_height", rendition.height ?: 0).put("quality", rendition.toStreamInfo().quality)
            .put("qualities", JSONArray(selection.qualities.map { "${it}P" }))
            .put("quality_provisional", speculative && FULL_HD !in selection.qualities)
        remember(id,video.copy(file=file,key=key,payload=payload))
        return payload
    }

    private fun media(id: String, session: IHTTPSession): Response {
        val entry = synchronized(this) { videos[id] } ?: return error(Response.Status.NOT_FOUND, "播放地址已过期")
        val requested = session.headers["range"]
        val bounds = parseRange(requested, entry.length)
            ?: return error(Response.Status.RANGE_NOT_SATISFIABLE, "无效的视频范围")
                .apply { addHeader("Content-Range", "bytes */${entry.length}") }
        val body = if (session.method == Method.HEAD) java.io.ByteArrayInputStream(byteArrayOf())
            else if (entry.file != null) entry.file.inputStream().apply { channel.position(bounds.first) }
            else ChunkedVideo(entry.source.open(repository.http), bounds)
        return newFixedLengthResponse(if (requested == null) Response.Status.OK else Response.Status.PARTIAL_CONTENT,
            "video/mp4", body, bounds.last - bounds.first + 1).apply {
                addHeader("Accept-Ranges", "bytes")
                if (requested != null) addHeader("Content-Range", "bytes ${bounds.first}-${bounds.last}/${entry.length}")
            }
    }

    private class ChunkedVideo(private val video: RemoteVideo, private val range: LongRange) : InputStream() {
        private var at = range.first
        private var reader: InputStream? = null
        private var remaining = 0
        private val single = ByteArray(1)
        override fun read(): Int = if (read(single, 0, 1) == -1) -1 else single[0].toInt() and 255
        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (at > range.last) return -1
            if (remaining == 0) {
                reader?.close()
                remaining = minOf(range.last - at + 1, 1024 * 1024L).toInt()
                val local = minOf(remaining, video.cachedBytes(at))
                if (local > 0) {
                    remaining = local
                    reader = java.io.ByteArrayInputStream(video.read(at, local))
                } else reader = video.openRead(at, remaining)
            }
            val read = checkNotNull(reader).read(target, offset, minOf(length, remaining))
            if (read < 0) throw java.io.EOFException("视频范围提前结束")
            at += read
            remaining -= read
            return read
        }
        override fun close() {
            try { reader?.close() } finally { video.close() }
        }
    }

    companion object {
        private const val FULL_HD = 1080
        internal data class Prepared<T>(val media: T, val track: VideoTracks.Track?)
        internal data class Playback<T>(val rendition: Rendition, val media: T, val qualities: List<Int>)

        internal fun <T> chooseCompatible(
            ladder: StreamLadder, max: Int, speculative: Boolean, recovering: Boolean,
            alternate: () -> StreamLadder?, prepare: (Rendition) -> Prepared<T>,
        ): Playback<T>? {
            val tried = mutableSetOf<String>()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(if (speculative) 2 else 8)
            fun select(rows: StreamLadder): Playback<T>? =
                choosePlayback(rows, max, speculative, { r ->
                    tried.add(r.url)
                    prepare(r)
                }, recovering)
            return RequestScope.withDeadline(deadline) {
                select(ladder)?.let { return@withDeadline it }
                if (speculative || System.nanoTime() >= deadline) return@withDeadline null
                RequestScope.ensureActive()
                val other = alternate() ?: return@withDeadline null
                select(StreamLadder(other.renditions.filterNot { it.url in tried },
                    other.qualityUpgrades.filterNot { it.url in tried }))
            }
        }

        /** The core separates optional upgrades from the original ladder. A label
         * is not proof: only advertise Full HD after the MP4 header confirms it. */
        internal fun <T> choosePlayback(
            ladder: StreamLadder,
            maxQuality: Int,
            speculative: Boolean,
            prepare: (Rendition) -> Prepared<T>,
        ): Playback<T>? = choosePlayback(ladder, maxQuality, speculative, prepare, false)

        private fun <T> choosePlayback(
            ladder: StreamLadder, maxQuality: Int, speculative: Boolean,
            prepare: (Rendition) -> Prepared<T>, recovering: Boolean,
        ): Playback<T>? {
            val hd = if (recovering) emptyList() else (ladder.qualityUpgrades + ladder.renditions.filter { it.quality == FULL_HD })
                .distinctBy { it.url }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(if (speculative) 400 else 1500)
            var validated: Pair<Rendition, Prepared<T>>? = null
            var recoveredPrimary: Pair<Rendition, Prepared<T>>? = null
            for (candidate in hd) {
                if (System.nanoTime() >= deadline) break
                try {
                    val entry = RequestScope.withDeadline(deadline) { prepare(candidate) }
                    val track = entry.track
                    if (track != null && minOf(track.width, track.height) == FULL_HD) {
                        validated = candidate.copy(width = track.width, height = track.height) to entry
                        break
                    }
                    // Keep an existing playable primary even if its HD label is
                    // wrong or its header is opaque. Do not advertise false HD.
                    if (candidate in ladder.renditions) {
                        val actual = track?.let { minOf(it.width, it.height) } ?: 0
                        if (actual <= maxQuality && actual > (recoveredPrimary?.first?.quality ?: -1)) {
                            recoveredPrimary = candidate.copy(quality = actual,
                                width = track?.width ?: candidate.width, height = track?.height ?: candidate.height) to entry
                        }
                    }
                } catch (_: IOException) {
                    RequestScope.ensureActive()
                }
            }
            val capped = StreamLadder(ladder.renditions.filter { it.quality != FULL_HD })
            val candidates = capped.playbackOrder(maxQuality).distinctBy { it.url }
            val primary = candidates.firstOrNull()
            val qualities = capped.renditions.map { it.quality }.filter { it > 0 }.toMutableSet()
            if (validated != null) qualities.add(FULL_HD)
            fun playback(selected: Rendition, entry: Prepared<T>): Playback<T> {
                if (selected.quality > 0) qualities.add(selected.quality)
                return Playback(selected, entry.media, qualities.sortedDescending())
            }
            if (maxQuality >= FULL_HD && validated != null && (primary?.quality ?: 0) <= FULL_HD) {
                return playback(validated.first, validated.second)
            }
            if (recoveredPrimary != null && (primary == null || recoveredPrimary.first.quality > primary.quality)) {
                return playback(recoveredPrimary.first, recoveredPrimary.second)
            }
            for (candidate in candidates.take(if (speculative) 1 else 4)) {
                RequestScope.ensureActive()
                val entry = try { prepare(candidate) } catch (_: IOException) {
                    RequestScope.ensureActive()
                    continue
                }
                val track = entry.track
                val actual = track?.let { minOf(it.width, it.height) }?.takeIf { it > 0 }
                // On a decoder retry, a different label alone is not proof of a smaller video.
                if ((actual == null && recovering) || (actual != null && actual > maxQuality)) {
                    qualities.remove(candidate.quality)
                    continue
                }
                if (actual == null) return playback(candidate, entry)
                val tier = if (actual == FULL_HD) FULL_HD else minOf(candidate.quality, actual)
                if (tier != candidate.quality) qualities.remove(candidate.quality)
                return playback(candidate.copy(quality = tier, width = track.width, height = track.height), entry)
            }
            return null
        }
        private const val RECOMMEND = "/api/v1/lists/recommend"
        private const val PLAY = "/api/v1/play/info"
        private const val DETAIL = "/api/v1/series/detail"
        private const val MEDIA = "/minireel-proxy/media/"
        private var instance: QtBackend? = null
        @JvmStatic @Synchronized fun start(directory: String): String {
            require(File(directory).isAbsolute)
            val server = instance ?: QtBackend(File(directory)).also { it.start(10_000, true); instance = it; println("QtBackend: ready") }
            return server.origin + server.access
        }

        internal fun directoryPayload(detail: Detail): JSONObject {
            val episodes = JSONArray()
            detail.episodes.forEachIndexed { index, id ->
                episodes.put(JSONObject().put("index", index + 1).put("video_id", id))
            }
            return JSONObject().put("series_id", detail.series.id).put("episode_count", episodes.length())
                .put("episodes", episodes)
        }

        // Match the existing Qt API contract: keep the signed original and
        // supply the same object on the compatible image CDN for HEIC covers.
        internal fun coverFallback(cover: String): String? {
            val url = cover.toHttpUrlOrNull() ?: return null
            val path = url.encodedPath
            if (!url.host.endsWith(".fqnovelpic.com") && !url.host.endsWith(".byteimg.com")) return null
            if (!path.startsWith("/novel-pic/") || !path.endsWith(".heic", ignoreCase = true) || '~' !in path) return null
            return "https://p3-novel.byteimg.com" + path.substringBefore('~') + "~tplv-shrink:640:0.image"
        }

        internal fun parseRange(header: String?, size: Long): LongRange? {
            if (size <= 0) return null
            if (header == null) return 0L until size
            val match = Regex("bytes=([0-9]*)-([0-9]*)").matchEntire(header) ?: return null
            val (start, end) = match.destructured
            if (start.isEmpty()) {
                val suffix = end.toLongOrNull()?.takeIf { it > 0 } ?: return null
                return (size - suffix).coerceAtLeast(0) until size
            }
            val first = start.toLongOrNull()?.takeIf { it in 0 until size } ?: return null
            val last = if (end.isEmpty()) size - 1 else end.toLongOrNull()?.coerceAtMost(size - 1) ?: return null
            return if (first <= last) first..last else null
        }
    }
}
