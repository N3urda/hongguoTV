// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.content.SharedPreferences
import android.media.MediaCodecList
import android.media.MediaFormat
import com.hongguotv.core.Rendition
import com.hongguotv.core.VideoTracks

/**
 * Device decoder capability probe. TV boxes commonly cap AVC decoders near 1920x1088 with
 * width/height checked independently, so portrait sizes like 1080x1920 are rejected while landscape
 * 1920x1080 plays fine. Runtime failures only override the probe for their episode and decoder mode.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object CodecCapabilities {
    private val lessons = DecoderLessons()
    private var prefs: SharedPreferences? = null
    private val verdicts = HashMap<String, Boolean>()
    @Volatile private var logged = false

    fun init(context: Context) {
        if (prefs != null) return
        // v1 banned a codec/size globally after any failure. Those verdicts cannot be migrated.
        val store = context.getSharedPreferences("native-decoder-lessons-v2", Context.MODE_PRIVATE)
        prefs = store
        // Earlier automatic mode could reject Main@L6.2 without ever trying compatible hardware.
        // Re-evaluate those old HEVC verdicts once; retain manual hardware/software failures.
        val retryAutomaticHevc = store.getInt("automatic_hevc_policy", 0) < 1
        lessons.restore(store.getStringSet("failures", emptySet()) ?: emptySet(), retryAutomaticHevc)
        if (retryAutomaticHevc) store.edit().putInt("automatic_hevc_policy", 1)
            .putStringSet("failures", lessons.keys()).apply()
    }

    fun mime(codec: String): String? =
        when (codec.lowercase()) {
            "h264",
            "avc",
            "avc1",
            "avc3" -> MediaFormat.MIMETYPE_VIDEO_AVC
            "bytevc1",
            "hvc1",
            "hev1",
            "h265",
            "hevc" -> MediaFormat.MIMETYPE_VIDEO_HEVC
            else -> null
        }

    fun supports(codec: String, width: Int?, height: Int?, scope: String? = null): Boolean {
        if (lessons.fails(codec, width, height, scope)) return false
        val type = mime(codec) ?: return true
        if (width == null || height == null || width <= 0 || height <= 0) return true
        val key = "$type $width $height"
        synchronized(verdicts) {
            verdicts[key]?.let {
                return it
            }
        }
        val verdict =
            runCatching {
                    // Match the renderer's aligned/portrait-size check (including Media3's
                    // device workarounds), rather than rejecting portrait video prematurely.
                    androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT
                        .getDecoderInfos(type, false, false).any { info ->
                            info.isVideoSizeAndRateSupportedV21(width, height, -1.0)
                        }
                }
                .getOrDefault(true) // A broken ROM probe must not block playback.
        synchronized(verdicts) { verdicts[key] = verdict }
        return verdict
    }

    fun supports(rendition: Rendition, scope: String? = null) =
        supports(rendition.codec, rendition.width, rendition.height, scope)

    fun supports(track: VideoTracks.Track, scope: String? = null) = supports(track.fourcc, track.width, track.height, scope)

    /**
     * Records a runtime decode failure; true when the static probe had claimed support
     * (over-reporting).
     */
    fun learnFailure(codec: String, width: Int?, height: Int?, scope: String?): Boolean {
        val overReported = supports(codec, width, height, scope)
        val key = lessons.remember(codec, width, height, scope) ?: return false
        prefs?.edit()?.putStringSet("failures", lessons.keys())?.apply()
        android.util.Log.w(
            "HongguoTV",
            "Learned decoder failure $key (static probe claimed support: $overReported)",
        )
        return overReported
    }

    fun resetLearned() {
        lessons.reset()
        prefs?.edit()?.putStringSet("failures", lessons.keys())?.apply()
    }

    fun learnedCount() = lessons.size()

    fun logDeviceCapabilities() {
        if (logged) return
        logged = true
        val lines =
            runCatching {
                    MediaCodecList(MediaCodecList.REGULAR_CODECS)
                        .codecInfos
                        .filter { !it.isEncoder }
                        .flatMap { info ->
                            listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)
                                .filter { type ->
                                    runCatching { info.getCapabilitiesForType(type) }.isSuccess
                                }
                                .map { type ->
                                    val video = info.getCapabilitiesForType(type).videoCapabilities
                                    "${info.name} $type up to ${video.supportedWidths.upper}x${video.supportedHeights.upper}"
                                }
                        }
                }
                .getOrNull() ?: return
        android.util.Log.i("HongguoTV", "Decoder capabilities: ${lines.joinToString("; ")}")
    }
}
