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
        when (mode) {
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
                store.clear()
                check(AccountStore(context).read() == null)
            }
            else -> error("Unexpected test mode")
        }
        test.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "Account storage $mode OK") })
    }
}
