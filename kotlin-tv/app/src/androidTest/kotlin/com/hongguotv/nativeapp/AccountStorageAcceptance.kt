// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.hongguotv.core.AccountCredentials
import java.security.KeyStore
import java.security.ProviderException

/** Run write and read in separate instrumentation processes on an isolated debug emulator. */
internal object AccountStorageAcceptance {
    fun run(test: Instrumentation, mode: String) {
        val context = test.targetContext
        check(context.packageName.endsWith(".debug"))
        val alias = "hongguotv.cloud.account.v1"
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val prefs = context.getSharedPreferences("cloud_account_secure", 0)
        val account = AccountCredentials("synthetic-cookie-241", "device", "install")
        val rsaAlias = "$alias.oaep"
        val envelope = "wrapped_key_oaep_v1"
        when (mode) {
            "rsa", "broken" -> {
                check(prefs.all.isEmpty() && !ks.containsAlias(alias) && !ks.containsAlias(rsaAlias))
                var attempts = 0
                // Reproduce the MiTV failure pair. The RSA and AES-GCM operations are real.
                val failing = AccountKeys({ null }, {
                    attempts++
                    throw ProviderException("synthetic generation failure")
                }, {
                    attempts++
                    throw java.security.KeyStoreException("synthetic import failure")
                })
                val store = AccountStore(context, failing)
                store.save(account)
                check(attempts == 2 && !ks.containsAlias(alias))
                check(ks.getKey(rsaAlias, null).encoded == null)
                check(prefs.all.keys == setOf("session", envelope))
                check(!prefs.all.toString().contains(account.cookie))
                check(AccountStore(context).read() == account)
                if (mode == "broken") {
                    val saved = prefs.all
                    ks.deleteEntry(rsaAlias)
                    check(runCatching { store.read() }.isFailure)
                    check(runCatching { store.save(account) }.isFailure)
                    check(prefs.all == saved && !ks.containsAlias(rsaAlias))
                }
            }
            "write", "normal" -> {
                check(prefs.all.isEmpty() && !ks.containsAlias(alias))
                var generated = false
                val store = if (mode == "normal") AccountStore(context) else {
                    AccountStore(context, androidAccountKeys(alias) {
                        generated = true
                        throw ProviderException("Keystore operation failed")
                    })
                }
                store.save(account)
                check(generated == (mode == "write"))
                check(ks.getKey(alias, null).encoded == null)
                check(prefs.all.keys == setOf("session"))
                check(!prefs.getString("session", "")!!.contains(account.cookie))
            }
            "read" -> {
                val store = AccountStore(context)
                check(store.read() == account)
                store.save(account.copy(cookie = "second-synthetic-cookie"))
                check(AccountStore(context).read()?.cookie == "second-synthetic-cookie")
                val wrapped = prefs.getString(envelope, null)
                if (wrapped != null) {
                    check(prefs.edit().putString(envelope, "invalid").commit())
                    check(runCatching { store.read() }.isFailure)
                    check(prefs.edit().putString(envelope, wrapped).commit())
                    check(store.read()?.cookie == "second-synthetic-cookie")
                }
                store.clear()
                check(prefs.all.isEmpty())
                check(AccountStore(context).read() == null)
            }
            else -> error("Unexpected test mode")
        }
        test.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "Account storage $mode OK") })
    }
}
