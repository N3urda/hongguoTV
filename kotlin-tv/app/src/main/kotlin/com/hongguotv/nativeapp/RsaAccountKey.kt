// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.annotation.TargetApi
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/** For TVs which cannot provision symmetric keys. Separate from Android 5's PKCS1 alias. */
internal class RsaAccountKey(private val alias: String) {
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    // Explicit MGF1 digest for interoperability between Android Keystore and Conscrypt.
    private val parameters = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)
    private fun cipher() = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")

    @TargetApi(23)
    fun create(): String = synchronized(lock) {
        accountStorageStep("RSA 密钥生成") {
            if (!store().containsAlias(alias)) {
                val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(2048)
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                    .build()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
                    initialize(spec)
                }.generateKeyPair()
            }
        }
        accountStorageStep("RSA 密钥封装") {
            val cipher = cipher()
            cipher.init(Cipher.ENCRYPT_MODE, store().getCertificate(alias).publicKey, parameters)
            val bytes = ByteArray(32)
            try {
                SecureRandom().nextBytes(bytes)
                Base64.encodeToString(cipher.doFinal(bytes), Base64.NO_WRAP)
            } finally {
                bytes.fill(0)
            }
        }
    }

    /** Read-only, including when the user restored preferences without the original key. */
    fun open(wrapped: String): SecretKey = accountStorageStep("RSA 密钥读取") {
        val privateKey = store().getKey(alias, null) as PrivateKey
        val cipher = cipher()
        cipher.init(Cipher.DECRYPT_MODE, privateKey, parameters)
        val bytes = cipher.doFinal(Base64.decode(wrapped, Base64.NO_WRAP))
        try {
            check(bytes.size == 32)
            SecretKeySpec(bytes, "AES")
        } finally {
            bytes.fill(0)
        }
    }

    private companion object { val lock = Any() }
}
