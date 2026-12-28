// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import android.media.MediaCodecInfo.CodecProfileLevel
import com.hongguotv.core.VideoTracks

@UnstableApi
internal fun VideoTracks.Track.videoFormat(): Format = Format.Builder()
    .setSampleMimeType(CodecCapabilities.mime(fourcc)).setCodecs(codecs)
    .setWidth(width).setHeight(height).build()

/** Android's OMX store marks OMX.google.* as neither vendor nor hardware but never software-only,
 * so Waydroid (Codec2 disabled) would otherwise route its only HEVC decoder through the level check. */
@get:UnstableApi
internal val MediaCodecInfo.isSoftwareDecoder: Boolean
    get() = softwareOnly || !hardwareAccelerated && !vendor

/** Software may ignore an overstated level, but a known profile/size mismatch is not equivalent. */
@UnstableApi
internal fun supportsSoftwareProfile(codec: MediaCodecInfo, format: Format): Boolean =
    codec.isSoftwareDecoder &&
        (codec.profileLevels.isEmpty() || codec.isFormatFunctionallySupported(format))

@UnstableApi
internal fun supportsSoftwareFormat(codec: MediaCodecInfo, format: Format): Boolean =
    supportsSoftwareProfile(codec, format) &&
        (format.width <= 0 || format.height <= 0 || codec.capabilities?.videoCapabilities == null ||
            codec.isVideoSizeAndRateSupportedV21(format.width, format.height, format.frameRate.toDouble()))

@UnstableApi
internal fun videoDecoderCandidates(
    candidates: List<MediaCodecInfo>,
    format: Format,
    mode: VideoDecoderMode,
): List<MediaCodecInfo> = orderVideoDecoders(
    candidates.filter {
        if (it.isSoftwareDecoder) supportsSoftwareFormat(it, format) else mode != VideoDecoderMode.SOFTWARE_ONLY
    },
    { it.isSoftwareDecoder }, { it.hardwareAccelerated }, { it.isFormatSupported(format) },
) { supportsCompatibleHevc(it, format, mode) }

/** The source commonly declares Main@L6.2 even for small SDR video. Only relax that known
 * declaration, within 1080P/30fps and the decoder's actual profile/size/rate capabilities.
 * Low-memory limits and runtime software fallback still apply before/after codec creation. */
@UnstableApi
internal fun supportsCompatibleHevc(codec: MediaCodecInfo, format: Format, mode: VideoDecoderMode): Boolean {
    if (mode == VideoDecoderMode.SOFTWARE_ONLY) return false
    if (mode == VideoDecoderMode.COMPATIBLE_HARDWARE) return supportsHevcWithoutLevel(codec, format)
    val profile = MediaCodecUtil.getCodecProfileAndLevel(format) ?: return false
    if (profile.first != CodecProfileLevel.HEVCProfileMain ||
        profile.second != CodecProfileLevel.HEVCMainTierLevel62 ||
        minOf(format.width, format.height) !in 1..1080 || maxOf(format.width, format.height) > 1920 ||
        format.frameRate > 30f) return false
    // Missing frame rate is not permission to skip the device's rate limit.
    return supportsHevcWithoutLevel(codec,
        if (format.frameRate <= 0) format.buildUpon().setFrameRate(30f).build() else format)
}

internal data class VideoDecoderSupport(val playable: Boolean, val softwareOnly: Boolean)

@UnstableApi
internal fun videoDecoderSupport(track: VideoTracks.Track, mode: VideoDecoderMode): VideoDecoderSupport =
    try {
        val format = track.videoFormat()
        val mime = format.sampleMimeType
        // Existing size probing remains the fallback for containers without a usable HEVC record.
        if (mime != MimeTypes.VIDEO_H265 || track.codecs == null) {
            VideoDecoderSupport(CodecCapabilities.supports(track), mode == VideoDecoderMode.SOFTWARE_ONLY)
        } else {
            val candidates = videoDecoderCandidates(MediaCodecSelector.DEFAULT.getDecoderInfos(mime, false, false), format, mode)
            VideoDecoderSupport(candidates.isNotEmpty(), candidates.isNotEmpty() && candidates.all { it.isSoftwareDecoder })
        }
    } catch (_: Exception) {
        // A broken ROM query must not become a global ban. The renderer applies the final filter.
        VideoDecoderSupport(CodecCapabilities.supports(track), mode == VideoDecoderMode.SOFTWARE_ONLY)
    }

@UnstableApi
internal fun hasSoftwareVideoDecoder(format: Format?): Boolean = format?.sampleMimeType?.let { mime ->
    runCatching {
        // The retry opens and validates a new rendition. A decoder that cannot handle the failed
        // large frame can still play a lower tier; keep size checks in preflight and the renderer.
        MediaCodecSelector.DEFAULT.getDecoderInfos(mime, false, false).any { supportsSoftwareProfile(it, format) }
    }.getOrDefault(false)
} == true

@UnstableApi
internal fun acceptsPlaybackTrack(
    track: VideoTracks.Track?,
    safety: PlaybackSafetyPolicy,
    mode: VideoDecoderMode,
    failureScope: String,
    automaticQuality: Boolean = true,
): Boolean {
    if (track == null) return !automaticQuality || safety.accepts(null, mode == VideoDecoderMode.SOFTWARE_ONLY)
    if (automaticQuality && !CodecCapabilities.supports(track, failureScope)) return false
    val support = videoDecoderSupport(track, mode)
    return support.playable && (!automaticQuality || safety.accepts(track, support.softwareOnly))
}
