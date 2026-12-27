// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.media.MediaCodecList
import android.view.LayoutInflater
import androidx.media3.ui.PlayerView
import com.hongguotv.core.VideoRotation

/**
 * Decides how decoded frames reach the screen.
 *
 * Rotated playback needs a TextureView because the view hierarchy cannot rotate a SurfaceView.
 * MStar tv chipsets (the vendor OMX.MS.* video decoders) additionally fail to show MediaCodec
 * frames through a SurfaceView: video decodes and audio plays while the picture stays black,
 * because the hardware video plane is not composited for the app window. The same frames reach a
 * TextureView through the GPU, so those devices always use one.
 */
internal object PlaybackSurface {
    val deviceForcesTexture: Boolean by lazy { mstarVideoDecoders(codecNames()) }

    fun mstarVideoDecoders(names: List<String>): Boolean = names.any { it.startsWith("OMX.MS.") }

    fun usesTexture(rotation: Int, forceTexture: Boolean): Boolean =
        forceTexture || VideoRotation.usesTexture(rotation)

    fun requiresRebuild(previousRotation: Int, nextRotation: Int, forceTexture: Boolean): Boolean =
        !forceTexture && VideoRotation.requiresSurfaceRebuild(previousRotation, nextRotation)

    fun playerView(
        context: Context,
        rotation: Int,
        forceTexture: Boolean = deviceForcesTexture,
    ): PlayerView =
        if (usesTexture(rotation, forceTexture))
            LayoutInflater.from(context).inflate(R.layout.video_player, null, false) as PlayerView
        else PlayerView(context)

    private fun codecNames(): List<String> = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { info -> info.supportedTypes.any { it.startsWith("video/") } }
            .map { it.name }
    }.getOrDefault(emptyList())
}
