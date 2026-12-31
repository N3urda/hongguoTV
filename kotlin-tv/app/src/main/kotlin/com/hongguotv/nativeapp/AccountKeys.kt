// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.annotation.TargetApi
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

private val provisionLock = Any()

// System exceptions may contain sensitive context. Only expose the operation and error type.
internal inline fun <T> accountStorageStep(operation: String, action: () -> T): T =
    try {
        action()
    } catch (error: Exception) {
        throw IllegalStateException("${operation}失败（${error.javaClass.simpleName}）")
    }

/** Only this failure permits trying a different key type. Never catch lookup errors as absence. */
internal class AesProvisionFailure(generate: Exception, imported: Exception) : IllegalStateException(
    "密钥生成失败（${generate.javaClass.simpleName}），密钥导入失败（${imported.javaClass.simpleName}）"
)

/** Only provision on a new login. A restore must never replace the key for existing ciphertext. */
internal class AccountKeys(
    private val lookup: () -> SecretKey?,
    private val generate: () -> Unit,
    private val importRandom: () -> Unit,
) {
    fun existing(): SecretKey = checkNotNull(lookup()) { "账号加密密钥不可用，请重新登录" }

    fun forSave(): SecretKey = synchronized(provisionLock) {
        lookup()?.let { return it }
        try {
            generate()
        } catch (failure: Exception) {
            // A provider can fail after creating the entry. Never overwrite such a key.
            lookup()?.let { return it }
            try {
                importRandom()
            } catch (error: Exception) {
                // An import can also return an error after persisting a usable entry.
                lookup()?.let { return it }
                throw AesProvisionFailure(failure, error)
            }
        }
        existing()
    }
}

@TargetApi(23)
internal fun androidAccountKeys(
    alias: String,
    generate: (KeyGenParameterSpec) -> Unit = { spec ->
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(spec)
        }.generateKey()
    },
): AccountKeys {
    val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
    fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    return AccountKeys(
        lookup = {
            accountStorageStep("密钥获取") {
                val ks = store()
                val key = ks.getKey(alias, null)
                check(key is SecretKey || (key == null && !ks.containsAlias(alias)))
                key as SecretKey?
            }
        },
        generate = {
            generate(
                KeyGenParameterSpec.Builder(alias, purposes)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
        },
        importRandom = {
            // Some TV Keymaster implementations reject generate_key. Import through
            // setEntry instead, then use only the non-exportable Keystore handle.
            val protection = KeyProtection.Builder(purposes)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
            val bytes = ByteArray(32)
            try {
                SecureRandom().nextBytes(bytes)
                val entry = KeyStore.SecretKeyEntry(SecretKeySpec(bytes, "AES"))
                store().setEntry(alias, entry, protection)
            } finally {
                bytes.fill(0)
            }
        },
    )
}
