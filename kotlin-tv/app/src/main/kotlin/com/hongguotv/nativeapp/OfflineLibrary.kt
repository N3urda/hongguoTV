// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.text.format.Formatter
import android.view.View
import android.widget.Toast
import java.util.concurrent.Executor

/** Keep file enumeration and deletion off the main thread, including on slow TV storage. */
internal class OfflineLibrary(
    private val downloads: OfflineDownloads,
    private val tools: TvTools,
    private val io: Executor,
    private val active: () -> Boolean,
    private val resume: (OfflineDownloads.Entry) -> Unit,
    private val play: (OfflineDownloads.Entry) -> Unit,
) {
    fun show(anchor: View) {
        io.execute {
            val entries = downloads.entries()
            anchor.post {
                if (!active() || !anchor.isAttachedToWindow || tools.showing) return@post
                if (entries.isEmpty()) {
                    Toast.makeText(anchor.context, "暂无缓存，请在播放时打开更多设置，选择离线缓存", Toast.LENGTH_LONG).show()
                    return@post
                }
                fun size(bytes: Long) = Formatter.formatShortFileSize(anchor.context, bytes)
                val labels = entries.map { entry ->
                    val status = when {
                        entry.playable -> "已完成"
                        entry.queued -> "排队中"
                        entry.failure != null -> entry.failure
                        entry.downloading -> "下载中 ${entry.percent}%"
                        entry.complete -> "缺少剧集信息"
                        else -> "未完成"
                    }
                    "${entry.label}  ·  $status  ·  ${size(entry.bytes)}"
                }
                tools.choose("离线缓存  ·  ${entries.size} 项  ·  ${size(entries.sumOf { it.bytes })}",
                    labels, anchor, { index -> actions(anchor, entries[index]) },
                    extra = "刷新列表", onExtra = { show(anchor) })
            }
        }
    }

    private fun actions(anchor: View, entry: OfflineDownloads.Entry) {
        val options = buildList {
            if (entry.playable) add("播放本集")
            if (entry.downloading) add("暂停下载并保留进度")
            if (!entry.complete && !entry.downloading && entry.seriesId.isNotBlank() && entry.episode > 0)
                add("继续下载")
            add("删除缓存")
        }
        tools.choose(entry.label, options, anchor, { index ->
            when {
                index == options.lastIndex -> tools.confirm("删除缓存", "删除「${entry.label}」的本地文件？观看记录将保留。", anchor) {
                    io.execute {
                        downloads.remove(entry.id)
                        anchor.post {
                            if (active() && anchor.isAttachedToWindow) show(anchor)
                        }
                    }
                }
                entry.downloading -> {
                    downloads.cancel(entry.id)
                    show(anchor)
                }
                entry.playable -> play(entry)
                else -> { resume(entry); show(anchor) }
            }
        }, onBack = { show(anchor) })
    }
}
