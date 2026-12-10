package com.hongguotv.nativeapp

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.hongguotv.core.EpisodeDirectoryUnavailableException
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class DirectoryFailureUiTest {
    private fun texts(view: View): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun render(problem: Throwable, verify: (List<TextView>, () -> Int) -> Unit) {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        var retries = 0
        try {
            val body = LinearLayout(activity)
            val retry: () -> Unit = { retries++ }
            MainActivity::class.java.getDeclaredMethod(
                "error", LinearLayout::class.java, Throwable::class.java, kotlin.jvm.functions.Function0::class.java,
            ).apply { isAccessible = true }.invoke(activity, body, problem, retry)
            verify(texts(body)) { retries }
        } finally {
            controller.destroy()
        }
    }

    @Test fun unavailableDirectoryOffersAnotherTitleInsteadOfRepeatedRetry() =
        render(EpisodeDirectoryUnavailableException()) { labels, retries ->
            assertTrue(labels.any { it.text.contains("101104") })
            assertTrue(labels.any { it.text.toString() == "返回选剧" })
            assertFalse(labels.any { it.text.contains("重试") })
            assertEquals(0, retries())
        }

    @Test fun transientDirectoryFailureRetainsManualRetry() =
        render(IOException("完整分集暂不可用，请稍后重试")) { labels, retries ->
            labels.single { it.text.toString() == "重试" }.performClick()
            assertEquals(1, retries())
            assertFalse(labels.any { it.text.toString() == "返回选剧" })
        }
}
