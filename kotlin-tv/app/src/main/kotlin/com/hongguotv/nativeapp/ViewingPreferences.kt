// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.PlaybackRouteTag
import com.hongguotv.core.EgressMode

internal enum class VideoDecoderMode(val label: String) {
    AUTOMATIC("硬解优先（自动回退）"),
    COMPATIBLE_HARDWARE("尝试兼容硬解（HEVC）"),
    SOFTWARE_ONLY("强制软件解码"),
}

internal data class SeekSteps(val tap: Int = 10, val hold: Int = 30, val boost: Int = 2) {
    fun millis(repeat: Int): Long = (if (repeat > 4) hold else tap) * 1000L
    val boostLabel get() = if (boost == 0) "连续快进" else "临时 ${boost}×"
    val label get() = "快进快退  ·  单按 ${tap} 秒 / 长按右键 $boostLabel"

    companion object {
        val options = listOf(3, 5, 10, 15, 20, 30, 60)
        fun decode(values: Map<String, *>) = SeekSteps(
            (values["seekTap"] as? Int)?.takeIf { it in options } ?: 10,
            (values["seekHold"] as? Int)?.takeIf { it in options } ?: 30,
            (values["rightBoost"] as? Int)?.takeIf { it in listOf(0, 2, 3) } ?: 2,
        )
    }
}

/** Local viewing preferences; unknown persisted values fall back to safe defaults. */
internal data class ViewingPreferences(
    val startupPage: Int = 0,
    val homeAutoplay: Boolean = true,
    val clockMode: Int = 1,
    val seasonAutoplay: Boolean = false,
    val videoDecoderMode: VideoDecoderMode = VideoDecoderMode.AUTOMATIC,
    val autoQualityDowngrade: Boolean = true,
    val portraitPlayback: Boolean = false,
    val playbackRoute: PlaybackRouteTag = PlaybackRouteTag.AUTO,
    val seriesAutoplay: Boolean = false,
    val showNetworkSpeed: Boolean = false,
    val kidsMode: Boolean = false,
    val seekSteps: SeekSteps = SeekSteps(),
    val egressMode: EgressMode = EgressMode.AUTO,
    val seniorMode: Boolean = false,
) {
    fun initialTab(): Int = startupPage
    companion object {
        fun decode(values: Map<String, *>): ViewingPreferences {
            fun number(key: String, range: IntRange, fallback: Int) =
                (values[key] as? Int)?.takeIf { it in range } ?: fallback
            val oldDecoderMode = if (values["forceSoftwareDecoding"] == true) VideoDecoderMode.SOFTWARE_ONLY
                else VideoDecoderMode.AUTOMATIC
            val decoderMode = VideoDecoderMode.entries.firstOrNull { it.name == values["videoDecoderMode"] }
            val route = PlaybackRouteTag.entries.firstOrNull { it.name == values["playbackRouteTag"] }
                ?: PlaybackRouteTag.AUTO
            val egress = EgressMode.entries.firstOrNull { it.name == values["egressMode"] }
                ?: EgressMode.AUTO
            return ViewingPreferences(
                number("startupTab", 0..8, if (values["startupPage"] == 1) 4 else 0),
                values["homeAutoplay"] as? Boolean ?: true, number("clockMode", 0..2, 1),
                values["seasonAutoplay"] as? Boolean ?: false,
                decoderMode ?: oldDecoderMode,
                values["autoQualityDowngrade"] as? Boolean ?: true,
                values["portraitPlayback"] as? Boolean ?: false,
                route,
                values["seriesAutoplay"] as? Boolean ?: false,
                values["showNetworkSpeed"] as? Boolean ?: false,
                values["kidsMode"] as? Boolean ?: false,
                SeekSteps.decode(values),
                egress,
                values["seniorMode"] == true,
            )
        }
    }
}
