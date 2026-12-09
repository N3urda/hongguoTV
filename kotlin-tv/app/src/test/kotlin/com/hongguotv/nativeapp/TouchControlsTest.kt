package com.hongguotv.nativeapp

import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21, 26], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class TouchControlsTest {
    private fun fixture(icon: Boolean = false, test: (TextView, () -> Int) -> Unit) {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        var clicks = 0
        try {
            val callback: () -> Unit = { clicks++ }
            val button = if (icon) PlaybackIconButton(activity, "episodes").apply {
                setOnClickListener { clicks++ }
            } else MainActivity::class.java.getDeclaredMethod(
                "button", String::class.java, Boolean::class.javaPrimitiveType, kotlin.jvm.functions.Function0::class.java,
            ).apply { isAccessible = true }.invoke(activity, "打开菜单", false, callback) as TextView
            val anchor = TextView(activity).apply { isFocusableInTouchMode = true }
            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(anchor, LinearLayout.LayoutParams(240, 60))
                addView(button, LinearLayout.LayoutParams(240, 60))
            }
            activity.setContentView(content)
            controller.visible()
            content.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY))
            content.layout(0, 0, 960, 540)
            assertTrue(anchor.requestFocus())
            assertFalse(button.hasFocus())
            test(button) { clicks }
        } finally {
            controller.destroy()
        }
    }

    private fun touch(button: View, action: Int, start: Long) {
        val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, 20f, 20f, 0)
        try { assertTrue(button.dispatchTouchEvent(event)) } finally { event.recycle() }
    }

    @Test fun firstTapActivatesAnUnfocusedMenuButtonExactlyOnce() = fixture { button, clicks ->
        val start = SystemClock.uptimeMillis()
        touch(button, MotionEvent.ACTION_DOWN, start)
        touch(button, MotionEvent.ACTION_UP, start)
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        assertEquals(1, clicks())
    }

    @Test fun firstTapActivatesAnUnfocusedPlaybackIcon() = fixture(icon = true) { button, clicks ->
        val start = SystemClock.uptimeMillis()
        touch(button, MotionEvent.ACTION_DOWN, start)
        touch(button, MotionEvent.ACTION_UP, start)
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        assertEquals(1, clicks())
    }

    @Test fun firstTapSelectsAnUnfocusedDialogOption() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val tools = TvTools(controller.get())
        var chosen = -1
        try {
            tools.choose("启动页面", listOf("首页", "找剧"), null, { chosen = it }, selected = 0)
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            val root = dialog.window!!.decorView
            val option = root.findViewWithTag<View>("choice-1")
            assertFalse(option.hasFocus())
            val start = SystemClock.uptimeMillis()
            touch(option, MotionEvent.ACTION_DOWN, start)
            touch(option, MotionEvent.ACTION_UP, start)
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            assertEquals(1, chosen)
            assertFalse(tools.showing)
        } finally {
            tools.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test fun cancelledTouchDoesNotActivateMenuButton() = fixture { button, clicks ->
        val start = SystemClock.uptimeMillis()
        touch(button, MotionEvent.ACTION_DOWN, start)
        touch(button, MotionEvent.ACTION_CANCEL, start)
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        assertEquals(0, clicks())
    }

    @Test fun remoteFocusAndConfirmStillActivateMenuButton() = fixture { button, clicks ->
        assertTrue(button.requestFocus())
        assertTrue(button.hasFocus())
        button.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
        button.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
        assertEquals(1, clicks())
    }
}
