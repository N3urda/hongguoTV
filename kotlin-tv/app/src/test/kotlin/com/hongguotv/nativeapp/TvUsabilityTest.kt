package com.hongguotv.nativeapp

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.hongguotv.core.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], qualifiers = "w960dp-h540dp-land-television-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class TvUsabilityTest {
    private fun get(target: Any, name: String) =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun set(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun texts(view: View): List<TextView> =
        if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else if (view is TextView) listOf(view) else emptyList()

    @Test
    fun historySelectionSupportsSelectAllClearAndDeletingOnlyCheckedRows() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val tools = TvTools(controller.get())
        var submitted: List<Int>? = null
        try {
            tools.chooseForDeletion("批量删除本机观看记录", listOf("第一部", "第二部", "第三部"), null) { submitted = it }
            val dialog = ShadowDialog.getLatestDialog() as android.app.AlertDialog
            val delete = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
            val selectAll = dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)
            assertFalse(delete.isEnabled)
            selectAll.performClick()
            assertEquals(3, dialog.listView.checkedItemCount)
            assertEquals("取消全选", selectAll.text.toString())
            selectAll.performClick()
            assertEquals(0, dialog.listView.checkedItemCount)
            assertFalse(delete.isEnabled)
            assertNull(submitted)
            dialog.listView.performItemClick(View(controller.get()), 1, 1L)
            assertTrue(delete.isEnabled)
            assertNull(submitted)
            delete.performClick()
            assertEquals(listOf(1), submitted)
        } finally {
            tools.destroy()
            controller.destroy()
        }
    }

    @Test
    fun portraitTouchEpisodeGridKeepsRemotePathsWithoutTakingTouchFocus() {
        var selected = -1
        val selector = EpisodeSelectorView(
            org.robolectric.RuntimeEnvironment.getApplication(),
            count = 12, current = 0, group = 0, lastWatched = null, lastCompleted = false,
            onGroup = {}, onJump = { _, _ -> }, onSelect = { selected = it },
            columns = 5, touchMode = true,
        )
        val second = selector.episodes[1]
        assertTrue(second.isFocusable)
        assertFalse(second.isFocusableInTouchMode)
        assertEquals(selector.episodes[6].id, second.nextFocusDownId)
        assertTrue(second.performClick())
        assertEquals(1, selected)
    }

    @Test
    fun nextSeasonBannerDoesNotOpenDialogAndIsRemovedOnCancelAndBackground() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            val account = get(activity, "cloudAccount") as AccountController
            (get(account, "worker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            (get(activity, "io") as ExecutorService).shutdownNow()
            set(activity, "io", worker)
            library.seasonAutoplay = true
            library.autoNext = true
            set(activity, "repository", ContentRepository(OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                    .body("""{"code":0,"data":[{"show_type":547,"video_data":[{"series_id":"222","title":"长剧第二季","content_type":1004,"episode_cnt":10,"season_index":2}]}]}""".toResponseBody()).build()
            }.build()))
            val current = Detail(Series("111", "长剧第一季"), listOf("123"))
            set(activity, "detail", current)
            set(activity, "episodeIndex", 0)
            set(activity, "foreground", true)
            set(activity, "screen", "player")
            set(activity, "pausedForLifecycle", false)
            val offer = MainActivity::class.java.getDeclaredMethod("offerNextSeason", Detail::class.java).apply { isAccessible = true }
            offer.invoke(activity, current)
            worker.submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            val banner = get(activity, "seasonBanner") as TextView
            assertTrue(banner.text.contains("本季结束后播放《长剧第二季》"))
            assertFalse(banner.isFocusable)
            MainActivity::class.java.getDeclaredMethod("cancelNextSeason").apply { isAccessible = true }.invoke(activity)
            assertNull(get(activity, "seasonBanner"))
            assertNull(banner.parent)
            assertFalse(get(activity, "seasonPending") as Boolean)
            offer.invoke(activity, current)
            worker.submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            val second = get(activity, "seasonBanner") as TextView
            MainActivity::class.java.getDeclaredMethod("onPause").apply { isAccessible = true }.invoke(activity)
            assertNull(second.parent)
            assertEquals("111", (get(activity, "detail") as Detail).series.id)
        } finally {
            worker.shutdownNow()
            controller.destroy()
        }
    }

    @Test
    fun startupLocalHistoryRendersRecordsWithoutSearchingAnEmptyKeyword() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            val account = get(activity, "cloudAccount") as AccountController
            (get(account, "worker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            library.save(WatchProgress(Series("123", "启动历史回归"), "456", 0, 1000, 90000, false, 1000))
            set(activity, "tab", 4)
            set(activity, "query", "")
            activity.javaClass.getDeclaredMethod("showCatalog", Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(activity, true, false, false)
            ShadowLooper.idleMainLooper()
            val root = get(activity, "root") as View
            val labels = texts(root).map { it.text.toString() }
            assertTrue(labels.contains("观看历史"))
            assertFalse(labels.contains("本机历史"))
            assertFalse(labels.any { it.contains("Failed requirement") || it.contains("正在加载…") })
            assertEquals(listOf("123"), (get(activity, "catalog") as List<*>).filterIsInstance<Series>().map { it.id })
            val reservationTab = texts(root).single { it.text == "预约" && it.isFocusable }
            for (action in listOf("管理本机记录", "登录红果", "账号管理")) {
                val button = texts(root).single { it.text == action && it.isFocusable }
                assertEquals(action, reservationTab.id, button.nextFocusUpId)
            }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun detailKeepsPlaybackCommentsAndSeparateSecondaryActions() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            val account = get(activity, "cloudAccount") as AccountController
            (get(account, "worker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            set(
                activity,
                "repository",
                ContentRepository(
                    OkHttpClient.Builder()
                        .addInterceptor { chain ->
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(404)
                                .message("fixture")
                                .body("".toResponseBody())
                                .build()
                        }
                        .build()
                ),
            )
            val series = Series("1", "详情测试剧", description = "很长的简介。".repeat(50))
            val data = Detail(series, (1..65).map { "$it" })
            library.save(WatchProgress(series, "25", 24, 12000, 90000, false, 1000))
            set(activity, "detail", data)
            set(activity, "episodeIndex", 24)
            set(activity, "group", 1)
            MainActivity::class
                .java
                .getDeclaredMethod("showDetail", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(activity, false)
            val root = activity.findViewById<View>(android.R.id.content)
            val rows = texts(root)
            val play = rows.first { it.text == "继续第 25 集" }
            val comments = rows.first { it.text == "评论 · 第 25 集" }
            assertFalse(rows.any { it.text.toString().startsWith("选集 · 共") })
            assertSame(play.parent, comments.parent)
            assertEquals(comments.id, play.nextFocusRightId)
            assertEquals(play.id, comments.nextFocusLeftId)
            assertNotSame(play.parent, rows.first { it.text == "加入本机收藏" }.parent)
            assertEquals(2, rows.first { it.text.toString().startsWith("很长的简介") }.maxLines)
            assertEquals(1, get(activity, "group"))
            val selected = texts(root).first { it.text == "25\n当前" }
            assertTrue(selected.isSelected)
            assertTrue(rows.any { it.text == "跳转集数" })
            assertEquals("detail", get(activity, "screen"))
            val favorite = rows.single { it.text.toString().contains("收藏") }
            val synopsis = rows.single { it.text == "完整简介" }
            assertEquals(synopsis.id, favorite.nextFocusRightId)
            assertEquals(favorite.id, synopsis.nextFocusLeftId)
            favorite.performClick()
            assertTrue(library.favorite(series.id))
            assertEquals("取消本机收藏", favorite.text.toString())
            favorite.performClick()
            assertFalse(library.favorite(series.id))

            // Switch the existing button in place; account actions must not write local favorites.
            set(account, "credentials", AccountCredentials("test-only"))
            set(account, "favorites", FavoriteState(listOf(CloudFavorite(series, 1000)), loaded = true))
            account.onHistoryChanged?.invoke()
            assertEquals("取消账户收藏", favorite.text.toString())
            assertEquals(1, texts(root).count { it.text.toString().contains("收藏") })
            set(account, "favorites", FavoriteState(loading = true))
            account.onHistoryChanged?.invoke()
            favorite.performClick()
            assertFalse(library.favorite(series.id))
            set(account, "credentials", null)
            account.onHistoryChanged?.invoke()
            assertEquals("加入本机收藏", favorite.text.toString())
            favorite.performClick()
            assertTrue(library.favorite(series.id))

            val ranges = texts(root).filter { it.tag?.toString()?.startsWith("episode-group-") == true }
            assertEquals(listOf("1–20", "21–40", "41–60", "61–65"), ranges.map { it.text.toString() })
            assertTrue(ranges[1].isSelected)
            assertFalse(rows.any { it.text == "下一组 ›" || it.text == "‹ 上一组" })
            ranges.last().performClick()
            assertEquals(3, get(activity, "group"))
            val lastRange = root.findViewWithTag<TextView>("episode-group-3")
            assertTrue(lastRange.isSelected)
            assertTrue(lastRange.hasFocus())
            val lastEpisodes = texts(root).filter { it.contentDescription?.toString()?.matches(Regex("第 [0-9]+ 集")) == true }
            assertEquals(listOf("61", "62", "63", "64", "65"), lastEpisodes.map { it.text.toString() })
            assertEquals(lastEpisodes.first().id, lastRange.nextFocusDownId)
            assertEquals(lastRange.id, lastEpisodes.first().nextFocusUpId)
            root.findViewWithTag<View>("episode-group-0").performClick()
            assertEquals(0, get(activity, "group"))
            assertEquals(20, texts(root).count { it.contentDescription?.toString()?.matches(Regex("第 [0-9]+ 集")) == true })

        } finally {
            controller.destroy()
        }
    }

    @Test
    fun settingsSeparatesAccountDataAndUpdatesWithValidFocusLinks() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            val library = get(activity, "library") as Library
            (get(library, "loader") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            (get(get(activity, "cloudAccount")!!, "worker") as ExecutorService)
                .submit {}
                .get(5, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            MainActivity::class
                .java
                .getDeclaredMethod("switchTab", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(activity, 6)
            val root = activity.findViewById<View>(android.R.id.content)
            root.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 960, 540)
            assertEquals("检查更新", (root.findFocus() as TextView).text.toString())
            val updateRoute = texts(root).single { it.text == "更新线路  ·  自动线路" }
            assertEquals(updateRoute.id, root.findFocus().nextFocusDownId)
            assertTrue(updateRoute.requestFocus())
            updateRoute.performClick()
            val routePicker = ShadowDialog.getLatestDialog().window!!.decorView
            val routeLabels = listOf("自动线路，当前已选", "GitHub 直连", "ghfast.top", "gh-proxy.org")
            routeLabels.forEachIndexed { index, label ->
                assertEquals(label, routePicker.findViewWithTag<View>("choice-$index").contentDescription)
            }
            routePicker.findViewWithTag<View>("choice-3").performClick()
            ShadowLooper.idleMainLooper()
            assertEquals("更新线路  ·  gh-proxy.org", updateRoute.text.toString())
            assertTrue(updateRoute.hasFocus())
            root.findViewWithTag<View>("settings-category-1").performClick()
            val quality = texts(root).first { it.text.toString().startsWith("默认清晰度") }
            assertTrue(quality.hasFocus())
            val card = quality.parent as View
            assertEquals(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, card.layoutParams.height)
            val rows = texts(root)
            listOf("检查更新", "播放", "外观与操作", "账户", "关于应用").forEach { title ->
                assertTrue(rows.any { it.text == title })
            }
            val automaticQuality = rows.single { it.text == "自动降低清晰度" }.parent as View
            assertTrue(automaticQuality.isFocusable)
            assertTrue(library.autoQualityDowngrade)
            automaticQuality.performClick()
            assertFalse(library.autoQualityDowngrade)
            assertEquals("自动降低清晰度，关闭，按确定切换", automaticQuality.contentDescription)
            val decoding = rows.single { it.text == "解码方式  ·  硬解优先（自动回退）" }
            assertTrue(decoding.isFocusable)
            assertEquals(VideoDecoderMode.AUTOMATIC, library.videoDecoderMode)
            decoding.performClick()
            ShadowDialog.getLatestDialog().window!!.decorView.findViewWithTag<View>("choice-2").performClick()
            assertEquals(VideoDecoderMode.SOFTWARE_ONLY, library.videoDecoderMode)
            decoding.performClick()
            ShadowDialog.getLatestDialog().window!!.decorView.findViewWithTag<View>("choice-1").performClick()
            assertEquals(VideoDecoderMode.COMPATIBLE_HARDWARE, library.videoDecoderMode)
            assertEquals("解码方式  ·  尝试兼容硬解（HEVC）", decoding.text.toString())
            val danmaku = rows.single { it.text == "弹幕设置" }
            assertTrue(danmaku.requestFocus())
            danmaku.performClick()
            val dialog = ShadowDialog.getLatestDialog()
            val options = texts(dialog.window!!.decorView)
            options.single { it.text == "弹幕：开" }.performClick()
            assertFalse(activity.getSharedPreferences("social", 0).getBoolean("enabled", true))
            options.single { it.text == "关闭" }.performClick()
            ShadowLooper.idleMainLooper()
            assertTrue(danmaku.hasFocus())
            val appearance = root.findViewWithTag<View>("settings-category-2")
            appearance.requestFocus()
            appearance.performClick()
            val startup = texts(root).first { it.text.toString().startsWith("启动页面") }
            assertTrue(texts(root).first { it.text.toString().startsWith("界面主题") }.hasFocus())
            assertEquals(appearance.id, startup.nextFocusLeftId)
            val clock = texts(root).first { it.text.toString().startsWith("播放时钟") }
            clock.requestFocus()
            root.findViewWithTag<View>("settings-category-1").requestFocus()
            assertTrue(texts(root).any { it.text.toString().startsWith("默认清晰度") })
            appearance.requestFocus()
            appearance.performClick()
            assertTrue(texts(root).first { it.text.toString().startsWith("播放时钟") }.hasFocus())
            val switches = mutableListOf<android.widget.Switch>()
            fun findSwitches(view: View) {
                if (view is android.widget.Switch) switches += view
                if (view is ViewGroup) for (i in 0 until view.childCount) findSwitches(view.getChildAt(i))
            }
            findSwitches(root)
            assertTrue(switches.any { (it.parent as View).contentDescription.toString().startsWith("长辈模式") })
            val preview = switches.single { (it.parent as View).contentDescription.toString().startsWith("随心看自动播放") }
            val previous = library.homeAutoplay
            (preview.parent as View).performClick()
            assertEquals(!previous, library.homeAutoplay)
            assertEquals(!previous, preview.isChecked)
            assertFalse(preview.isFocusable)
            root.findViewWithTag<View>("settings-category-3").requestFocus()
            val account = texts(root).first { it.text == "登录与账户管理" }
            assertEquals(root.findViewWithTag<View>("settings-category-3").id, account.nextFocusLeftId)
            assertFalse(texts(root).any { it.text.toString().startsWith("版本与更新") })
            root.findViewWithTag<View>("settings-category-4").requestFocus()
            assertTrue(texts(root).any { it.text == "关于hongguoTV" })
            assertFalse(texts(root).any { it.text == "登录与账户管理" })
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
