// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import com.hongguotv.core.AccountCredentials
import com.hongguotv.core.CloudProfile
import java.security.ProviderException
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class AccountTemporaryLoginTest {
    private val verified = AccountCredentials("secret") to CloudProfile("a", "测试")
    private val failure = AccountStorageFailure(
        StorageStage.KEY_GENERATION, ProviderException("secret", IllegalStateException("secret"))
    )

    @Test fun diagnosticsKeepInnerStageAndDropSensitiveMessages() {
        for (stage in StorageStage.values()) {
            val error = assertThrows(AccountStorageFailure::class.java) {
                storageStep(StorageStage.KEY_LOOKUP) {
                    storageStep(stage) { throw ProviderException("secret", IllegalStateException("secret")) }
                }
            }
            assertEquals(stage, error.stage)
            assertEquals("${stage.label} · ProviderException → IllegalStateException · 错误码 不可用", error.message)
            assertNull(error.cause)
        }
        val error = assertThrows(AccountStorageFailure::class.java) {
            AccountCipher.encrypt(byteArrayOf(1), SecretKeySpec(ByteArray(3), "AES"), false)
        }
        assertEquals(StorageStage.CIPHER_INIT, error.stage)
    }

    @Test fun onlyExplicitConsentActivatesSessionAndDestroyDropsIt() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val controller = AccountController(activity.get()) {}
        val prefs = activity.get().getSharedPreferences("cloud_account_secure", 0)
        try {
            controller.showSaveFailure(verified, failure)
            ShadowAlertDialog.getLatestAlertDialog().cancel()
            ShadowLooper.idleMainLooper()
            assertFalse(controller.signedIn)
            controller.showSaveFailure(verified, AccountStorageFailure(StorageStage.WRITE, Exception()))
            val writeDialog = ShadowAlertDialog.getLatestAlertDialog()
            assertNotEquals(View.VISIBLE, writeDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.visibility)
            writeDialog.cancel()
            controller.showSaveFailure(verified, failure)
            assertFalse(controller.signedIn)
            // Prevent the profile refresh from starting real network requests.
            controller.onHistoryChanged = {
                if (controller.signedIn) AccountController::class.java.getDeclaredField("busy")
                    .apply { isAccessible = true }.setBoolean(controller, true)
            }
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            ShadowLooper.idleMainLooper()
            assertTrue(controller.signedIn)
            assertEquals("测试（临时）", controller.accountLabel)
            assertTrue(prefs.all.isEmpty())
        } finally {
            controller.destroy()
            activity.pause().stop().destroy()
        }
        assertFalse(controller.signedIn)
        assertTrue(prefs.all.isEmpty())
    }
}
