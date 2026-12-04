// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs

/** Own touchscreen gestures on the video surface. The overlay's controls receive their own touches. */
internal fun View.installEpisodeSwipe(onSwipe: (direction: Int, downTime: Long) -> Unit) {
    val density = resources.displayMetrics.density
    val threshold = 50 * density
    val edge = 24 * density
    val tapSlop = ViewConfiguration.get(context).scaledTouchSlop
    var startX = 0f
    var startY = 0f
    var canSwipe = false
    var canTap = false
    setOnTouchListener { view, event ->
        if (!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) return@setOnTouchListener false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x
                startY = event.y
                canTap = true
                canSwipe = startX in edge..(view.width - edge) && startY in edge..(view.height - edge)
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(event.x - startX) > tapSlop || abs(event.y - startY) > tapSlop) canTap = false
            }
            MotionEvent.ACTION_UP -> {
                val dx = abs(event.x - startX)
                val dy = event.y - startY
                when {
                    canSwipe && abs(dy) > threshold && abs(dy) > dx -> onSwipe(if (dy < 0) 1 else -1, event.downTime)
                    canTap && dx <= tapSlop && abs(dy) <= tapSlop -> view.performClick()
                }
                canTap = false
                canSwipe = false
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                canTap = false
                canSwipe = false
            }
        }
        true
    }
}
