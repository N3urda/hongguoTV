// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/** 播放线路代号（设置界面与日志共用，不暴露完整域名）。 */
enum class PlaybackRouteTag(val label: String) {
    AUTO("自动"),
    B("线路 B"),
    HL("线路 HL"),
    LF("线路 LF"),
    ;

    companion object {
        /** 域名 → 代号；未登记的域名归为 AUTO（不可固定）。 */
        fun of(host: String): PlaybackRouteTag = when (host) {
            "api5-normal-sinfonlineb.fqnovel.com" -> B
            "api5-normal-hl.fqnovel.com" -> HL
            "api5-normal-lf.fqnovel.com" -> LF
            else -> AUTO
        }

        fun resolve(tag: PlaybackRouteTag): String? = when (tag) {
            B -> "api5-normal-sinfonlineb.fqnovel.com"
            HL -> "api5-normal-hl.fqnovel.com"
            LF -> "api5-normal-lf.fqnovel.com"
            AUTO -> null
        }
    }
}

/**
 * 全局播放线路偏好。默认 AUTO：按各线路健康度自动轮换（现状行为）。
 * 固定某条线路后，所有 PlaybackRoutes 计划只返回该线路；固定线路临时失败时
 * 仍走原有冷却与重试，但不会跳到其它线路，避免"看起来能用其实全坏了"的抖动。
 */
object PlaybackRoutePreference {
    @Volatile
    var pinned: PlaybackRouteTag = PlaybackRouteTag.AUTO

    fun host(): String? = PlaybackRouteTag.resolve(pinned)

    fun describe(): String = pinned.label
}
