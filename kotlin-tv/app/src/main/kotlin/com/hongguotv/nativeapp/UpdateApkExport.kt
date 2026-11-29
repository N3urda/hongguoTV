// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.hongguotv.core.AppUpdate
import com.hongguotv.core.UpdateFiles
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Publish only a complete, verified APK in public Downloads; never change private-file modes. */
internal object UpdateApkExport {
    fun save(context: Context, source: File, update: AppUpdate): String {
        if (!UpdateFiles.verify(source, update)) throw IOException("安装包校验未通过，请重新下载")
        if (Build.VERSION.SDK_INT < 29) {
            @Suppress("DEPRECATION")
            val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            return saveLegacy(source, directory, update).absolutePath
        }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, update.fileName)
            put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("无法创建下载目录文件")
        try {
            (resolver.openOutputStream(uri) ?: throw IOException("无法写入下载目录")).use { output ->
                source.inputStream().use { input -> input.copyTo(output) }
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            (resolver.openInputStream(uri) ?: throw IOException("无法校验保存的安装包")).use { input ->
                val buffer = ByteArray(32768)
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw IOException("保存已取消")
                    val count = input.read(buffer)
                    if (count < 0) break
                    size += count
                    digest.update(buffer, 0, count)
                }
            }
            if (size != update.size || digest.digest().joinToString("") { "%02x".format(it) } != update.sha256)
                throw IOException("保存的安装包校验失败")
            if (resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) != 1)
                throw IOException("无法完成安装包保存")
            val name = resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: update.fileName
            return "Download/$name"
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    internal fun saveLegacy(source: File, directory: File, update: AppUpdate): File {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建下载目录")
        require(update.fileName == File(update.fileName).name && update.fileName.endsWith(".apk"))
        val target = File(directory, update.fileName)
        source.inputStream().use { UpdateFiles.receive(it, target, update) }
        return target
    }
}
