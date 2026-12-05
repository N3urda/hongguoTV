// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.PlaybackRouteTag
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Timing only. Never records a URL, headers, identity or response body. */
private class StartupRequestTiming(call: Call, private val report: (String) -> Unit) : EventListener() {
    private val request = call.request()
    private val phase = when {
        request.header("Range")?.startsWith("bytes=0-") == true -> "media-prefix"
        request.url.encodedPath.contains("video_model") -> "model-${request.method.lowercase()}"
        request.url.encodedPath.contains("device_register") -> "registration"
        else -> null
    }
    private var started = 0L
    private var dnsStarted = 0L
    private var dnsMs = 0L
    private var connectStarted = 0L
    private var headersAt = 0L
    private var status = 0

    override fun callStart(call: Call) { started = SystemClock.elapsedRealtime() }
    override fun dnsStart(call: Call, domainName: String) { dnsStarted = SystemClock.elapsedRealtime() }
    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
        dnsMs += SystemClock.elapsedRealtime() - dnsStarted
    }
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        connectStarted = SystemClock.elapsedRealtime()
    }
    override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) {
        if (phase != null) report("wire phase=$phase connectMs=${SystemClock.elapsedRealtime() - connectStarted} error=${ioe.javaClass.simpleName}")
    }
    override fun responseHeadersEnd(call: Call, response: Response) {
        status = response.code
        headersAt = SystemClock.elapsedRealtime() - started
    }
    override fun callEnd(call: Call) = finish("ok")
    override fun callFailed(call: Call, ioe: IOException) = finish(ioe.javaClass.simpleName)
    private fun finish(result: String) {
        if (phase != null) report("wire phase=$phase elapsedMs=${SystemClock.elapsedRealtime() - started} " +
            "dnsMs=$dnsMs headersMs=$headersAt status=$status result=$result")
    }
}

