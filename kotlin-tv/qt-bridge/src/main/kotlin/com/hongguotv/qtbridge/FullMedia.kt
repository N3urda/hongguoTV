// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.qtbridge

import java.io.File
import java.io.InputStream
import java.io.IOException
import java.util.concurrent.FutureTask
import java.util.concurrent.ConcurrentHashMap

/** Short-lived compatibility downloads; independent of the user's offline library. */
internal class FullMedia(private val dir: File) {
    private val pending = ConcurrentHashMap<String, FutureTask<File>>()

    init {
        dir.mkdirs()
        dir.listFiles()?.filter { it.name.startsWith("episode-") }?.forEach { it.delete() }
    }

    fun download(key: String, length: Long, open: () -> InputStream): File {
        val task = FutureTask<File> {
            if (length !in 1..256L*1024*1024 || dir.usableSpace < length+128L*1024*1024)
                throw UiFailure("整集缓存空间不足，请使用边播边下")
            val file = File.createTempFile("episode-", ".mp4", dir)
            try {
                val count = open().use { input -> file.outputStream().use { input.copyTo(it,128*1024) } }
                if (count != length) throw IOException("整集下载不完整")
                file
            } catch (e: Exception) {
                file.delete()
                throw e
            }
        }
        val running = pending.putIfAbsent(key,task)
        if (running != null) return running.get()
        try {
            task.run()
            return task.get()
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        } finally { pending.remove(key,task) }
    }
}
