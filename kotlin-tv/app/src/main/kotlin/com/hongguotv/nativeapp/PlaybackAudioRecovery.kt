// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.os.Build
import android.os.Handler
import androidx.media3.common.Player
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId

/** Android 5 can keep an audio clock ahead of output after a long PCM underrun. */
@UnstableApi
internal class PlaybackAudioRecovery(
    private val player: ExoPlayer,
    private val enabled: Boolean = Build.VERSION.SDK_INT <= 22,
    private val canRecover: () -> Boolean = { true },
) : AnalyticsListener {
    private data class Underrun(val period: MediaPeriodId, val mediaId: String, val timeMs: Long, val gapMs: Long)

    private val handler = Handler(player.applicationLooper)
    private var pending: Underrun? = null
    private var episode: String? = null
    private var attempts = 0
    private var recoveredAt: Long? = null

    override fun onIsPlayingChanged(eventTime: AnalyticsListener.EventTime, isPlaying: Boolean) {
        if (isPlaying) recoverWhenPlaying(eventTime)
    }

    override fun onPlayWhenReadyChanged(eventTime: AnalyticsListener.EventTime, playWhenReady: Boolean, reason: Int) {
        if (!playWhenReady) pending = null
    }

    override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
        if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) pending = null
    }

    override fun onPlaybackParametersChanged(eventTime: AnalyticsListener.EventTime, parameters: PlaybackParameters) {
        pending = null
    }

    override fun onPositionDiscontinuity(eventTime: AnalyticsListener.EventTime,
        oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        pending = null
    }

    override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int,
        bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
        val gapMs = elapsedSinceLastFeedMs - bufferSizeMs
        val period = eventTime.mediaPeriodId ?: return
        if (!enabled || bufferSizeMs <= 0 || gapMs < 150 || period != eventTime.currentMediaPeriodId ||
            !player.playWhenReady || player.audioFormat == null || player.videoFormat == null) return
        if (player.playbackState != Player.STATE_BUFFERING && player.playbackState != Player.STATE_READY) return
        val id = player.currentMediaItem?.mediaId ?: return
        if (episode != id) { episode = id; attempts = 0; recoveredAt = null }
        if (attempts >= 3 || recoveredAt?.let { eventTime.realtimeMs - it < 10_000 } == true) return
        if (pending?.let { it.period == period && eventTime.realtimeMs - it.timeMs in 0..10_000 } == true) return
        pending = Underrun(period, id, eventTime.realtimeMs, gapMs)
        recoverWhenPlaying(eventTime)
    }

    private fun recoverWhenPlaying(eventTime: AnalyticsListener.EventTime) {
        val underrun = pending ?: return
        if (eventTime.currentMediaPeriodId != underrun.period || eventTime.realtimeMs - underrun.timeMs !in 0..10_000) {
            pending = null
            return
        }
        // The audio callback can arrive while Media3 is rebuffering. Let it resume before seeking.
        if (!player.isPlaying) return
        handler.post {
            if (pending !== underrun || !player.isPlaying) return@post
            pending = null
            if (player.playbackState != Player.STATE_READY || player.playerError != null ||
                player.currentMediaItem?.mediaId != underrun.mediaId || player.totalBufferedDuration < 1_000 || !canRecover()) return@post
            val position = player.currentPosition
            if (position <= 0) return@post
            attempts++
            recoveredAt = eventTime.realtimeMs
            android.util.Log.i("HGPlayback", "Recreating legacy audio clock after underrun gapMs=${underrun.gapMs} attempt=$attempts")
            // Media3 ignores a seek to the same millisecond. Move back 1ms so the audio
            // renderer actually flushes its stale AudioTrack clock, without skipping content.
            player.seekTo(position - 1)
        }
    }
}
