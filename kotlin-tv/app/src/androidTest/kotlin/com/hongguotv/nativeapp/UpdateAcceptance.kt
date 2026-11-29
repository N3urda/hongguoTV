// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import com.hongguotv.core.AppUpdate
import java.io.File
import java.security.MessageDigest

/** Run only against the isolated debug app, with a newer same-signer APK staged in its cache. */
internal object UpdateAcceptance {
    fun run(test: Instrumentation, args: Bundle) {
        val result = Bundle()
        var activity: MainActivity? = null
        try {
            val context = test.targetContext
            check(context.packageName.endsWith(".debug"))
            val apk = File(context.cacheDir, "updates/update.apk")
            val info = checkNotNull(context.packageManager.getPackageArchiveInfo(apk.path, 0))
            @Suppress("DEPRECATION")
            val update = AppUpdate(info.versionCode.toLong(), checkNotNull(info.versionName), 21,
                "kotlin-v0.16.24-test", "hongguotv-kotlin-0.16.24-test-android5.apk", apk.length(),
                MessageDigest.getInstance("SHA-256").digest(apk.readBytes()).joinToString("") { "%02x".format(it) }, "本地安装验收")
            val prefs = context.getSharedPreferences("app_updates", 0)
            prefs.edit().putBoolean("automatic", false).putString("downloaded_update", AppUpdater.cachedUpdate(update)).commit()
            context.getSharedPreferences("update_acceptance", 0).edit().putString("keep", "preserved").commit()
            val current = test.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = current
            val updater = MainActivity::class.java.getDeclaredField("updater").apply { isAccessible = true }.get(current) as AppUpdater
            fun field(name: String) = AppUpdater::class.java.getDeclaredField(name).apply { isAccessible = true }
            var ready = false
            val deadline = SystemClock.elapsedRealtime() + 20_000
            while (!ready && SystemClock.elapsedRealtime() < deadline) {
                test.runOnMainSync { ready = field("ready").getBoolean(updater) }
                Thread.sleep(50)
            }
            check(ready) { "Downloaded APK did not pass restoration validation" }
            test.runOnMainSync { updater.show(null) }
            val install = args.getString("updateAcceptance") == "install"
            if (install) {
                test.runOnMainSync {
                    (field("dialog").get(updater) as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                }
                test.sendStatus(0, Bundle().apply { putString("stream", "Validated cached APK restored; production install action started; awaiting system confirmation\n") })
                // The host confirms the system UI, then checks version and preserved preferences.
                // Successful self-update ends this instrumentation process.
                Thread.sleep(60_000)
                error("System install was not completed within the acceptance window")
            }
            test.runOnMainSync {
                (field("dialog").get(updater) as AlertDialog).getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
                val options = field("optionsDialog").get(updater) as AlertDialog
                options.listView.performItemClick(null, 2, 2)
            }
            var status = ""
            val saveDeadline = SystemClock.elapsedRealtime() + 20_000
            while (!status.startsWith("安装包已保存") && SystemClock.elapsedRealtime() < saveDeadline) {
                test.runOnMainSync { status = field("status").get(updater) as String }
                Thread.sleep(50)
            }
            if (!status.startsWith("安装包已保存")) {
                // Surface the actual storage exception only in this debug instrumentation.
                UpdateApkExport.save(context, apk, update)
                error(status)
            }
            result.putString("stream", "PASS: cached APK restored after signature validation; public Downloads export verified; $status\n")
            test.runOnMainSync { current.finish() }
            test.finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            activity?.let { test.runOnMainSync { it.finish() } }
            result.putString("stream", "FAIL update acceptance: ${error.message}\n")
            test.finish(Activity.RESULT_CANCELED, result)
        }
    }
}
