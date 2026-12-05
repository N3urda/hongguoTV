package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.view.View
import android.widget.TextView
import com.hongguotv.core.AppUpdate
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21, 23, 29])
class UpdateOptionsTest {
    private fun set(updater: AppUpdater, name: String, value: Any) =
        AppUpdater::class.java.getDeclaredField(name).apply { isAccessible = true }.set(updater, value)

    @Test fun downloadedPackageOffersAlternateInstallAndSaveEvenAfterPermissionDenial() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val updater = AppUpdater(controller.get()) { true }
        try {
            set(updater, "available", AppUpdate(100, "1.0.0", 21, "kotlin-v1.0.0",
                "hongguotv-kotlin-1.0.0-android5.apk", 1, "a".repeat(64), ""))
            set(updater, "ready", true)
            updater.resume()
            updater.show(null)
            val main = ShadowAlertDialog.getLatestAlertDialog()
            val more = main.getButton(AlertDialog.BUTTON_NEUTRAL)
            assertEquals(View.VISIBLE, more.visibility)
            more.performClick()
            val options = ShadowAlertDialog.getLatestAlertDialog()
            val list = options.listView
            val labels = (0 until list.count).map { list.adapter.getItem(it).toString() }
            assertTrue(labels.containsAll(listOf("系统兼容安装", "常规安装", "保存安装包到下载目录")))
            assertEquals(android.os.Build.VERSION.SDK_INT < 24, "旧版文件安装" in labels)
            assertEquals(TvStyle.text, (list.adapter.getView(0, null, list) as TextView).currentTextColor)
            options.dismiss()
            updater.onStoragePermissionResult(AppUpdater.EXPORT_PERMISSION, intArrayOf(PackageManager.PERMISSION_DENIED))
            assertEquals("安装新版", main.getButton(AlertDialog.BUTTON_POSITIVE).text)
            assertTrue(more.isEnabled)
            more.performClick()
            updater.pause()
            assertFalse(ShadowAlertDialog.getLatestAlertDialog().isShowing)
        } finally { updater.destroy(); controller.pause().stop().destroy() }
    }

    @Test fun downloadRequiredBeforeInstallationOptionsAreShown() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val updater = AppUpdater(controller.get()) { true }
        try {
            updater.resume()
            updater.show(null)
            assertEquals(View.GONE, ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEUTRAL).visibility)
        } finally { updater.destroy(); controller.pause().stop().destroy() }
    }
}
