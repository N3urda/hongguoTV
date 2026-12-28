// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.os.Build
import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import com.hongguotv.core.RustPlaybackCore

@UnstableApi
internal fun playbackRenderers(
    context: Context,
    diagnostics: PlaybackDiagnostics? = null,
    videoDecoderMode: () -> VideoDecoderMode,
): DefaultRenderersFactory =
    PlaybackRenderers(context, diagnostics, videoDecoderMode)
        .setEnableDecoderFallback(true)
        .setExtensionRendererMode(
            audioExtensionRendererMode(Build.VERSION.SDK_INT, BuildConfig.LEGACY_AUDIO)
        )

internal fun <T> orderVideoDecoders(
    candidates: List<T>,
    softwareOnly: (T) -> Boolean,
    hardwareAccelerated: (T) -> Boolean,
    supportsFormat: (T) -> Boolean,
    supportsCompatibleHardware: (T) -> Boolean = { false },
): List<T> {
    if (RustPlaybackCore.available) {
        val flags = candidates.map {
            (if (softwareOnly(it)) 1 else 0) or
                (if (supportsFormat(it)) 2 else 0) or
                (if (hardwareAccelerated(it)) 4 else 0) or
                (if (supportsCompatibleHardware(it)) 8 else 0)
        }.toIntArray()
        RustPlaybackCore.videoDecoderOrder(flags)?.let { order -> return order.map(candidates::get) }
    }
    val (software, others) = candidates.partition(softwareOnly)
    val (supported, unsupported) = others.partition(supportsFormat)
    val preferred = supported.sortedByDescending(hardwareAccelerated)
    // Lack of a software decoder is not permission to feed an unsupported format to a driver.
    return preferred + unsupported.filter(supportsCompatibleHardware) + software
}

// Some HEVC streams declare a higher level than their coded dimensions and frame rate need.
@UnstableApi
internal fun supportsHevcWithoutLevel(codec: MediaCodecInfo, format: Format): Boolean =
    codec.hardwareAccelerated && format.sampleMimeType == MimeTypes.VIDEO_H265 &&
        format.width > 0 && format.height > 0 && codec.isFormatFunctionallySupported(format) &&
        codec.isVideoSizeAndRateSupportedV21(format.width, format.height, format.frameRate.toDouble())

@UnstableApi
private class PlaybackVideoRenderer(
    builder: MediaCodecVideoRenderer.Builder,
    private val diagnostics: PlaybackDiagnostics?,
    private val videoDecoderMode: () -> VideoDecoderMode,
) : MediaCodecVideoRenderer(builder) {
    private var initializedMode: VideoDecoderMode? = null
    override fun getDecoderInfos(
        mediaCodecSelector: MediaCodecSelector,
        format: Format,
        requiresSecureDecoder: Boolean,
    ): List<MediaCodecInfo> {
        val candidates = videoDecoderCandidates(
            super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder),
            format, videoDecoderMode(),
        )
        android.util.Log.i("HGPlayback", "videoCandidates mode=${videoDecoderMode()} mime=${format.sampleMimeType} " +
            "codecs=${format.codecs} size=${format.width}x${format.height} decoders=${candidates.joinToString { it.name }}")
        return candidates
    }

    override fun canReuseCodec(
        codecInfo: MediaCodecInfo,
        oldFormat: Format,
        newFormat: Format,
    ): DecoderReuseEvaluation {
        val mode = videoDecoderMode()
        val canUseDecoder = supportsSoftwareFormat(codecInfo, newFormat) ||
            (mode != VideoDecoderMode.SOFTWARE_ONLY && (codecInfo.isFormatSupported(newFormat) ||
                supportsCompatibleHevc(codecInfo, newFormat, mode)))
        if (!canUseDecoder || initializedMode != null && initializedMode != mode) {
            return DecoderReuseEvaluation(
                codecInfo.name,
                oldFormat,
                newFormat,
                DecoderReuseEvaluation.REUSE_RESULT_NO,
                DecoderReuseEvaluation.DISCARD_REASON_APP_OVERRIDE,
            )
        }
        return super.canReuseCodec(codecInfo, oldFormat, newFormat)
    }

    override fun onCodecInitialized(
        name: String,
        configuration: MediaCodecAdapter.Configuration,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        super.onCodecInitialized(name, configuration, initializedTimestampMs, initializationDurationMs)
        initializedMode = videoDecoderMode()
        diagnostics?.videoDecoder = configuration.codecInfo.let {
            ActiveVideoDecoder(name, it.hardwareAccelerated, it.isSoftwareDecoder)
        }
    }

    override fun onCodecReleased(name: String) {
        initializedMode = null
        diagnostics?.videoDecoder = null
        super.onCodecReleased(name)
    }
}

@UnstableApi
internal fun audioExtensionRendererMode(sdk: Int, legacyAudio: Boolean): Int =
    if (legacyAudio && sdk <= 22) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
    else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF

@UnstableApi
private class PlaybackRenderers(
    context: Context,
    private val diagnostics: PlaybackDiagnostics?,
    private val videoDecoderMode: () -> VideoDecoderMode,
) : DefaultRenderersFactory(context) {
    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        // Media3 uses this selector for both track capabilities and codec initialization.
        val videoSelector = MediaCodecSelector { mimeType, secure, tunneling ->
            val candidates = mediaCodecSelector.getDecoderInfos(mimeType, secure, tunneling)
            if (videoDecoderMode() == VideoDecoderMode.SOFTWARE_ONLY) candidates.filter { it.isSoftwareDecoder } else candidates
        }
        // The only bundled extension is the Android 5 audio renderer.
        out += PlaybackVideoRenderer(
            MediaCodecVideoRenderer.Builder(context)
                .setCodecAdapterFactory(codecAdapterFactory)
                .setMediaCodecSelector(videoSelector)
                .setEnableDecoderFallback(enableDecoderFallback)
                .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                .setEventHandler(eventHandler)
                .setEventListener(eventListener)
                .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY)
                // Shed disposable frames before codec work when video falls behind audio.
                .experimentalSetLateThresholdToDropDecoderInputUs(50_000),
            diagnostics,
            videoDecoderMode,
        )
    }

    /** Keep PCM available to AudioFlinger through brief playback-thread stalls on Android 5. */
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink? {
        if (Build.VERSION.SDK_INT > 22) {
            return super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)
        }
        return DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .setAudioTrackBufferSizeProvider(
                DefaultAudioTrackBufferSizeProvider.Builder().setMinPcmBufferDurationUs(650_000).build()
            )
            .build()
    }
}
