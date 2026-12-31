// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.os.Build

internal enum class StorageStage(val label: String) {
    KEY_LOOKUP("密钥获取"),
    KEY_GENERATION("密钥生成"),
    CIPHER_INIT("加密器初始化"),
    ENCRYPT("加密"),
    WRITE("偏好写入"),
}

// Never propagate provider messages, stack traces or the original cause to the UI.
internal class AccountStorageFailure(val stage: StorageStage, error: Exception) :
    Exception(diagnostic(stage, error))

private fun diagnostic(stage: StorageStage, error: Exception): String {
    val chain = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
    val code = if (Build.VERSION.SDK_INT >= 33) {
        chain.filterIsInstance<android.security.KeyStoreException>().firstOrNull()?.numericErrorCode
    } else null
    val types = chain.map { it.javaClass.simpleName }.distinct().joinToString(" → ")
    return "${stage.label} · $types · 错误码 ${code ?: "不可用"}"
}

internal inline fun <T> storageStep(stage: StorageStage, action: () -> T): T =
    try {
        action()
    } catch (failure: AccountStorageFailure) {
        throw failure
    } catch (error: Exception) {
        throw AccountStorageFailure(stage, error)
    }
