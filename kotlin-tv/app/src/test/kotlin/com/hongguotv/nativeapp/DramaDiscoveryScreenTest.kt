package com.hongguotv.nativeapp

import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import com.hongguotv.core.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], qualifiers = "w960dp-h540dp-land-television-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class DramaDiscoveryScreenTest {
    private fun get(target: Any, name: String) =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun set(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun texts(view: View): List<TextView> =
        if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else if (view is TextView) listOf(view) else emptyList()

    private fun awaitStartup(activity: MainActivity) {
        val library = get(activity, "library") as Library
        (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
        val account = get(activity, "cloudAccount") as AccountController
        (get(account, "worker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
        ShadowLooper.idleMainLooper()
    }

    private fun switchTab(activity: MainActivity, tab: Int) {
        MainActivity::class.java.getDeclaredMethod("switchTab", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(activity, tab)
    }

    private fun pump(activity: MainActivity) {
        (get(activity, "workJob") as? Future<*>)?.get(5, TimeUnit.SECONDS)
        ShadowLooper.idleMainLooper()
        layout(activity)
    }

    private fun layout(activity: MainActivity) {
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 960, 540)
        ShadowLooper.idleMainLooper()
    }

    private fun body(request: Request): JSONObject {
        val buffer = okio.Buffer()
        request.body!!.writeTo(buffer)
        return JSONObject(buffer.readUtf8())
    }

    private fun views(view: View): List<View> =
        listOf(view) +
            (if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) }
            else emptyList())

    private fun response(request: Request): String {
        if (request.url.encodedPath == "/incent_resource/suggestion")
            return """{"suggest_list":[{"name":"大佬，你该出手了"}]}"""
        if (request.url.encodedPath == "/api/search/result")
            return """{"hasMore":false,"searchList":[{"series_id":"900","series_name":"大佬搜索结果剧"}]}"""
        val input = body(request)
        val offset = input.getInt("offset")
        val real =
            input.getJSONObject("select_items").getJSONArray("genre").optString(0) == "short_play"
        val rows = JSONArray()
        fun row(type: String, vararg options: Pair<String, String>) {
            rows.put(
                JSONObject()
                    .put("type", type)
                    .put(
                        "items",
                        JSONArray().apply {
                            options.forEach { (id, name) ->
                                put(JSONObject().put("selector_item_id", id).put("show_name", name))
                            }
                        },
                    )
            )
        }
        row("genre", "short_play" to "真人剧", "comic_series" to "漫剧", "ai_series" to "AI剧")
        row("category_dim_theme", (if (real) "cate_5000" else "cate_7") to if (real) "爱情" else "玄幻")
        row("category_dim_role", "cate_36" to "重生")
        row("category_dim_epoch", "cate_1" to "都市")
        row("sort", "hot_score" to "最高热度")
        row("gender", "0" to "女频", "1" to "男频")
        row("online_time", "days_7" to "7天内上新")
        val data =
            JSONObject()
                .put(
                    "video_data",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("series_id", "${101+offset}")
                                .put("title", "分类第${offset+1}页")
                        ),
                )
                .put("has_more", offset == 0)
                .put("next_offset", offset + 1)
                .put("session_id", "test-cursor")
        if (input.getBoolean("need_selector_panel")) data.put("selector_rows", rows)
        return JSONObject().put("code", 0).put("data", data).toString()
    }

    @Test
    fun searchRendersMatchesBeforePagingAndCanRetryAnUnavailablePage() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().visible()
        val activity = controller.get()
        try {
            val pages = CopyOnWriteArrayList<Int>()
            val recovered = AtomicBoolean(false)
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                var status = 200
                val payload = if (request.url.encodedPath == "/api/search/result") {
                    val page = request.url.queryParameter("page")!!.toInt()
                    pages += page
                    when {
                        page == 1 -> """{"pageNum":1,"hasMore":true,"searchList":[{"series_id":"101","series_name":"海洋之恋"}]}"""
                        recovered.get() -> """{"pageNum":2,"hasMore":false,"searchList":[{"series_id":"102","series_name":"海洋之恋第二季"}]}"""
                        else -> {
                            status = 502
                            """{"code":"upstream_unavailable","failure_reason":"resource_response_failed"}"""
                        }
                    }
                } else """{"suggest_list":[]}"""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(status).message("test").body(payload.toResponseBody()).build()
            }.build()
            set(activity, "repository", ContentRepository(http, sleep = {}))
            awaitStartup(activity)
            set(activity, "foreground", true)
            switchTab(activity, 7)
            val panel = get(activity, "tvSearchPanel") as TvSearchPanel
            panel.input.setText("海洋之恋")
            panel.searchButton.performClick()
            val firstPage = get(activity, "workJob")
            pump(activity)
            val browser = get(activity, "continuousCatalog") as ContinuousCatalogView
            assertSame("Showing matches must not start a speculative load", firstPage, get(activity, "workJob"))
            assertEquals(listOf(1), pages)
            assertEquals(1, browser.grid.adapter.count)
            assertTrue(browser.grid.hasFocus())

            val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)
            browser.grid.dispatchKeyEvent(down)
            pump(activity)
            assertEquals(listOf(1, 2, 2, 2), pages)
            assertEquals(1, browser.grid.adapter.count)
            assertEquals("101", browser.capture()?.id)
            assertTrue(texts(browser).any { "更多搜索结果暂不可用（HTTP 502）" in it.text })
            assertEquals("重试加载", browser.next.text.toString())

            recovered.set(true)
            browser.grid.dispatchKeyEvent(down)
            assertTrue(browser.next.hasFocus())
            browser.next.performClick()
            assertTrue(browser.next.hasFocus())
            pump(activity)
            assertEquals(listOf(1, 2, 2, 2, 2), pages)
            val adapter = browser.grid.adapter
            assertEquals(listOf("101", "102"), (0 until adapter.count).map { (adapter.getItem(it) as Series).id })
            assertTrue(browser.grid.hasFocus())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun combinedFiltersPagingSearchAndReturnKeepServerConditionsAndSelection() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            awaitStartup(activity)
            val requests = java.util.concurrent.CopyOnWriteArrayList<Request>()
            val failNext = java.util.concurrent.atomic.AtomicBoolean(false)
            set(
                activity,
                "repository",
                ContentRepository(
                    OkHttpClient.Builder()
                        .addInterceptor { chain ->
                            val request = chain.request()
                            requests += request
                            if (failNext.compareAndSet(true, false))
                                throw java.io.IOException("测试断网")
                            Response.Builder()
                                .request(request)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(response(request).toResponseBody())
                                .build()
                        }
                        .build()
                ),
            )
            set(activity, "foreground", true)
            switchTab(activity, 1)
            pump(activity)
            val root = activity.findViewById<View>(android.R.id.content)
            assertNull(get(activity, "searchInput"))
            assertTrue((get(activity, "discoveryBrowser") as DiscoveryBrowserState).expanded)
            for (label in listOf("主题", "设定", "背景", "推荐", "受众", "时间")) assertTrue(
                label,
                texts(root).any { it.text.toString() == label },
            )
            texts(root).single { it.text.toString() == "重生" }.performClick()
            pump(activity)
            texts(root).single { it.text.toString() == "都市" }.performClick()
            pump(activity)
            val selected = body(requests.last()).getJSONObject("select_items")
            assertEquals("cate_36", selected.getJSONArray("category_dim_role").getString(0))
            assertEquals("cate_1", selected.getJSONArray("category_dim_epoch").getString(0))
            assertTrue(texts(root).single { it.text.toString() == "都市" }.hasFocus())
            val browser = views(root).filterIsInstance<ContinuousCatalogView>().single()
            failNext.set(true)
            browser.next.performClick()
            pump(activity)
            assertEquals(1, browser.grid.adapter.count)
            assertEquals("重试加载", browser.next.text.toString())
            browser.next.performClick()
            pump(activity)
            assertEquals("test-cursor", body(requests.last()).getString("session_id"))
            assertEquals(1, body(requests.last()).getInt("offset"))
            assertEquals(2, browser.grid.adapter.count)
            browser.grid.setSelection(1)
            browser.enter()
            layout(activity)
            assertEquals("102", browser.capture()?.id)
            val state = get(activity, "discoveryBrowser") as DiscoveryBrowserState
            assertTrue(state.expanded)
            assertNull("Discovery must not mount the search panel", get(activity, "tvSearchPanel"))
            assertNull("Discovery must not contain a search input", get(activity, "searchInput"))
            assertTrue(views(root).none { it is EditText })
            assertEquals(5, browser.grid.numColumns)
            @Suppress("UNCHECKED_CAST")
            val nav = get(activity, "nav") as List<View>
            nav[7].performClick()
            assertNull("Search must not mount discovery filters", get(activity, "discoveryScreen"))
            assertTrue((get(activity, "tvSearchPanel") as TvSearchPanel).entry().hasFocus())
            val input = get(activity, "searchInput") as EditText
            input.setText("大佬")
            (get(activity, "tvSearchPanel") as TvSearchPanel).searchButton.performClick()
            pump(activity)
            assertTrue(texts(root).any { it.text.toString() == "大佬搜索结果剧" })
            assertTrue("Explicit search should focus results", views(root).filterIsInstance<ContinuousCatalogView>().single().grid.hasFocus())
            val count = requests.size
            nav[1].performClick()
            layout(activity)
            assertEquals(count, requests.size)
            var restored = views(root).filterIsInstance<ContinuousCatalogView>().single()
            assertEquals("102", restored.capture()?.id)
            assertEquals(2, restored.grid.adapter.count)
            assertEquals("cate_36", state.selection.values["category_dim_role"])
            for (label in listOf("重生", "都市")) {
                val chip = texts(root).single { it.text.toString() == label }
                assertTrue("Restored filter $label", chip.isSelected)
            }
            val savedSelection = state.selection
            set(activity, "detail", Detail(Series("102", "分类第2页"), listOf("1001")))
            MainActivity::class
                .java
                .getDeclaredMethod("showDetail", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(activity, false)
            pump(activity)
            MainActivity::class
                .java
                .getDeclaredMethod("goBack")
                .apply { isAccessible = true }
                .invoke(activity)
            layout(activity)
            restored = views(root).filterIsInstance<ContinuousCatalogView>().single()
            assertEquals("102", restored.capture()?.id)
            assertEquals(savedSelection, state.selection)
            for (label in listOf("重生", "都市")) assertTrue(
                texts(root).single { it.text.toString() == label }.isSelected
            )
            MainActivity::class
                .java
                .getDeclaredMethod("goBack")
                .apply { isAccessible = true }
                .invoke(activity)
            layout(activity)
            assertEquals("102", restored.capture()?.id)
            assertTrue(texts(root).single { it.isClickable && it.text.toString() == "找剧" }.hasFocus())
            assertEquals(savedSelection, state.selection)
            texts(root).single { it.text.toString() == "真人剧" }.performClick()
            pump(activity)
            assertEquals(mapOf("genre" to "short_play"), state.selection.values)
            assertTrue(texts(root).any { it.text.toString() == "爱情" })
            assertFalse(texts(root).any { it.text.toString() == "玄幻" })
        } finally {
            controller.destroy()
        }
    }
}
