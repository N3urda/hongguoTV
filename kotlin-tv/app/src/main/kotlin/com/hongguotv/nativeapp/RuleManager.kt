// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.content.SharedPreferences
import com.hongguotv.core.NativePlaybackProvider
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Only display local, bounded summaries. Never persist URLs, response bodies or device data. */
internal class RuleManager(
    private val activity: Activity,
    private val preferences: SharedPreferences,
    private val change: (Long?) -> Unit,
) {
    private var dialog: AlertDialog? = null

    fun dismiss() {
        dialog?.dismiss()
        dialog = null
    }

    fun record(event: String) {
        val time = SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(Date())
        val recent = preferences.getString("rule_events", "").orEmpty().lineSequence()
            .filter { it.isNotBlank() }.take(7).toList()
        preferences.edit().putString("rule_events", (listOf("$time  $event") + recent).joinToString("\n")).apply()
    }

    fun show(state: NativePlaybackProvider.Status) {
        dismiss()
        val choices = buildList<Pair<String, () -> Unit>> {
            if (state.selected == null) add("单独检查规则更新" to { change(null) })
            else add("恢复自动选择（解除固定）" to { confirm("恢复自动选择", -1) })
            if (state.previous > 0 && state.previous != state.active) {
                val label = "回滚到上一版 ${state.previous}"
                add(label to { confirm(label, state.previous) })
            }
            if (state.selected != 0L) add("切换至内置规则" to { confirm("切换至内置规则", 0) })
            add("最近操作与检查记录" to {
                val history = preferences.getString("rule_events", "").orEmpty().ifBlank { "暂无记录" }
                dialog = AlertDialog.Builder(activity).setTitle("规则记录 · 最近 8 次")
                    .setMessage(history).setPositiveButton("返回") { _, _ -> show(state) }.show()
            })
        }
        val subtitle = buildList {
            add("当前 ${state.active.takeIf { it > 0 } ?: "内置"}")
            if (state.highest > 0) add("历史最高 ${state.highest}")
            add(if (state.selected == null) "跟随更新" else "已固定")
        }.joinToString("  ·  ")
        dialog = AlertDialog.Builder(activity).setTitle("规则管理 · 自动线路\n$subtitle")
            .setItems(choices.map { it.first }.toTypedArray()) { _, i -> choices[i].second() }
            .setNegativeButton("关闭", null).show()
    }

    private fun confirm(label: String, revision: Long) {
        val effect = if (revision < 0) "恢复使用本机最新可用规则，后续按应用更新设置检查。"
            else "固定后暂停规则更新，直到手动恢复自动选择。"
        dialog = AlertDialog.Builder(activity).setTitle(label)
            .setMessage("$effect\n仅影响自动线路的下一次取流，不中断当前播放。")
            .setPositiveButton("确认") { _, _ -> change(revision) }
            .setNegativeButton("取消", null).show()
    }
}
