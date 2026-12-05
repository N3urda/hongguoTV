// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.view.*
import android.widget.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class TvSocialTest {
    @Test
    fun timedDiagnosticsExposeCountsWithoutIdentityAndSettingsCanScroll() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val social = TvSocial(activity, { null }, { null })
        try {
            val page = JSONObject().put("items", JSONArray(listOf(
                JSONObject().put("id", "test-id-private").put("text", "测试").put("timeMS", 0),
            )))
            val field = social.javaClass.getDeclaredField("pages").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (field.get(social) as MutableMap<Long, JSONObject>)[0] = page
            social.settings(Button(activity))
            val settings = ShadowDialog.getLatestDialog()
            assertTrue(settings.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) is ScrollView)
            views(settings.window!!.decorView).single { it.text.toString().startsWith("弹幕排查") }.performClick()
            views(settings.window!!.decorView).single { it.text.toString() == "查看读取诊断" }.performClick()
            val report = views(ShadowDialog.getLatestDialog().window!!.decorView).joinToString { it.text.toString() }
            assertTrue(report.contains("弹幕诊断 D3"))
            assertTrue(report.contains("去重 1 条"))
            assertFalse(report.contains("test-id-private"))
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun rowLimitDensityAndFontCanBeAdjustedIndependently() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val social = TvSocial(activity, { null }, { null })
        val prefs = activity.getSharedPreferences("social", 0)
        prefs.edit().putInt("lanes", 2).putInt("font", 16).apply()
        try {
            social.settings(Button(activity))
            val dialog = ShadowDialog.getLatestDialog()
            fun row(prefix: String) = views(dialog.window!!.decorView).single { it.text.toString().startsWith(prefix) }
            assertFalse(row("重新读取弹幕").isShown)
            val density = row("密度：")
            val rows = row("行数上限：")
            val font = row("字号：")
            assertEquals("密度：标准", density.text.toString())
            assertEquals("行数上限：2 行", rows.text.toString())
            density.requestFocus()
            density.performClick()
            density.performClick()
            assertEquals("密度：稀疏", density.text.toString())
            assertTrue(density.hasFocus())
            assertEquals(2, prefs.getInt("lanes", 0))
            rows.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
            assertEquals("行数上限：1 行", rows.text.toString())
            font.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
            font.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
            assertEquals("字号：12", font.text.toString())
            assertEquals("sparse", prefs.getString("density", null))
            assertEquals(1, prefs.getInt("lanes", 0))
            assertEquals(12, prefs.getInt("font", 0))
            val page = JSONObject().put("items", JSONArray())
            val field = social.javaClass.getDeclaredField("pages").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val pages = field.get(social) as MutableMap<Long, JSONObject>
            pages[0] = page
            val enabled = row("弹幕：")
            enabled.requestFocus()
            enabled.performClick()
            assertTrue(dialog.isShowing)
            assertTrue(enabled.hasFocus())
            assertEquals(1, pages.size)
            row("弹幕排查").performClick()
            row("重新读取弹幕").performClick()
            assertTrue(dialog.isShowing)
            assertTrue(pages.isEmpty())
            dialog.dismiss()
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun displayAreaUsesRemoteStepsAndPersistsAcrossOpeningTheDialog() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val social = TvSocial(activity, { null }, { null })
        val anchor = Button(activity)
        try {
            social.settings(anchor)
            fun areaRow() = views(ShadowDialog.getLatestDialog().window!!.decorView)
                .single { it.text.startsWith("显示区域：") }
            val area = areaRow()
            assertEquals("显示区域：顶部 1/2", area.text.toString())
            assertTrue(area.requestFocus())
            assertTrue(area.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)))
            assertTrue(area.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_LEFT)))
            assertEquals("显示区域：顶部 1/4", area.text.toString())
            assertTrue(area.hasFocus())
            assertTrue(area.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
            assertEquals("显示区域：顶部 1/2", area.text.toString())
            area.performClick()
            social.settings(anchor)
            assertEquals("显示区域：顶部 3/4", areaRow().text.toString())
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun overlayAppliesTheTwoRowLimitAndOverlapSettingAfterItIsLaidOut() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val social = TvSocial(activity, { null }, { null })
        val root = FrameLayout(activity)
        val anchor = Button(activity)
        root.addView(anchor)
        activity.setContentView(root)
        try {
            activity.getSharedPreferences("social", 0).edit().putInt("lanes", 2).apply()
            social.attach(root)
            val overlay = root.getChildAt(1)
            val rows = (1..30).map { index ->
                JSONObject().put("id", "id$index").put("text", "测试弹幕 $index").put("timeMS", 0L)
            }
            overlay.javaClass.getDeclaredMethod("setRows", List::class.java)
                .apply { isAccessible = true }.invoke(overlay, rows)
            val field = overlay.javaClass.getDeclaredField("scheduled").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            fun scheduled() = field.get(overlay) as List<ScheduledDanmaku>
            assertTrue(scheduled().isEmpty())
            overlay.layout(0, 0, 960, 540)
            assertEquals(setOf(0, 1), scheduled().map { it.lane }.toSet())
            assertTrue(scheduled().size < rows.size)

            social.settings(anchor)
            val overlap = views(ShadowDialog.getLatestDialog().window!!.decorView).single { it.text == "防重叠：开" }
            overlap.performClick()
            assertEquals("防重叠：关", overlap.text.toString())
            assertEquals(rows.size, scheduled().size)
            assertEquals(setOf(0, 1), scheduled().map { it.lane }.toSet())
            val density = views(ShadowDialog.getLatestDialog().window!!.decorView).single { it.text == "密度：标准" }
            density.performClick()
            density.performClick()
            assertEquals(listOf(0L, 1000L, 2000L, 3000L), scheduled().map { it.startMs })
            assertEquals(2, activity.getSharedPreferences("social", 0).getInt("lanes", 0))
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun knownEmojiUsesImageAndUnknownLabelIsPreserved() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val text =
                CommentEmoji(controller.get()).render("你好[笑哭]【赞】[未知表情]", 32f)
                    as android.text.Spanned
            assertEquals(
                2,
                text.getSpans(0, text.length, android.text.style.ImageSpan::class.java).size,
            )
            assertTrue(text.toString().contains("[未知表情]"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun commentSignatureWorksOnAndroid6And8() {
        val headers =
            com.hongguotv.core
                .CommentSignature()
                .headers("aid=8662&device_id=123", 1700000000123, ByteArray(11) { it.toByte() })
        assertEquals("840420e100007c44bd0bfe74163888622f1454edf858fca6234c", headers["X-Gorgon"])
        assertEquals("AgMEBVbVr6bCGXEl3RbL1aAkpFGUXoV+4yYWolKDMC0DpDXW", headers["X-Ladon"])
        assertTrue(headers["X-Argus"]!!.length > 100)
    }

    private fun views(v: View): List<TextView> =
        (if (v is TextView) listOf(v) else emptyList()) +
            if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) }
            else emptyList()

    private fun flush(social: TvSocial) {
        val f = social.javaClass.getDeclaredField("worker").apply { isAccessible = true }
        (f.get(social) as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
        Thread.sleep(80)
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun remoteCommentContinuationDeduplicatesAndRestoresFocus() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val root = FrameLayout(activity)
        val anchor =
            Button(activity).apply {
                text = "评论"
                isFocusableInTouchMode = true
            }
        root.addView(anchor)
        activity.setContentView(root)
        val calls = mutableListOf<String>()
        val social =
            TvSocial(
                activity,
                { null },
                { "123456" to "234567" },
                { _, _, cursor ->
                    synchronized(calls) { calls.add(cursor) }
                    val rows = JSONArray()
                    for (id in if (cursor.isEmpty()) listOf("1", "2") else listOf("2", "3")) rows
                        .put(
                            JSONObject()
                                .put("id", id)
                                .put("author", "作者$id")
                                .put("content", "评论$id")
                                .put("created", 1700000000)
                                .put("likes", 2)
                        )
                    JSONObject()
                        .put("items", rows)
                        .put("total", 3)
                        .put("hasMore", cursor.isEmpty())
                        .put("nextCursor", if (cursor.isEmpty()) "next" else "")
                },
            )
        try {
            social.attach(root)
            social.showComments(anchor)
            flush(social)
            val d = ShadowDialog.getLatestDialog()
            val decor = d.window!!.decorView
            assertTrue(views(decor).any { it.text.contains("已加载 2 条") })
            views(decor).first { it.text == "加载更多评论" }.performClick()
            flush(social)
            assertEquals(listOf("", "next"), calls)
            assertTrue(views(decor).any { it.text.contains("已加载 3 条") })
            assertEquals(1, views(decor).count { it.text.contains("作者2") })
            views(decor).first { it.text == "关闭" }.performClick()
            ShadowLooper.idleMainLooper()
            assertFalse(d.isShowing)
            assertTrue(anchor.hasFocus())
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun remoteSettingsPersistAndResetClearsOverlay() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val a = controller.get()
        val root = FrameLayout(a)
        val anchor = Button(a)
        root.addView(anchor)
        a.setContentView(root)
        val social = TvSocial(a, { null }, { null })
        try {
            social.attach(root)
            social.settings(anchor)
            val d = ShadowDialog.getLatestDialog()
            val buttons = views(d.window!!.decorView)
            buttons.first { it.text.toString().startsWith("弹幕：") }.performClick()
            assertFalse(a.getSharedPreferences("social", 0).getBoolean("enabled", true))
            buttons.first { it.text.toString().startsWith("字号：") }.performClick()
            assertEquals(26, a.getSharedPreferences("social", 0).getInt("font", 24))
            social.foreground(false)
            social.reset()
            d.dismiss()
        } finally {
            social.destroy()
            controller.pause().stop().destroy()
        }
    }
}