/** Real LF models and CDN media through the production Activity; only preceding failures are synthetic. */
internal object Issue179PlaybackAcceptance {
    fun run(
        test: Instrumentation,
        fullHdAndTouch: Boolean = false,
        stallDuringPlayback: Boolean = false,
        phoneStartup: Boolean = false,
    ) {
        var activity: MainActivity? = null
        val result = Bundle()
        fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
        fun report(text: String) = test.sendStatus(0, Bundle().apply { putString("stream", "$text\n") })
        try {
            check(test.targetContext.packageName.endsWith(".debug"))
            val current = test.startActivitySync(Intent(test.targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = current
            val original = field("repository").get(current) as ContentRepository
            val query = when {
                phoneStartup -> "万妖图录传第十五季"
                stallDuringPlayback -> "全球死考"
                else -> "持械入宋"
            }
            val matches = original.searchAll(query).items
            val match = matches.firstOrNull { it.title == query } ?: matches.first { it.title.startsWith(query) }
            val detail = original.detail(match.id)
            check(detail.episodes.size >= 3)
            val forceEmpty = AtomicBoolean(false)
            val forcedRequests = AtomicInteger()
            val liveLfRequests = AtomicInteger()
            val stalledRange = AtomicBoolean(false)
            val canceledRange = AtomicBoolean(false)
            val transportBuilder = original.http.newBuilder()
            if (phoneStartup) transportBuilder.eventListenerFactory { StartupRequestTiming(it, ::report) }
            val transport = transportBuilder.addInterceptor { chain ->
                val request = chain.request()
                val model = request.url.encodedPath.contains("video_model")
                val lf = request.url.host == "api5-normal-lf.fqnovel.com"
                val rangeStart = request.header("Range")?.substringAfter("bytes=")?.substringBefore('-')?.toLongOrNull()
                if (stallDuringPlayback && rangeStart != null && rangeStart >= 512 * 1024 &&
                    stalledRange.compareAndSet(false, true)
                ) {
                    val limit = SystemClock.elapsedRealtime() + 55_000
                    while (!chain.call().isCanceled() && SystemClock.elapsedRealtime() < limit) SystemClock.sleep(50)
                    if (!chain.call().isCanceled()) throw SocketTimeoutException("Test range was not canceled")
                    canceledRange.set(true)
                    throw IOException("Test range was canceled")
                }
                if (model && forceEmpty.get() && !lf) {
                    forcedRequests.incrementAndGet()
                    Response.Builder().request(request).protocol(Protocol.HTTP_2).code(200)
                        .message("fixture-empty").body("".toResponseBody()).build()
                } else {
                    if (model && lf) liveLfRequests.incrementAndGet()
                    chain.proceed(request).also { response ->
                        if (model && !phoneStartup) {
                            val route = if (lf) "LF" else if (request.url.host.contains("sinfonlineb")) "B"
                                else if (request.url.host.contains("-hl.")) "HL" else "primary"
                            report("model route=$route; method=${request.method}; status=${response.code}; bytes=${response.peekBody(65536).bytes().size}")
                        }
                    }
                }
            }.build()
            val repository = ContentRepository(transport, playbackSession = PlaybackDeviceSession.shared)
            val library = field("library").get(current) as Library
            test.runOnMainSync {
                check(!(field("cloudAccount").get(current) as AccountController).signedIn)
                field("repository").set(current, repository)
                library.homeAutoplay = false
                library.autoNext = false
                library.playbackRoute = PlaybackRouteTag.AUTO
                library.autoQualityDowngrade = true
                library.playbackSpeed = 1f
                if (fullHdAndTouch || phoneStartup) library.maxQuality = 1080
                if (stallDuringPlayback) library.maxQuality = 720
                field("detail").set(current, detail)
            }
            val play = MainActivity::class.java.getDeclaredMethod("playEpisode", Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            fun player() = field("player").get(current) as? ExoPlayer
            fun awaitProgress(index: Int, minimum: Long, fullHd: Boolean = false, recovering: Boolean = false): Pair<Int, Int> {
                val deadline = SystemClock.elapsedRealtime() + 60_000
                var ready = false
                var failed = false
                var evidence = ""
                var counters = 0 to 0
                while (SystemClock.elapsedRealtime() < deadline) {
                    test.runOnMainSync {
                        val p = player()
                        p?.volume = 0f
                        val video = p?.videoDecoderCounters?.apply { ensureUpdated() }?.renderedOutputBufferCount ?: 0
                        val audio = p?.audioDecoderCounters?.apply { ensureUpdated() }?.renderedOutputBufferCount ?: 0
                        counters = video to audio
                        failed = field("playError").getBoolean(current) &&
                            !(recovering && field("autoRecovery").getBoolean(current))
                        ready = p?.isPlaying == true && p.currentPosition >= minimum &&
                            p.currentMediaItem?.mediaId == detail.episodes[index] &&
                            !field("waitingForFirstFrame").getBoolean(current) && video > 0 && audio > 0 &&
                            p.videoSize.width > 0 && p.videoSize.height > 0 &&
                            (!fullHd || minOf(p.videoSize.width, p.videoSize.height) == 1080)
                        evidence = "episode=${index + 1}; position=${p?.currentPosition}; video=$video; audio=$audio; " +
                            "size=${p?.videoSize?.width}x${p?.videoSize?.height}; forced=${forcedRequests.get()}; lf=${liveLfRequests.get()}"
                    }
                    if (ready || failed) break
                    Thread.sleep(100)
                }
                if (!ready || failed) {
                    report("FAIL $evidence; playError=$failed; diagnostic=${field("lastPlaybackDetail").get(current)}")
                }
                check(ready && !failed) { "No decoded progress: $evidence" }
                report("PASS $evidence")
                return counters
            }
            fun start(index: Int, minimum: Long = 8000): Pair<Int, Int> {
                test.runOnMainSync { play.invoke(current, index, 0L, true, false, false, false, false) }
                return awaitProgress(index, minimum, fullHdAndTouch)
            }
            if (stallDuringPlayback) {
                report("title=${detail.series.title}; mode=real-media-with-one-stalled-range")
                start(0, minimum = 500)
                var stalledAt = -1L
                val deadline = SystemClock.elapsedRealtime() + 75_000
                var resumeAt = -1L
                while (SystemClock.elapsedRealtime() < deadline && resumeAt < 0) {
                    test.runOnMainSync {
                        val p = player()
                        if (stalledRange.get() && stalledAt < 0 &&
                            p?.playbackState == Player.STATE_BUFFERING &&
                            !field("waitingForFirstFrame").getBoolean(current)
                        ) stalledAt = p.currentPosition
                        val trace = field("lastPlaybackDetail").get(current) as? String
                        if (canceledRange.get() && trace?.contains("stage=media-buffer") == true) {
                            resumeAt = field("retryPosition").getLong(current)
                        }
                    }
                    if (resumeAt < 0) SystemClock.sleep(100)
                }
                check(stalledAt > 0 && resumeAt >= stalledAt && resumeAt - stalledAt < 1500) {
                    "Invalid buffer recovery: stalledAt=$stalledAt, resumeAt=$resumeAt, canceled=${canceledRange.get()}"
                }
                report("PASS stalled range canceled; same episode retry from ${resumeAt}ms (buffering at ${stalledAt}ms)")
                awaitProgress(0, resumeAt + 20_000, recovering = true)
                test.runOnMainSync {
                    library.autoNext = true
                    val p = checkNotNull(player())
                    check(p.duration > 12_000)
                    p.seekTo(p.duration - 6_000)
                }
                awaitProgress(1, 5000)
                test.runOnMainSync {
                    current.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
                    current.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_UP))
                }
                awaitProgress(0, 3000)
                test.runOnMainSync { current.finish() }
                result.putString("stream", "PASS real playback after buffer recovery, automatic next and remote previous\n")
                test.finish(Activity.RESULT_OK, result)
                return
            }
            if (fullHdAndTouch || phoneStartup) {
                fun swipe(up: Boolean) {
                    val offset = IntArray(2)
                    var width = 0
                    var height = 0
                    test.runOnMainSync {
                        val view = field("playerView").get(current) as View
                        view.getLocationOnScreen(offset)
                        width = view.width
                        height = view.height
                    }
                    val x = offset[0] + width * 0.5f
                    val from = offset[1] + height * if (up) 0.7f else 0.3f
                    val to = offset[1] + height * if (up) 0.3f else 0.7f
                    val down = SystemClock.uptimeMillis()
                    for ((action, y) in listOf(MotionEvent.ACTION_DOWN to from,
                        MotionEvent.ACTION_MOVE to (from + to) / 2, MotionEvent.ACTION_UP to to)) {
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                        try {
                            event.source = InputDevice.SOURCE_TOUCHSCREEN
                            test.sendPointerSync(event)
                        } finally {
                            event.recycle()
                        }
                    }
                }
                if (phoneStartup) {
                    report("title=${detail.series.title}; mode=phone-startup; every episode starts at 00:00")
                    val second = start(1)
                    val played = awaitProgress(1, 18_000)
                    check(played.first > second.first && played.second > second.second)
                    swipe(up = false)
                    awaitProgress(0, 5000)
                    swipe(up = true)
                    awaitProgress(1, 8000)
                    test.runOnMainSync { current.finish() }
                    result.putString("stream", "PASS real phone playback with advancing audio and video and swipe in both directions\n")
                    test.finish(Activity.RESULT_OK, result)
                    return
                }
                report("title=${detail.series.title}; mode=auto-1080; episodes=${detail.episodes.size}")
                start(0)
                swipe(up = true)
                awaitProgress(1, 3000, fullHd = true)
                swipe(up = false)
                awaitProgress(0, 3000, fullHd = true)
                test.runOnMainSync {
                    library.autoNext = true
                    val player = checkNotNull(player())
                    check(player.duration > 10_000)
                    player.seekTo(player.duration - 6_000)
                }
                awaitProgress(1, 5000, fullHd = true)
                test.runOnMainSync {
                    current.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
                    current.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_UP))
                }
                awaitProgress(0, 3000, fullHd = true)
                fun cecBack(action: Int): KeyEvent {
                    val time = SystemClock.uptimeMillis()
                    return KeyEvent(time, time, action, KeyEvent.KEYCODE_BACK, 0, 0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_HDMI)
                }
                test.runOnMainSync {
                    MainActivity::class.java.getDeclaredMethod("hidePlaybackOverlay").apply { isAccessible = true }
                        .invoke(current)
                    check(current.dispatchKeyEvent(cecBack(KeyEvent.ACTION_DOWN)))
                    check(field("screen").get(current) == "player")
                }
                SystemClock.sleep(80)
                test.runOnMainSync {
                    check(current.dispatchKeyEvent(cecBack(KeyEvent.ACTION_UP)))
                    check(field("screen").get(current) == "detail")
                    check(player() == null)
                }
                report("PASS injected Android 9 HDMI-CEC BACK press and release returned to detail")
                test.runOnMainSync { current.finish() }
                result.putString("stream", "PASS 1080P real playback, touchscreen previous/next, auto next and remote previous\n")
                test.finish(Activity.RESULT_OK, result)
                return
            }
            val failures = mutableListOf<Throwable>()
            fun attempt(action: () -> Unit) {
                try { action() } catch (failure: Throwable) { failures += failure }
            }
            report("title=${detail.series.title}; episodes=${detail.episodes.size}; mode=real-auto")
            attempt {
                var previous = start(0)
                var duration = 0L
                test.runOnMainSync { duration = player()!!.duration }
                val target = minOf(30_000L, duration - 1500)
                check(target > 10_000) { "Continuous playback sample is too short" }
                for (position in listOf(16_000L, target).filter { it <= target }.distinct()) {
                    val currentCounters = awaitProgress(0, position)
                    check(currentCounters.first > previous.first && currentCounters.second > previous.second) {
                        "Playback position advanced without new decoded video and audio"
                    }
                    previous = currentCounters
                }
                report("PASS continuous playback from 00:00 to ${target}ms; video-and-audio-counters=advancing")
            }
            forceEmpty.set(true)
            forcedRequests.set(0)
            liveLfRequests.set(0)
            report("mode=forced-primary-B-HL-empty; LF-and-CDN=real-network")
            attempt {
                start(1)
                check(forcedRequests.get() >= 3 && liveLfRequests.get() >= 1)
            }
            forceEmpty.set(false)
            report("mode=real-AUTO-next")
            attempt {
                start(2)
                test.runOnMainSync { player()!!.seekTo(15_000) }
                awaitProgress(2, 18_000)
                var pausedAt = 0L
                test.runOnMainSync { player()!!.pause(); pausedAt = player()!!.currentPosition }
                Thread.sleep(500)
                test.runOnMainSync {
                    check(!player()!!.isPlaying && kotlin.math.abs(player()!!.currentPosition - pausedAt) < 300)
                    player()!!.play()
                }
                awaitProgress(2, pausedAt + 1500)
            }
            // The route picker clears recent sources, so a route change must obtain fresh metadata.
            test.runOnMainSync {
                library.playbackRoute = PlaybackRouteTag.LF
                (field("recentPlaybackSources").get(current) as PlaybackSourceCache).clear()
            }
            report("mode=manual-LF-current-episode; recent-source-reuse=disabled")
            attempt { start(2) }
            test.runOnMainSync { library.playbackRoute = PlaybackRouteTag.AUTO }
            check(failures.isEmpty()) { "${failures.size} playback scenarios failed; see preceding diagnostics" }
            test.runOnMainSync { current.finish() }
            result.putString("stream", "PASS real AUTO, real LF after forced empty predecessors, next episode, seek, pause/resume, switch current episode to LF\n")
            test.finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            activity?.let { test.runOnMainSync { it.finish() } }
            result.putString("stream", "FAIL issue179: ${error.javaClass.simpleName}: ${error.message}\n")
            test.finish(Activity.RESULT_CANCELED, result)
        }
    }
}
