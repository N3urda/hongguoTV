// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.content.res.Configuration
import kotlin.math.roundToInt

internal object InterfaceScale {
    val percentages = listOf(100, 110, 125, 140, 150, 175, 200)

    private fun preferences(context: Context) = context.getSharedPreferences("interface", Context.MODE_PRIVATE)

    fun read(context: Context): Int =
        preferences(context).getInt("scale_percent", 100).takeIf { it in percentages } ?: 100

    fun save(context: Context, percent: Int) {
        require(percent in percentages)
        preferences(context).edit().putInt("scale_percent", percent).apply()
    }

    fun wrap(context: Context): Context {
        val percent = read(context)
        if (percent == 100) return context
        val config = Configuration().apply {
            densityDpi = (context.resources.displayMetrics.densityDpi * (percent / 100f)).roundToInt()
        }
        return context.createConfigurationContext(config)
    }
}
