// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.hongguotv.core.AppUpdateRepository
import com.hongguotv.core.AppUpdateRoute
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.Detail
import com.hongguotv.core.DeviceRegister
import com.hongguotv.core.NativePlaybackProvider
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.PlaybackRoutePreference
import com.hongguotv.core.PlaybackRouteTag
import com.hongguotv.core.DiscoverySelection
import com.hongguotv.core.Rendition
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.ResumePlayback
import com.hongguotv.core.ResumeTarget
import com.hongguotv.core.RustPlaybackCore
import com.hongguotv.core.StreamLadder
import com.hongguotv.core.TimedComments
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject

/** Check the packaged core and, in the live suite, the production player on real episodes. */
class LivePlaybackInstrumentation : Instrumentation() {
    private var accountStorage: String? = null
    private var updateArgs: Bundle? = null
    private var audioProbeArgs: Bundle? = null
    private var issue102Samples = false
    private var suite = "live"
    private var providerDownloadRoute = AppUpdateRoute.GITHUB
    private var providerRevision = 0L
    private var expectedProvider = 0L
    private var catalogSample: Triple<String, String, Long>? = null

    private var issue144Samples = false
    private var issue179Samples = false
    private var issue187Samples = false
    private var phoneStartupSamples = false
    private var issue168Samples = false
    private var decoderStability = false
    private var lowMemoryProfile = false
    private var hevcRecovery = false
    private var softwareOverload = false
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        accountStorage = arguments?.getString("accountStorage")
        if (arguments?.getString("updateAcceptance") != null) updateArgs = arguments
        if (arguments?.getString("audioProbe") == "true") audioProbeArgs = arguments
        issue102Samples = arguments?.getString("issue102Samples") == "true"
        issue144Samples = arguments?.getString("issue144Samples") == "true"
        issue179Samples = arguments?.getString("issue179Samples") == "true"
        issue187Samples = arguments?.getString("issue187Samples") == "true"
        phoneStartupSamples = arguments?.getString("phoneStartupSamples") == "true"
        issue168Samples = arguments?.getString("issue168Samples") == "true"
        decoderStability = arguments?.getString("decoderStability") == "true"
        lowMemoryProfile = arguments?.getString("lowMemoryProfile") == "true"
        hevcRecovery = arguments?.getString("hevcRecovery") == "true"
        softwareOverload = arguments?.getString("softwareOverload") == "true"
        suite = arguments?.getString("suite") ?: "live"
        providerRevision = arguments?.getString("provider_revision")?.toLongOrNull() ?: 0L
        providerDownloadRoute = AppUpdateRoute.fromPreference(arguments?.getString("provider_route") ?: "GITHUB")
        expectedProvider = arguments?.getString("provider_expected")?.toLongOrNull() ?: providerRevision
        val series = arguments?.getString("series")
        val episode = arguments?.getString("episode")
        val duration = arguments?.getString("duration_ms")?.toLongOrNull()
        if (series != null && episode != null && duration != null) {
            catalogSample = Triple(series, episode, duration)
        }
        start()
    }

    private fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun verifyRustCore() {
        check(RustPlaybackCore.available) { "Rust JNI library failed to load" }
        val ids = listOf("1", "2")
        check(ResumePlayback.target(ids, "1", 1200L, false) == ResumeTarget(0, 1200L))
        check(ResumePlayback.target(ids, "1", 1200L, true) == ResumeTarget(1, 0L))
        val hevc = Rendition(1080, "hevc", 1080, 1920, "https://example.invalid/hevc", null)
        val avc = hevc.copy(quality = 720, codec = "h264", url = "https://example.invalid/avc")
        check(StreamLadder(listOf(hevc, avc)).select(1080) { it.codec == "h264" } === avc)
        check(RustPlaybackCore.rangeTotal("bytes 16-63/64", 16, 128, 64) == 64L)
        check(RustPlaybackCore.rangeTotal("bytes 17-63/64", 16, 128, 64) == -2L)
        check(RustPlaybackCore.rangeTotal("bytes 16-63/64", 16, 128, 65) == -3L)
        check(RustPlaybackCore.videoDecoderOrder(intArrayOf(0, 1, 2, 6, 12))?.contentEquals(intArrayOf(3, 2, 4, 1)) == true)
        val updateRoute = RustPlaybackCore.catalog(
            """{"operation":"update_urls","route":"GHFAST",
                "origin":"https://github.com/N3urda/hongguoTV/releases/latest/download/update.json"}""",
            "",
        )
        check(JSONObject(checkNotNull(updateRoute)).getJSONObject("value").getJSONArray("urls")
            .getString(0).startsWith("https://ghfast.top/https://github.com/"))
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val selected = JSONObject(body).getJSONObject("select_items").getJSONArray("gender")
            check(selected.getString(0) == "0")
            val fixture = """{"code":0,"data":{"selector_rows":[{"type":"genre","items":[]}],
                "video_data":[{"series_id":123456,"title":"校验短剧","category_schema":[{"name":"类型标签"}]}]}}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body(fixture.toResponseBody()).build()
        }.build()
        val discovery = ContentRepository(http).filteredDiscovery(DiscoverySelection(mapOf("gender" to "0")))
        check(discovery.items.single().tags == "类型标签")
        val terminal = JSONObject(
            """{"code":0,"data":{"common_list_info":{"has_more":false},"data_list":[]}}"""
        )
        val timed = TimedComments.parse(terminal, "123456", "234567", 30000, 90000)
        check(!timed.getBoolean("hasMore") && timed.getLong("nextMS") == 90000L)
    }

    private fun checkProviderDownload() {
        check(RustPlaybackCore.providerEnabled())
        val isolated = File(targetContext.filesDir, "provider-download-" + java.util.UUID.randomUUID())
        try {
            NativePlaybackProvider.configure(isolated)
            val feed = checkNotNull(NativePlaybackProvider.feed()) { "Official rules feed is not configured" }
            val revision = AppUpdateRepository(Build.VERSION.SDK_INT) { providerDownloadRoute }.use {
                it.installProvider(feed, NativePlaybackProvider::stage)
            }
            check(revision == providerRevision) { "Downloaded revision $revision differs from expected $providerRevision" }
            check(RustPlaybackCore.providerRevision(File(isolated, "playback-provider").absolutePath) == providerRevision) {
                "Downloaded rules did not become active"
            }
            sendStatus(0, Bundle().apply { putString("stream", "PASS: official rules download, signature and activation via ${providerDownloadRoute.label}\n") })
        } finally {
            NativePlaybackProvider.configure(targetContext.filesDir)
            isolated.deleteRecursively()
        }
    }

    private fun checkProvider() {
        check(RustPlaybackCore.providerEnabled()) { "Use an APK with the fixture signing public key" }
        NativePlaybackProvider.configure(targetContext.filesDir)
        val path = File(targetContext.filesDir, "playback-provider").absolutePath
        val selected = RustPlaybackCore.providerRevision(path)
        if (suite == "provider-rollback") {
            val old = File(targetContext.filesDir, "provider-previous.hgp").readBytes()
            val latest = File(targetContext.filesDir, "provider-fixture.hgp").readBytes()
            val previous = NativePlaybackProvider.stage(old)
            check(previous > 0 && NativePlaybackProvider.stage(latest) == providerRevision)
            check(NativePlaybackProvider.status()?.previous == previous)
            check(NativePlaybackProvider.select(previous))
            check(NativePlaybackProvider.revision() == previous)
            check(NativePlaybackProvider.select(0))
            check(NativePlaybackProvider.revision() == 0L)
            check(NativePlaybackProvider.status()?.selected == 0L)
            check(NativePlaybackProvider.select(-1))
            check(NativePlaybackProvider.revision() == providerRevision)
            check(NativePlaybackProvider.stage(old) == 0L)
            return
        }
        if (suite == "provider-stage") {
            val fixture = File(targetContext.filesDir, "provider-fixture.hgp")
            check(fixture.length() in 1L..NativePlaybackProvider.MAX_PACKAGE_BYTES.toLong())
            val staged = NativePlaybackProvider.stage(fixture.readBytes())
            check(staged == providerRevision) { "Expected staged provider $providerRevision, got $staged" }
            check(RustPlaybackCore.providerRevision(path) == staged) { "Staged provider must activate for the next acquisition" }
            return
        }
        check(selected == providerRevision) { "Expected loaded provider $providerRevision, got $selected" }
        val device = PlaybackDeviceSession()
        var registrations = 0
        var requests = 0
        var episode = "123"
        val video = if (suite == "provider-play") {
            val fixture = File(targetContext.filesDir, "provider-clip.mp4")
            check(fixture.length() in 1L..4 * 1024 * 1024L)
            fixture.readBytes()
        } else null
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.url.host == "media.example") {
                val media = checkNotNull(video)
                val range = checkNotNull(Regex("bytes=(\\d+)-(\\d+)").matchEntire(request.header("Range").orEmpty()))
                val start = range.groupValues[1].toInt()
                val end = minOf(range.groupValues[2].toInt(), media.lastIndex)
                check(start in 0..end)
                return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(206).message("Partial Content")
                    .header("Content-Range", "bytes $start-$end/${media.size}")
                    .body(media.copyOfRange(start, end + 1).toResponseBody()).build()
            }
            if (request.url.encodedPath == "/service/2/device_register/") {
                registrations++
                check(request.url.host == "log5-applog-lf.fqnovel.com")
                check(request.header("Cookie") == null && request.header("Authorization") == null)
                val encrypted = okio.Buffer().also { request.body!!.writeTo(it) }.readByteArray()
                check(encrypted.size > 128 && encrypted[0] == 0x74.toByte() && encrypted[1] == 0x63.toByte()) {
                    "Registration rule must emit a ttEncrypt payload"
                }
                return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body("""{"device_id":321,"install_id":654}""".toResponseBody()).build()
            }
            requests++
            check(request.url.host == (PlaybackRoutePreference.host() ?: "reading.snssdk.com"))
            check(request.header("Cookie") == null && request.header("Authorization") == null)
            check(!request.header("x-medusa").isNullOrEmpty())
            val fixture = """{"code":0,"data":{"1004":{"$episode":{"video_model":{"video_list":[{"main_url":"https://media.example/$episode.mp4","codec_type":"h264","vwidth":720,"vheight":1280}]}}}}}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body(fixture.toResponseBody()).build()
        }.build()
        val repository = ContentRepository(http, playbackSession = device)
        if (video != null) {
            verifyProviderPlayback { next ->
                episode = next
                val stream = repository.streamLadderWithCompatibility(next).renditions.single()
                check(stream.quality == 720 && stream.url.endsWith("/$next.mp4"))
                RemoteVideo(http, stream.toStreamInfo()).prepare(16 * 1024)
            }
            check(requests == 2) { "Expected one model request per episode" }
        } else {
            check(repository.streamLadderWithCompatibility("123").renditions.single().quality == 720)
            check(requests == 1) { "Provider fallback must not duplicate a model request" }
        }
        val previous = PlaybackRoutePreference.pinned
        try {
            PlaybackRoutePreference.pinned = PlaybackRouteTag.LF
            val before = requests
            check(repository.streamLadderWithCompatibility(episode).renditions.single().quality == 720)
            check(requests == before + 1 && device.routeHealthy(PlaybackRouteTag.LF) == true)
        } finally {
            PlaybackRoutePreference.pinned = previous
        }
        check(registrations == 1) { "Expected one registration shared across model requests" }
        check(RustPlaybackCore.providerRevision(path) == expectedProvider)
    }

    private fun verifyProviderPlayback(resolve: (String) -> RemoteVideo) {
        lateinit var player: ExoPlayer
        lateinit var texture: SurfaceTexture
        lateinit var surface: Surface
        runOnMainSync {
            texture = SurfaceTexture(0)
            surface = Surface(texture)
            player = ExoPlayer.Builder(targetContext).build()
            player.setVideoSurface(surface)
        }
        try {
            for (episode in listOf("123", "124")) resolve(episode).use { video ->
                val firstFrame = CountDownLatch(1)
                val failure = AtomicReference<PlaybackException?>()
                val listener = object : Player.Listener {
                    override fun onRenderedFirstFrame() {
                        if (player.currentMediaItem?.mediaId == episode) firstFrame.countDown()
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        failure.set(error)
                        firstFrame.countDown()
                    }
                }
                try {
                    runOnMainSync {
                        player.addListener(listener)
                        val item = MediaItem.Builder()
                            .setUri(video.info.url).setMediaId(episode).build()
                        player.setMediaSource(playbackSourceFactory { VideoDataSource(video) }.createMediaSource(item))
                        player.prepare()
                        player.play()
                    }
                    check(firstFrame.await(15, TimeUnit.SECONDS)) { "No first frame for $episode" }
                    check(failure.get() == null) { "Decoder error for $episode" }
                    if (episode == "123") {
                        runOnMainSync { player.seekTo(3500) }
                        val deadline = SystemClock.elapsedRealtime() + 8000
                        var playingAfterSeek = false
                        while (!playingAfterSeek && SystemClock.elapsedRealtime() < deadline) {
                            runOnMainSync { playingAfterSeek = player.isPlaying && player.currentPosition >= 3650 }
                            if (!playingAfterSeek) SystemClock.sleep(50)
                        }
                        check(playingAfterSeek) { "Playback did not resume after seek" }
                    }
                } finally {
                    runOnMainSync {
                        player.removeListener(listener)
                        player.stop()
                    }
                }
            }
        } finally {
            runOnMainSync {
                player.release()
                surface.release()
                texture.release()
            }
        }
    }

    override fun onStart() {
        accountStorage?.let { AccountStorageAcceptance.run(this, it); return }
        updateArgs?.let { UpdateAcceptance.run(this, it); return }
        audioProbeArgs?.let { AudioPlaybackAcceptance.run(this, it); return }
        if (decoderStability) { DecoderStabilityAcceptance.run(this, lowMemoryProfile, hevcRecovery, softwareOverload); return }
        if (issue144Samples) { Issue144DirectoryAcceptance.run(this); return }
        if (issue187Samples) { Issue179PlaybackAcceptance.run(this, fullHdAndTouch = true); return }
        if (phoneStartupSamples) { Issue179PlaybackAcceptance.run(this, phoneStartup = true); return }
        if (issue168Samples) { Issue179PlaybackAcceptance.run(this, stallDuringPlayback = true); return }
        if (issue179Samples) { Issue179PlaybackAcceptance.run(this); return }
        if (issue102Samples) { Issue102PlaybackAcceptance.run(this); return }
        val result = Bundle()
        var activity: MainActivity? = null
        try {
            check(targetContext.packageName.endsWith(".debug")) { "Use isolated debug app" }
            if (suite == "performance") {
                result.putString("stream", LibraryPerformance.run())
                finish(Activity.RESULT_OK, result)
                return
            }
            if (suite in setOf("provider-rollback", "provider-stage", "provider-resolve", "provider-play", "provider-download")) {
                if (suite == "provider-download") checkProviderDownload() else checkProvider()
                result.putString("stream", "PASS: $suite on Android API ${Build.VERSION.SDK_INT} (${Build.SUPPORTED_ABIS.first()})\n")
                finish(Activity.RESULT_OK, result)
                return
            }
            check(suite in setOf("live", "rust", "catalog", "season", "offline")) { "Unknown instrumentation suite" }
            verifyRustCore()
            fun assertProviderActive() {
                if (providerRevision <= 0) return
                NativePlaybackProvider.configure(targetContext.filesDir)
                val path = File(targetContext.filesDir, "playback-provider").absolutePath
                check(RustPlaybackCore.providerRevision(path) == providerRevision) {
                    "Live verification must keep the requested signed provider active"
                }
            }
            assertProviderActive()
            if (suite == "catalog") {
                val (series, episode, duration) = checkNotNull(catalogSample) { "Provide series, episode and duration_ms" }
                val repo = ContentRepository()
                check(episode in repo.detail(series).episodes) { "Episode differs from official detail" }
                val selection = DiscoverySelection()
                val first = repo.filteredDiscovery(selection)
                check(first.items.isNotEmpty() && first.groups.any { it.type == "genre" }) { "Discovery page is empty" }
                first.next?.let { repo.filteredDiscovery(selection, it) }
                sendStatus(0, Bundle().apply { putString("stream", "PASS: live filtered discovery through APK JNI\n") })
                val timed = TimedComments()
                val page = timed.read(series, episode, 0, duration)
                val next = page.getLong("nextMS")
                TimedComments.continuation(page, series, episode, next, duration)?.let { cursor ->
                    timed.read(series, episode, next, duration, cursor)
                }
                result.putString("stream", "PASS: live filtered discovery and timed comments through APK JNI\n")
                finish(Activity.RESULT_OK, result)
                return
            }
            val current = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = current
            val handset = (field("handset\$delegate").get(current) as Lazy<*>).value as Boolean
            val tv = !handset
            val platform = if (tv) "TV" else "phone"
            val rustEvidence = "PASS: Rust JNI, resume, rendition, ranges, discovery and timed comments on Android $platform API ${Build.VERSION.SDK_INT} (${Build.SUPPORTED_ABIS.first()})"
            sendStatus(0, Bundle().apply { putString("stream", rustEvidence + "\n") })
            runOnMainSync { check(!(field("cloudAccount").get(current) as AccountController).signedIn) }
            if (suite == "rust") {
                runOnMainSync {
                    check(current.findViewById<android.view.ViewGroup>(android.R.id.content).childCount > 0)
                    current.finish()
                }
                result.putString("stream", "PASS: MainActivity started on Android $platform\n")
                finish(Activity.RESULT_OK, result)
                return
            }
            val repo = field("repository").get(current) as ContentRepository
            val play = MainActivity::class.java.getDeclaredMethod("playEpisode", Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            fun player() = field("player").get(current) as? ExoPlayer
            fun awaitFrame(detail: Detail, index: Int, minimum: Long = 5000) {
                val deadline = SystemClock.elapsedRealtime() + 50_000
                var ready = false
                var failed = false
                var dimensions = ""
                var counters = ""
                while (SystemClock.elapsedRealtime() < deadline) {
                    runOnMainSync {
                        val p = player()
                        p?.volume = 0f
                        val video = p?.videoDecoderCounters?.apply { ensureUpdated() }?.renderedOutputBufferCount ?: 0
                        val audio = p?.audioDecoderCounters?.apply { ensureUpdated() }?.renderedOutputBufferCount ?: 0
                        failed = field("playError").getBoolean(current)
                        ready = p?.isPlaying == true && p.currentPosition >= minimum &&
                            p.currentMediaItem?.mediaId == detail.episodes[index] &&
                            !field("waitingForFirstFrame").getBoolean(current) &&
                            p.videoSize.width > 0 && p.videoSize.height > 0 && video > 0 && audio > 0
                        dimensions = "${p?.videoSize?.width}x${p?.videoSize?.height}"
                        counters = "video=$video; audio=$audio"
                    }
                    if (ready || failed) break
                    Thread.sleep(100)
                }
                check(ready && !failed) { "No decoded progress: episode=${index+1}; error=$failed" }
                val evidence = "series=${detail.series.title}; episode=${index+1}; frame=true; position>=${minimum}; size=$dimensions; $counters"
                result.putString("last", evidence)
                sendStatus(0, Bundle().apply { putString("stream", evidence + "\n") })
            }
            fun start(detail: Detail, index: Int) {
                runOnMainSync {
                    field("detail").set(current, detail)
                    play.invoke(current, index, 0L, true, false, false, false, false)
                }
                awaitFrame(detail, index)
            }
            if (suite == "offline") {
                val sample = repo.detail("7663491547907755033")
                val ids = sample.episodes.take(2)
                val dir = File(targetContext.filesDir, "offline")
                check(ids.size == 2 && dir.listFiles().orEmpty().none { it.nameWithoutExtension in ids }) {
                    "Run on a clean test device with no existing sample downloads"
                }
                val downloads = OfflineDownloads.shared(targetContext, repo.http)
                fun queue(i: Int) = check(downloads.queue(ids[i], sample.series.id, sample.series.title,
                    i + 1, 480, VideoDecoderMode.AUTOMATIC, true))
                fun awaitFile(i: Int): File {
                    val deadline = SystemClock.elapsedRealtime() + 90000
                    while (SystemClock.elapsedRealtime() < deadline) {
                        val status = downloads.status(ids[i])
                        check(status.state != OfflineDownloads.State.FAILED) { "Download failed: ${status.message}" }
                        downloads.file(ids[i])?.let { return it }
                        Thread.sleep(100)
                    }
                    error("Download timed out")
                }
                try {
                    queue(0)
                    queue(1)
                    val first = awaitFile(0)
                    val second = awaitFile(1)
                    val size = second.length()
                    val partial = File(dir, "${ids[1]}.part")
                    check(size > 8192 && first.isFile)
                    check(second.renameTo(partial))
                    java.io.RandomAccessFile(partial, "rw").use { it.setLength(size / 2) }
                    File(dir, "${ids[1]}.size").writeText(size.toString())
                    // Simulate an interrupted process and verify cancellation retains the partial.
                    queue(1)
                    downloads.cancel(ids[1])
                    check(downloads.status(ids[1]).state == OfflineDownloads.State.IDLE)
                    queue(1)
                    check(awaitFile(1).length() == size && !partial.exists())
                    start(sample, 0)
                    runOnMainSync {
                        check(field("playingLocal").getBoolean(current))
                        val segment = field("segment").get(current) as PlaybackLoop
                        segment.markStart(1000)
                        check(segment.markEnd(4000))
                        (field("repeatSegment").get(current) as Runnable).run()
                    }
                    Thread.sleep(500)
                    runOnMainSync { check(player()!!.currentPosition in 900L..3500L) }
                    java.io.RandomAccessFile(awaitFile(1), "rw").use { it.setLength(16) }
                    start(sample, 1)
                    runOnMainSync { check(!field("playingLocal").getBoolean(current)) }
                    check(downloads.file(ids[1])?.length() == 16L)
                    result.putString("stream", "PASS: serial downloads, cancellation, local playback, AB loop and damaged-cache recovery\n")
                } finally {
                    runOnMainSync { current.finish() }
                    ids.forEach(downloads::remove)
                }
                finish(Activity.RESULT_OK, result)
                return
            }
            if (suite == "season") {
                val previous = repo.detail("7691938290202577944")
                val next = repo.detail("7700477891418524696")
                val settings = field("library").get(current) as Library
                val auto = settings.autoNext
                val season = settings.seasonAutoplay
                try {
                    runOnMainSync {
                        settings.autoNext = true
                        settings.seasonAutoplay = true
                    }
                    start(previous, previous.episodes.lastIndex)
                    runOnMainSync {
                        val p = player()!!
                        check(p.duration > 3000)
                        p.seekTo(p.duration - 2000)
                    }
                    awaitFrame(next, 0)
                    runOnMainSync {
                        check(settings.progress(previous.series.id)?.completed == true)
                        check(settings.progress(next.series.id)?.completed != true)
                    }
                    assertProviderActive()
                } finally {
                    runOnMainSync {
                        settings.seasonAutoplay = season
                        settings.autoNext = auto
                        current.finish()
                    }
                }
                result.putString("stream", "PASS: live finale to next season with separate progress\n")
                finish(Activity.RESULT_OK, result)
                return
            }
            val home = repo.home()
            check(home.items.size >= 2)
            val first = repo.detail(home.items[0].id)
            start(first, 0)
            if (tv) {
                sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
                awaitFrame(first, 1)
                sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP)
                awaitFrame(first, 0)
                sendStatus(0, Bundle().apply { putString("stream", "PASS: TV remote next and previous episode\n") })
                var comments: android.app.Dialog? = null
                var commentsAnchor: TextView? = null
                var beforeComments = 0L
                runOnMainSync {
                    current.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU))
                    current.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU))
                    commentsAnchor = (field("controls").get(current) as View).findViewWithTag("comments")
                    check(commentsAnchor!!.requestFocus())
                    beforeComments = player()!!.currentPosition
                    commentsAnchor!!.performClick()
                    val social = (field("social\$delegate").get(current) as Lazy<*>).value!!
                    comments = social.javaClass.getDeclaredField("dialog").apply { isAccessible = true }
                        .get(social) as android.app.Dialog
                    check(comments!!.isShowing && player()!!.isPlaying)
                }
                fun labels(view: View): List<String> = when (view) {
                    is TextView -> listOf(view.text.toString())
                    is android.view.ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
                    else -> emptyList()
                }
                var commentsLoaded = false
                val commentsDeadline = SystemClock.elapsedRealtime() + 15_000
                while (SystemClock.elapsedRealtime() < commentsDeadline && !commentsLoaded) {
                    Thread.sleep(100)
                    runOnMainSync {
                        commentsLoaded = labels(comments!!.window!!.decorView).any { it.startsWith("已加载 ") }
                    }
                }
                check(commentsLoaded) { "Episode comments did not load" }
                Thread.sleep(3000)
                runOnMainSync {
                    check(comments!!.isShowing && player()!!.isPlaying)
                    check(player()!!.currentPosition >= beforeComments + 2500)
                    comments!!.dismiss()
                }
                waitForIdleSync()
                runOnMainSync { check(commentsAnchor!!.hasFocus() && player()!!.isPlaying) }
                sendStatus(0, Bundle().apply { putString("stream", "PASS: episode comments loaded during advancing playback; closing restored menu focus\n") })
            } else {
                fun point(view: View, at: Float, height: Float): Pair<Float, Float> {
                    val location = IntArray(2)
                    view.getLocationOnScreen(location)
                    return (location[0] + view.width * at) to (location[1] + view.height * height)
                }
                fun gesture(vararg points: Pair<Float, Float>) {
                    val down = SystemClock.uptimeMillis()
                    val events = listOf(MotionEvent.ACTION_DOWN to points.first()) +
                        points.drop(1).map { MotionEvent.ACTION_MOVE to it } +
                        (MotionEvent.ACTION_UP to points.last())
                    for ((action, position) in events) {
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, position.first, position.second, 0)
                        try { sendPointerSync(event) } finally { event.recycle() }
                    }
                }
                // Input dispatch, the posted click and layout can finish on separate frames.
                // Assert on the instrumentation thread so a timeout reports a test failure.
                fun awaitUi(message: String, ready: () -> Boolean) {
                    val deadline = SystemClock.uptimeMillis() + 3000
                    do {
                        var met = false
                        runOnMainSync { met = ready() }
                        if (met) return
                        SystemClock.sleep(32)
                    } while (SystemClock.uptimeMillis() < deadline)
                    error(message)
                }
                lateinit var surface: Pair<Float, Float>
                awaitUi("Player controls did not settle before tap") {
                    current.hasWindowFocus() && !field("panel").getBoolean(current)
                }
                runOnMainSync { surface = point(current.window.decorView, .5f, .25f) }
                gesture(surface)
                lateinit var from: Pair<Float, Float>
                lateinit var to: Pair<Float, Float>
                awaitUi("Tap did not open playback controls") {
                    val bar = field("touchSeekBar").get(current) as SeekBar
                    if (!field("panel").getBoolean(current) || !bar.isShown || !bar.isEnabled ||
                        bar.width == 0 || bar.isLayoutRequested) return@awaitUi false
                    from = point(bar, .2f, .5f)
                    to = point(bar, .55f, .5f)
                    true
                }
                gesture(from, to)
                awaitUi("Dragging the playback progress bar did not seek") {
                    val p = player() ?: return@awaitUi false
                    p.duration > 0 && p.currentPosition in (p.duration * .47).toLong()..(p.duration * .65).toLong()
                }
                gesture(surface)
                awaitUi("Tap did not close playback controls") { !field("panel").getBoolean(current) }
                sendStatus(0, Bundle().apply { putString("stream", "PASS: phone tap controls and drag to seek\n") })
            }
            val library = field("library").get(current) as Library
            val downAt = SystemClock.uptimeMillis()
            runOnMainSync {
                MainActivity::class.java.getDeclaredMethod("hidePlaybackOverlay")
                    .apply { isAccessible = true }.invoke(current)
                check(player()!!.isPlaying)
                current.dispatchKeyEvent(KeyEvent(downAt, downAt, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, 0))
            }
            Thread.sleep(android.view.ViewConfiguration.getLongPressTimeout() + 200L)
            runOnMainSync {
                check(player()!!.playbackParameters.speed == 2f)
                current.dispatchKeyEvent(KeyEvent(downAt, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT, 0))
                check(player()!!.playbackParameters.speed == library.playbackSpeed)
                check(field("pendingSeek").get(current) == null)
            }
            sendStatus(0, Bundle().apply { putString("stream", "PASS: right hold boosts temporarily without seeking and restores speed\n") })
            val initialProgressSetting = library.alwaysShowProgress
            try {
                for (alwaysShow in listOf(true, false)) {
                    var target = 0L
                    runOnMainSync {
                        library.alwaysShowProgress = alwaysShow
                        val p = player()!!
                        p.pause()
                        p.seekTo(0)
                        MainActivity::class.java.getDeclaredMethod("hidePlaybackOverlay")
                            .apply { isAccessible = true }.invoke(current)
                        val hud = field("hud").get(current) as View
                        val bar = field("persistentBar").get(current) as View
                        val hint = field("seekHint").get(current) as TextView
                        check(bar.isShown == alwaysShow)
                        val now = SystemClock.uptimeMillis()
                        for ((key, repeat) in listOf(KeyEvent.KEYCODE_DPAD_RIGHT to 0,
                            KeyEvent.KEYCODE_DPAD_RIGHT to 5, KeyEvent.KEYCODE_DPAD_LEFT to 0)) {
                            current.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, key, repeat))
                            target = (target + (if (key == KeyEvent.KEYCODE_DPAD_LEFT) -10000L
                                else if (repeat == 5) 30000L else 10000L)).coerceIn(0, p.duration - 500)
                            val seconds = target / 1000
                            check(hint.isShown && hint.text == "%02d:%02d".format(seconds / 60, seconds % 60))
                            check(!hud.isShown && bar.isShown == alwaysShow)
                        }
                    }
                    Thread.sleep(1500)
                    runOnMainSync {
                        check(!(field("seekHint").get(current) as View).isShown)
                        check(!(field("hud").get(current) as View).isShown)
                        check(kotlin.math.abs(player()!!.currentPosition - target) < 1000)
                    }
                }
                sendStatus(0, Bundle().apply { putString("stream", "PASS: seek target, repeat keys, hint dismissal and both progress settings\n") })
            } finally {
                runOnMainSync { library.alwaysShowProgress = initialProgressSetting; player()?.play() }
            }
            runOnMainSync { player()!!.seekTo(15_000) }
            awaitFrame(first, 0, 18_000)
            runOnMainSync { player()!!.pause() }
            Thread.sleep(400)
            runOnMainSync { check(!player()!!.isPlaying); player()!!.play() }
            awaitFrame(first, 0, 19_000)
            runOnMainSync {
                (field("library").get(current) as Library).autoNext = true
                val p = player()!!
                check(p.duration > 3000)
                p.seekTo((p.duration - 10_000).coerceAtLeast(0))
            }
            awaitFrame(first, 1)
            for ((key, index) in listOf(KeyEvent.KEYCODE_DPAD_UP to 0, KeyEvent.KEYCODE_DPAD_DOWN to 1)) {
                runOnMainSync {
                    check(current.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)))
                    check(current.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key)))
                }
                awaitFrame(first, index, 1500)
            }
            sendStatus(0, Bundle().apply { putString("stream", "PASS: automatic next and remote previous/next each rendered and advanced\n") })
            val second = repo.detail(home.items[1].id)
            start(second, 0)
            start(second, 1)
            val later = repo.detail("7663491547907755033")
            for (index in listOf(53, 54, 69)) start(later, index)
            assertProviderActive()
            result.putString("stream", "PASS: seven real episodes, rendered frames, seek, pause/resume and episode switching\n")
            runOnMainSync { current.finish() }
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            activity?.let { runOnMainSync { it.finish() } }
            result.putString("failure", error.javaClass.simpleName + ":" + error.message)
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}
