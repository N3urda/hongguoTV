// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// TV 主页面入口：协调栏目切换、详情和正式播放；具体界面组件及数据请求由协作对象负责。

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.*
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.media3.common.*
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.ui.PlayerView
import com.hongguotv.core.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import kotlin.math.roundToInt

private const val PLAYBACK_PREPARATION_MILLIS = 20_000L
private const val FIRST_FRAME_STALL_MILLIS = 20_000L
private const val FIRST_FRAME_PROGRESS_WINDOW_MILLIS = 3_000L
private const val RETURN_TO_INTERFACE_SCALE = "return_to_interface_scale"

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MainActivity : Activity() {
    private val bg get() = TvStyle.background
    private val surface get() = TvStyle.surface
    private val accent get() = TvStyle.accent
    private val white get() = TvStyle.text
    private val muted get() = TvStyle.muted
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(3)
    @Suppress("DEPRECATION") // Some older televisions report only FEATURE_TELEVISION.
    private val handset by lazy {
        if (BuildConfig.FORCE_TV_CONTROLS) return@lazy false
        if (BuildConfig.FORCE_PHONE_UI) return@lazy true
        val mode = resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        val features = packageManager
        mode != Configuration.UI_MODE_TYPE_TELEVISION &&
            !features.hasSystemFeature(PackageManager.FEATURE_LEANBACK) &&
            !features.hasSystemFeature(PackageManager.FEATURE_LEANBACK_ONLY) &&
            !features.hasSystemFeature(PackageManager.FEATURE_TELEVISION) &&
            features.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
    }
    private val repository = ContentRepository(playbackSession = PlaybackDeviceSession.shared)
    private val kidsCatalog = KidsCatalogPage(repository)
    private var kidsGrid: ContinuousCatalogView? = null

    private fun setKidsMode(enabled: Boolean) {
        library.kidsMode = enabled
        kidsCatalog.reset()
        if (enabled) phoneConsole.stop() else phoneConsole.resume()
        detailTrail.clear()
        phoneSettingsOpen = !enabled
        favoriteMonitor.stop()
        tvTools.close()
        releasePlayer()
        detail = null
        pendingDetail = null
        collection = null
        tab = if (enabled) 0 else 6
        showCatalog(load = !enabled)
    }

    private var seniorGrid: ContinuousCatalogView? = null
    private var seniorTab = 0
    private var seniorPage = 0
    private val seniorItems = mutableListOf<Series>()
    private var seniorMore = true
    private var seniorPosition: ContinuousCatalogView.Position? = null
    private var seniorHeader: View? = null

    private fun setSeniorMode(enabled: Boolean) {
        library.seniorMode = enabled
        seniorPosition = null
        seniorItems.clear()
        seniorPage = 0
        seniorMore = true
        seniorTab = 0
        if (!enabled) {
            tab = 6
            settingsGroup = 2
        }
        showCatalog()
    }

    private fun showSeniorCatalog() {
        invalidatePage()
        releaseCatalogViews()
        initialCatalogPending = false
        restoreStoppedPage = false
        detailTrail.clear()
        pendingDetail = null
        screen = "senior"
        val body = base()
        val heading = row()
        body.addView(heading)
        val categories = listOf(DramaCategory.REAL, DramaCategory.COMIC, DramaCategory.AI)
        val tabs = categories.map { it.label } + listOf("继续看", "收藏")
        tabs.forEachIndexed { index, label ->
            val entry = addButton(heading, label, index == seniorTab) {
                if (index == seniorTab) seniorGrid?.enter()
                else {
                    seniorTab = index
                    seniorPage = 0
                    seniorItems.clear()
                    seniorMore = true
                    seniorPosition = null
                    showSeniorCatalog()
                }
            }
            entry.textSize = 20f
            if (index == seniorTab) seniorHeader = entry
        }
        addButton(heading, "普通模式") {
            tvTools.confirm("退出长辈模式", "恢复普通首页和完整设置？", currentFocus) { setSeniorMode(false) }
        }.textSize = 18f
        val header = checkNotNull(seniorHeader)
        val category = categories.getOrNull(seniorTab)
        if (category == null) {
            seniorItems.clear()
            seniorItems.addAll(if (seniorTab == 3) library.history().map { it.series } else library.favorites())
            seniorMore = false
        }
        lateinit var browser: ContinuousCatalogView
        fun open(item: Series, resume: Boolean) {
            seniorPosition = browser.capture()
            openDetail(item, resume)
        }
        browser = ContinuousCatalogView(this, 3, header, { item, reusable ->
            val card = reusable as? CatalogPosterCard ?: CatalogPosterCard(this, large = true)
            card.show(item)
            card.title.textSize = 20f
            card.badge.textSize = 17f
            library.progress(item.id)?.let { card.badge.text = "看到第 ${it.episodeIndex + 1} 集" }
            loadCover(card.image, item.cover)
            card
        }, {}, { open(it, true) }, { item, _ -> open(item, false) }, {
            if (category != null) {
                val page = seniorPage + 1
                work({ repository.discover(category, page = page) }, { result ->
                    if (seniorGrid === browser) {
                        seniorPage = page
                        val ids = seniorItems.mapTo(hashSetOf()) { it.id }
                        val added = result.items.filter { ids.add(it.id) }
                        seniorItems.addAll(added)
                        seniorMore = result.hasMore && added.isNotEmpty()
                        browser.append(added, seniorMore)
                    }
                }, { browser.fail(it) })
            }
        })
        seniorGrid = browser
        body.addView(browser, lp(-1, 0).apply { weight = 1f })
        browser.useRemoteNavigation()
        browser.show(seniorItems, seniorMore, seniorPosition)
        body.addView(text("确定播放  ·  长按查看选集  ·  返回键回到分类", 16f, muted))
        if (seniorItems.isEmpty() && seniorMore) browser.requestMore(false)
        if (seniorPosition != null && seniorItems.isNotEmpty()) browser.enter() else header.requestFocus()
    }

    private fun showKidsCatalog(focus: Boolean = false) {
        invalidatePage()
        releaseCatalogViews()
        initialCatalogPending = false
        restoreStoppedPage = false
        screen = "kids"
        val body = base()
        val heading = row()
        heading.addView(text("儿童模式 · 少儿短剧", 22f), lp(0, -2).apply { weight = 1f })
        val exit = addButton(heading, "关闭儿童模式") {
            tvTools.confirm("关闭儿童模式", "关闭后将恢复普通内容。", currentFocus) { setKidsMode(false) }
        }
        body.addView(heading)
        val browser = ContinuousCatalogView(
            this,
            if (widthDp() < 800) 3 else if (widthDp() < 1200) 4 else 6,
            exit,
            { item, recycled ->
                val card = recycled as? CatalogPosterCard ?: CatalogPosterCard(this)
                card.show(item)
                loadCover(card.image, item.cover)
                card
            },
            { _ -> Unit },
            { item -> openDetail(item, false) },
            { item, anchor -> kidsQuickActions(item, anchor) },
            { loadKidsPage() },
        )
        kidsGrid = browser
        body.addView(browser, lp(-1, 0).apply { weight = 1f })
        browser.show(kidsCatalog.items, kidsCatalog.canLoadMore())
        browser.useRemoteNavigation()
        if (kidsCatalog.items.isEmpty()) loadKidsPage()
        if (focus) browser.enter() else exit.requestFocus()
    }

    private fun loadKidsPage() {
        val browser = kidsGrid ?: return
        val request = kidsCatalog.request() ?: return
        work(
            request,
            { result ->
                if (screen == "kids" && kidsGrid === browser) {
                    kidsCatalog.append(result)
                    browser.append(kidsCatalog.items, kidsCatalog.canLoadMore())
                }
            },
            { browser.fail(it) },
        )
    }

    private fun kidsQuickActions(item: Series, anchor: View) {
        tvTools.choose(item.title, listOf("播放", "返回"), anchor, { choice ->
            if (choice == 0) openDetail(item, false)
        }, compact = true)
    }
    private var phoneSettingsOpen = false
    private var phoneFeed: PhoneFeed? = null
    private var phoneFeedRequest: Any? = null
    private val phoneUi by lazy {
        PhoneFrontend(
            this, library, ::loadCover,
            load = { request, done, failed ->
                work({
                    when (request.tab) {
                        PhoneFrontend.Tab.HOME -> repository.home(type = ContentType.SHORT)
                        PhoneFrontend.Tab.DISCOVER -> repository.rankPage(requireNotNull(request.board), request.page)
                        PhoneFrontend.Tab.SEARCH -> repository.searchAll(request.query, request.page)
                        PhoneFrontend.Tab.LIBRARY -> error("本机片库无需联网")
                    }
                }, done, failed)
            },
            loadDiscovery = { selection, cursor, done ->
                work({ repository.filteredDiscovery(selection, cursor) },
                    { done(it, null) }, { done(null, it) })
            },
            open = { series, resume -> openDetail(series, resume) },
            openCloud = { progress -> openDetail(progress.series, resume = true, cloudProgress = progress) },
            openFeed = { startPhoneFeed(DramaCategory.REAL) },
            settings = { phoneSettingsOpen = true; showPhoneCatalog() },
            cloud = cloudAccount,
            loadRelated = { series, done, failed ->
                work({ RelatedWorks.ordered(series, repository.related(series.id)) }, done, failed)
            },
            describeReservation = ::reservationDescription,
            tracking = { anchor -> personal().tracking(anchor) { openDetail(it, resume = true) } },
            preferences = { series, anchor -> personal().preferences(series, anchor) },
        )
    }
    private val phoneCatalog by lazy {
        PhoneControlCatalog(library, cloudAccount) { series, progress ->
            // Save while the old detail still identifies the playing episode.
            saveProgress()
            library.flush()
            releasePlayer()
            tvTools.close()
            openDetail(series, resume = true, cloudProgress = progress, fromPhone = true)
        }
    }
    private val phoneConsole by lazy {
        PhoneConsole(this, tvTools, phoneCatalog, ::phoneControl, searchRepository = repository) { keyword, requestedPage, result ->
            saveProgress()
            releasePlayer()
            library.rememberSearch(keyword, ContentType.SHORT)
            searchDraft = keyword
            query = keyword
            submittedSearch = keyword
            collection = null
            tab = 7
            page = requestedPage
            catalog = result.items
            hasMore = result.hasMore
            catalogFocus = ""
            showCatalog(false)
        }
    }

    private fun phoneControl(body: JSONObject): JSONObject {
        if (!library.isLoaded || library.kidsMode) return JSONObject().put("active", false)
        val action = body.getString("action")
        val active = screen == "player" && detail != null
        if (action == "status") return JSONObject()
            .put("active", active).put("title", if (active) detail?.series?.title.orEmpty() else "")
            .put("episode", if (active) playingEpisodeNumber() else 0)
            .put("episodes", if (active) detail?.episodes?.size ?: 0 else 0)
            .put("position", if (active) currentPosition() else 0)
            .put("duration", if (active) player?.duration?.coerceAtLeast(0) ?: 0 else 0)
            .put("playing", active && player?.isPlaying == true)
            .put("speed", library.playbackSpeed).put("quality", library.maxQuality)
            .put("scope", cloudAccount.historyScope).put("account", cloudAccount.accountLabel)
            .put("signedIn", cloudAccount.signedIn).put("accountStatus", cloudAccount.status)
            .put("message", phoneCatalog.message).put("reservation", phoneCatalog.reservationStatus())
            .put("catalogRevision", phoneCatalog.revision).put("favorite", phoneCatalog.favoriteStatus())
        if (action == "account") {
            tvTools.close()
            cloudAccount.show()
            return JSONObject().put("message", "请在电视完成账户操作")
        }
        if (action == "key") {
            val key = when (body.getString("value")) {
                "up" -> KeyEvent.KEYCODE_DPAD_UP
                "down" -> KeyEvent.KEYCODE_DPAD_DOWN
                "left" -> KeyEvent.KEYCODE_DPAD_LEFT
                "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
                "ok" -> KeyEvent.KEYCODE_DPAD_CENTER
                "back" -> KeyEvent.KEYCODE_BACK
                else -> throw IllegalArgumentException("Unknown key")
            }
            for (event in listOf(KeyEvent(KeyEvent.ACTION_DOWN, key), KeyEvent(KeyEvent.ACTION_UP, key))) {
                if (!tvTools.dispatchPhoneKey(event) && !cloudAccount.dispatchPhoneKey(event)) dispatchKeyEvent(event)
            }
            return JSONObject().put("message", "已发送遥控指令")
        }
        if (!active) return JSONObject().put("error", "请先选择剧目并在电视播放；首页可使用方向遥控")
        when (action) {
            "pause" -> requestPlayback(false)
            "resume" -> requestPlayback(true)
            "previous" -> skipEpisode(-1)
            "next" -> skipEpisode(1)
            "backward", "forward" -> {
                if (!playbackReady) return JSONObject().put("error", "播放器尚未准备完成")
                seekTo(currentPosition() + if (action == "forward") 15000 else -15000)
            }
            "episode" -> {
                val index = body.getInt("value") - 1
                require(index in detail!!.episodes.indices)
                playEpisode(index)
            }
            "speed" -> {
                val speed = body.getDouble("value").toFloat()
                require(speed in PlaybackSpeed.options)
                library.playbackSpeed = speed
                player?.setPlaybackSpeed(speed)
            }
            "quality" -> {
                val quality = body.getInt("value")
                require(quality in PlaybackQuality.options)
                if (library.maxQuality != quality || qualityRecovery.limited(detail?.episodes?.getOrNull(episodeIndex))) {
                    qualityRecovery.clear()
                    library.maxQuality = quality
                    playEpisode(episodeIndex, currentPosition(), player?.playWhenReady ?: requestedAutoplay)
                }
            }
            else -> throw IllegalArgumentException("Unknown command")
        }
        return JSONObject().put("message", "已执行")
    }

    // 榜单专用并行加载通道：最多四榜各自在途、互不取消，与全局单飞 work() 隔离。
    private val rankWorker = Executors.newFixedThreadPool(3)
    private val networkCleanup = Executors.newSingleThreadExecutor()
    private val prefetchWorker = Executors.newSingleThreadExecutor()
    private var prefetchHttp: okhttp3.OkHttpClient? = null
    private var playbackHttp: okhttp3.OkHttpClient? = null

    // 伴机兜底（bytevc2 锁定集）：会话与尝试标记随每次 playEpisode 重置。
    private var relayAttempted = false
    private var relaySessionId: String? = null
    private var relaySlowCount = 0
    private var relaySlowHintShown = false
    private var relaySpeedWatch: Runnable? = null
    private val relayStore by lazy { RelayStore(this) }
    private val relayHttp: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }
    private val preparedNext =
        PreparedSlot<OpenedStream>({ android.os.SystemClock.elapsedRealtime() })
    private val recentPlaybackSources = PlaybackSourceCache()
    private var prefetchJob: java.util.concurrent.Future<*>? = null
    private var prefetchScope: RequestScope? = null

    private data class PendingEpisodePreparation(
        val key: String,
        val ticket: Long,
        val job: java.util.concurrent.Future<*>,
        val scope: RequestScope,
        val http: okhttp3.OkHttpClient,
    )

    private var promotedPreparation: PendingEpisodePreparation? = null
    private var lastPlaybackFailure = ""
    private var lastPlaybackDetail: String? = null
    private var autoRecoveredPlay = false
    private var queuedNext: OpenedStream? = null
    private var queuedHttp: okhttp3.OkHttpClient? = null
    private var queuedEpisode = -1
    private var episodeDuration = 0L
    private var prefetchedFor = ""
    private var readySince = 0L
    private lateinit var artwork: ArtworkLoader
    private var gradualPreloader: GradualPreloader? = null

    private fun startGradualPreloading() {
        if (gradualPreloader != null) return
        val warmer = GradualPreloader(allowed = {
            foreground && library.isLoaded && workJob?.isDone != false &&
                screen == "catalog" && !rankBrowser.isRefreshing(rankBrowser.board) &&
                (homeFeed?.canWarmCatalog() ?: true)
        })
        gradualPreloader = warmer
        fun extra(rows: List<Series>) {
            main.post {
                rows.take(6).forEach { item -> warmer.enqueue("cover:${item.id}") { artwork.warm(item.cover) } }
                rows.take(2).forEach { item -> warmer.enqueue("detail:${item.id}") { repository.warmDetail(item.id) } }
            }
        }
        warmer.enqueue("rank:ALL:1") { extra(repository.warmRankPage(RankBoard.ALL, 1).items) }
        warmer.enqueue("discovery") { extra(repository.warmDiscovery().items) }
        for (page in 2..5) warmer.enqueue("rank:ALL:$page") { repository.warmRankPage(RankBoard.ALL, page) }
        RankBoard.entries.filter { it != RankBoard.ALL }.forEach { board ->
            warmer.enqueue("rank:$board:1") { extra(repository.warmRankPage(board, 1).items) }
        }
        // One page per slot instead of fetching five pages and all covers in a startup burst.
        for (page in 2..5) RankBoard.entries.filter { it != RankBoard.ALL }.forEach { board ->
            warmer.enqueue("rank:$board:$page") { repository.warmRankPage(board, page) }
        }
        warmer.resume()
    }


    private data class DeferredUi(val apply: () -> Unit, val discard: () -> Unit = {})

    private var deferredWork: DeferredUi? = null
    private var initialCatalogPending = true
    private var restoreStoppedPage = false
    private var pendingDetail: Series? = null
    // 仅在当前详情中保留云端续播信息，并按账号会话隔离，不预先导入本机历史。
    private var detailCloudProgress: CloudProgress? = null
    private var detailCloudScope = -1
    private var seasonGeneration = 0
    private var seasonBanner: TextView? = null
    private var nextSeasonWork: RelatedWork? = null
    private var seasonSuppressed = false
    // 下一部：来自红果相关剧单的首个可播剧集，预取后供菜单与自动连播共用。
    private var nextSeriesCandidate: Series? = null
    private var nextSeriesFor: String? = null
    private var nextSeriesScope: RequestScope? = null
    private var nextSeriesResolved = false
    private var suppressedNextSeriesId: String? = null
    private var retryNextSeriesAt = 0L
    private var seasonPending = false
    private var seasonScope: RequestScope? = null
    private var waitingForSeason = false
    private var detailAutoplay = true
    private var libraryLoadError: Throwable? = null
    private var workScope: RequestScope? = null
    private var workJob: java.util.concurrent.Future<*>? = null
    private var playerListener: Player.Listener? = null
    private lateinit var playbackTitle: TextView
    private var homePlayback = false
    private var directPlayback = false
    private var phonePlayback = false
    private var collection: String? = null
    private var hotContentType = ContentType.COMIC
    private var collectionReturn: CatalogState? = null
    private var collectionFocus = ""
    private var collectionBack: View? = null
    private val pageSize = 20
    private var continuousCatalog: ContinuousCatalogView? = null
    private val continuousPositions = linkedMapOf<String, ContinuousCatalogView.Position>()
    private var continuousKey = ""
    private var catalogScroll: ScrollView? = null
    private var catalogBody: LinearLayout? = null
    private var homePosition: HomeScreen.Position? = null
    private var catalogPageKey = ""
    private val scrollPositions = mutableMapOf<String, Int>()
    private val catalogCards = linkedMapOf<String, View>()
    private val cardImages = linkedMapOf<String, Pair<ImageView, String>>()
    private var prefetchAttemptAt = 0L
    private var prefetchAttempts = 0
    private val homeFeedState = DramaFeedState()
    private var homeFeed: HomeFeedScreen? = null
    private var catalogShell: CatalogShell? = null
    private var homeFeedIdentity = ""
    private var homeScreen: HomeScreen? = null
    private var selectionPreview: SeriesPreview? = null
    private var homeFromCache = false
    private var homeUpdateCount = 0
    private var launchStarted = android.os.SystemClock.elapsedRealtime()
    private val activityStarted = launchStarted
    private var homeContentLogged = false
    private lateinit var library: Library
    private var searchDraft: String? = null
    private var searchSuggestions: SearchSuggestionsView? = null
    private var searchEditState: TvSearchPanel.EditState? = null
    private var tvSearchPanel: TvSearchPanel? = null
    private var submittedSearch: String? = null
    private val discoveryBrowser = DiscoveryBrowserState()
    private var discoveryScreen: DiscoveryScreen? = null
    private var rankingScreen: RankingScreen? = null
    private lateinit var tvTools: TvTools
    private lateinit var updater: AppUpdater

    private data class DetailVisit(
        val detail: Detail,
        val episode: Int,
        val group: Int,
        val cloudProgress: CloudProgress?,
        val cloudScope: Int,
    )

    private val detailTrail = java.util.ArrayDeque<DetailVisit>()
    private var relatedSection: RelatedWorksView? = null
    private var producerDialog: ProducerWorksDialog? = null
    private var accountFavoriteButton: TextView? = null
    private var reservationOnline = true
    private val reservationFilters = mutableListOf<View>()
    private var accountHistoryScope = 0
    private lateinit var cloudAccount: AccountController
    private lateinit var mediaSession: TvMediaSession
    private val sleepTimer = SleepTimer { android.os.SystemClock.elapsedRealtime() }
    private var sleepStopped = false
    private var playerView: PlayerView? = null
    private val bufferingIndicator = PlaybackBufferingIndicator(main) { visible ->
        playerView?.setShowBuffering(if (visible) PlayerView.SHOW_BUFFERING_ALWAYS else PlayerView.SHOW_BUFFERING_NEVER)
    }
    private val social by lazy {
        TvSocial(
            this,
            { player },
            {
                if (screen == "player" || screen == "detail")
                    detail?.let { data ->
                        data.episodes.getOrNull(episodeIndex)?.let { data.series.id to it }
                    }
                else null
            },
        )
    }
    private lateinit var favoriteMonitor: FavoriteMonitor
    private val favoriteBadges = mutableMapOf<String, TextView>()
    private var favoriteStatus: TextView? = null
    private var favoriteCheck: TextView? = null
    private var homeUpdates: TextView? = null
    private val resumeCards = mutableListOf<View>()
    private var episodePanel: EpisodePanel? = null
    private val recovery = RecoveryBudget()
    private var retryPending = false
    private var autoRecovery = false
    private var recoveryScheduledAt = 0L
    private var recoveryDelayMillis = 0L

    /**
     * 恢复等待期的逐秒倒计时（issue #41 后续）：慢段单次等待最长 105 秒，静态文案看起来像死机。
     * 只按剩余毫秒刷新文本，调度权仍在 scheduleRecovery/retryRunnable；remaining 归零即停，
     * 由 retryRunnable 接管。
     */
    private val recoveryCountdown =
        object : Runnable {
            override fun run() {
                if (!retryPending) return
                val remaining =
                    recoveryScheduledAt + recoveryDelayMillis - android.os.SystemClock.uptimeMillis()
                if (remaining <= 0) return
                showRecoveryStatus(remaining)
                main.postDelayed(this, 1000)
            }
        }
    private var startPosition = 0L
    private var retryPosition = 0L
    private var requestedAutoplay = true
    private var waitingForFirstFrame = false
    private var firstFrameWaitSince: Long? = null
    private var firstFrameBufferedPosition = 0L
    private var firstFrameRetried = false
    private data class FirstFrameProgress(
        val counters: DecoderCounters?,
        val frames: Int,
        val videoFrameSequence: Long,
        val positionMs: Long,
        val sampledAt: Long,
    )
    private var firstFrameProgress: FirstFrameProgress? = null
    private var hideAutoplayOverlay = false
    private var recoveryDisplayActive = false
    private var allowSlowRecovery = false
    private var waitForEmptyPlaybackModels = false
    private val slowRecoveryAllowed get() = allowSlowRecovery || waitForEmptyPlaybackModels
    private var playbackPreparationUntil = 0L
    private var waitingForPlaybackNetwork = false
    private var recoveryAction: TextView? = null
    private var retryAutoplay = true
    private var foreground = false
    private lateinit var connectivity: ConnectivityManager
    private var networkRegistered = false
    private val networkCallback =
        object : ConnectivityManager.NetworkCallback() {
            private var wasOffline = false
            private fun changed() {
                main.post {
                    val online = networkAvailable()
                    if (wasOffline && online) PlaybackDeviceSession.shared.resetRoutes(clear = false)
                    wasOffline = !online
                    phoneConsole.networkChanged()
                    if (connectivity.isActiveNetworkMetered || !networkAvailable()) cancelPrefetch()
                    if (foreground && screen == "player" && playError && autoRecovery)
                        scheduleRecovery()
                }
            }

            override fun onAvailable(network: Network) {
                changed()
            }

            override fun onLost(network: Network) {
                changed()
            }

            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: NetworkCapabilities,
            ) {
                changed()
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                changed()
            }
        }
    private val retryRunnable = Runnable {
        retryPending = false
        if (foreground && screen == "player" && playError && autoRecovery) {
            if (!networkAvailable()) scheduleRecovery()
            else if (!slowRecoveryAllowed && android.os.SystemClock.elapsedRealtime() >= playbackPreparationUntil) scheduleRecovery()
            else if (recovery.consume()) {
                android.util.Log.i(
                    "HongguoTV",
                    "Automatic playback recovery ${recovery.attempts}/${recovery.total} at ${retryPosition}ms",
                )
                autoRecoveredPlay = true
                playEpisode(episodeIndex, retryPosition, retryAutoplay, recovering = true)
            }
        }
    }
    private lateinit var root: FrameLayout
    private var generation = 0
    private var screen = "catalog"
        set(value) {
            if (field == value) return
            field = value
            applyPlaybackOrientation()
        }
    private var tab = 0
    private var startupApplied = false
    private var changingInterfaceScale = false
    private var restoreInterfaceScaleFocus = false
    private var settingsAccountStatus: TextView? = null
    private var settingsGroup = 0
    private val settingsPositions = IntArray(5)
    private var settingsSidebar = emptyList<View>()
    private var settingsRows = emptyList<View>()
    private var page = 1
    private var query = ""
    private var catalog = emptyList<Series>()
    private var hasMore = false
    private var catalogFocus = ""

    private data class CatalogState(
        val page: Int,
        val items: List<Series>,
        val hasMore: Boolean,
        val ranking: ComicRanking?,
    )

    private val rankBrowser = RankBrowserState()
    private var ranking: ComicRanking? = null
    private var rankRefresh: View? = null
    private var rankSubtitle: TextView? = null
    private val tabState = mutableMapOf<Int, CatalogState>()
    private val tabFocus = mutableMapOf<Int, String>()
    private val nav = mutableListOf<View>()
    private val typeButtons = mutableMapOf<ContentType, View>()
    private var searchInput: View? = null
    private var searchButton: View? = null
    private val searchActions = mutableListOf<View>()
    private var historyManage: View? = null
    private var detail: Detail? = null
        set(value) { field = value; offlinePlaybackEpisode = 0 }
    private var episodeIndex = 0
    private var group = 0
    private var synopsisExpanded = false
    private var player: ExoPlayer? = null
    private var playerDiagnostics: PlaybackDiagnostics? = null
    private val playbackSafety by lazy { PlaybackSafetyPolicy.from(this) { library.autoQualityDowngrade } }
    private val decoderRecovery = PlaybackDecoderRecovery()
    private val qualityRecovery = PlaybackQualityRecovery { library.autoQualityDowngrade }
    private fun decoderMode(id: String?) = decoderRecovery.mode(id, library.videoDecoderMode)
    private fun requestedPlaybackQuality(id: String?) =
        playbackSafety.maxQuality(library.maxQuality, decoderMode(id) == VideoDecoderMode.SOFTWARE_ONLY)
    private fun playbackMaxQuality(id: String? = null) = qualityRecovery.maximum(id, requestedPlaybackQuality(id))
    private fun decoderScope(id: String) = "$id/${decoderMode(id).name}"
    private var video: RemoteVideo? = null
    private var playbackEpisodeId = ""
    private var playingLocal = false
    @Volatile private var bypassCache: String? = null
    private var networkReduced = false

    private fun playableCache(id: String) = if (id == bypassCache) null else offline.file(id)

    private fun resetEpisodeRecovery() {
        bypassCache = null
        networkReduced = false
        lastPlaybackFailure = ""
        lastPlaybackDetail = null
    }

    // 断网续播时详情页不可用，只能从下载元数据还原真实集数。
    private var offlinePlaybackEpisode = 0
    private val offline by lazy { OfflineDownloads.shared(applicationContext, repository.http) }
    private var playbackReady = false
    private var pausedForLifecycle = false
    private lateinit var hud: LinearLayout
    private var seekHint: TextView? = null
    private var persistentBar: ProgressBar? = null
    private lateinit var playbackText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var controls: LinearLayout
    private var panel = false
    private var touchControls = false
    private var touchSeekBar: SeekBar? = null
    private var touchExit: TextView? = null
    private var remotePlaybackGuide: TextView? = null
    private var touchSeekMediaId: String? = null
    // Consume the entire shortcut press, even when ACTION_DOWN opens a focusable panel.
    private val playerShortcutKeys = mutableSetOf<Int>()
    private data class PlayerBackPress(val downTime: Long, val deviceId: Int, val source: Int)
    private var playerBackPress: PlayerBackPress? = null
    private var pendingEpisodeTarget: Int? = null
    private var pendingEpisodeSwitch: Runnable? = null
    private var automaticEpisodeFrom = -1
    private var automaticEpisodeAt = -1L

    private fun cancelEpisodeSwitch() {
        pendingEpisodeSwitch?.let(main::removeCallbacks)
        pendingEpisodeSwitch = null
        pendingEpisodeTarget = null
    }

    private fun playerModalOpen() =
        tvTools.showing || relayDialog != null || social.showing

    private fun playerControlsOpen() =
        panel || playError || recoveryDisplayActive ||
            (controls.visibility == View.VISIBLE && controls.childCount > 0)

    private var playbackStatus: LinearLayout? = null
    private var playbackClock: TextClock? = null
    private var playbackNetworkSpeed: TextView? = null
    private val networkSpeed = PlaybackNetworkSpeed()
    private var transportPlay: TextView? = null
    private var sleepButton: TextView? = null
    private var relayDialog: AlertDialog? = null
    private var pendingSeek: Long? = null
    private var playError = false
    private var lastSaved = 0L
    private var quality = ""
    private var attemptedQuality = 0
    private var currentTrack: VideoTracks.Track? = null
    private var currentRendition: Rendition? = null
    private var currentTiers: List<Rendition> = emptyList()
    private var autoDowngrades = 0
    private val stallGuard = PlaybackStallGuard()
    private var lastPlaybackDiagnosticAt = 0L
    private val tick =
        object : Runnable {
            override fun run() {
                if (!foreground || isDestroyed) return
                if (screen == "player") {
                    if (sleepTimer.poll()) stopForSleep()
                    updateClock()
                    if (hud.visibility == View.VISIBLE || library.alwaysShowProgress) updatePlaybackText()
                    maybePrefetch()
                    maybePrepareSeason()
                    maybePrepareSeries()
                    updateSeasonBanner()
                    val now = android.os.SystemClock.elapsedRealtime()
                    updatePlaybackNetworkSpeed(now)
                    if (android.util.Log.isLoggable("HGPlayback", android.util.Log.DEBUG) && now - lastPlaybackDiagnosticAt >= 1000) {
                        player?.let { p ->
                            val video = p.videoDecoderCounters?.also { it.ensureUpdated() }
                            val audio = p.audioDecoderCounters?.also { it.ensureUpdated() }
                            android.util.Log.d("HGPlayback",
                                "tMs=$now dropped=${video?.droppedBufferCount} skipped=${video?.skippedOutputBufferCount}" +
                                    " size=${p.videoSize.width}x${p.videoSize.height} state=${p.playbackState} playing=${p.isPlaying}" +
                                    " suppressed=${p.playbackSuppressionReason} position=${p.currentPosition} buffered=${p.totalBufferedDuration}" +
                                    " audio=${audio?.renderedOutputBufferCount} audioQueued=${audio?.queuedInputBufferCount}" +
                                    " audioMime=${p.audioFormat?.sampleMimeType} audioRate=${p.audioFormat?.sampleRate}" +
                                    " audioChannels=${p.audioFormat?.channelCount} video=${video?.renderedOutputBufferCount}")
                        }
                        lastPlaybackDiagnosticAt = now
                    }
                    player?.let { p ->
                        val counters = p.videoDecoderCounters?.also { it.ensureUpdated() }
                        val videoFrameSequence = playerDiagnostics?.videoFrameSequence ?: 0L
                        if (recoverStalledFirstFrame(p, now, counters, videoFrameSequence)) return@let
                        if (recoverStalledBuffering(p, now)) return@let
                        if (stallGuard.offer(
                            episodeId = detail?.episodes?.getOrNull(episodeIndex).orEmpty(),
                            now = now,
                            frames = counters?.renderedOutputBufferCount,
                            videoFrameSequence = videoFrameSequence,
                            eligible = playbackReady && !waitingForFirstFrame && !playError &&
                                pendingSeek == null && p.isPlaying && root.hasWindowFocus() &&
                                p.playbackState == Player.STATE_READY && p.totalBufferedDuration >= 5000,
                        )) {
                            playerFailure(PlaybackException(
                                "视频解码停滞，正在尝试兼容恢复", null,
                                PlaybackException.ERROR_CODE_DECODING_FAILED,
                            ))
                        }
                    }
                    if (!waitingForFirstFrame && player?.isPlaying == true && now - lastSaved > 5000) {
                        saveProgress()
                        lastSaved = now
                    }
                }
                if (screen != "player") stallGuard.suspendObservation()
                main.postDelayed(this, 1000)
            }
        }
    private val hideHud = Runnable {
        if (screen == "player" && player?.isPlaying == true && !playerControlsOpen() && !playerModalOpen() && !waitingForFirstFrame && root.hasWindowFocus())
            hidePlaybackOverlay()
    }
    private val seekRunnable = Runnable {
        pendingSeek?.let { player?.seekTo(it) }
        pendingSeek = null
    }

    private fun dp(value: Number) = (value.toFloat() * resources.displayMetrics.density).toInt()

    private fun widthDp() = resources.displayMetrics.widthPixels / resources.displayMetrics.density

    private fun lp(
        w: Int = LinearLayout.LayoutParams.MATCH_PARENT,
        h: Int = LinearLayout.LayoutParams.WRAP_CONTENT,
    ) = LinearLayout.LayoutParams(w, h)

    private fun rounded(color: Int, border: Int = Color.TRANSPARENT) =
        TvStyle.shape(this, color, border)

    private fun text(value: String, size: Float = 16f, color: Int = white) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            includeFontPadding = false
        }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun row() =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

    private fun focusStyle(view: View, selected: Boolean = false) {
        view.id = View.generateViewId()
        view.isSelected = selected
        view.isFocusable = true
        // Touch should activate the control immediately; D-pad navigation still takes focus.
        view.isFocusableInTouchMode = false
        fun paint(focused: Boolean) {
            view.background = TvStyle.card(this, focused, selected)
        }
        paint(false)
        view.setOnFocusChangeListener { _, focused -> paint(focused) }
    }

    // 统一创建可点击的文字按钮；将界面样式、焦点效果与业务回调连接起来。
    private fun button(label: String, selected: Boolean = false, onClick: () -> Unit): TextView =
        text(label, 15f).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            minHeight = dp(42)
            if (selected) setTextColor(accent)
            focusStyle(this, selected)
            setOnClickListener { onClick() }
        }

    private fun addButton(
        parent: LinearLayout,
        label: String,
        selected: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        val view = button(label, selected, onClick)
        parent.addView(
            view,
            lp().apply {
                width = LinearLayout.LayoutParams.WRAP_CONTENT
                rightMargin = dp(8)
            },
        )
        return view
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(InterfaceScale.wrap(newBase))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (changingInterfaceScale) outState.putBoolean(RETURN_TO_INTERFACE_SCALE, true)
    }

    // 启动入口：创建根容器，初始化账户、更新和媒体控制，再异步读取本机记录。
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state?.getBoolean(RETURN_TO_INTERFACE_SCALE) == true) {
            tab = 6
            settingsGroup = 2
            startupApplied = true
            restoreInterfaceScaleFocus = true
        }
        NativePlaybackProvider.configure(filesDir)
        TvStyle.load(this)
        ContentRepository.deviceStore = PreferencesPlayerDeviceStore(
            getSharedPreferences("native-player-device", MODE_PRIVATE)
        )
        if (handset) requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        setViewingSystemBars(immersive = !handset)
        library = Library(this)
        artwork = ArtworkLoader(this)
        tvTools = TvTools(this, touch = handset)
        root = FrameLayout(this).apply { background = TvVisual.backdrop(this@MainActivity) }
        root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) applyVideoRotation()
        }
        setContentView(root)
        CodecCapabilities.init(this)
        CodecCapabilities.logDeviceCapabilities()
        cloudAccount =
            AccountController(this) { remote ->
                openDetail(remote.series, true, cloudProgress = remote)
            }
        cloudAccount.onHistoryChanged = {
            if (handset) phoneUi.refreshAccount()
            settingsAccountStatus?.text = accountSettingsLabel()
            if (homeFeedIdentity != cloudAccount.recommendationIdentity) {
                homeFeedState.refresh(resetRecommendations = true)
                homeFeedIdentity = cloudAccount.recommendationIdentity
                if (homeFeed != null || (screen == "catalog" && tab == 8 && library.isLoaded)) showCatalog()
            }
            homeFeed?.refreshAccountLabel()
            relatedSection?.refreshLabels()
            detail?.series?.let {
                accountFavoriteButton?.text = detailFavoriteLabel(it.id)
            }
            if (
                screen == "detail" &&
                    relatedSection != null &&
                    cloudAccount.signedIn &&
                    cloudAccount.reservationState(false).message == "尚未读取预约记录"
            )
                cloudAccount.refreshReservations()
            if (accountHistoryScope != cloudAccount.historyScope) {
                accountHistoryScope = cloudAccount.historyScope
                listOf(3, 4, 5).forEach {
                    tabState.remove(it)
                    tabFocus.remove(it)
                }
                if (accountCatalog()) {
                    page = 1
                    catalogFocus = ""
                }
            }
            if (screen == "catalog" && accountCatalog() && library.isLoaded) {
                val focusNav = nav.any { it.hasFocus() }
                val focusManage = historyManage?.hasFocus() == true
                showCatalog(focusNav = focusNav)
                if (focusManage) historyManage?.requestFocus()
                if (cloudAccount.signedIn) {
                    if (
                        tab == 5 &&
                            cloudAccount.reservationState(reservationOnline).message == "尚未读取预约记录"
                    )
                        cloudAccount.refreshReservations()
                    if (isFavorites() && cloudAccount.favoriteState().message == "尚未读取账户收藏")
                        cloudAccount.refreshFavorites()
                }
            }
        }
        updater =
            AppUpdater(this) {
                foreground &&
                    library.isLoaded &&
                    screen == "catalog" &&
                    homeFeed == null &&
                    !tvTools.showing &&
                    !cloudAccount.showing
            }
        connectivity = NetworkCompat.manager(this)
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 24)
                connectivity.registerDefaultNetworkCallback(networkCallback)
            else
                connectivity.registerNetworkCallback(
                    android.net.NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(),
                    networkCallback,
                )
            networkRegistered = true
        }
        favoriteMonitor = FavoriteMonitor(library, repository) { refreshFavoriteLabels() }
        mediaSession =
            TvMediaSession(
                this,
                { if (foreground && screen == "player") requestPlayback(true) },
                { if (foreground && screen == "player") requestPlayback(false) },
                { position -> if (foreground && screen == "player") seekTo(position) },
                { direction -> skipEpisode(direction) },
                { if (foreground && screen == "player") returnToDetail() },
            )
        message(base(), "正在读取本机记录…")
        loadLibrary()
    }

    private fun showLibraryError(problem: Throwable) {
        val body = base()
        error(body, problem) {
            message(base(), "正在读取本机记录…")
            loadLibrary()
        }
    }

    // 本机记录加载成功后才展示内容；失败时保留错误并在前台提供重试入口。
    private fun loadLibrary() {
        libraryLoadError = null
        library.loadAsync(
            onFailure = { problem ->
                if (!isDestroyed) {
                    libraryLoadError = problem
                    if (foreground) showLibraryError(problem)
                }
            }
        ) {
            if (!isDestroyed && !startupApplied) {
                tab = library.initialTab()
                if (handset) {
                    phoneUi.start(tab)
                    phoneSettingsOpen = tab == 6
                }
                startupApplied = true
            }
            if (!isDestroyed && foreground) {
                showCatalog(load = true)
                refreshAccountSection()
                if (!library.kidsMode) {
                    phoneConsole.resume()
                    favoriteMonitor.check()
                }
            }
        }
    }

    // 创建页面公共容器；清除旧视图后设置边距，可按需添加标题和返回按钮。
    private fun base(title: String? = null): LinearLayout {
        catalogShell = null
        root.removeAllViews()
        root.background = TvVisual.backdrop(this)
        val container = column()
        val horizontal = dp(widthDp() * .05f)
        val vertical = (resources.displayMetrics.heightPixels * .05f).toInt()
        container.setPadding(horizontal, vertical, horizontal, vertical)
        root.addView(container, FrameLayout.LayoutParams(-1, -1))
        if (title != null) {
            val heading = row()
            addButton(heading, "‹ 返回") { goBack() }
            heading.addView(
                text(title, 22f).apply { setTypeface(null, Typeface.BOLD) },
                lp(0, dp(44)).apply { weight = 1f },
            )
            container.addView(heading)
        }
        return container
    }

    private fun loadCover(view: ImageView, url: String) {
        var ancestor: View? = view
        var focused = false
        while (ancestor != null && ancestor !== root) {
            if (ancestor.isFocused) {
                focused = true
                break
            }
            ancestor = ancestor.parent as? View
        }
        artwork.load(
            view,
            url,
            if (focused) ArtworkLoader.PRIORITY_FOCUSED else ArtworkLoader.PRIORITY_VISIBLE,
        )
    }

    private fun cancelWork() {
        phoneFeedRequest = null
        deferredWork?.discard?.invoke()
        deferredWork = null
        workScope?.cancel()
        workScope = null
        workJob?.cancel(true)
        workJob = null
        cancelPromotedPreparation()
        (io as? java.util.concurrent.ThreadPoolExecutor)?.purge()
    }

    private fun invalidatePage() {
        cancelEpisodeSwitch()
        cancelNextSeason()
        playerBackPress = null
        generation++
        cancelWork()
        artwork.cancelPage()
    }

    private fun releaseCatalogViews() {
        seniorGrid?.close()
        seniorGrid = null
        seniorHeader = null
        kidsGrid?.close()
        kidsGrid = null
        producerDialog?.close()
        producerDialog = null
        settingsAccountStatus = null
        settingsSidebar = emptyList()
        settingsRows = emptyList()
        searchSuggestions?.close()
        searchSuggestions = null
        tvSearchPanel = null
        discoveryScreen?.close()
        discoveryScreen = null
        rankingScreen?.close()
        rankingScreen = null
        continuousCatalog?.let { view ->
            view.capture()?.let { continuousPositions[continuousKey] = it }
            view.close()
        }
        continuousCatalog = null
        while (continuousPositions.size > 20) continuousPositions.remove(
            continuousPositions.keys.first()
        )
        val closingFeed = homeFeed
        homeFeed = null
        closingFeed?.close()
        relatedSection = null
        accountFavoriteButton = null
        homeScreen?.let {
            homePosition = it.capturePosition()
        }
        catalogScroll?.let { scrollPositions[catalogPageKey] = it.scrollY }
        catalogBody = null
        homeScreen = null
        selectionPreview = null
        catalogScroll = null
        nav.clear()
        typeButtons.clear()
        searchInput = null
        searchButton = null
        searchActions.clear()
        historyManage = null
        rankRefresh = null
        rankSubtitle = null
        collectionBack = null
        favoriteBadges.clear()
        favoriteStatus = null
        favoriteCheck = null
        homeUpdates = null
        resumeCards.clear()
        catalogCards.clear()
        cardImages.clear()
    }

    // 后台执行耗时任务；回到主线程前校验页面代次，避免旧请求覆盖新页面。
    private fun <T> work(action: () -> T, done: (T) -> Unit, failed: (Throwable) -> Unit) {
        cancelWork()
        val ticket = generation
        val scope = RequestScope()
        workScope = scope
        workJob =
            io.submit {
                try {
                    val result = scope.run(action)
                    main.post {
                        val discard = {
                            if (result is java.io.Closeable) result.close()
                            Unit
                        }
                        if (isDestroyed || generation != ticket) discard()
                        else if (foreground) done(result)
                        else {
                            deferredWork?.discard?.invoke()
                            deferredWork = DeferredUi({ done(result) }, discard)
                        }
                    }
                } catch (e: Exception) {
                    main.post {
                        if (!isDestroyed && generation == ticket) {
                            if (foreground) failed(e) else deferredWork = DeferredUi({ failed(e) })
                        }
                    }
                }
            }
    }

    private fun message(parent: LinearLayout, label: String) {
        parent.addView(text(label, 17f, muted).apply { setPadding(0, dp(28), 0, dp(18)) })
    }

    private fun error(parent: LinearLayout, problem: Throwable, retry: () -> Unit) {
        if (problem is EpisodeDirectoryUnavailableException) {
            message(parent, "完整分集暂不可用")
            parent.addView(text(problem.message.orEmpty(), 13f, muted))
            addButton(parent, "返回选剧", onClick = ::goBack).requestFocus()
            return
        }
        message(parent, "暂时无法加载，请稍后重试。")
        val detail = networkFailureReason(problem)
            ?: problem.message.orEmpty().replace(Regex("https?://\\S+"), "[地址]").take(160)
        if (detail.isNotBlank()) parent.addView(text(detail, 13f, muted))
        addButton(parent, "重试", onClick = retry).requestFocus()
    }

    // 导航按钮的点击入口：记录当前栏目状态，再切换到目标栏目。
    private fun switchTab(next: Int) {
        val keepNavigationFocus = nav.any { it.hasFocus() }
        if (tab == 7) {
            saveSearchDraft()
            continuousCatalog?.capture()?.let { catalogFocus = it.id }
        }
        leaveCollection()
        tabState[tab] = CatalogState(page, catalog, hasMore, ranking)
        tabFocus[tab] = catalogFocus
        if (next == 6) { settingsGroup = 0; settingsPositions[0] = 0 }
        tab = next
        val saved = tabState[next]
        page = saved?.page ?: 1
        catalog = saved?.items ?: emptyList()
        hasMore = saved?.hasMore ?: false
        ranking = saved?.ranking
        catalogFocus = tabFocus[next].orEmpty()
        showCatalog(load = ((next <= 2 || next == 7 && query.isNotBlank()) && catalog.isEmpty()), focusNav = keepNavigationFocus && next != 7 && next != 6)
        if (next == 7) tvSearchPanel?.entry()?.requestFocus()
        refreshAccountSection()
    }

    private fun switchContentType(type: ContentType) {
        if (hotContentType == type) return
        hotContentType = type
        collection = "hotMore"
        page = 1
        catalog = emptyList()
        hasMore = false
        ranking = null
        catalogFocus = ""
        showCatalog(load = true, focusType = true)
    }

    private fun leaveCollection() {
        if (collection == null) return
        collection = null
        collectionReturn?.let {
            page = it.page
            catalog = it.items
            hasMore = it.hasMore
            ranking = it.ranking
        }
        catalogFocus = collectionFocus
        collectionReturn = null
    }

    private fun showMoreHot() {
        if (collectionReturn == null) {
            collectionReturn = CatalogState(page, catalog, hasMore, ranking)
            collectionFocus = homeScreen?.capturePosition()?.focus ?: catalogFocus
        }
        collection = "hotMore"
        hotContentType = ContentType.COMIC
        page = 2
        catalogFocus = ""
        showCatalog(true)
    }

    private fun showCollection(kind: String) {
        collectionReturn = CatalogState(page, catalog, hasMore, ranking)
        collectionFocus = homeScreen?.capturePosition()?.focus ?: catalogFocus
        collection = kind
        if (kind == "hot") hotContentType = ContentType.COMIC
        page = 1
        catalogFocus = ""
        showCatalog()
    }



    private fun isHistory() = tab == 4

    private fun isFavorites() = tab == 3

    private fun accountCatalog() = isHistory() || isFavorites() || tab == 5

    private fun refreshAccountSection() {
        if (!cloudAccount.signedIn) return
        if (isHistory()) cloudAccount.refreshHistory()
        if (isFavorites()) {
            cloudAccount.refreshFavorites()
            cloudAccount.refreshHistory()
        }
        if (tab == 5) {
            cloudAccount.refreshReservations()
            cloudAccount.refreshHistory()
        }
    }

    private fun mergedCloudProgress(id: String): CloudProgress? {
        val cloud = cloudAccount.progress(id) ?: return null
        val local = library.progress(id)
        return cloud.takeIf { local == null || it.updatedAt > local.updatedAt }
    }

    // 合并片单的卡片、预览与续播统一使用较新的观看进度。
    private fun collectionEpisodeTotal(series: Series): Int {
        val remote = isFavorites() || isHistory() || tab == 5
        val cloud = if (tab == 5) cloudAccount.progress(series.id) else if (remote) mergedCloudProgress(series.id) else null
        val local = if (tab != 5) library.progress(series.id) else null
        val update = if (tab != 5) library.favoriteUpdate(series.id) else null
        return maxOf(
                EpisodeSummary.total(series.badge),
                EpisodeSummary.total(cloud?.series?.badge.orEmpty()),
                EpisodeSummary.total(local?.series?.badge.orEmpty()),
                cloud?.episodeCount ?: 0,
                update?.total ?: 0,
            )
    }

    private fun collectionPreviewSeries(series: Series): Series {
        if (tab !in 3..5 || (tab == 5 && !reservationOnline)) return series
        val total = collectionEpisodeTotal(series)
        return if (total > 0) series.copy(badge = "共 $total 集") else series
    }

    private fun collectionEpisodeLabel(series: Series): String {
        val remote = isFavorites() || isHistory() || tab == 5
        val cloud = if (tab == 5) cloudAccount.progress(series.id) else if (remote) mergedCloudProgress(series.id) else null
        val local = if (tab != 5) library.progress(series.id) else null
        val update = if (tab != 5) library.favoriteUpdate(series.id) else null
        return EpisodeSummary.label(
            collectionEpisodeTotal(series),
            cloud?.episodeIndex ?: local?.episodeIndex,
            account = cloud != null,
            ready = cloudAccount.historyReady,
            loading = cloudAccount.historyLoading,
            markedWatched = cloud == null && library.watched(series.id),
            pending = tab == 5 && !reservationOnline,
            added = update?.added ?: 0,
        )
    }

    private fun localCatalog() = tab in 3..5 || (collection != null && collection != "hotMore")

    private fun localItems(): List<Series> =
        when (collection) {
            "hot" -> collectionReturn?.items.orEmpty().filterNot { it.id in library.hidden() }
            "later" -> library.later()
            "updates" ->
                library.favorites().filter { (library.favoriteUpdate(it.id)?.added ?: 0) > 0 }
            "resume" ->
                library.history().filterNot { library.watched(it.series.id) }.map { it.series }
            else ->
                when {
                isFavorites() -> (library.favorites() + cloudAccount.favoriteState().rows.map { it.series }).distinctBy { it.id }
                isHistory() -> (library.history().map { it.series to it.updatedAt } +
                    cloudAccount.historyRows().map { it.series to it.updatedAt })
                    .sortedByDescending { it.second }.distinctBy { it.first.id }.map { it.first }
                    tab == 5 ->
                        cloudAccount.reservationState(reservationOnline).rows.map { it.series }
                    else -> library.history().map { it.series }
                }
        }

    // 内容页总入口：复用顶部导航，只替换当前栏目的内容。
    private fun setViewingSystemBars(immersive: Boolean) {
        window.decorView.systemUiVisibility = if (immersive)
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        else 0
    }

    private fun startPhoneFeed(category: DramaCategory) {
        if (phoneFeedRequest != null) return
        if (screen == "phone") phoneUi.rememberPosition()
        val requested = PhoneFeed(category)
        if (screen != "player") phoneFeed = requested
        movePhoneFeed(0, requested)
    }

    private fun movePhoneFeed(direction: Int, requested: PhoneFeed? = null) {
        val active = phoneFeed ?: return
        val feed = requested ?: active
        if (phoneFeedRequest != null || direction < 0 && !feed.hasPrevious ||
            direction > 0 && !feed.hasNext) return
        if (screen == "player" && !playbackReady && !playError) return
        val ticket = Any()
        var initialBody: LinearLayout? = null
        if (screen != "player") {
            invalidatePage()
            releaseCatalogViews()
            screen = "phone-feed"
            val frame = phoneUi.frame(root)
            frame.addView(phoneUi.lineAction("‹ 返回首页") { showPhoneCatalog() })
            frame.addView(phoneUi.message("正在准备随心看…"))
            initialBody = frame
        } else {
            Toast.makeText(this, "正在切换作品…", Toast.LENGTH_SHORT).show()
        }
        fun unavailable(message: String) {
            phoneFeedRequest = null
            if (initialBody != null) {
                initialBody.removeAllViews()
                initialBody.addView(phoneUi.lineAction("‹ 返回首页") { showPhoneCatalog() })
                initialBody.addView(phoneUi.message(message))
                initialBody.addView(phoneUi.action("重试") { startPhoneFeed(feed.category) })
            } else Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
        val prepare = screen == "player"
        val quality = library.maxQuality
        if (direction > 0 && screen == "player" && playbackReady && currentPosition() in 1L..3999L)
            detail?.series?.let { library.insights.signal(it, "skip") }
        val rank = library.insights.ranker(library)
        val localHistory = library.history()
        val accountScope = cloudAccount.historyScope
        val remoteHistory = cloudAccount.historyRows()
        work(
            {
                val selection = feed.select(direction, { page -> rank(repository.discover(feed.category, page = page).let { it.copy(items = it.items.shuffled()) }) }, repository::detail)
                val item = selection.detail
                if (item == null) PhoneFeed.Prepared(selection, null, null)
                else {
                    val resume = ResumePlayback.progress(item, localHistory.firstOrNull { it.series.id == item.series.id },
                        remoteHistory.lastOrNull { it.series.id == item.series.id })
                    val target = ResumePlayback.target(item.episodes, resume?.episodeId, resume?.position ?: 0, resume?.completed == true)
                    val stream = if (prepare) {
                        RequestScope.withDeadline(System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)) {
                            openStream(repository.http, repository, item.episodes[target.index], quality,
                                CodecCapabilities::supports, recentPlaybackSources) { it == null || CodecCapabilities.supports(it) }
                                ?: throw java.io.IOException("下一部暂无可播放的清晰度")
                        }
                    } else null
                    PhoneFeed.Prepared(selection, target, stream)
                }
            },
            loaded@ { prepared ->
                if (phoneFeedRequest !== ticket || phoneFeed !== active) {
                    prepared.close()
                    return@loaded
                }
                if (accountScope != cloudAccount.historyScope || quality != library.maxQuality) {
                    prepared.close()
                    unavailable("播放设置或账户已变化，请重新切换")
                    return@loaded
                }
                phoneFeedRequest = null
                val selection = prepared.selection
                val result = selection.detail
                val target = prepared.target
                if (result == null || target == null) {
                    if (feed === active) phoneFeed = selection.feed
                    unavailable(if (selection.feed.hasMore) "暂未找到可播放的作品" else "已经看到最后一部")
                    return@loaded
                }
                if (screen == "player") {
                    saveProgress()
                    library.flush()
                    releasePlayer()
                }
                phoneFeed = selection.feed
                homePlayback = false
                phonePlayback = false
                directPlayback = true
                detailTrail.clear()
                detail = result
                detailCloudProgress = remoteHistory.lastOrNull { it.series.id == result.series.id }
                detailCloudScope = accountScope
                episodeIndex = target.index
                group = episodeIndex / 20
                prepared.stream?.let { stream ->
                    val key = "${result.episodes[target.index]}:$quality"
                    preparedNext.complete(preparedNext.begin(key), key, stream)
                }
                playEpisode(target.index, target.position, autoplay = library.homeAutoplay)
            },
            {
                if (phoneFeedRequest === ticket && phoneFeed === active)
                    unavailable("这部作品暂时无法播放，可以重试")
            },
        )
        phoneFeedRequest = ticket
    }

    private fun showPhoneCatalog() {
        phoneFeed = null
        invalidatePage()
        releaseCatalogViews()
        setViewingSystemBars(immersive = false)
        screen = "phone"
        pendingDetail = null
        if (phoneSettingsOpen) {
            val frame = phoneUi.frame(root)
            frame.addView(phoneUi.lineAction("‹ 返回我的") { phoneSettingsOpen = false; showPhoneCatalog() })
            settings(frame)
        } else phoneUi.showCatalog(root)
    }

    private fun showCatalog(
        load: Boolean = false,
        focusNav: Boolean = false,
        focusType: Boolean = false,
    ) {
        if (library.kidsMode) return showKidsCatalog()
        if (!handset && library.seniorMode) return showSeniorCatalog()
        if (handset) {
            showPhoneCatalog()
            return
        }
        val loadRemote = load && !localCatalog()
        relatedSection = null
        detailTrail.clear()
        reservationFilters.clear()
        initialCatalogPending = false
        restoreStoppedPage = false
        pendingDetail = null
        // Never cache a new page number with the previous page's results while a request is
        // pending.
        if (loadRemote) {
            val cached =
                if (tab == 0 && page == 1 && collection == null) library.cachedHome(ContentType.COMIC) else null
            catalog = cached?.items ?: emptyList()
            hasMore = cached?.hasMore ?: false
            ranking = null
            homeFromCache = cached != null
        }
        invalidatePage()
        screen = "catalog"
        releaseCatalogViews()
        val shell = catalogShell?.takeIf { it.parent === root } ?: CatalogShell(this, phone = { anchor -> phoneConsole.show(anchor) }) { next -> switchTab(next) }.also {
            root.removeAllViews()
            root.setBackgroundColor(TvStyle.background)
            root.addView(it, FrameLayout.LayoutParams(-1, -1))
            catalogShell = it
        }
        shell.clearBody()
        shell.select(tab)
        nav.addAll(shell.navigation)
        val container = shell.body
        if (tab != 0 && tab != 8 && foreground && library.isLoaded && !favoriteMonitor.running)
            main.post { if (foreground && screen == "catalog") favoriteMonitor.check() }
        if (tab == 6) {
            val body = column()
            container.addView(body, lp(-1, 0).apply { weight = 1f })
            settings(body)
            if (focusNav) nav[tab].requestFocus()
            return
        }
        if (tab == 8) {
            favoriteMonitor.stop()
            homeFeedIdentity = cloudAccount.recommendationIdentity
            if (cloudAccount.recommendationLoading) {
                container.addView(text("正在恢复账号推荐…", 18f, muted))
                if (focusNav) nav[8].requestFocus()
                return
            }
            val feed =
                HomeFeedScreen(
                    this,
                    homeFeedState,
                    listOf(nav[8]),
                    { openDetail(it, resume = true, fromHome = true) },
                    { series, anchor ->
                        if (cloudAccount.signedIn) accountFavoriteAction(series, anchor)
                        else {
                            library.toggle(series)
                            homeFeed?.refreshAccountLabel()
                            Toast.makeText(this, if (library.favorite(series.id)) "已加入本机收藏" else "已取消本机收藏", Toast.LENGTH_SHORT).show()
                        }
                    },
                    { id -> if (cloudAccount.signedIn) cloudAccount.favoriteActionLabel(id)
                        else if (library.favorite(id)) "已收藏 · 本机" else "加入本机收藏" },
                    PublicFeedBackend(
                        playbackMaxQuality(),
                        account = cloudAccount.recommendationCredentials(),
                        startupCache = cloudAccount.recommendationStartupCache(),
                        recentSources = recentPlaybackSources,
                        safety = playbackSafety,
                        decoderMode = ::decoderMode,
                        qualityRecovery = qualityRecovery,
                        autoQualityDowngrade = library.autoQualityDowngrade,
                    ),
                    Media3TrialPlayback(this, library.playbackSpeed, library.frameMode, decoderRecovery) { library.videoDecoderMode },
                    autoPreview = library.homeAutoplay,
                    autoQualityDowngrade = library.autoQualityDowngrade,
                    decoderMode = ::decoderMode,
                    backgroundBusy = { gradualPreloader?.busy == true },
                    loadCover = ::loadCover,
                    related = ::showHomeRelated,
                    autoNext = library.autoNext,
                    restoreProgress = library::progress,
                    createRanker = { library.insights.ranker(library) },
                    feedback = { s, anchor -> personal().preferences(s, anchor) },
                    skip = { library.insights.signal(it, "skip") },
                    saveProgress = { progress, count, force ->
                        library.save(progress)
                        cloudAccount.upload(CloudProgress(progress.series, progress.episodeId,
                            progress.episodeIndex, progress.position, progress.duration, progress.updatedAt),
                            count, force || progress.completed || !foreground)
                    },
                )
            homeFeed = feed
            container.addView(feed, lp(-1, 0).apply { weight = 1f })
            feed.start(foreground, focusNav)
            return
        }
        if (tab == 2) {
            val ranks =
                RankingScreen(
                    this,
                    rankBrowser,
                    nav,
                    tvTools,
                    ::loadCover,
                    { item -> openDetail(item, false) },
                    { item, anchor -> quickActions(item, anchor) },
                    { board, done ->
                        // 榜单加载走独立并行通道：不与全局 work() 互相取消，快速切换
                        // 多个榜单时各自的读取都会完成并写入会话缓存。
                        rankWorker.submit {
                            val result = runCatching { repository.rankSnapshot(board) }
                            main.post {
                                if (isDestroyed) return@post
                                result.fold(
                                    { done(it, null) },
                                    { done(null, it.message ?: "网络暂不可用") },
                                )
                            }
                        }
                    },
                )
            rankingScreen = ranks
            container.addView(ranks, lp(-1, 0).apply { weight = 1f })
            ranks.start(load, focusNav)
            return
        }
        if (tab == 1) {

            val browser = DiscoveryScreen(
            this, discoveryBrowser, nav[tab], ::loadCover,
            { openDetail(it, false) }, ::quickActions,
            { selection, cursor, done ->
                work({ repository.filteredDiscovery(selection, cursor) },
                    { done(it, null) }, { done(null, it) })
            },
            )
            discoveryScreen = browser
            browser.setSideEntry(nav[1])
            container.addView(browser, lp(-1, 0).apply { weight = 1f })
            nav.forEach { it.nextFocusDownId = browser.entry().id }
            browser.navigationChanged = { nav.forEach { it.nextFocusDownId = browser.entry().id } }
            browser.start(!focusNav)
            if (focusNav) nav[tab].requestFocus()
            return
        }
        if (tab == 7) {
            val panel =
                TvSearchPanel(
                    this,
                    searchDraft ?: query,
                    library.searches().map { it.query },
                    nav[tab],
                    repository::searchSuggestions,
                    ::runSearch,

                )
            tvSearchPanel = panel
            searchEditState?.let { panel.restore(it) }
            if (query.isNotBlank()) { panel.resultTitle(query); panel.showResults() }
            searchInput = panel.input
            searchButton = panel.searchButton
            searchSuggestions = panel.suggestions
            panel.resultEntry = { continuousCatalog?.grid?.takeIf { catalog.isNotEmpty() } }
            container.addView(panel, lp(-1, 0).apply { weight = 1f })
            nav.forEach { it.nextFocusDownId = panel.entry().id }
            if (query.isBlank()) {
                panel.results.addView(TvEmptyState(this, "想看什么？", "输入剧名或拼音，选择联想词或按搜索\n也可以用手机输入"), lp(-1, -1))
                panel.entry().requestFocus()
                return
            }
        } else if (tab > 2) {
            val personalTabs = row()
            val sectionTabs = listOf(3 to "收藏", 4 to "观看历史", 5 to "预约").map { (index, label) ->
                addButton(personalTabs, label, index == tab) { switchTab(index) }
            }
            val headingUpTarget = sectionTabs.last().id
            lateinit var tracker: TextView
            tracker = addButton(personalTabs, "追剧中心") { personal().tracking(tracker) { openDetail(it, resume = true) } }
            lateinit var prefs: TextView
            prefs = addButton(personalTabs, "推荐偏好") { personal().preferences(null, prefs) }
            personalTabs.addView(Space(this), lp(0, 1).apply { weight = 1f })
            addButton(personalTabs, "退出应用") { confirmExit() }.isFocusableInTouchMode = false
            container.addView(personalTabs)
            val heading = row().apply { setPadding(0, dp(4), 0, dp(4)) }
            heading.addView(
                text(
                        when (tab) {
                            3 -> "我的收藏"
                            4 -> "观看历史"
                            else -> "账户预约"
                        },
                        22f,
                    )
                    .apply { setTypeface(null, Typeface.BOLD) },
                lp(0, -2).apply { weight = 1f },
            )
            if (isFavorites())
                favoriteCheck =
                    addButton(heading, "检查更新") { favoriteMonitor.check(force = true) }
                        .apply { nextFocusUpId = headingUpTarget }
            if (isHistory() && library.history().isNotEmpty()) {
                historyManage =
                    addButton(heading, "管理本机记录") {
                            val rows = library.history()
                            tvTools.choose(
                                "选择要管理的本机观看记录",
                                listOf("批量删除") + rows.map { it.series.title },
                                historyManage,
                                { index ->
                                    if (index == 0) deleteSelectedHistory(rows, historyManage)
                                    else manageHistory(rows[index - 1].series, historyManage)
                                },
                                "清空本机记录",
                            ) {
                                tvTools.confirm(
                                    "清空本机观看记录",
                                    "只删除这台电视的观看进度，账户历史和本机收藏均保留。",
                                    historyManage,
                                ) {
                                    library.clearHistory()
                                    catalogFocus = ""
                                    showCatalog()
                                }
                            }
                        }
                        .apply { nextFocusUpId = headingUpTarget }
            }
            if (accountCatalog()) {
                historyManage =
                    addButton(
                            heading,
                            if (!cloudAccount.signedIn) "登录红果"
                            else
                                when {
                                    isFavorites() -> "刷新收藏"
                                    isHistory() -> "刷新历史"
                                    else -> "刷新预约"
                                },
                        ) {
                            if (!cloudAccount.signedIn) cloudAccount.show()
                            else refreshAccountSection()
                        }
                        .apply { nextFocusUpId = headingUpTarget }
                addButton(heading, "账号管理") { cloudAccount.show() }
                    .apply { nextFocusUpId = headingUpTarget }
            }
            container.addView(heading)
            if (tab == 3 || tab == 4) {
                val note = if (!cloudAccount.signedIn) "本机记录 · 登录后在这里合并显示账户记录"
                    else if (tab == 3) "本机与账户收藏已合并 · 相同剧集只显示一次 · ${cloudAccount.favoriteState().message}"
                    else "本机与账户历史已合并 · 按最近观看排序 · ${cloudAccount.historyStatus}"
                container.addView(text(note, 12f, muted).apply { maxLines = 2 })
            }
            if (tab == 5) {
                val state = cloudAccount.reservationState(reservationOnline)
                val filters = row().apply { setPadding(0, dp(2), 0, dp(4)) }
                for (online in listOf(true, false)) {
                    val category = cloudAccount.reservationState(online)
                    val count = if (category.loaded) category.rows.size.toString() else "—"
                    reservationFilters +=
                        addButton(
                                filters,
                                "${if(online) "已上线" else "待上线"} · $count",
                                reservationOnline == online,
                            ) {
                                reservationOnline = online
                                page = 1
                                catalogFocus = ""
                                showCatalog()
                            }
                            .apply { nextFocusUpId = historyManage!!.id }
                }
                filters.addView(
                    text(
                            "${cloudAccount.accountLabel} · ${state.message}\n每类读取最近 20 部预约，以下数量为当前已加载数",
                            12f,
                            muted,
                        )
                        .apply {
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(dp(10), 0, 0, 0)
                        },
                    lp(0, -2).apply { weight = 1f },
                )
                container.addView(filters)
                historyManage?.nextFocusDownId =
                    reservationFilters[if (reservationOnline) 0 else 1].id
                nav.forEach { it.nextFocusDownId = historyManage!!.id }
            }
        }
        val body = column()
        catalogBody = body
        (tvSearchPanel?.results ?: container).addView(body, lp(-1, 0).apply { weight = 1f })
        if (localCatalog()) {
            catalog = localItems()
            ranking = null
            page = page.coerceIn(1, maxOf(1, (catalog.size + pageSize - 1) / pageSize))
            hasMore = page * pageSize < catalog.size
        }
        if (loadRemote) {
            if (tab == 0) catalogGrid(body, focusNav, focusType, loading = true)
            else {
                message(body, "正在加载…")
                if (tvSearchPanel != null) tvSearchPanel?.entry()?.requestFocus()
                else if (focusType) typeButtons[hotContentType]?.requestFocus()
                else nav[tab].requestFocus()
            }
            val requestTab = tab
            val requestPage = page
            val requestQuery = query
            val requestType = if (collection == "hotMore") hotContentType else ContentType.COMIC
            work(
                {
                    val result =
                        when (requestTab) {
                            0 -> repository.home(requestPage, requestType)
                            2 -> repository.comicRanking(requestPage)
                            else -> repository.searchAll(requestQuery, requestPage)
                        }
                    result
                },
                { result ->
                    if (requestTab == 0 && requestPage == 1 && collection == null)
                        library.cacheHome(requestType, result.items, result.hasMore)
                    run {
                        catalog = result.items
                        hasMore = result.hasMore
                        ranking = result.ranking
                        val keepNav = nav.any { it.hasFocus() }
                        val keepType = typeButtons.values.any { it.hasFocus() }
                        val keepInput = searchInput?.hasFocus() == true
                        val keepSuggestion =
                            tvSearchPanel?.findFocus() ?: searchSuggestions?.findFocus()
                        rankSubtitle?.text =
                            ranking?.updatedText?.ifBlank { "来源：红果漫剧热播榜" } ?: "来源：红果漫剧热播榜"
                        val focusResults = submittedSearch == requestQuery &&
                            !keepNav &&
                            tvSearchPanel?.entry()?.hasFocus() == true
                        homeScreen?.capturePosition()?.let { homePosition = it; catalogFocus = it.focus }
                        body.removeAllViews()
                        catalogGrid(body, keepNav || focusNav, keepType || focusType)
                        if (submittedSearch == requestQuery) submittedSearch = null
                        if (focusResults && catalog.isNotEmpty()) continuousCatalog?.enter()
                        else if (keepInput) searchInput?.requestFocus()
                        else if (keepSuggestion != null) keepSuggestion.requestFocus()
                    }
                },
                { problem ->
                    if (requestTab == 0 && requestPage == 1 && collection == null) {
                        homeScreen?.showStatus(if (catalog.isEmpty()) "热门暂时无法加载，请稍后重新进入首页" else "")
                        return@work
                    }
                    catalog = emptyList()
                    hasMore = false
                    ranking = null
                    rankSubtitle?.text = "榜单加载失败"
                    if (problem is SearchSessionExpiredException) {
                        page = 1
                        catalogFocus = ""
                        Toast.makeText(this, "搜索结果已过期，已回到第 1 页刷新", Toast.LENGTH_LONG).show()
                        showCatalog(true)
                    } else {
                        body.removeAllViews()
                        addCollectionHeader(body)
                        error(body, problem) { showCatalog(true) }
                        searchSuggestions?.updateNavigation()
                        if (focusType) typeButtons[hotContentType]?.requestFocus()
                        else if (resumeCards.isNotEmpty()) resumeCards.first().requestFocus()
                    }
                },
            )
        } else catalogGrid(body, focusNav, focusType)
    }

    private fun addCollectionHeader(body: LinearLayout) {
        collectionBack = null
        if (collection != null) {
            val heading = row()
            collectionBack =
                addButton(heading, "‹ 返回首页") {
                        leaveCollection()
                        showCatalog()
                    }
                    .apply {
                        nextFocusUpId = id
                        nextFocusDownId = id
                    }
            if (collection != "hot" && collection != "hotMore") heading.addView(
                text(
                    when (collection) {
                        "later" -> "稍后看"
                        "updates" -> "收藏有更新"
                        else -> "接着看"
                    },
                    22f,
                )
            )
            if (collection == "hot" || collection == "hotMore") {
                typeButtons.clear()
                val selected = if (collection == "hot") ContentType.COMIC else hotContentType
                ContentType.entries.forEach { type ->
                    typeButtons[type] = addButton(heading, type.label, selected == type) { switchContentType(type) }
                        .apply { nextFocusUpId = id; nextFocusDownId = id }
                }
            }
            body.addView(heading)
        }
    }

    private fun catalogGrid(
        body: LinearLayout,
        focusNav: Boolean,
        focusType: Boolean = false,
        loading: Boolean = false,
    ) {
        if (tab == 0 && page == 1 && collection == null) {
            renderHome(body, focusNav, focusType, loading)
            return
        }
        resumeCards.clear()
        catalogCards.clear()
        cardImages.clear()
        addCollectionHeader(body)
        catalogPageKey =
            "$tab:${collection.orEmpty()}:$page:$query:${if(accountCatalog()) cloudAccount.historyScope else 0}:$reservationOnline"
        if (tab == 7 && collection == null) {
            renderContinuousDiscovery(body, focusNav, focusType)
            return
        }
        val preview = SeriesPreview(this)
        selectionPreview = preview
        body.addView(preview)
        val scroll =
            ScrollView(this).apply {
                isFillViewport = false
                isVerticalScrollBarEnabled = false
                clipToPadding = false
            }
        catalogScroll = scroll
        val list = column()
        scroll.addView(list)
        body.addView(scroll, lp(-1, 0).apply { weight = 1f })
        var restoringScroll = true
        val displayed =
            if (localCatalog()) catalog.drop((page - 1) * pageSize).take(pageSize)
            else if (tab == 0) catalog.filterNot { it.id in library.hidden() } else catalog.take(30)
        if (displayed.isEmpty()) {
            val empty =
                when {
                    tab == 1 -> if (query.isBlank()) "该分类暂无剧集，可切换题材或输入关键词搜索" else "没有找到相关剧集，换个关键词试试"
                    isFavorites() ->
                        if (!cloudAccount.signedIn) "暂无收藏，可在剧集详情中收藏，或登录后合并显示账户收藏"
                        else if (cloudAccount.favoriteState().loading) "正在读取账户收藏…"
                        else if (!cloudAccount.favoriteState().loaded) "账户收藏读取失败，请按上方刷新重试"
                        else "暂无收藏，可在剧集详情中收藏，或在手机收藏后刷新"
                    isHistory() ->
                        if (!cloudAccount.signedIn) "暂无观看历史，播放后会自动记录；登录后可合并显示账户历史"
                        else if (cloudAccount.historyLoading) "正在读取账户观看历史…"
                        else if (!cloudAccount.historyReady) "账户历史读取失败，请按上方刷新重试"
                        else "暂无观看历史，播放后会自动记录"
                    tab == 5 ->
                        if (!cloudAccount.signedIn) "登录红果账号后，在这里同步手机预约"
                        else if (cloudAccount.reservationState(reservationOnline).loading)
                            "正在读取预约记录…"
                        else if (!cloudAccount.reservationState(reservationOnline).loaded)
                            "预约读取失败，请按上方刷新预约重试"
                        else if (reservationOnline) "当前没有已上线的预约" else "当前没有待上线的预约"
                    else -> "本页没有更多内容"
                }
            preview.visibility = View.GONE
            message(list, if (loading) "正在加载推荐…" else empty)
            if (!loading && (isHistory() || isFavorites())) {
                addButton(list, "去首页看看") { switchTab(0) }
            }
            if ((tab <= 2 || localCatalog()) && page > 1)
                addButton(list, "上一页") {
                    page--
                    showCatalog(!localCatalog())
                }
            if ((tab <= 2 || localCatalog()) && hasMore)
                addButton(list, "下一页") {
                    page++
                    showCatalog(!localCatalog())
                }
            if (resumeCards.isNotEmpty()) {
                typeButtons.values.forEach { it.nextFocusDownId = resumeCards.first().id }
                resumeCards.forEach { it.nextFocusDownId = it.id }
            }
            if (focusType) typeButtons[hotContentType]?.requestFocus()
            else if (collectionBack != null && !focusNav) collectionBack?.requestFocus()
            else if (focusNav || resumeCards.isEmpty()) nav[tab].requestFocus()
            else resumeCards.first().requestFocus()
            return
        }
        val cards = mutableListOf<View>()
        val count = 5
        val gap = dp(14)
        val width =
            ((resources.displayMetrics.widthPixels - dp(160) - gap * (count - 1)) / count).toInt()
        displayed.chunked(count).forEach { items ->
            val line = row()
            line.gravity = Gravity.TOP
            items.forEachIndexed { columnIndex, item ->
                val card = column()
                card.setPadding(dp(4), dp(4), dp(4), dp(6))
                focusStyle(card)
                card.contentDescription = item.title
                card.tag = item.id
                catalogCards[item.id] = card
                val position = if (tab == 2) ranking?.positions?.get(item.id) else null
                val artwork = FrameLayout(this)
                card.addView(
                    artwork,
                    lp(-1, ((width - dp(8)) / TvStyle.POSTER_ASPECT).roundToInt()),
                )
                val image =
                    ImageView(this).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                artwork.addView(image, FrameLayout.LayoutParams(-1, -1))
                loadCover(image, item.cover)
                cardImages[item.id] = image to item.cover
                if (tab == 2) {
                    val rankLabel = position?.rank?.let { "第 $it 名" } ?: "名次暂无"
                    artwork.addView(
                        text(rankLabel, 15f).apply {
                            setTypeface(null, Typeface.BOLD)
                            setPadding(dp(8), dp(5), dp(8), dp(5))
                            background =
                                rounded(
                                    if ((position?.rank ?: Int.MAX_VALUE) <= 3) accent
                                    else Color.rgb(28, 31, 39)
                                )
                        },
                        FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START),
                    )
                    card.contentDescription =
                        "$rankLabel，${item.title}，${position?.heat?.ifBlank { "热度暂无" } ?: "热度暂无"}"
                }
                card.addView(
                    text(item.title, 14f).apply {
                        maxLines = 2
                        minLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(dp(3), dp(5), dp(3), 0)
                    },
                    lp(-1, -2).apply { weight = 1f },
                )
                val cloud = if (isHistory()) mergedCloudProgress(item.id) else null
                val progress =
                    cloud?.let {
                        WatchProgress(
                            it.series,
                            it.episodeId,
                            it.episodeIndex,
                            it.position,
                            it.duration,
                            false,
                            it.updatedAt,
                        )
                    }
                        ?: if (isHistory() || collection == "resume") library.progress(item.id)
                        else null
                val summary =
                    when {
                        tab == 5 -> collectionEpisodeLabel(item) + "\n" + selectionStatus(item)
                        tab == 3 -> collectionEpisodeLabel(item)
                        tab == 4 ->
                            collectionEpisodeLabel(item) +
                                (progress?.let { " · ${formatTime(it.position)}" } ?: "")
                        tab == 2 -> position?.heat?.ifBlank { "热度暂无" } ?: "热度暂无"
                        else -> item.badge
                    }
                val badge =
                    text(summary, 12f, if (tab == 2) accent else muted)
                        .apply {
                            maxLines = if (tab == 5) 3 else if (tab == 3 || tab == 4) 2 else 1
                            minLines = maxLines
                            minHeight =
                                dp(if (tab == 5) 45 else if (tab == 3 || tab == 4) 31 else 18)
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(dp(3), 0, 0, 0)
                        }
                card.addView(badge, lp(-1, -2))
                if (isFavorites()) favoriteBadges[item.id] = badge
                card.setOnClickListener {
                    if (reservationNotice(item, card)) return@setOnClickListener
                    catalogFocus = item.id
                    openDetail(
                        item,
                        isHistory() ||
                            collection == "resume" ||
                            collection == "updates",
                        cloudProgress =
                            if (isHistory()) mergedCloudProgress(item.id) else null,
                    )
                }
                card.setOnLongClickListener {
                    catalogFocus = item.id
                    quickActions(item, card)
                    true
                }
                card.setOnKeyListener { _, key, event ->
                    if (key == KeyEvent.KEYCODE_MENU) {
                        if (event.action == KeyEvent.ACTION_UP) {
                            catalogFocus = item.id
                            quickActions(item, card)
                        }
                        true
                    } else false
                }
                card.setOnFocusChangeListener { _, focused ->
                    card.background = TvStyle.card(this, focused)
                    if (focused) {
                        catalogFocus = item.id
                        loadCover(image, item.cover)
                        preview.show(collectionPreviewSeries(item), selectionStatus(item))
                        if (!restoringScroll)
                            scroll.post {
                                scroll.smoothScrollTo(
                                    0,
                                    when {
                                        line.top < scroll.scrollY -> line.top
                                        line.bottom > scroll.scrollY + scroll.height ->
                                            if (line.height >= scroll.height) line.top
                                            else (line.bottom - scroll.height).coerceAtLeast(0)
                                        else -> scroll.scrollY
                                    },
                                )
                            }
                    }
                }
                // The row measures its tallest card, then stretches siblings to keep badges
                // aligned.
                line.addView(
                    card,
                    lp(width, -1).apply { if (columnIndex < count - 1) rightMargin = gap },
                )
                cards += card
            }
            list.addView(line, lp(-1, -2).apply { bottomMargin = dp(10) })
        }
        val paging = row()
        paging.gravity = Gravity.CENTER
        var prev: View? = null
        var next: View? = null
        if (tab <= 2 || localCatalog()) {
            prev =
                addButton(paging, "上一页") {
                        if (page > 1) {
                            page--
                            catalogFocus = ""
                            showCatalog(!localCatalog())
                        }
                    }
                    .apply {
                        isEnabled = page > 1
                        isFocusable = page > 1
                        alpha = if (page > 1) 1f else .4f
                    }
            paging.addView(
                text(
                        if (localCatalog())
                            "第 $page / ${maxOf(1,(catalog.size+pageSize-1)/pageSize)} 页"
                        else if (tab == 2 && ranking != null) "第 $page / ${ranking!!.totalPages} 页"
                        else "第 $page 页",
                        14f,
                        muted,
                    )
                    .apply { gravity = Gravity.CENTER },
                lp(dp(if (tab == 2) 135 else 95), dp(44)),
            )
            next =
                addButton(paging, "下一页") {
                        if (hasMore) {
                            page++
                            catalogFocus = ""
                            showCatalog(!localCatalog())
                        }
                    }
                    .apply {
                        isEnabled = hasMore
                        isFocusable = hasMore
                        alpha = if (hasMore) 1f else .4f
                    }
            if (collection == "hot" && !hasMore && collectionReturn?.hasMore == true) {
                next =
                    addButton(paging, "下一批热门") {
                        showMoreHot()
                    }
            }
            list.addView(paging, lp(-1, dp(50)))
        }
        cards.forEachIndexed { index, card ->
            card.nextFocusLeftId = if (index % count == 0) nav[tab].id else cards[index - 1].id
            card.nextFocusRightId =
                if (index % count == count - 1 || index == cards.lastIndex) card.id
                else cards[index + 1].id
            card.nextFocusUpId =
                if (index < count)
                    (searchInput?.id
                        ?: collectionBack?.id
                        ?: reservationFilters.getOrNull(if (reservationOnline) 0 else 1)?.id
                        ?: typeButtons[hotContentType]?.id
                        ?: rankRefresh?.id
                        ?: favoriteCheck?.id
                        ?: historyManage?.id
                        ?: resumeCards.getOrNull(minOf(index, 2))?.id
                        ?: nav[tab].id)
                else cards[index - count].id
            card.nextFocusDownId =
                if (index + count < cards.size) cards[index + count].id
                else if (index / count < cards.lastIndex / count) cards.last().id
                else
                    next?.takeIf { it.isFocusable }?.id
                        ?: prev?.takeIf { it.isFocusable }?.id
                        ?: card.id
        }
        nav.forEach {
            it.nextFocusDownId =
                searchInput?.id
                    ?: typeButtons[hotContentType]?.id
                    ?: rankRefresh?.id
                    ?: favoriteCheck?.id
                    ?: historyManage?.id
                    ?: cards.first().id
        }
        rankRefresh?.nextFocusDownId = cards.first().id
        historyManage?.nextFocusDownId =
            reservationFilters.getOrNull(if (reservationOnline) 0 else 1)?.id ?: cards.first().id
        reservationFilters.forEach { it.nextFocusDownId = cards.first().id }
        favoriteCheck?.nextFocusDownId = cards.first().id
        collectionBack?.nextFocusDownId = cards.first().id
        typeButtons.values.forEach { it.nextFocusDownId = cards.first().id }
        resumeCards.forEachIndexed { index, v ->
            v.nextFocusDownId = cards[minOf(index, cards.lastIndex)].id
        }
        if (resumeCards.isNotEmpty())
            cards.take(count).forEachIndexed { index, v ->
                v.nextFocusUpId = resumeCards[minOf(index, resumeCards.lastIndex)].id
            }
        else
            homeUpdates?.let { updates ->
                updates.nextFocusUpId = typeButtons[hotContentType]?.id ?: nav[0].id
                updates.nextFocusDownId = cards.first().id
                cards.take(count).forEach { it.nextFocusUpId = updates.id }
            }
        typeButtons.values.forEach {
            it.nextFocusDownId =
                searchInput?.id
                    ?: resumeCards.firstOrNull()?.id
                    ?: homeUpdates?.id
                    ?: cards.first().id
        }
        searchInput?.nextFocusDownId = cards.first().id
        searchButton?.nextFocusDownId = cards[minOf(4, cards.lastIndex)].id
        searchActions.forEach { it.nextFocusDownId = cards[minOf(4, cards.lastIndex)].id }
        if (focusType) typeButtons[hotContentType]?.requestFocus()
        else if (focusNav) nav[tab].requestFocus()
        else if (
            resumeCards.isNotEmpty() &&
                (catalogFocus.isEmpty() || catalogFocus.startsWith("resume:"))
        )
            (resumeCards.firstOrNull { it.tag == catalogFocus } ?: resumeCards.first())
                .requestFocus()
        else cards[displayed.indexOfFirst { it.id == catalogFocus }.coerceAtLeast(0)].requestFocus()
        val savedScroll = scrollPositions[catalogPageKey]
        scroll.post {
            if (catalogScroll !== scroll) return@post
            savedScroll?.let { scroll.scrollTo(0, it) }
            (cards.firstOrNull { it.hasFocus() }?.parent as? View)?.let { line ->
                val y =
                    when {
                        line.top < scroll.scrollY -> line.top
                        line.bottom > scroll.scrollY + scroll.height ->
                            if (line.height >= scroll.height) line.top
                            else line.bottom - scroll.height
                        else -> scroll.scrollY
                    }
                scroll.scrollTo(0, y.coerceAtLeast(0))
            }
            restoringScroll = false
        }
    }

    private fun renderContinuousDiscovery(
        body: LinearLayout,
        focusNav: Boolean,
        focusType: Boolean,
    ) {
        val requestQuery = query
        continuousKey = requestQuery
        val upper = tvSearchPanel?.resultBackEntry() ?: searchInput ?: nav[tab]
        lateinit var browser: ContinuousCatalogView
        browser =
            ContinuousCatalogView(
                this,
                if (tvSearchPanel != null) {
                    if (widthDp() < 800) 2 else if (widthDp() < 1200) 3 else 4
                } else 6,
                upper,
                { item, recycled ->
                    if (tvSearchPanel != null) {
                        val card = recycled as? SearchResultCard ?: SearchResultCard(this)
                        card.show(item)
                        loadCover(card.image, item.cover)
                        card
                    } else {
                        val card = recycled as? CatalogPosterCard ?: CatalogPosterCard(this)
                        card.show(item)
                        loadCover(card.image, item.cover)
                        card
                    }
                },
                { item -> catalogFocus = item.id },
                { item ->
                    catalogFocus = item.id
                    openDetail(item, false)
                },
                { item, anchor ->
                    catalogFocus = item.id
                    quickActions(item, anchor)
                },
                {
                    val nextPage = page + 1
                    if (nextPage > 100) {
                        hasMore = false
                        browser.append(emptyList(), false)
                    } else
                        work(
                            { repository.searchAll(requestQuery, nextPage) },
                            { result ->
                                if (continuousCatalog === browser) {
                                    val seen = catalog.mapTo(HashSet()) { it.id }
                                    catalog = catalog + result.items.filter { seen.add(it.id) }
                                    page = nextPage
                                    hasMore = result.hasMore && page < 100
                                    browser.append(result.items, hasMore)
                                    if (tvSearchPanel?.showingResults == true && catalog.isEmpty() && hasMore && page < 5)
                                        browser.post { if (continuousCatalog === browser) browser.requestMore(false) }
                                }
                            },
                            { problem ->
                                if (continuousCatalog === browser) {
                                    browser.fail(problem)
                                    if (problem is SearchSessionExpiredException)
                                        tvTools.confirm(
                                            "搜索结果已过期",
                                            "当前列表已保留，是否重新搜索？",
                                            browser.next,
                                        ) {
                                            runSearch(requestQuery)
                                        }
                                }
                            },
                        )
                },
            )
        if (tvSearchPanel != null) browser.useSearchPresentation()
        continuousCatalog = browser
        body.addView(browser, lp(-1, 0).apply { weight = 1f })
        val position =
            catalogFocus
                .takeIf { it.isNotBlank() }
                ?.let { id ->
                    continuousPositions[continuousKey]?.takeIf { it.id == id }
                        ?: ContinuousCatalogView.Position(id, 0)
                }
        browser.show(catalog, hasMore && page < 100, position)
        if (tvSearchPanel?.showingResults == true && catalog.isEmpty() && hasMore && page < 5)
            browser.post { if (continuousCatalog === browser) browser.requestMore(false) }
        nav.forEach { it.nextFocusDownId = searchInput?.id ?: upper.id }
        searchInput?.nextFocusDownId = browser.grid.id
        searchButton?.nextFocusDownId = browser.grid.id
        searchActions.forEach { it.nextFocusDownId = browser.grid.id }
        searchSuggestions?.updateNavigation()
        tvSearchPanel?.let { panel ->
            panel.updateNavigation()
            browser.setSideEntry(if (panel.showingResults) panel.resultBackEntry() else panel.middleEntry() ?: panel.entry())
            nav.forEach { it.nextFocusDownId = panel.entry().id }
        }
        if (focusNav) nav[tab].requestFocus()
        else if (focusType) upper.requestFocus() else browser.enter()
    }

    private fun reservationNotice(series: Series, anchor: View): Boolean {
        if (tab != 5) return false
        val row =
            cloudAccount.reservationState(reservationOnline).rows.firstOrNull {
                it.series.id == series.id
            } ?: return true
        if (row.online) return false
        tvTools.info(series.title, reservationDescription(row) + "\n上线后可在「已上线」中打开观看。", anchor)
        return true
    }

    /** Homepage overlay reuses the account reservation flow without changing detail pages. */
    private fun showHomeRelated(series: Series, anchor: View) {
        fun stillCurrent() = screen == "catalog" && tab == 8 && homeFeedState.current?.id == series.id
        Toast.makeText(this, "正在读取相关作品…", Toast.LENGTH_SHORT).show()
        work(
            { RelatedWorks.ordered(series, repository.related(series.id)) },
            { rows ->
                if (stillCurrent()) {
                    if (rows.isEmpty()) tvTools.info("相关剧集", "暂无相关剧集或可预约作品", anchor)
                    else tvTools.choose(
                        "${series.title} · 相关剧集",
                        rows.map { "${it.series.title} · ${if (it.upcoming) cloudAccount.reservationLabel(it) else "查看剧集"}" },
                        anchor,
                        { index ->
                            val chosen = rows[index]
                            if (!chosen.upcoming) openDetail(chosen.series, false)
                            else if (!cloudAccount.signedIn) cloudAccount.show()
                            else {
                                val accountScope = cloudAccount.historyScope
                                cloudAccount.reserve(chosen) { message ->
                                    if (stillCurrent() && accountScope == cloudAccount.historyScope)
                                        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        covers = rows.map { it.series.cover },
                        loadCover = ::loadCover,
                    )
                }
            },
            { if (stillCurrent()) tvTools.choose("相关剧集读取失败", listOf("重试"), anchor, { showHomeRelated(series, anchor) }) },
        )
    }

    private fun reservationDescription(row: CloudReservation): String {
        if (row.online) return "已上线 · 可观看"
        if (row.publishText.isNotBlank()) return "待上线 · ${row.publishText}"
        return if (row.publishAt > 0)
            "待上线 · 预计 " +
                java.text
                    .SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA)
                    .format(java.util.Date(row.publishAt))
        else "待上线 · 上线时间暂未公布"
    }

    private fun selectionStatus(series: Series): String {
        if (tab == 5)
            return cloudAccount
                .reservationState(reservationOnline)
                .rows
                .firstOrNull { it.series.id == series.id }
                ?.let(::reservationDescription)
                .orEmpty()
        if (isHistory() && mergedCloudProgress(series.id) != null)
            return mergedCloudProgress(series.id)
                ?.let { "账号进度 · 第 ${it.episodeIndex+1} 集 · ${formatTime(it.position)}" }
                .orEmpty()
        val progress = library.progress(series.id)
        return listOf(
                if (library.favorite(series.id)) "已在本机收藏" else "",
                if (library.queued(series.id)) "稍后看" else "",
                if (library.watched(series.id)) "整剧已看完"
                else
                    progress
                        ?.let { "上次第 ${it.episodeIndex+1} 集 · ${formatTime(it.position)}" }
                        .orEmpty(),
            )
            .filter { it.isNotBlank() }
            .joinToString(" · ")
    }

    private fun renderHome(
        body: LinearLayout,
        focusNav: Boolean,
        focusType: Boolean,
        loading: Boolean,
    ) {
        homeUpdateCount = library.updatedFavorites()
        val preview = SeriesPreview(this)
        selectionPreview = preview
        val filter = nav[0]
        val shelves = homeShelves()
        val home =
            HomeScreen(
                this,
                filter,
                ::loadCover,
                { item, label ->
                    preview.show(
                        item,
                        if (label.startsWith("第 ")) selectionStatus(item)
                        else
                            listOf(label, selectionStatus(item))
                                .filter { it.isNotBlank() }
                                .joinToString(" · "),
                    )
                },
                { item, resume -> openDetail(item, resume) },
                ::quickActions,
                { catalogFocus = it },
            )
        home.setSideEntry(nav[0])
        shelves.firstOrNull { it.key == "resume" }?.entries?.firstOrNull()?.let { entry ->
            home.setLeadingSection(HomeSpotlight(this, entry.series, entry.label, true, ::loadCover) { resume ->
                openDetail(entry.series, resume)
            })
        }
        homeScreen = home
        body.addView(home, lp(-1, 0).apply { weight = 1f })
        val hot = catalog.filterNot { it.id in library.hidden() }
        home.render(
            shelves,
            catalogFocus,
            !focusNav && !focusType,
            if (hasMore) {
                {
                    showMoreHot()
                }
            } else null,
            homePosition,
        )
        home.showStatus(if (loading && hot.isEmpty()) "正在加载热门…" else "")
        if (focusNav || focusType) nav[0].requestFocus()
        if (hot.isNotEmpty() && !homeContentLogged) {
            homeContentLogged = true
            body.post {
                android.util.Log.i(
                    "HongguoTV",
                    "Home content ready cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-activityStarted}",
                )
            }
        }
        if (launchStarted > 0) {
            val started = launchStarted
            launchStarted = 0
            body.post {
                android.util.Log.i(
                    "HongguoTV",
                    "Home displayed cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-started}",
                )
            }
        }
    }

    private fun homeShelves(): List<HomeScreen.Shelf> {
        val recent = library.history().filterNot { library.watched(it.series.id) }
        val updates = library.favorites().filter { (library.favoriteUpdate(it.id)?.added ?: 0) > 0 }
        val later = library.later()
        val hidden = library.hidden()
        val hot = catalog.filterNot { it.id in hidden }
        return listOf(
            HomeScreen.Shelf(
                "resume",
                "接着看",
                recent.take(8).map { p ->
                    HomeScreen.Entry(
                        p.series,
                        "第 ${p.episodeIndex+1} 集 · ${if(p.completed) "接着看下一集" else formatTime(p.position)}",
                        true,
                        if (p.duration > 0) (p.position * 100 / p.duration).toInt().coerceIn(0, 100)
                        else null,
                    )
                },
                if (recent.size > 8) {
                    { showCollection("resume") }
                } else null,
            ),
            HomeScreen.Shelf(
                "updates",
                "收藏有更新",
                updates.take(8).map { HomeScreen.Entry(it, library.favoriteLabel(it.id), true) },
                if (updates.size > 8) {
                    { showCollection("updates") }
                } else null,
            ),
            HomeScreen.Shelf(
                "later",
                "稍后看",
                later.take(10).map { HomeScreen.Entry(it, "稍后看 · 长按管理") },
                if (later.size > 10) {
                    { showCollection("later") }
                } else null,
            ),
            HomeScreen.Shelf(
                "hot",
                "热门发现",
                hot.take(10).map { HomeScreen.Entry(it, it.badge.ifBlank { "查看剧集" }) },
                if (hot.size > 10) {
                    { showCollection("hot") }
                } else null,
            ),
        )
    }

    private fun refreshLibraryCards(changedId: String, removed: Boolean = false) {
        if (screen != "catalog") return
        val home = homeScreen
        if (home != null) {
            home.updateShelves(homeShelves(), requestFocus = true)
            home.refreshSelection()
            return
        }
        if (removed && (localCatalog() || tab == 0)) {
            val oldIds = catalogCards.keys.toList()
            val index = oldIds.indexOf(changedId).coerceAtLeast(0)
            if (localCatalog()) {
                catalog = localItems()
                page = page.coerceIn(1, maxOf(1, (catalog.size + pageSize - 1) / pageSize))
                hasMore = page * pageSize < catalog.size
            }
            val remaining =
                if (localCatalog()) catalog.drop((page - 1) * pageSize).take(pageSize)
                else catalog.filterNot { it.id in library.hidden() }
            catalogFocus =
                remaining
                    .getOrNull(index.coerceAtMost((remaining.size - 1).coerceAtLeast(0)))
                    ?.id
                    .orEmpty()
            val y = catalogScroll?.scrollY ?: 0
            scrollPositions[catalogPageKey] = y
            artwork.cancelPage()
            favoriteBadges.clear()
            catalogBody?.let { body ->
                body.removeAllViews()
                catalogGrid(body, false)
            }
        } else {
            catalog
                .firstOrNull { it.id == changedId }
                ?.let { selectionPreview?.show(collectionPreviewSeries(it), selectionStatus(it)) }
            catalog
                .firstOrNull { it.id == changedId }
                ?.let { favoriteBadges[changedId]?.text = collectionEpisodeLabel(it) }
        }
    }

    private fun personal() = PersonalTools(library, tvTools, {
        homeFeedState.refresh(resetRecommendations = true)
        if (homeFeed != null) showCatalog()
        phoneFeed?.let { feed ->
            if (screen == "player") phoneFeed = feed.copy(items = feed.items.take(feed.index + 1), page = 0, hasMore = true)
        }
    }) { series, anchor, picked ->
        val ticket = generation
        fun valid() = foreground && ticket == generation && anchor.isAttachedToWindow
        io.execute {
            val cast = runCatching {
                val actors = repository.detailWithExtras(series.id).second.optJSONArray("actors")
                List(actors?.length() ?: 0) { actors!!.getJSONObject(it) }
            }.getOrNull().orEmpty()
            main.post {
                if (!valid()) return@post
                if (cast.isEmpty()) tvTools.info("屏蔽演员", "暂时没有演员资料，可按关键词屏蔽。", anchor)
                else tvTools.choose("屏蔽演员", cast.map { it.optString("name") }, anchor, { index ->
                    val actor = cast[index]
                    io.execute {
                        val ids = runCatching { repository.actorWorks(actor.optString("id")).map { it.id } }.getOrNull()
                        main.post {
                            if (valid()) picked(actor.optString("name"), ids.orEmpty() + series.id)
                        }
                    }
                })
            }
        }
    }

    private fun quickActions(series: Series, anchor: View) {
        if (reservationNotice(series, anchor)) return
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions +=
            (if (
                library.progress(series.id) != null ||
                    isHistory() && cloudAccount.progress(series.id) != null
            )
                "继续观看"
            else "直接播放") to
                {
                    openDetail(
                        series,
                        true,
                        cloudProgress =
                            if (isHistory()) mergedCloudProgress(series.id) else null,
                    )
                }
        actions += "查看剧集详情" to { openDetail(series) }
        actions +=
            cloudAccount.favoriteActionLabel(series.id) to { accountFavoriteAction(series, anchor) }
        actions +=
            (if (library.favorite(series.id)) "取消本机收藏" else "加入本机收藏") to
                {
                    val added = library.toggle(series)
                    Toast.makeText(this, if (added) "已加入本机收藏" else "已取消本机收藏", Toast.LENGTH_SHORT)
                        .show()
                    refreshLibraryCards(
                        series.id,
                        !added && (isFavorites() || collection == "updates"),
                    )
                    if (added) favoriteMonitor.check()
                }
        actions += "查看完整标题" to { tvTools.info("完整标题", series.title, anchor) }
        if (isHistory() && library.progress(series.id) != null) actions += "管理本机观看记录" to { manageHistory(series, anchor) }
        actions += (library.insights.seasonLabel(library, series.id)) to {
            library.insights.toggleSeason(series.id)
            if (library.insights.season(series.id) && !library.favorite(series.id) && library.progress(series.id) == null) library.toggle(series)
        }
        actions += "随心看推荐偏好" to { personal().preferences(series, anchor) }
        tvTools.choose(
            series.title,
            actions.map { it.first },
            anchor,
            { actions[it].second() },
            compact = true,
        )
    }

    private fun detailFavoriteLabel(id: String): String =
        if (cloudAccount.signedIn) cloudAccount.favoriteActionLabel(id)
        else if (library.favorite(id)) "取消本机收藏" else "加入本机收藏"

    private fun accountFavoriteAction(series: Series, anchor: View?) {
        if (!cloudAccount.signedIn) {
            cloudAccount.show()
            return
        }
        if (cloudAccount.favoriteState().loading) {
            Toast.makeText(this, "账户收藏正在处理，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        val pending = cloudAccount.favoriteNeedsRefresh(series.id)
        val add = cloudAccount.favoriteTarget(series.id)
        val scope = cloudAccount.historyScope
        val apply = {
            if (scope == cloudAccount.historyScope && cloudAccount.signedIn)
                cloudAccount.changeFavorite(series, add) { message ->
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                }
        }
        if (add || pending) apply()
        else tvTools.confirm("取消账户收藏", "将《${series.title}》从账户收藏中移除？", anchor, apply)
    }

    private fun refreshFavoriteLabels() {
        if (screen != "catalog" || !library.isLoaded) return
        favoriteBadges.forEach { (id, label) ->
            val value =
                catalog.firstOrNull { it.id == id }?.let(::collectionEpisodeLabel)
                    ?: return@forEach
            if (label.text.toString() != value) label.text = value
        }
        favoriteStatus?.text = favoriteMonitor.status
        favoriteCheck?.text = if (favoriteMonitor.running) "正在检查…" else "检查更新"
        homeUpdates?.text = "收藏更新 ${library.updatedFavorites()} 部"
        val home = homeScreen
        if (
            screen == "catalog" &&
                tab == 0 &&
                page == 1 &&
                collection == null &&
                home != null &&
                library.updatedFavorites() != homeUpdateCount
        ) {
            // A stable resume key can be restored without moving the user's selection.
            if (
                !tvTools.showing &&
                    !updater.showing &&
                    currentFocus?.tag?.toString()?.startsWith("resume:") == true
            ) {
                homeUpdateCount = library.updatedFavorites()
                home.updateShelves(homeShelves())
            } else {
                home.showStatus("收藏更新 ${library.updatedFavorites()} 部")
            }
        }
    }

    private fun accountSettingsLabel() =
        if (cloudAccount.signedIn) "当前已登录红果账户" else "当前未登录，可继续使用本机收藏与历史"

    // 分类与内容并列显示；焦点位置仅在当前应用会话内记忆。
    private fun settings(parent: LinearLayout) {
        parent.addView(Space(this), lp(1, dp(20)))
        val layout = (if (handset) column() else row()).apply { gravity = Gravity.TOP }
        parent.addView(layout, lp(-1, 0).apply { weight = 1f })
        val sidebar = if (handset) row() else column()
        if (handset) {
            layout.addView(HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(sidebar)
            }, lp(-1, dp(60)))
        } else {
            val sidebarScroll = ScrollView(this).apply {
                isFocusable = false
                isVerticalScrollBarEnabled = false
                addView(sidebar, FrameLayout.LayoutParams(-1, -2))
            }
            layout.addView(sidebarScroll, lp(dp(170), -1).apply { rightMargin = dp(22) })
        }
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; isFillViewport = false }
        val content = column().apply {
            setPadding(dp(20), dp(14), dp(20), dp(14))
            background = TvVisual.panel(this@MainActivity)
        }
        scroll.addView(content, android.widget.FrameLayout.LayoutParams(-1, -2))
        layout.addView(scroll, (if (handset) lp(-1, 0) else lp(0, -1)).apply { weight = 1f })
        val categories = listOf("检查更新", "播放", "外观与操作", "账户", "关于应用")
        val entries = mutableListOf<View>()
        fun setting(label: String, action: () -> Unit): TextView {
            val view = SettingsValueView(this).apply {
                text = label
                textSize = 16f
                minimumHeight = dp(46)
                focusStyle(this)
                setPadding(dp(20), dp(8), dp(18), dp(8))
                background = TvVisual.row(this@MainActivity, false)
                setOnFocusChangeListener { _, focused ->
                    background = TvVisual.row(this@MainActivity, focused)
                    invalidate()
                }
                setOnClickListener { action() }
            }
            content.addView(view, lp(-1, -2).apply { bottomMargin = dp(4) })
            entries += view
            return view
        }
        fun toggle(label: String, checked: Boolean, change: (Boolean) -> Unit): LinearLayout {
            val view = row().apply {
                focusStyle(this)
                setPadding(dp(20), dp(11), dp(14), dp(11))
                minimumHeight = dp(46)
                background = TvVisual.row(this@MainActivity, false)
                setOnFocusChangeListener { _, focused -> background = TvVisual.row(this@MainActivity, focused) }
            }
            view.addView(text(label, 15f), lp(0, -2).apply { weight = 1f })
            val control = SettingsSwitch(this).apply {
                isChecked = checked
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                if (android.os.Build.VERSION.SDK_INT >= 23) thumbTintList = android.content.res.ColorStateList.valueOf(white)
                if (android.os.Build.VERSION.SDK_INT >= 23) trackTintList = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(accent, TvStyle.outline))
            }
            view.addView(control)
            view.setOnFocusChangeListener { _, focused ->
                view.background = TvVisual.row(this@MainActivity, focused)
                (view.getChildAt(0) as? TextView)?.setTextColor(TvVisual.primary)
                control.rowFocused = focused
            }
            fun describe() { view.contentDescription = "$label，${if (control.isChecked) "开启" else "关闭"}，按确定切换" }
            describe()
            view.setOnClickListener { control.isChecked = !control.isChecked; change(control.isChecked); describe() }
            content.addView(view, lp(-1, -2).apply { bottomMargin = dp(8) })
            entries += view
            return view
        }
        lateinit var render: (Int) -> Unit
        val buttons = categories.mapIndexed { index, title ->
            button(title, onClick = {
                if (settingsGroup != index) render(index)
                settingsRows.getOrNull(settingsPositions[index].coerceAtMost(settingsRows.lastIndex))?.requestFocus()
            }).apply {
                tag = "settings-category-$index"
                minHeight = dp(52)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(22), dp(10), dp(12), dp(10))
                sidebar.addView(this, lp(if (handset) -2 else -1, -2).apply { bottomMargin = dp(8) })
                setOnFocusChangeListener { _, focused ->
                    if (focused) render(index)
                    background = TvVisual.row(this@MainActivity, focused, settingsGroup == index, category = true)
                    setTextColor(if (focused || settingsGroup == index) TvVisual.focusedValue else muted)
                }
            }
        }
        settingsSidebar = buttons
        render = { index ->
            settingsGroup = index
            entries.clear()
            settingsAccountStatus = null
            content.removeAllViews()
            scroll.scrollTo(0, 0)
            content.addView(text(categories[index], 20f).apply { setTypeface(null, Typeface.BOLD) })
            content.addView(View(this).apply { setBackgroundColor(TvStyle.outline) }, lp(-1, dp(1)).apply { topMargin = dp(12); bottomMargin = dp(10) })
            when (index) {
                0 -> {
                    content.addView(text("当前版本  ·  ${BuildConfig.VERSION_NAME}", 17f).apply {
                        setPadding(0, dp(4), 0, dp(12))
                    })
                    content.addView(text("主动检查新版本，查看更新并下载安装。", 15f, muted).apply {
                        setPadding(0, 0, 0, dp(16))
                    })
                    lateinit var updates: TextView
                    updates = setting("检查更新") { updater.show(updates) }
                    lateinit var route: TextView
                    route = setting("更新线路  ·  ${updater.updateRoute.label}") {
                        tvTools.choose(
                            title = "更新线路",
                            labels = AppUpdateRoute.entries.map { it.label },
                            anchor = route,
                            onChoice = { index ->
                                updater.updateRoute = AppUpdateRoute.entries[index]
                                route.text = "更新线路  ·  ${updater.updateRoute.label}"
                            },
                            selected = updater.updateRoute.ordinal,
                        )
                    }
                }
                1 -> {
                    lateinit var qualityButton: TextView
                    qualityButton = setting("默认清晰度  ·  ${library.maxQuality}P") { showQualityPicker(qualityButton, false) }
                    toggle("自动降低清晰度", library.autoQualityDowngrade) { setAutoQualityDowngrade(it, false) }
                    content.addView(text("关闭后保持所选清晰度；片源不足时使用最高可用档，播放失败时可手动切换清晰度或解码方式。", 14f, muted))
                    lateinit var speed: TextView
                    speed = setting("默认倍速  ·  ${PlaybackSpeed.label(library.playbackSpeed)}") { showSpeedPicker(speed, false) }
                    lateinit var danmaku: TextView
                    danmaku = setting("弹幕设置") { social.settings(danmaku, touch = handset) }
                    lateinit var frame: TextView
                    frame = setting("画面模式  ·  ${library.frameMode.label}") { showFramePicker(frame, false) }
                    if (!handset) {
                        lateinit var rotationButton: TextView
                        rotationButton = setting("画面旋转  ·  ${library.videoRotation}°") { showRotationPicker(rotationButton) }
                    }
                    toggle("竖屏播放", library.portraitPlayback) { library.portraitPlayback = it }
                        .isFocusableInTouchMode = false
                    lateinit var decoder: TextView
                    decoder = setting("解码方式  ·  ${library.videoDecoderMode.label}") { showVideoDecoderPicker(decoder, false) }
                    lateinit var route: TextView
                    route = setting("播放线路  ·  ${library.playbackRoute.label}") { showRoutePicker(route, false) }
                    lateinit var egress: TextView
                    egress = setting("网络出口  ·  ${library.egressMode.label}") { showEgressPicker(egress) }
                    content.addView(text("家中网络分发 IPv6 地址但无法连通时，选「仅 IPv4」可避免详情、找剧等页面请求超时；网络正常时保持「自动」。", 14f, muted))
                    lateinit var steps: TextView
                    steps = setting(library.seekSteps.label) { showSeekSteps(steps, false) }
                    lateinit var offlineButton: TextView
                    offlineButton = setting("离线缓存  ·  播放与管理") { offlineLibrary.show(offlineButton) }
                    toggle("常驻播放进度", library.alwaysShowProgress) { library.alwaysShowProgress = it }
                    toggle("显示网速", library.showNetworkSpeed) { library.showNetworkSpeed = it }
                    toggle("儿童模式", library.kidsMode, ::setKidsMode)
                    toggle("自动连播", library.autoNext) { library.autoNext = it }
                    toggle("跨季自动连播（需开启自动连播）", library.seasonAutoplay) { library.seasonAutoplay = it }
                    toggle("看完整部后自动接相关剧单下一部（需开启自动连播）", library.seriesAutoplay) { library.seriesAutoplay = it }
                }
                2 -> {
                    lateinit var theme: TextView
                    theme = setting("界面主题  ·  ${TvStyle.current.label}") {
                        tvTools.choose("界面主题", TvStyle.themes.map { it.label }, theme, { choice ->
                            TvStyle.select(this, TvStyle.themes[choice])
                            catalogShell = null
                            showCatalog()
                        }, selected = TvStyle.themes.indexOf(TvStyle.current))
                    }
                    lateinit var scale: TextView
                    val percent = InterfaceScale.read(this)
                    scale = setting("界面缩放  ·  $percent%") {
                        tvTools.choose("界面缩放", InterfaceScale.percentages.map { "$it%" }, scale, { choice ->
                            val selected = InterfaceScale.percentages[choice]
                            if (selected != percent) {
                                InterfaceScale.save(this, selected)
                                changingInterfaceScale = true
                                recreate()
                            }
                        }, selected = InterfaceScale.percentages.indexOf(percent))
                    }
                    scale.tag = "interface-scale"
                    val labels = listOf("首页", "找剧", "排行榜", "收藏", "观看历史", "账户预约", "设置", "搜索", "随心看")
                    lateinit var startup: TextView
                    startup = setting("启动页面  ·  ${labels[library.startupPage]}") {
                        tvTools.choose("启动页面", labels, startup, { choice ->
                            library.startupPage = choice
                            startup.text = "启动页面  ·  ${labels[choice]}"
                        }, selected = library.startupPage)
                    }
                    if (!handset) toggle("长辈模式 · 大字选剧", library.seniorMode, ::setSeniorMode)
                    toggle("随心看自动播放", library.homeAutoplay) { library.homeAutoplay = it }
                    val clocks = listOf("关闭", "操作时显示", "始终显示")
                    lateinit var clock: TextView
                    clock = setting("播放时钟  ·  ${clocks[library.clockMode]}") {
                        tvTools.choose("播放时钟", clocks, clock, { choice ->
                            library.clockMode = choice
                            clock.text = "播放时钟  ·  ${clocks[choice]}"
                        }, selected = library.clockMode)
                    }
                }
                3 -> {
                    content.addView(text(accountSettingsLabel(), 15f, muted).apply {
                        settingsAccountStatus = this
                        setPadding(0, 0, 0, dp(14))
                    })
                    setting("登录与账户管理") { cloudAccount.show() }
                    setting("手机控制台 · 搜索 / 遥控 / 账户片单") { phoneConsole.show(null) }
                }
                4 -> {
                    lateinit var about: TextView
                    about = setting("关于hongguoTV") {
                        tvTools.info("关于hongguoTV", "hongguoTV · 非官方客户端\n基于 N3urda/hongguoTV\n功能同步：tsukiyo-zero/hongguoTV\n版本：${BuildConfig.VERSION_NAME}\n项目：https://github.com/N3urda/hongguoTV\n\n本应用与红果官方无隶属关系。", about)
                    }
                    lateinit var license: TextView
                    license = setting("开源许可") {
                        tvTools.info("开源许可", "本原生版以 GPL-3.0 发布。\n内容协议与加密处理移植自 drpys（22261ad）。\nAndroidX Media3 / OkHttp：Apache-2.0\nKotlin：Apache-2.0\nBouncy Castle：MIT\n完整源码和许可证见 GitHub：N3urda/hongguoTV。", license)
                    }
                }
            }
            settingsRows = entries.toList()
            settingsRows.forEachIndexed { position, view ->
                view.nextFocusLeftId = buttons[index].id
                view.nextFocusRightId = view.id
                view.nextFocusUpId = settingsRows.getOrNull(position - 1)?.id ?: if (handset) View.NO_ID else nav[tab].id
                view.nextFocusDownId = settingsRows.getOrNull(position + 1)?.id ?: view.id
                val paint = view.onFocusChangeListener
                view.setOnFocusChangeListener { target, focused ->
                    paint?.onFocusChange(target, focused)
                    if (focused) settingsPositions[index] = position
                }
            }
            buttons.forEachIndexed { category, view ->
                view.nextFocusRightId = settingsRows[settingsPositions[index].coerceAtMost(settingsRows.lastIndex)].id
                view.nextFocusUpId = buttons.getOrNull(category - 1)?.id ?: if (handset) View.NO_ID else nav[tab].id
                view.nextFocusDownId = buttons.getOrNull(category + 1)?.id ?: view.id
                view.background = TvVisual.row(this@MainActivity, view.hasFocus(), category == index, category = true)
                view.setTextColor(if (view.hasFocus() || category == index) TvVisual.focusedValue else muted)
            }
            nav.forEach { it.nextFocusDownId = buttons[index].id }
        }
        render(settingsGroup)
        val scale = if (restoreInterfaceScaleFocus) settingsRows.firstOrNull { it.tag == "interface-scale" } else null
        restoreInterfaceScaleFocus = false
        if (!handset) {
            parent.addView(text("↑↓ 选择  ·  → 进入选项  ·  ← 返回分类  ·  返回：分类 / 顶部导航", 12f, Color.rgb(112, 122, 140)).apply { setPadding(0, dp(12), 0, 0) })
            val focused = scale ?: settingsRows.getOrNull(settingsPositions[settingsGroup].coerceAtMost(settingsRows.lastIndex))
            focused?.requestFocus()
        }
        scale?.post {
            if (scale.isAttachedToWindow) {
                if (handset) scroll.smoothScrollTo(0, scale.top)
                else scroll.requestChildFocus(content, scale)
            }
        }
    }

    private fun saveSearchDraft() {
        (searchInput as? EditText)?.let { searchDraft = it.text.toString() }
    }

    private fun clearSearch() {
        query = ""
        searchDraft = ""
        page = 1
        catalog = emptyList()
        hasMore = false
        catalogFocus = ""
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(searchInput?.windowToken, 0)
        showCatalog(load = false)
    }

    // 统一接收键盘、历史等来源的搜索词，保存历史并重置到第一页。
    private fun runSearch(value: String) {
        val clean = value.trim().take(80)
        if (clean.isEmpty()) {
            clearSearch()
            return
        }
        (searchInput as? EditText)?.let {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(it.windowToken, 0)
        }
        library.rememberSearch(clean, ContentType.SHORT)
        searchEditState = tvSearchPanel?.capture()
        searchDraft = clean
        query = clean
        submittedSearch = clean
        tab = 7
        page = 1
        catalogFocus = ""
        showCatalog(true)
    }

    private fun showSearchHistory(anchor: View) {
        val history = library.searches().distinctBy { it.query }
        if (history.isEmpty()) {
            tvTools.info("搜索历史", "搜索过的剧名会保存在这里，最多保留 20 条。", anchor)
            return
        }
        tvTools.choose(
            "搜索历史",
            history.map { it.query },
            anchor,
            { index -> runSearch(history[index].query) },
            "清空历史",
        ) {
            tvTools.confirm("清空搜索历史", "清除本机保存的搜索词？", anchor) { library.clearSearches() }
        }
    }

    private fun manageHistory(series: Series, anchor: View?) {
        tvTools.choose(
            series.title,
            listOf("继续观看", if (library.watched(series.id)) "恢复未看状态" else "标记整剧已看", "删除这条记录"),
            anchor,
            { index ->
                when (index) {
                    0 -> openDetail(series, true)
                    1 -> {
                        library.setWatched(series.id, !library.watched(series.id))
                        catalogFocus = series.id
                        showCatalog()
                    }
                    2 ->
                        tvTools.confirm("删除本机观看记录", "删除《${series.title}》的本机观看进度？收藏会保留。", anchor) {
                            library.removeHistory(series.id)
                            showCatalog()
                        }
                }
            },
        )
    }

    private fun deleteSelectedHistory(rows: List<WatchProgress>, anchor: View?) {
        tvTools.chooseForDeletion("批量删除本机观看记录", rows.map { it.series.title }, anchor) { selected ->
            val ids = selected.map { rows[it].series.id }.toSet()
            tvTools.confirm("删除本机观看记录", "确认删除所选 ${ids.size} 条本机观看记录？", anchor) {
                library.removeHistory(ids)
                if (catalogFocus in ids) catalogFocus = ""
                showCatalog()
            }
        }
    }

    // 作品详情入口：衔接来源页面、详情数据与后续观看操作。
    private fun openDetail(
        series: Series,
        resume: Boolean = false,
        autoplay: Boolean = true,
        cloudProgress: CloudProgress? = null,
        fromRelated: Boolean = false,
        fromHome: Boolean = false,
        fromPhone: Boolean = false,
    ) {
        if (library.kidsMode && (fromPhone || !kidsCatalog.allows(series.id))) return
        if (handset && screen == "phone") phoneUi.rememberPosition()
        val trial = if (fromHome && resume) homeFeed?.currentPlayback(series.id) else null
        val trialEpisodeId = trial?.episodeId
        val trialSource = trial?.video?.preparedSource()
        val trialCapturedAt = android.os.SystemClock.elapsedRealtime()
        val trialMaxQuality = trialSource?.let { playbackMaxQuality(trialEpisodeId) }
        if (!fromRelated) detailTrail.clear()
        suppressedNextSeriesId = null
        relatedSection = null
        val accountScope = cloudAccount.historyScope
        detailCloudScope = accountScope
        detailCloudProgress =
            cloudProgress ?: if (!resume || fromHome) cloudAccount.progress(series.id) else null
        pendingDetail = series
        detailAutoplay = autoplay
        invalidatePage()
        releaseCatalogViews()
        screen = "detail"
        homePlayback = fromHome
        phonePlayback = fromPhone
        directPlayback = resume && !fromHome
        detail = null
        synopsisExpanded = false
        val body = if (handset) {
            setViewingSystemBars(immersive = false)
            phoneUi.frame(root).apply {
                addView(phoneUi.lineAction("‹ 返回") { goBack() })
                addView(phoneUi.message(series.title))
            }
        } else base(series.title)
        message(body, "正在加载剧集…")
        work(
            { repository.detail(series) },
            { result ->
                detail = result
                library.observeFavorite(
                    series.id,
                    result.episodes.size,
                    System.currentTimeMillis(),
                    acknowledge = true,
                )
                if (
                    cloudProgress != null &&
                        (accountScope != cloudAccount.historyScope || !cloudAccount.signedIn)
                ) {
                    showCatalog()
                    return@work
                }
                val progress = detailProgress(result, preferCloud = cloudProgress != null)
                val target =
                    ResumePlayback.target(
                        result.episodes,
                        progress?.episodeId,
                        progress?.position ?: 0,
                        progress?.completed == true,
                    )
                episodeIndex = target.index
                group = episodeIndex / 20
                if (!resume) {
                    showDetail(false)
                    return@work
                }
                val episodeId = result.episodes.getOrNull(target.index)
                if (trial != null && trialSource != null && episodeId != null && episodeId == trialEpisodeId &&
                    trialMaxQuality == playbackMaxQuality(episodeId) &&
                    qualityRecovery.accepts(episodeId, trial.track) &&
                    acceptsPlaybackTrack(trial.track, playbackSafety, decoderMode(episodeId), decoderScope(episodeId), library.autoQualityDowngrade) &&
                    android.os.SystemClock.elapsedRealtime() - trialCapturedAt in 0..15_000
                ) {
                    cancelPrefetch()
                    val key = "$episodeId:$trialMaxQuality"
                    val opened = OpenedStream(trialSource.open(repository.http), trial.rendition, trial.tiers, trial.track)
                    preparedNext.complete(preparedNext.begin(key), key, opened)
                }
                playEpisode(target.index, target.position, autoplay = detailAutoplay)
            },
            { problem ->
                // 断网打不开详情时，用已缓存的这一集直接续播，不再卡在错误页。
                fun unavailable() = error(body, problem) {
                    if (cloudProgress != null && accountScope != cloudAccount.historyScope)
                        showCatalog()
                    else openDetail(series, resume, detailAutoplay, cloudProgress, fromRelated, fromHome, fromPhone)
                }
                if (!resume) unavailable()
                else {
                    val preferred = library.progress(series.id)?.episodeId
                    work({
                        offline.cachedEpisode(series.id, preferred)?.let { it to offline.episodeNumber(it) }
                    }, { cached ->
                        if (cached == null) unavailable()
                        else playCachedEpisode(series, cached.first, cached.second, detailAutoplay)
                    }, { unavailable() })
                }
            },
        )
    }

    private fun detailProgress(data: Detail, preferCloud: Boolean = false): WatchProgress? =
        ResumePlayback.progress(
            data,
            library.progress(data.series.id),
            detailCloudProgress?.takeIf {
                cloudAccount.signedIn && detailCloudScope == cloudAccount.historyScope
            },
            preferCloud,
        )

    private fun showDetail(focusEpisode: Boolean) {
        invalidatePage()
        releaseCatalogViews()
        screen = "detail"
        val data = detail ?: return showCatalog()
        if (library.kidsMode) {
            if (!kidsCatalog.allows(data.series.id)) return showCatalog()
            val body = base(data.series.title)
            group = group.coerceIn(0, data.episodes.lastIndex.coerceAtLeast(0) / 20)
            val selector = EpisodeSelectorView(
                this, data.episodes.size, episodeIndex, group, 0, false,
                onGroup = { group = it; showDetail(false) },
                onJump = { focused, anchor -> tvTools.episodePicker(data.episodes.size, focused, anchor, ::playSelectedEpisode) },
                onSelect = ::playSelectedEpisode,
            episodeStatus = { library.insights.episode(data.series.id, data.episodes[it])?.label },
            )
            body.addView(selector)
            selector.episodes.firstOrNull()?.requestFocus()
            return
        }
        if (handset) {
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            setViewingSystemBars(immersive = false)
            val progress = detailProgress(data)
            val target = ResumePlayback.target(data.episodes, progress?.episodeId, progress?.position ?: 0, progress?.completed == true)
            phoneUi.showDetail(
                root, data, target, episodeIndex,
                play = { index, position -> playEpisode(index, position) },
                back = ::goBack,
                cloudFavorite = ::accountFavoriteAction,
            )
            return
        }
        val body = base("剧集详情")
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val content = column()
        scroll.addView(content)
        body.addView(scroll, lp(-1, 0).apply { weight = 1f })
        val hero = row()
        hero.gravity = Gravity.TOP
        hero.setPadding(0, dp(12), 0, dp(12))
        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = TvStyle.shape(this@MainActivity, TvStyle.surface, radius = 7)
            clipToOutline = true
        }
        hero.addView(
            image,
            lp(dp(123), (dp(123) / TvStyle.POSTER_ASPECT).roundToInt()).apply {
                rightMargin = dp(24)
            },
        )
        loadCover(image, data.series.cover)
        val info = column()
        hero.addView(info, lp(0, -2).apply { weight = 1f })
        info.addView(
            text(data.series.title, 26f).apply {
                setTypeface(null, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        info.addView(
            text("${data.episodes.size} 集  ·  ${data.series.tags}", 13f, TvStyle.muted).apply {
                maxLines = 1
                setPadding(0, dp(8), 0, dp(8))
            }
        )
        val description = data.series.description.ifBlank { "选择剧集开始观看" }
        val synopsis =
            text(description, 14f, muted).apply {
                setLineSpacing(dp(3).toFloat(), 1f)
                maxLines = if (synopsisExpanded) 20 else 2
                ellipsize = TextUtils.TruncateAt.END
            }
        info.addView(synopsis)
        var production: Producer? = null
        var retryProducer: () -> Unit = {}
        lateinit var producerButton: TextView
        producerButton = addButton(info, "制作方 · 正在读取…") {
            val producer = production
            if (producer == null) retryProducer()
            else {
                producerDialog?.close()
                producerDialog = ProducerWorksDialog(this, repository, producer, data.series, producerButton, ::loadCover) { target ->
                    if (target.id != data.series.id) {
                        if (detailTrail.size >= 10) detailTrail.removeFirst()
                        detailTrail.addLast(DetailVisit(data, episodeIndex, group, detailCloudProgress, detailCloudScope))
                        openDetail(target, fromRelated = true)
                    }
                }
            }
        }
        producerButton.textSize = 13f
        producerButton.isEnabled = false
        val actions = row()
        actions.setPadding(0, dp(12), 0, 0)
        info.addView(actions)
        val progress = detailProgress(data)
        val resumeIndex =
            progress?.let { data.episodes.indexOf(it.episodeId).takeIf { n -> n >= 0 } } ?: 0
        val watched = library.watched(data.series.id)
        val continueTarget =
            ResumePlayback.target(
                data.episodes,
                progress?.episodeId,
                progress?.position ?: 0,
                progress?.completed == true,
            )
        val play =
            addButton(
                actions,
                if (watched) "重新观看"
                else if (progress != null) "继续第 ${continueTarget.index+1} 集" else "开始观看",
            ) {
                // 点击时重新读取进度，避免账号切换后仍使用界面创建时捕获的旧账号记录。
                val current = detailProgress(data)
                val target =
                    ResumePlayback.target(
                        data.episodes,
                        current?.episodeId,
                        current?.position ?: 0,
                        current?.completed == true,
                    )
                playEpisode(if (watched) 0 else target.index, if (watched) 0 else target.position)
            }
        lateinit var detailComments: TextView
        detailComments =
            addButton(actions, "评论 · 第 ${episodeIndex+1} 集") { social.showComments(detailComments) }
        val secondary = row().apply { setPadding(0, dp(8), 0, 0) }
        info.addView(secondary)
        accountFavoriteButton =
            addButton(secondary, detailFavoriteLabel(data.series.id)) {
                if (cloudAccount.signedIn) {
                    accountFavoriteAction(data.series, accountFavoriteButton)
                } else {
                    favoriteMonitor.stop()
                    val saved = library.toggle(data.series)
                    if (saved)
                        library.observeFavorite(
                            data.series.id,
                            data.episodes.size,
                            System.currentTimeMillis(),
                            acknowledge = true,
                        )
                    accountFavoriteButton?.text = detailFavoriteLabel(data.series.id)
                }
            }
        lateinit var synopsisButton: TextView
        synopsisButton =
            addButton(secondary, if (synopsisExpanded) "收起简介" else "完整简介") {
                val previousScroll = scroll.scrollY
                synopsisExpanded = !synopsisExpanded
                synopsis.maxLines = if (synopsisExpanded) 20 else 2
                synopsisButton.text = if (synopsisExpanded) "收起简介" else "完整简介"
                scroll.post { scroll.scrollTo(0, previousScroll) }
            }
        content.addView(hero)
        content.addView(text("选集分组 · 共 ${data.episodes.size} 集", 12f, muted).apply {
            setPadding(0, dp(12), 0, dp(6))
        })
        group = group.coerceIn(0, data.episodes.lastIndex / 20)
        val selector = EpisodeSelectorView(
            this, data.episodes.size, episodeIndex, group, resumeIndex, progress?.completed == true,
            onGroup = { index ->
                group = index
                showDetail(true)
                root.findViewWithTag<View>("episode-group-$index")?.requestFocus()
            },
            onJump = { focused, anchor ->
                tvTools.episodePicker(data.episodes.size, focused, anchor, ::playSelectedEpisode)
            },
            onSelect = ::playSelectedEpisode,
        )
        content.addView(selector)
        val groupButtons = selector.groupButtons
        val jump = selector.jump
        val episodes = selector.episodes
        val primary = listOf(play, detailComments)
        play.setTextColor(accent)
        val secondaryActions = listOf(accountFavoriteButton!!, synopsisButton)
        secondaryActions.forEach {
            it.textSize = 13f
            it.setTextColor(muted)
        }
        producerButton.nextFocusDownId = play.id
        primary.forEachIndexed { i, v ->
            v.nextFocusUpId = producerButton.id
            v.nextFocusLeftId = primary.getOrNull(i - 1)?.id ?: v.id
            v.nextFocusRightId = primary.getOrNull(i + 1)?.id ?: v.id
            v.nextFocusDownId = secondaryActions[minOf(i, secondaryActions.lastIndex)].id
        }
        secondaryActions.forEachIndexed { i, v ->
            v.nextFocusUpId = primary[minOf(i, primary.lastIndex)].id
            v.nextFocusLeftId = secondaryActions.getOrNull(i - 1)?.id ?: v.id
            v.nextFocusRightId = secondaryActions.getOrNull(i + 1)?.id ?: v.id
            v.nextFocusDownId = groupButtons[group].id
        }
        groupButtons.forEachIndexed { index, item ->
            item.nextFocusLeftId = groupButtons.getOrNull(index - 1)?.id ?: item.id
            item.nextFocusRightId = groupButtons.getOrNull(index + 1)?.id ?: jump.id
            item.nextFocusUpId = secondaryActions.first().id
            item.nextFocusDownId = episodes.firstOrNull()?.id ?: item.id
        }
        jump.nextFocusLeftId = groupButtons.last().id
        jump.nextFocusUpId = secondaryActions.last().id
        jump.nextFocusDownId = episodes.firstOrNull()?.id ?: jump.id
        episodes.take(10).forEach { it.nextFocusUpId = groupButtons[group].id }
        fun showProducer(producer: Producer?) {
            production = producer
            producerButton.text = producer?.let { "制作方：${it.name} · 查看作品 ›" } ?: "制作方：暂无资料"
            producerButton.isEnabled = producer != null
        }
        fun producerFailed(problem: Throwable) {
            producerButton.text = if (problem is EmptyProducerResponseException) {
                "制作方接口返回空内容 · 重试"
            } else "制作方资料读取失败 · 重试"
            producerButton.isEnabled = true
        }
        lateinit var section: RelatedWorksView
        fun loadRelated(force: Boolean = false) {
            section.loading()
            work(
                {
                    val related = runCatching { repository.related(data.series.id, force) }
                    if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                    related to runCatching { repository.producer(data.series.id) }
                },
                { (related, credit) ->
                    related.fold({ section.show(RelatedWorks.ordered(data.series, it)) }, { section.failed() })
                    credit.fold(::showProducer, ::producerFailed)
                },
                { problem -> section.failed(); producerFailed(problem) },
            )
        }
        section =
            RelatedWorksView(
                this,
                episodes,
                ::loadCover,
                cloudAccount::reservationLabel,
                { related, anchor ->
                    if (related.upcoming) {
                        if (!cloudAccount.signedIn) cloudAccount.show()
                        else {
                            val scope = cloudAccount.historyScope
                            cloudAccount.reserve(related) { message ->
                                if (screen == "detail" && detail?.series?.id == data.series.id &&
                                    scope == cloudAccount.historyScope)
                                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                            }
                        }
                    } else {
                        if (detailTrail.size >= 10) detailTrail.removeFirst()
                        detailTrail.addLast(
                            DetailVisit(
                                data,
                                episodeIndex,
                                group,
                                detailCloudProgress,
                                detailCloudScope,
                            )
                        )
                        openDetail(related.series, fromRelated = true)
                    }
                },
                { loadRelated(true) },
            )
        retryProducer = {
            producerButton.text = "制作方 · 正在读取…"
            producerButton.isEnabled = false
            work({ repository.producer(data.series.id) }, ::showProducer, ::producerFailed)
        }
        relatedSection = section
        content.addView(section)
        if (cloudAccount.signedIn && cloudAccount.reservationState(false).message == "尚未读取预约记录")
            cloudAccount.refreshReservations()
        loadRelated()
        if (
            cloudAccount.signedIn &&
                !cloudAccount.favoriteState().loaded &&
                !cloudAccount.favoriteState().loading
        )
            cloudAccount.refreshFavorites()
        if (focusEpisode)
            episodes
                .getOrNull((episodeIndex - group * 20).coerceIn(0, episodes.lastIndex))
                ?.requestFocus()
        else play.requestFocus()
    }

    // 正式播放入口：准备指定剧集的播放资源与播放器状态。
    private fun playEpisode(
        index: Int,
        position: Long = 0,
        autoplay: Boolean = true,
        recovering: Boolean = false,
        autoDowngrade: Boolean = false,
        automaticNext: Boolean = false,
        recreateView: Boolean = false,
    ) {
        rightKey.cancel()
        clearSegment()
        val keepOverlayHidden = screen == "player" && !panel && hud.visibility != View.VISIBLE
        val restoreControls = automaticNext && panel && !playError
        val restoreTouchControls = touchControls
        val restoreControlTag = if (restoreControls) controls.findFocus()?.tag else null
        if (automaticNext) {
            if (pendingEpisodeTarget != null) return
            automaticEpisodeFrom = episodeIndex
            automaticEpisodeAt = android.os.SystemClock.uptimeMillis()
        } else {
            automaticEpisodeFrom = -1
            automaticEpisodeAt = -1L
        }
        cancelEpisodeSwitch()
        cancelNextSeason()
        seasonSuppressed = false
        updater.interrupt()
        social.reset()
        val data = detail ?: return
        if (library.kidsMode && !kidsCatalog.allows(data.series.id)) return
        val feedPlayer = handset && phoneFeed != null
        if (nextSeriesFor != null && nextSeriesFor != data.series.id) cancelNextSeries()
        var playbackStarted = android.os.SystemClock.elapsedRealtime()
        val keepRecoveryStatus = recovering || (screen == "player" && playError && index == episodeIndex)
        val surfaceRotation = if (handset) 0 else library.videoRotation
        val reuse =
            screen == "player" && player != null && playerView != null && (!playError || recovering) && !recreateView
                && ((playerView?.videoSurfaceView is TextureView) ==
                    PlaybackSurface.usesTexture(surfaceRotation, PlaybackSurface.deviceForcesTexture))
        library.setWatched(data.series.id, false)
        val selectedIndex = index.coerceIn(0, data.episodes.lastIndex)
        if (
            position == 0L &&
                autoplay &&
                !recovering &&
                !playError &&
                queuedEpisode == selectedIndex &&
                queuedNext != null &&
                player?.hasNextMediaItem() == true
        ) {
            requestedAutoplay = true
            pausedForLifecycle = false
            player?.seekToNextMediaItem()
            player?.play()
            return
        }
        val requestedId = data.episodes[selectedIndex]
        if (screen != "player" || requestedId != playbackEpisodeId) resetEpisodeRecovery()
        val requestedQuality = requestedPlaybackQuality(requestedId)
        val maxQuality = qualityRecovery.maximum(requestedId, requestedQuality)
        val prepareKey = "$requestedId:$maxQuality"
        val failureScope = decoderScope(requestedId)
        val selectedDecoderMode = decoderMode(requestedId)
        // Retain a nearly completed prefetch while keeping most of the foreground deadline available.
        val pending =
            if (position == 0L && !recovering) claimPendingPreparation(prepareKey) else null
        val prefetched =
            if (!recovering && pending == null) preparedNext.take(prepareKey)
            else null
        val claimedHttp =
            if (prefetched != null) prefetchHttp.also { prefetchHttp = null } else null
        android.util.Log.i(
            "HongguoTV",
            "Episode transition target=${selectedIndex+1} cached=${prefetched!=null} warmupAttempts=$prefetchAttempts warmupRunning=${prefetchJob?.isDone==false}",
        )
        saveProgress()
        library.flush()
        invalidatePage()
        relayStopAsync() // 换集即结束上一会话；伴机兜底会另起新会话
        favoriteMonitor.stop()
        releaseCatalogViews()
        if (reuse) {
            cancelRecovery()
            cancelPrefetchState(keepPrepared = pending != null)
            tvTools.close()
            episodePanel?.dismiss()
            episodePanel = null
            playerListener?.let { player?.removeListener(it) }
            playerListener = null
            player?.stop()
            player?.clearMediaItems()
            video?.close()
            video = null
            closeTransport(playbackHttp)
            playbackHttp = null
            hideSeekHint()
            main.removeCallbacks(hideHud)
            main.removeCallbacks(seekRunnable)
            pendingSeek = null
        } else releasePlayer(keepPrepared = pending != null)
        artwork.cancelPage(clearMemory = true)
        playbackHttp = claimedHttp
        video = prefetched?.video
        var firstReady = true
        if (!recovering) {
            recovery.reset()
            allowSlowRecovery = false
            waitForEmptyPlaybackModels = false
            playbackPreparationUntil = android.os.SystemClock.elapsedRealtime() + PLAYBACK_PREPARATION_MILLIS
            autoRecoveredPlay = false
        }
        autoRecovery = false
        readySince = 0
        startPosition = position.coerceAtLeast(0)
        requestedAutoplay = autoplay
        if (autoplay) sleepStopped = false
        screen = "player"
        if (handset) setViewingSystemBars(immersive = true)
        episodeIndex = selectedIndex
        group = episodeIndex / 20
        panel = false
        playError = false
        waitForEpisodeFrame(resetRetry = !recovering)
        hideAutoplayOverlay = (automaticNext || keepOverlayHidden) && !keepRecoveryStatus
        recoveryDisplayActive = keepRecoveryStatus
        relayAttempted = false
        relaySlowHintShown = false
        stopRelaySpeedWatch()
        playbackReady = false
        episodeDuration = 0
        quality = ""
        attemptedQuality = 0
        currentTrack = null
        currentRendition = null
        currentTiers = emptyList()
        if (!autoDowngrade) autoDowngrades = 0
        pausedForLifecycle = !autoplay
        player?.playWhenReady = requestedAutoplay
        prefetchAttempts = 0
        prefetchAttemptAt = 0
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!reuse) {
            root.removeAllViews()
            root.setBackgroundColor(Color.BLACK)
            val view =
                PlaybackSurface.playerView(this, surfaceRotation).apply {
                    useController = false
                    resizeMode = frameResizeMode()
                    setKeepContentOnPlayerReset(true)
                    setShutterBackgroundColor(Color.BLACK)
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    setOnClickListener { toggleTouchControls() }
                    installEpisodeSwipe { direction, downTime -> skipEpisode(direction, downTime) }
                    isFocusable = false
                }
            playerView = view
            root.addView(view, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            if (handset) {
                root.addView(phoneVideoSurface(feedPlayer), FrameLayout.LayoutParams(-1, -1))
            }
            if (!handset) {
                view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyVideoRotation() }
                view.post { if (playerView === view) applyVideoRotation() }
            }
            persistentBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progressTintList = android.content.res.ColorStateList.valueOf(accent)
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = View.GONE
            }
            root.addView(persistentBar, FrameLayout.LayoutParams(-1, dp(3), Gravity.BOTTOM))
            seekHint = text("", 18f, Color.WHITE).apply {
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = rounded(Color.argb(150, 11, 15, 21))
                visibility = View.GONE
            }
            root.addView(seekHint, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            if (!library.kidsMode) social.attach(root)
            playbackStatus = column().apply {
                gravity = Gravity.END
                playbackClock = TextClock(this@MainActivity).apply {
                    format12Hour = "HH:mm"
                    format24Hour = "HH:mm"
                    textSize = 18f
                    setTextColor(Color.WHITE)
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    background = rounded(Color.argb(150, 11, 15, 21))
                    isFocusable = false
                }.also { addView(it, lp(-2, -2)) }
                playbackNetworkSpeed = text("网速 —", 14f, Color.WHITE).apply {
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    background = rounded(Color.argb(150, 11, 15, 21))
                    visibility = View.GONE
                }.also { addView(it, lp(-2, -2)) }
            }.also { status ->
                root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or if (feedPlayer) Gravity.START else Gravity.END))
            }
            hud =
                column().apply {
                    background =
                        GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            intArrayOf(Color.TRANSPARENT, Color.argb(240, 11, 15, 21)),
                        )
                }
            playbackTitle =
                text("", 23f, Color.WHITE).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTypeface(null, Typeface.BOLD)
                    if (handset) setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
                }
            val titleRow = row()
            if (!feedPlayer) titleRow.addView(playbackTitle, lp(0, -2).apply { weight = 1f })
            touchExit = button("退出全屏") { returnToDetail() }.apply {
                tag = "exit-fullscreen"
                minHeight = dp(48)
                isFocusable = false
                visibility = View.GONE
            }.also { titleRow.addView(it, lp(-2, -2)) }
            if (!feedPlayer) hud.addView(titleRow)
            playbackText = text("", 15f, Color.LTGRAY).apply {
                setPadding(0, dp(10), 0, dp(9))
                if (handset) setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
            }
            hud.addView(playbackText)
            progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progressTintList = android.content.res.ColorStateList.valueOf(accent)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(surface)
            }
            hud.addView(progressBar, lp(-1, dp(4)))
            touchSeekBar = buildTouchSeekBar().also { hud.addView(it, lp(-1, dp(48))) }
            remotePlaybackGuide =
                text("观看时 ↑ 上一集  ↓ 下一集  ← → 快退/快进\n确认 暂停/继续并打开菜单 · 菜单键 打开菜单", 13f, Color.LTGRAY)
                    .apply { setPadding(0, dp(12), 0, 0) }
                    .also { hud.addView(it) }
            controls =
                column().apply {
                    setPadding(0, dp(12), 0, 0)
                    visibility = View.GONE
                }
            hud.addView(controls)
            val overlay = ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                addView(hud)
            }
            val bottom = if (feedPlayer) phoneFeedFooter(overlay) else overlay
            root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            if (feedPlayer) {
                lateinit var settings: TextView
                settings = phoneUi.playbackAction("播放设置", "playback-settings") { showPlaybackSettings(settings) }
                root.addView(settings, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(28)
                    marginEnd = dp(16)
                })
            }
            fitPlaybackOverlay()
        }
        playbackTitle.text = "${data.series.title}  ·  第 ${playingEpisodeNumber()} 集"
        playbackText.text = preparingPlaybackText(recoveryDisplayActive, lastPlaybackFailure, false)
        progressBar.progress = 0
        setTouchOverlayVisible(false)
        main.removeCallbacks(hideHud)
        hud.visibility = if (hideAutoplayOverlay) View.GONE else View.VISIBLE
        updateClock()
        updatePlaybackNetworkSpeed(android.os.SystemClock.elapsedRealtime())
        controls.removeAllViews()
        controls.visibility = if (recoveryDisplayActive) View.VISIBLE else View.GONE
        if (recoveryDisplayActive) {
            addButton(controls, "取消恢复") { stopPreparingPlayback() }
            addButton(controls, "返回选集") { returnToDetail(true) }
        }
        transportPlay = null
        sleepButton = null
        if (restoreControls) {
            showPanel(touch = restoreTouchControls)
            if (restoreControlTag != null) controls.findViewWithTag<View>(restoreControlTag)?.requestFocus()
        }
        syncMediaSession()
        playbackEpisodeId = requestedId
        playingLocal = false
        val ticket = generation
        var usedPending = false
        work(
            {
                val remaining = if (slowRecoveryAllowed) PLAYBACK_PREPARATION_MILLIS else
                    playbackPreparationUntil - android.os.SystemClock.elapsedRealtime()
                if (remaining <= 0) throw java.net.SocketTimeoutException("播放准备超时")
                RequestScope.withDeadline(System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(remaining)) {
                    // 已离线缓存：完全跳过网络取流，断网也能直接播放。
                    if (playableCache(requestedId) != null) {
                        prefetched?.video?.close()
                        null
                    }
                    else {
                        val prepared =
                            prefetched
                                ?: pending?.let {
                                    awaitPreparedEpisode(it, remaining).also { ready -> usedPending = ready != null }
                                }
                        prepared
                            ?: openStream(
                                repository.http,
                                repository,
                                requestedId,
                                maxQuality,
                                { !library.autoQualityDowngrade || playbackSafety.accepts(it) && CodecCapabilities.supports(it, failureScope) },
                                recentPlaybackSources,
                                metadataAhead = data.episodes.drop(selectedIndex + 1).take(2),
                                allowQualityFallback = library.autoQualityDowngrade,
                                preferFullHd = true,
                            ) {
                                qualityRecovery.accepts(requestedId, it) &&
                                    acceptsPlaybackTrack(it, playbackSafety, selectedDecoderMode, failureScope, library.autoQualityDowngrade)
                            }
                            ?: throw java.io.IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
                    }
                }
            },
            { opened ->
                if (promotedPreparation === pending) promotedPreparation = null
                if (pending != null) {
                    if (usedPending) playbackHttp = pending.http else closeTransport(pending.http)
                }
                val local = if (opened == null) playableCache(requestedId) else null
                playingLocal = local != null
                val remote = opened?.video
                if (opened != null && remote != null) {
                    video = remote
                    applyOpenedStream(opened, requestedQuality)
                } else {
                    video = null
                    quality = "本地"
                    attemptedQuality = 0
                    currentTrack = null
                    currentRendition = null
                    currentTiers = emptyList()
                }
                val p =
                    ensurePlayer()
                p.setPlaybackSpeed(library.playbackSpeed)
                val listener =
                    object : Player.Listener {
                        private fun active() =
                            player === p &&
                                generation == ticket &&
                                p.currentMediaItem?.mediaId == data.episodes.getOrNull(episodeIndex)

                        override fun onPlaybackStateChanged(state: Int) {
                            if (!active()) return
                            if (state == Player.STATE_READY) {
                                if (!p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                                    playerFailure(
                                        PlaybackException(
                                            "资源没有可解码的视频轨道",
                                            null,
                                            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                                        )
                                    )
                                    return
                                }
                                playbackReady = true
                                episodeDuration = p.duration.coerceAtLeast(0)
                                if (firstReady) {
                                    firstReady = false
                                    readySince = android.os.SystemClock.elapsedRealtime()
                                    android.util.Log.i(
                                        "HongguoTV",
                                        "Playback ready episode=${episodeIndex+1} preloaded=${prefetched!=null} reused=$reuse elapsedMs=${readySince-playbackStarted}",
                                    )
                                }
                                if (hud.visibility == View.VISIBLE || library.alwaysShowProgress) updatePlaybackText()
                            }
                            syncMediaSession()
                            if (state == Player.STATE_ENDED) {
                                saveProgress(true)
                                if (sleepTimer.episodeEnded()) stopForSleep()
                                else if (pendingEpisodeTarget != null) return
                                else if (
                                    foreground &&
                                        requestedAutoplay &&
                                        !pausedForLifecycle &&
                                        library.autoNext &&
                                        episodeIndex < data.episodes.lastIndex
                                )
                                    playEpisode(episodeIndex + 1, automaticNext = true)
                                else {
                                    val continueSeason = requestedAutoplay
                                    requestedAutoplay = false
                                    p.pause()
                                    playbackText.text = "本集已结束"
                                    showPanel()
                                    if (continueSeason && foreground && !pausedForLifecycle && !sleepStopped && library.autoNext &&
                                        episodeIndex == data.episodes.lastIndex &&
                                        !finishSeason(data)) finishSeries(data)
                                }
                            }
                        }

                        override fun onRenderedFirstFrame() {
                            if (active() && waitingForFirstFrame) {
                                playbackFirstFrame()
                                android.util.Log.i(
                                    "HongguoTV",
                                    "Playback first frame episode=${episodeIndex+1} preloaded=${prefetched!=null} reused=$reuse elapsedMs=${android.os.SystemClock.elapsedRealtime()-playbackStarted}",
                                )
                            }
                        }

                        override fun onIsPlayingChanged(playing: Boolean) {
                            if (active()) {
                                if (hud.visibility == View.VISIBLE) showHud()
                                syncMediaSession()
                            }
                        }

                        override fun onPlaybackParametersChanged(parameters: PlaybackParameters) {
                            if (active()) syncMediaSession()
                        }

                        override fun onPositionDiscontinuity(
                            oldPosition: Player.PositionInfo,
                            newPosition: Player.PositionInfo,
                            reason: Int,
                        ) {
                            if (
                                player === p &&
                                    generation == ticket &&
                                    newPosition.mediaItem?.mediaId ==
                                        queuedNext?.let {
                                            data.episodes.getOrNull(queuedEpisode)
                                        } &&
                                    reason in
                                        listOf(
                                            Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                                            Player.DISCONTINUITY_REASON_SEEK,
                                        )
                            ) {
                                if (
                                    advanceQueuedEpisode(
                                        oldPosition.positionMs,
                                        reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                                    )
                                ) {
                                    playbackStarted = android.os.SystemClock.elapsedRealtime()
                                    firstReady = true
                                }
                            }
                            if (active()) syncMediaSession()
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            if (active() && !playError) playerFailure(error)
                        }
                    }
                playerListener = listener
                p.addListener(listener)
                val source = when {
                    local != null -> localSource(local, requestedId)
                    remote != null -> episodeSource(remote, requestedId)
                    else -> { playerFailure(java.io.IOException("视频源已失效")); return@work }
                }
                p.setMediaSource(source)
                p.seekTo(position.coerceAtLeast(0))
                p.prepare()
                p.playWhenReady =
                    foreground && requestedAutoplay && !pausedForLifecycle && episodePanel == null
            },
            { problem ->
                cancelPromotedPreparation()
                playerFailure(problem)
            },
        )
        // work() 会先取消上一项工作，因此在它建立新任务之后绑定本次接管资源。
        promotedPreparation = pending
    }

    private fun claimPendingPreparation(key: String): PendingEpisodePreparation? {
        if (prefetchedFor != key || preparedNext.isFresh(key)) return null
        val job = prefetchJob?.takeIf { !it.isDone } ?: return null
        val ticket = preparedNext.ticketFor(key) ?: return null
        val scope = prefetchScope ?: return null
        val http = prefetchHttp ?: return null
        prefetchJob = null
        prefetchScope = null
        prefetchHttp = null
        prefetchedFor = ""
        return PendingEpisodePreparation(key, ticket, job, scope, http)
    }

    private fun awaitPreparedEpisode(pending: PendingEpisodePreparation, remainingMillis: Long): OpenedStream? {
        try {
            pending.job.get(minOf(400L, remainingMillis), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            cancelPreparedWork(pending)
            return null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.io.InterruptedIOException("播放准备已取消")
        } catch (_: java.util.concurrent.ExecutionException) {
            // A failed background request leaves the foreground path available.
        } catch (_: java.util.concurrent.CancellationException) {
            // Check the foreground scope below before using the network again.
        }
        RequestScope.ensureActive()
        return preparedNext.take(pending.key, pending.ticket)
    }

    private fun cancelPreparedWork(pending: PendingEpisodePreparation) {
        preparedNext.take(pending.key, pending.ticket)?.close()
        pending.scope.cancel()
        pending.job.cancel(true)
    }

    private fun cancelPromotedPreparation() {
        val pending = promotedPreparation ?: return
        promotedPreparation = null
        cancelPreparedWork(pending)
        closeTransport(pending.http)
    }

    private fun closeTransport(http: okhttp3.OkHttpClient?) {
        if (http == null) return
        // Closing an idle TLS connection can write close_notify; keep it off the UI thread.
        networkCleanup.execute {
            http.dispatcher.cancelAll()
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
        }
    }

    private fun cancelPrefetch() {
        cancelPrefetchState(keepPrepared = false)
    }

    private fun cancelPrefetchState(keepPrepared: Boolean) {
        clearQueuedEpisode()
        prefetchScope?.cancel()
        prefetchScope = null
        if (!keepPrepared) preparedNext.clear()
        prefetchJob?.cancel(true)
        prefetchJob = null
        closeTransport(prefetchHttp)
        prefetchHttp = null
        prefetchedFor = ""
    }

    private fun maybePrefetch() {
        val p = player ?: return
        val data = detail ?: return
        if (
            !foreground ||
                !p.isPlaying ||
                waitingForFirstFrame ||
                !library.autoNext ||
                playError ||
                sleepStopped ||
                sleepTimer.episodesLeft == 1 ||
                queuedNext != null ||
                episodeIndex >= data.episodes.lastIndex
        )
            return
        val id = data.episodes[episodeIndex + 1]
        if (decoderMode(data.episodes[episodeIndex]) != library.videoDecoderMode) return
        val metadataAhead = data.episodes.drop(episodeIndex + 2).take(2)
        val quality = playbackMaxQuality(id)
        val failureScope = decoderScope(id)
        val selectedDecoderMode = decoderMode(id)
        val key = "$id:$quality"
        if (preparedNext.isFresh(key) || prefetchJob?.isDone == false) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (
            readySince == 0L ||
                !PrefetchPolicy.canStart(
                    p.currentPosition,
                    p.duration,
                    p.playbackParameters.speed,
                    now - readySince,
                    p.bufferedPosition - p.currentPosition,
                )
        )
            return
        if (
            prefetchAttempts >= 3 ||
                (prefetchAttempts > 0 && now - prefetchAttemptAt < 15_000) ||
                repository.shouldDeferPlaybackPrefetch() ||
                connectivity.isActiveNetworkMetered ||
                !networkAvailable()
        )
            return
        cancelPrefetch()
        prefetchedFor = key
        prefetchAttemptAt = now
        prefetchAttempts++
        val ticket = preparedNext.begin(key)
        val http = newPrefetchTransport()
        prefetchHttp = http
        val scope = RequestScope()
        prefetchScope = scope
        prefetchJob =
            prefetchWorker.submit {
                try {
                    val prepared =
                        scope.run {
                            RequestScope.withDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(5)) {
                                openStream(
                                    http,
                                    repository,
                                    id,
                                    quality,
                                    { !library.autoQualityDowngrade || playbackSafety.accepts(it) && CodecCapabilities.supports(it, failureScope) },
                                    recentPlaybackSources,
                                    initialBytes = 32 * 1024,
                                    metadataAhead = metadataAhead,
                                    speculative = true,
                                    allowQualityFallback = library.autoQualityDowngrade,
                                    preferFullHd = true,
                                ) {
                                    qualityRecovery.accepts(id, it) &&
                                        acceptsPlaybackTrack(it, playbackSafety, selectedDecoderMode, failureScope, library.autoQualityDowngrade)
                                } ?: throw java.io.IOException("没有电视可播放的清晰度")
                            }
                        }
                    if (preparedNext.complete(ticket, key, prepared)) {
                        android.util.Log.i(
                            "HongguoTV",
                            "Next episode header ready; handing media buffering to playback queue",
                        )
                        main.post { queuePreparedEpisode(key) }
                    }
                } catch (problem: Exception) {
                    android.util.Log.i(
                        "HongguoTV",
                        "Next episode preparation unavailable: ${problem.javaClass.simpleName}",
                    )
                }
            }
    }

    private fun newPrefetchTransport(): okhttp3.OkHttpClient =
        repository.http
            .newBuilder()
            .dispatcher(okhttp3.Dispatcher())
            .connectionPool(okhttp3.ConnectionPool())
            .build()

    private fun episodeSource(remote: RemoteVideo, id: String) =
        playableCache(id)?.let { localSource(it, id) }
            ?: playbackSourceFactory { VideoDataSource(remote) }
                .createMediaSource(
                    MediaItem.Builder()
                        .setMediaId(id)
                        .setUri("hongguotv://episode/$id")
                        .setMimeType(MimeTypes.VIDEO_MP4)
                        .build()
                )

    /** 本地已缓存文件，由 media3 直接读取，不经过自建数据源。 */
    private fun localSource(file: java.io.File, id: String) =
        playbackSourceFactory { DefaultDataSource.Factory(applicationContext).createDataSource() }
            .createMediaSource(
                MediaItem.Builder()
                    .setMediaId(id)
                    .setUri(Uri.fromFile(file))
                    .setMimeType(MimeTypes.VIDEO_MP4)
                    .build()
            )

    private val offlineLibrary by lazy {
        OfflineLibrary(offline, tvTools, io, { foreground && !isDestroyed && !library.kidsMode }, { entry ->
            offline.queue(entry.id, entry.seriesId, entry.title, entry.episode, library.maxQuality,
                library.videoDecoderMode, library.autoQualityDowngrade)
        }) { entry ->
            if (offline.file(entry.id) == null) {
                Toast.makeText(this, "缓存文件已不存在", Toast.LENGTH_SHORT).show()
            } else {
                invalidatePage()
                releaseCatalogViews()
                detailTrail.clear()
                phoneFeed = null
                homePlayback = false
                phonePlayback = false
                pendingDetail = null
                detailCloudProgress = null
                val saved = library.progress(entry.seriesId)
                val series = saved?.series ?: Series(entry.seriesId, entry.title.ifBlank { entry.seriesId })
                playCachedEpisode(series, entry.id, entry.episode, true)
            }
        }
    }

    private fun playCachedEpisode(series: Series, id: String, number: Int, autoplay: Boolean) {
        detail = Detail(series, listOf(id))
        episodeIndex = 0
        offlinePlaybackEpisode = number.coerceAtLeast(1)
        directPlayback = true
        val saved = library.progress(series.id)
        val position = saved?.takeIf { it.episodeId == id && !it.completed }?.position ?: 0L
        playEpisode(0, position, autoplay = autoplay)
    }

    private fun batchDownload(anchor: View) {
        val data = detail ?: return
        val labels = data.episodes.indices.map { "第 ${it + 1} 集" }
        tvTools.chooseMultiple("批量缓存 · ${data.series.title}", labels, anchor, "加入队列") { indices ->
            val quality = library.maxQuality
            val mode = library.videoDecoderMode
            val automatic = library.autoQualityDowngrade
            val downloads = offline
            io.execute {
                val added = indices.count { index ->
                    downloads.queue(data.episodes[index], data.series.id, data.series.title,
                        index + 1, quality, mode, automatic)
                }
                main.post {
                    if (foreground) Toast.makeText(this, "已加入 $added 集，跳过 ${indices.size - added} 集", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun togglePlaybackOffline() {
        val id = playbackEpisodeId
        if (id.isEmpty()) {
            Toast.makeText(this, "请先播放一集", Toast.LENGTH_SHORT).show()
            return
        }
        if (playingLocal) {
            Toast.makeText(this, "正在播放本地文件，请退出播放后在设置中管理缓存", Toast.LENGTH_SHORT).show()
            return
        }
        when (offline.status(id).state) {
            OfflineDownloads.State.QUEUED, OfflineDownloads.State.DOWNLOADING -> offline.cancel(id)
            OfflineDownloads.State.DONE -> tvTools.confirm("删除缓存", "删除第 ${playingEpisodeNumber()} 集的本地文件？", currentFocus) {
                io.execute { offline.remove(id) }
            }
            else -> {
                val remote = video
                if (remote == null) Toast.makeText(this, "请先播放本集再下载", Toast.LENGTH_SHORT).show()
                else {
                    val data = detail
                    offline.start(
                        id,
                        remote,
                        buildMap {
                            data?.let {
                                put("seriesId", it.series.id)
                                put("title", it.series.title)
                            }
                            put("episode", playingEpisodeNumber().toString())
                        },
                    )
                    Toast.makeText(this, "已开始下载本集，可继续观看", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun offlineMenuLabel(): String {
        val id = playbackEpisodeId
        if (playingLocal) return "离线缓存  本地播放中"
        if (id.isEmpty()) return "离线缓存  下载本集"
        return when (offline.status(id).state) {
            OfflineDownloads.State.QUEUED -> "离线缓存  排队中（选择取消）"
            OfflineDownloads.State.DOWNLOADING -> "离线缓存  下载中 ${offline.status(id).percent}%（选择取消）"
            OfflineDownloads.State.DONE -> "离线缓存  已下载（管理）"
            OfflineDownloads.State.FAILED -> "离线缓存  失败，选择重试"
            else -> "离线缓存  下载本集"
        }
    }

    /** 播放中显示的集数：断网续播的本地集用下载时记录的集数。 */
    private fun playingEpisodeNumber() =
        if (offlinePlaybackEpisode > 0) offlinePlaybackEpisode else episodeIndex + 1

    private fun queuePreparedEpisode(key: String) {
        val p = player ?: return
        val data = detail ?: return
        val next = episodeIndex + 1
        if (
            !foreground ||
                screen != "player" ||
                playError ||
                !library.autoNext ||
                sleepStopped ||
                sleepTimer.episodesLeft == 1 ||
                queuedNext != null ||
                next !in data.episodes.indices ||
                key != "${data.episodes[next]}:${playbackMaxQuality(data.episodes[next])}" ||
                p.mediaItemCount != 1 ||
                p.currentMediaItem?.mediaId != data.episodes[episodeIndex]
        )
            return
        val prepared = preparedNext.take(key) ?: return
        queuedNext = prepared
        queuedHttp = prefetchHttp
        prefetchHttp = null
        queuedEpisode = next
        p.addMediaSource(episodeSource(prepared.video, data.episodes[next]))
        android.util.Log.i("HongguoTV", "Next episode added to playback queue target=${next+1}")
    }

    private fun clearQueuedEpisode() {
        val p = player
        if (queuedNext != null && p != null && p.currentMediaItemIndex + 1 < p.mediaItemCount)
            p.removeMediaItems(p.currentMediaItemIndex + 1, p.mediaItemCount)
        queuedNext?.close()
        queuedNext = null
        queuedEpisode = -1
        closeTransport(queuedHttp)
        queuedHttp = null
    }

    /** Queue transition only: no stop, clearMediaItems, setMediaSource or prepare. */
    private fun advanceQueuedEpisode(oldPosition: Long, completed: Boolean): Boolean {
        val p = player ?: return false
        val data = detail ?: return false
        val next = queuedNext ?: return false
        if (
            queuedEpisode != episodeIndex + 1 ||
                p.currentMediaItem?.mediaId != data.episodes.getOrNull(queuedEpisode)
        )
            return false
        val old =
            WatchProgress(
                data.series,
                data.episodes[episodeIndex],
                episodeIndex,
                oldPosition.coerceAtLeast(0),
                maxOf(episodeDuration, oldPosition),
                completed,
                System.currentTimeMillis(),
            )
        library.save(old)
        cloudAccount.upload(
            CloudProgress(
                old.series,
                old.episodeId,
                old.episodeIndex,
                old.position,
                old.duration,
                old.updatedAt,
            ),
            data.episodes.size,
            true,
        )
        val previous = video
        val previousHttp = playbackHttp
        social.reset()
        video = next.video
        playbackHttp = queuedHttp
        if (completed) {
            automaticEpisodeFrom = episodeIndex
            automaticEpisodeAt = android.os.SystemClock.uptimeMillis()
        }
        rightKey.cancel()
        clearSegment()
        resetEpisodeRecovery()
        episodeIndex = queuedEpisode
        playbackEpisodeId = data.episodes[episodeIndex]
        playingLocal = playableCache(playbackEpisodeId) != null
        group = episodeIndex / 20
        queuedNext = null
        queuedHttp = null
        queuedEpisode = -1
        if (p.currentMediaItemIndex > 0) p.removeMediaItems(0, p.currentMediaItemIndex)
        previous?.close()
        closeTransport(previousHttp)
        hideSeekHint()
        applyOpenedStream(next, playbackMaxQuality(data.episodes[episodeIndex]))
        autoDowngrades = 0
        pendingSeek = null
        startPosition = 0
        waitForEpisodeFrame(resetRetry = true)
        playbackReady = p.playbackState == Player.STATE_READY
        episodeDuration = p.duration.coerceAtLeast(0)
        readySince = android.os.SystemClock.elapsedRealtime()
        playbackPreparationUntil = readySince + PLAYBACK_PREPARATION_MILLIS
        prefetchAttempts = 0
        prefetchAttemptAt = 0
        cancelRecovery()
        recovery.reset()
        playbackTitle.text = "${data.series.title}  ·  第 ${playingEpisodeNumber()} 集"
        if (panel && completed) {
            if (pendingEpisodeTarget == null) showPanel()
        } else {
            controls.removeAllViews()
            controls.visibility = View.GONE
            panel = false
            setTouchOverlayVisible(false)
        }
        // Preserve a hidden overlay for both automatic and remote episode switches.
        hideAutoplayOverlay = completed || hud.visibility != View.VISIBLE
        if (hideAutoplayOverlay && !panel && !playerModalOpen()) hidePlaybackOverlay()
        if (!panel) transportPlay = null
        saveProgress()
        syncMediaSession()
        android.util.Log.i("HongguoTV", "Playback queue transition episode=${episodeIndex+1}")
        if (completed && sleepTimer.episodeEnded()) stopForSleep()
        return true
    }

    private fun networkAvailable(): Boolean = NetworkCompat.available(connectivity)

    private fun currentPosition(): Long =
        pendingSeek ?: player?.currentPosition?.takeIf { playbackReady } ?: startPosition

    private fun cancelRecovery() {
        main.removeCallbacks(retryRunnable)
        main.removeCallbacks(recoveryCountdown)
        retryPending = false
        autoRecovery = false
        waitingForPlaybackNetwork = false
    }

    private fun showRecoveryStatus(remainingMillis: Long) {
        playbackText.text =
            recoveryStatusText(
                failure = lastPlaybackFailure,
                autoplay = retryAutoplay,
                slow = recovery.slow,
                attempt = recovery.attempts + 1,
                total = if (slowRecoveryAllowed) recovery.total else recovery.fastAttempts,
                remainingMillis = remainingMillis,
                positionText = formatTime(retryPosition),
            )
    }

    private fun scheduleRecovery() {
        if (!foreground || !playError || !autoRecovery || retryPending) return
        if (recovery.remaining && (slowRecoveryAllowed || !recovery.slow) && !networkAvailable()) {
            waitingForPlaybackNetwork = true
            playbackText.text =
                "$lastPlaybackFailure\n网络已断开，联网后自动续播 · 第 ${episodeIndex+1} 集 ${formatTime(retryPosition)}"
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (waitingForPlaybackNetwork) {
            waitingForPlaybackNetwork = false
            playbackPreparationUntil = now + PLAYBACK_PREPARATION_MILLIS
        }
        if (!recovery.remaining || (!slowRecoveryAllowed &&
            (recovery.slow || now >= playbackPreparationUntil))) {
            autoRecovery = false
            playbackText.text = (if (recovery.remaining)
                "$lastPlaybackFailure\n快速恢复暂未成功，可立即重试、换集或选择继续等待。"
                else recoveryExhaustedText(lastPlaybackFailure))
            recoveryAction?.apply {
                text = if (recovery.remaining) "继续等待恢复" else "恢复次数已用尽"
                isEnabled = recovery.remaining
            }
            return
        }
        val plannedDelay = recovery.delayMillis ?: return
        val delay = if (slowRecoveryAllowed) plannedDelay else minOf(plannedDelay,
            (playbackPreparationUntil - now).coerceAtLeast(0))
        recoveryScheduledAt = android.os.SystemClock.uptimeMillis()
        recoveryDelayMillis = delay
        showRecoveryStatus(delay)
        retryPending = true
        main.postDelayed(retryRunnable, delay)
        main.postDelayed(recoveryCountdown, 1000)
    }

    /** 按需展示的脱敏诊断详情（issue #38）：机型/系统/版本/失败阶段/恢复计数，便于截图定位。 */
    private fun showDiagnostics(anchor: View?) {
        val ticket = generation
        val p = player
        val counters = p?.videoDecoderCounters?.apply { ensureUpdated() }
        val snapshot = buildString {
            appendLine(playbackDiagnostics().trim())
            appendLine("第 ${playingEpisodeNumber()} 集 · ${formatTime(currentPosition())} · 已缓冲 ${(p?.totalBufferedDuration ?: 0) / 1000} 秒")
            appendLine("已渲染 ${counters?.renderedOutputBufferCount ?: "—"} 帧 · 丢帧 ${counters?.droppedBufferCount ?: "—"}")
            val connection = if (networkAvailable()) "网络可用" else "网络不可用"
            val source = when {
                playingLocal -> "离线文件"
                relaySessionId != null -> "伴机转码"
                else -> "线路 ${library.playbackRoute.label}"
            }
            appendLine("$connection · $source · ${library.egressMode.label}")
            append("清晰度上限 ${library.maxQuality}P · ${decoderMode(playbackEpisodeId).label}")
        }
        io.execute {
            val state = runCatching { NativePlaybackProvider.status() }.getOrNull()
            val version = when {
                state == null -> "未知"
                state.active == 0L -> "内置"
                else -> state.active.toString()
            }
            main.post {
                if (foreground && screen == "player" && generation == ticket && !tvTools.showing)
                    tvTools.info("播放诊断", "$snapshot\n自动线路可用规则 $version" +
                        if (state?.selected != null) "（已固定）" else "", anchor)
            }
        }
    }

    private fun playbackDiagnostics(): String =
        try {
            "\n" +
                diagnosticLine(
                    model = Build.MODEL,
                    androidVersion = Build.VERSION.RELEASE,
                    appVersion = BuildConfig.VERSION_NAME,
                    failure = lastPlaybackFailure.ifBlank { "本集暂无故障" },
                    recoveryAttempts = recovery.attempts,
                    total = recovery.total,
                    detail = lastPlaybackDetail,
                ) + "\n" + playbackVideoInfo(quality,
                    player?.videoFormat ?: playerDiagnostics?.lastVideoFormat ?: currentTrack?.videoFormat(),
                    playerDiagnostics?.videoDecoder ?: playerDiagnostics?.lastVideoDecoder) + "\n" + playbackAudioInfo()
        } catch (_: Exception) {
            ""
        }

    private fun playbackAudioInfo(): String = (playerDiagnostics?.audioInfo(player?.audioFormat,
        player?.currentTracks?.isTypeSelected(C.TRACK_TYPE_AUDIO) == true, player?.volume) ?: "音轨 尚未初始化") +
        "\n" + systemMediaVolumeInfo(this)

    /**
     * Requests recovery only for a batch of persistently late video frames. Media3 reports
     * processing offsets when its renderer stops, so this does not measure lip sync directly.
     */
    private fun playbackDriftListener(p: ExoPlayer): AnalyticsListener {
        val guard = PlaybackSyncGuard()
        return object : AnalyticsListener {
            private var bufferingStartedAt: Long? = null

            override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
                if (player !== p) return
                val now = android.os.SystemClock.elapsedRealtime()
                if (state == Player.STATE_BUFFERING && bufferingStartedAt == null) {
                    bufferingStartedAt = now
                    val runtime = Runtime.getRuntime()
                    // No media URLs or account data: retain enough evidence for long-session stalls.
                    android.util.Log.i("HGPlayback", "Buffering start episode=${episodeIndex + 1} positionMs=${p.currentPosition} bufferedMs=${p.totalBufferedDuration} queue=${p.mediaItemCount} heapMb=${(runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)}")
                } else if (state != Player.STATE_BUFFERING) {
                    bufferingStartedAt?.let { started ->
                        android.util.Log.i("HGPlayback", "Buffering end state=$state elapsedMs=${now - started} bufferedMs=${p.totalBufferedDuration}")
                    }
                    bufferingStartedAt = null
                }
            }

            override fun onVideoFrameProcessingOffset(
                eventTime: AnalyticsListener.EventTime,
                totalProcessingOffsetUs: Long,
                frameCount: Int,
            ) {
                val window = guard.offer(totalProcessingOffsetUs, frameCount, p.isPlaying) ?: return
                android.util.Log.i("HongguoTV", "Video frame offset ${window.averageUs/1000}ms")
                if (window.resync)
                    main.post {
                        if (
                            player === p &&
                                playbackReady &&
                                p.isPlaying &&
                                pendingSeek == null &&
                                !playError
                        ) {
                            android.util.Log.w(
                                "HongguoTV",
                                "Resync after audio/video drift ${window.averageUs/1000}ms at ${formatTime(p.currentPosition)}",
                            )
                            p.seekTo(p.currentPosition)
                        }
                    }
            }
        }
    }

    private fun playedQualityLabel(opened: OpenedStream, maxQuality: Int): String {
        val rendition = opened.rendition ?: return opened.video.info.quality
        val label = if (rendition.quality > 0) "${rendition.quality}P" else "自动"
        if (rendition.quality > maxQuality) return label + "（兼容资源）"
        val ideal = opened.tiers.filter { it.quality in 1..maxQuality }.maxOfOrNull { it.quality }
        return if (ideal != null && rendition.quality < ideal) label + "（自动降清）" else label
    }

    private fun applyOpenedStream(opened: OpenedStream, maxQuality: Int) {
        quality = playedQualityLabel(opened, maxQuality)
        attemptedQuality = opened.rendition?.quality ?: 0
        currentTrack = opened.track
        currentRendition = opened.rendition
        currentTiers = opened.tiers
    }

    private fun lowerSoftwareVideoQuality(p: ExoPlayer) {
        if (player !== p || !p.isPlaying) return
        val id = p.currentMediaItem?.mediaId ?: return
        val ticket = generation
        main.post {
            if (player !== p || generation != ticket || !p.isPlaying || !foreground ||
                !playbackReady || playError || waitingForFirstFrame || pendingSeek != null || pendingEpisodeTarget != null ||
                playerModalOpen() || detail?.episodes?.getOrNull(episodeIndex) != id ||
                p.currentMediaItem?.mediaId != id
            ) return@post
            if (!qualityRecovery.reduce(id, attemptedQuality, currentTrack, currentTiers) {
                    playbackSafety.accepts(it) && CodecCapabilities.supports(it, decoderScope(id))
                }) return@post
            android.util.Log.i("HongguoTV", "Reducing software HEVC playback from ${attemptedQuality}P after sustained dropped frames")
            playEpisode(episodeIndex, currentPosition(), p.playWhenReady)
        }
    }

    /** 懒建播放器（正式路径与伴机路径共用）；已存在则原样返回。 */
    private fun ensurePlayer(): ExoPlayer =
        player
            ?: run {
                // Older TVs recover poorly from starvation. Read ahead while bandwidth is
                // available, with the same startup thresholds and allocator byte target.
                val load =
                    DefaultLoadControl.Builder()
                        .setBufferDurationsMs(
                            if (Build.VERSION.SDK_INT <= 22) 50_000 else 15_000,
                            if (Build.VERSION.SDK_INT <= 22) 60_000 else 30_000,
                            1000,
                            2000,
                        )
                        .setTargetBufferBytes(12 * 1024 * 1024)
                        .build()
                val diagnostics = PlaybackDiagnostics("player")
                val renderers = playbackRenderers(this, diagnostics) { decoderMode(detail?.episodes?.getOrNull(episodeIndex)) }
                ExoPlayer.Builder(this, renderers).setLoadControl(load).build().also {
                    // stop() between episodes can flush a compatible codec instead of resetting it.
                    // The player is always released on leaving playback or entering the background.
                    it.setForegroundMode(true)
                    player = it
                    playerDiagnostics = diagnostics
                    // Buffer the start of the queued episode once current media loading settles.
                    it.preloadConfiguration = ExoPlayer.PreloadConfiguration(2_000_000L)
                    it.addListener(bufferingIndicator)
                    playerView?.player = it
                    it.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                            .build(),
                        true,
                    )
                    it.setHandleAudioBecomingNoisy(true)
                    it.addAnalyticsListener(diagnostics)
                    it.setVideoFrameMetadataListener(diagnostics)
                    it.addAnalyticsListener(playbackDriftListener(it))
                    val p = it
                    it.addAnalyticsListener(PlaybackAudioRecovery(p) {
                        player === p && foreground && playbackReady && !playError && !waitingForFirstFrame &&
                            pendingSeek == null && pendingEpisodeTarget == null && !playerModalOpen()
                    })
                    it.addAnalyticsListener(SoftwareVideoFallback(it, diagnostics, ::lowerSoftwareVideoQuality))
                }
            }

    /** 解析 bytevc2 档并让伴机起转码会话；失败抛 RelayException。 */
    private fun relayOpen(episodeId: String): RelayPlayback {
        val host = relayStore.host
        if (host.isBlank()) throw RelayException("伴机地址未配置，请在播放设置里填写")
        val client = RelayClient(relayHttp, host, relayStore.token)
        val health = client.health() ?: throw RelayException("伴机不可达（$host），请确认其电脑已启动伴机")
        if (!health.optBoolean("ffmpegOk", false))
            throw RelayException("伴机缺少 VVC 解码器，请在其电脑上安装 ffmpeg 7+")
        health.optJSONObject("session")?.takeIf { it.optString("state") == "RUNNING" }
            ?.let { throw RelayException("伴机正被其他播放占用") }
        val pick =
            repository.rawVideoModel(episodeId)
                .filter { it.codec in setOf("bytevc2", "bvc2") }
                .maxByOrNull { it.quality }
                ?: throw RelayException("本集没有 bytevc2 档位，伴机无用武之地")
        val keyB64 =
            pick.key?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
        val (sessionId, hlsUrl) =
            client.createSession(
                pick.url,
                keyB64,
                if (pick.quality > 0) "${pick.quality}P" else "自动",
            ) ?: throw RelayException("伴机会话创建失败（可能正被占用）")
        val label =
            buildString {
                append(if (pick.quality > 0) "${pick.quality}P" else "自动")
                if ((pick.width ?: 0) > 0 && (pick.height ?: 0) > 0)
                    append(" · ${pick.width}×${pick.height}")
            }
        return RelayPlayback(sessionId, hlsUrl, label)
    }

    /** 把当前播放器切到伴机 HLS（复用既有进度/界面机制）；须在主线程调用。 */
    private fun startRelaySource(
        p: ExoPlayer,
        hlsUrl: String,
        id: String,
        position: Long,
        qualityLabel: String,
    ) {
        p.stop()
        p.clearMediaItems()
        playbackReady = false
        playError = false
        panel = false
        quality = "伴机转码 $qualityLabel"
        setTouchOverlayVisible(false)
        playbackText.text = "正在由伴机转码…"
        controls.removeAllViews()
        controls.visibility = View.GONE
        val source =
            androidx.media3.exoplayer.hls.HlsMediaSource.Factory(
                androidx.media3.datasource.DefaultDataSource.Factory(this),
            )
                .createMediaSource(
                    MediaItem.Builder()
                        .setMediaId(id)
                        .setUri(hlsUrl)
                        .setMimeType(MimeTypes.APPLICATION_M3U8)
                        .build(),
                )
        p.setMediaSource(source)
        p.seekTo(position.coerceAtLeast(0))
        p.prepare()
        p.playWhenReady = foreground && requestedAutoplay && !pausedForLifecycle
    }

    /** 伴机兜底入口（playerFailure 面板前调用）：起会话成功则切 HLS，失败回落错误面板。 */
    private fun attemptRelayPlayback(position: Long, autoplay: Boolean) {
        val data = detail
        if (data == null) {
            playerFailure(RelayException("伴机不可用"))
            return
        }
        playbackText.text = "正在由伴机转码…"
        setTouchOverlayVisible(false)
        val requestedId = data.episodes[episodeIndex]
        val ticket = generation
        work(
            { relayOpen(requestedId) },
            { result ->
                relaySessionId = result.sessionId
                // 正式路径监听器可能仍挂着（硬解失败路径），换上伴机专用监听避免双重处理。
                playerListener?.let { player?.removeListener(it) }
                playerListener = null
                val p = ensurePlayer()
                val relayListener =
                    object : Player.Listener {
                        private fun active() =
                            player === p &&
                                generation == ticket &&
                                p.currentMediaItem?.mediaId == requestedId

                        override fun onRenderedFirstFrame() {
                            if (active() && waitingForFirstFrame) playbackFirstFrame()
                        }

                        override fun onPlaybackStateChanged(state: Int) {
                            if (!active()) return
                            if (state == Player.STATE_READY) {
                                playbackReady = true
                                episodeDuration = p.duration.coerceAtLeast(0)
                                if (hud.visibility == View.VISIBLE || library.alwaysShowProgress) updatePlaybackText()
                            }
                            syncMediaSession()
                            if (state == Player.STATE_ENDED) {
                                saveProgress(true)
                                if (sleepTimer.episodeEnded()) stopForSleep()
                                else if (pendingEpisodeTarget != null) return
                                else if (
                                    foreground && requestedAutoplay && !pausedForLifecycle && library.autoNext &&
                                        !sleepStopped &&
                                        episodeIndex + 1 < data.episodes.size
                                ) {
                                    playEpisode(episodeIndex + 1, automaticNext = true)
                                } else if (foreground && requestedAutoplay && !pausedForLifecycle &&
                                    !sleepStopped && library.autoNext && episodeIndex == data.episodes.lastIndex) {
                                    if (!finishSeason(data)) finishSeries(data)
                                }
                            }
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            if (active()) playerFailure(error)
                        }
                    }
                playerListener = relayListener
                p.addListener(relayListener)
                startRelaySource(p, result.hlsUrl, requestedId, position, result.qualityLabel)
                startRelaySpeedWatch(ticket)
                android.util.Log.i(
                    "HongguoTV",
                    "Relay playback started episode=${episodeIndex + 1} position=$position quality=${result.qualityLabel}",
                )
            },
            { problem ->
                // 伴机失败：回落既有错误面板（relayAttempted 已置位，不会循环重试伴机）。
                playerFailure(problem)
            },
        )
    }

    /** 结束伴机会话（尽力而为，网络失败静默——伴机侧有空闲超时兜底）。 */
    private fun relayStopAsync() {
        val sessionId = relaySessionId ?: return
        relaySessionId = null
        val host = relayStore.host
        if (host.isBlank()) return
        Thread {
            runCatching { RelayClient(relayHttp, host, relayStore.token).stop(sessionId) }
        }.apply { isDaemon = true }.start()
    }

    /** 轻量性能监控：转码速度持续 <1x 实时提示一次（伴机 /health 的 speed 字段）。 */
    private fun startRelaySpeedWatch(ticket: Int) {
        stopRelaySpeedWatch()
        val poll =
            object : Runnable {
                override fun run() {
                    if (generation != ticket || relaySessionId == null) return
                    val host = relayStore.host
                    Thread {
                            val speed =
                                runCatching {
                                        RelayClient(relayHttp, host, relayStore.token)
                                            .health()
                                            ?.optJSONObject("session")
                                            ?.optDouble("speed")
                                            ?: Double.NaN
                                    }
                                    .getOrDefault(Double.NaN)
                            main.post {
                                if (generation != ticket || relaySessionId == null) return@post
                                if (!speed.isNaN() && speed < 1.0) {
                                    relaySlowCount++
                                    if (relaySlowCount >= 2 && !relaySlowHintShown) {
                                        relaySlowHintShown = true
                                        playbackText.text =
                                            "伴机性能不足（转码 ${"%.1f".format(speed)}x 实时），建议降低清晰度或稍后重试"
                                    }
                                } else relaySlowCount = 0
                                main.postDelayed(this, 10_000)
                            }
                        }.apply { isDaemon = true }.start()
                }
            }
        relaySpeedWatch = poll
        main.postDelayed(poll, 8_000)
    }

    private fun stopRelaySpeedWatch() {
        relaySpeedWatch?.let { main.removeCallbacks(it) }
        relaySpeedWatch = null
        relaySlowCount = 0
    }

    /** 伴机设置：开关 + 局域网地址 + 连接测试。 */
    private fun showRelaySettings(anchor: TextView, onBack: (() -> Unit)? = null) {
        if (relayDialog != null) return
        val container =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(16), dp(24), 0)
            }
        val toggle =
            Switch(this).apply {
                isChecked = relayStore.enabled
                text = "启用伴机代解码（仅 bytevc2 兜底）"
            }
        val hostInput =
            EditText(this).apply {
                hint = "伴机地址，如 192.168.1.100:46521"
                setText(relayStore.host)
                setSingleLine(true)
            }
        val tokenInput =
            EditText(this).apply {
                hint = "伴机令牌（伴机电脑启动日志可查）"
                setText(relayStore.token)
                setSingleLine(true)
            }
        container.addView(toggle)
        container.addView(hostInput)
        container.addView(tokenInput)
        val searchStatus =
            TextView(this).apply {
                setTextColor(muted)
                textSize = 13f
                setPadding(0, dp(6), 0, 0)
            }
        val toolsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val searchButton = Button(this).apply { text = "搜索伴机" }
        val qrButton = Button(this).apply { text = "扫码输入" }
        searchButton.setOnClickListener {
            it.isEnabled = false
            searchStatus.text = "正在搜索局域网伴机（约 5 秒）…"
            val started =
                RelayDiscovery.discover(this@MainActivity, 5_000) { hosts ->
                    searchButton.isEnabled = true
                    when {
                        hosts.isEmpty() ->
                            searchStatus.text = "未发现伴机：请确认其电脑已启动伴机，或改用扫码/手动输入"
                        hosts.size == 1 -> {
                            hostInput.setText(hosts.first())
                            searchStatus.text = "已找到伴机 ${hosts.first()}"
                        }
                        else -> {
                            searchStatus.text = "发现 ${hosts.size} 台伴机，请选择"
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("发现多台伴机")
                                .setItems(hosts.toTypedArray()) { _, picked ->
                                    hostInput.setText(hosts[picked])
                                    searchStatus.text = "已选用 ${hosts[picked]}"
                                }
                                .show()
                        }
                    }
                }
            if (!started) {
                searchButton.isEnabled = true
                searchStatus.text = "此设备不支持自动发现，请改用扫码或手动输入"
            }
        }
        qrButton.setOnClickListener {
            tvTools.phoneInput(
                anchor,
                inputTitle = "手机输入伴机地址",
                pageTitle = "在电视上输入",
                pagePrompt = "输入伴机的局域网地址与令牌（示例 192.168.1.100:46521）。",
                inputPlaceholder = "伴机地址",
                extraFieldLabel = "伴机令牌",
                extraFieldPlaceholder = "8 位，伴机电脑启动日志可查",
            ) { host, token ->
                // 手机上留空的字段保持电视上原值（地址已配置时只需补令牌，反之亦然）。
                val normalized = RelayClient.normalizeHost(host ?: hostInput.text.toString())
                val trimmedToken = token?.trim().takeUnless { it.isNullOrEmpty() } ?: tokenInput.text.toString()
                when {
                    normalized == null ->
                        Toast.makeText(this@MainActivity, "无法确定伴机地址，请检查手机输入或地址栏", Toast.LENGTH_SHORT).show()
                    trimmedToken.isBlank() ->
                        Toast.makeText(this@MainActivity, "令牌不能为空（伴机电脑启动日志可查）", Toast.LENGTH_SHORT).show()
                    else -> {
                        hostInput.setText(normalized)
                        tokenInput.setText(trimmedToken)
                        searchStatus.text = "已填入 $normalized"
                    }
                }
            }
        }
        toolsRow.addView(searchButton, LinearLayout.LayoutParams(0, -2, 1f))
        toolsRow.addView(qrButton, LinearLayout.LayoutParams(0, -2, 1f))
        container.addView(toolsRow, LinearLayout.LayoutParams(-1, -2))
        container.addView(searchStatus)
        val dialog =
            AlertDialog.Builder(this)
                .setTitle("伴机代解码")
                .setView(container)
                .setPositiveButton("保存", null)
                .setNeutralButton("测试连接", null)
                .setNegativeButton("取消", null)
                .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val normalized = RelayClient.normalizeHost(hostInput.text.toString())
                if (toggle.isChecked && (normalized == null || tokenInput.text.toString().isBlank())) {
                    val reason = if (normalized == null) "地址格式不对（示例 192.168.1.100:46521）" else "启用伴机需填写令牌（见伴机电脑启动日志）"
                    Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                relayStore.enabled = toggle.isChecked
                if (normalized != null) relayStore.host = normalized
                relayStore.token = tokenInput.text.toString().trim()
                relayDialog?.dismiss()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val normalized = RelayClient.normalizeHost(hostInput.text.toString())
                if (normalized == null) {
                    Toast.makeText(this, "地址格式不对（示例 192.168.1.100:46521）", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                Toast.makeText(this, "正在连接 $normalized …", Toast.LENGTH_SHORT).show()
                val token = tokenInput.text.toString().trim()
                Thread {
                    val health = RelayClient(relayHttp, normalized, token).health()
                    val message =
                        when {
                            health == null -> "伴机不可达，请确认其电脑已启动伴机"
                            !health.optBoolean("ffmpegOk", false) -> "已连接，但伴机缺少 VVC 解码器（需 ffmpeg 7+）"
                            else -> "连接成功：果映伴机 ${health.optString("version")}"
                        }
                    runOnUiThread {
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    }
                }.apply { isDaemon = true }.start()
            }
        }
        dialog.setOnDismissListener {
            relayDialog = null
            if (anchor.isAttachedToWindow) anchor.requestFocus()
        }
        relayDialog = dialog
        if (onBack != null) dialog.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) {
                    dialog.dismiss()
                    main.post { if (screen == "player" && anchor.isAttachedToWindow) onBack() }
                }
                true
            } else false
        }
        dialog.show()
    }

    private fun playerFailure(problem: Throwable) {
        rightKey.cancel()
        // 已出画后的故障重新计时。本集保留已用的恢复次数，避免一直重试同一位置。
        if (!waitingForFirstFrame && !playError) {
            playbackPreparationUntil = android.os.SystemClock.elapsedRealtime() + PLAYBACK_PREPARATION_MILLIS
            allowSlowRecovery = false
        }
        waitForEmptyPlaybackModels = hasEmptyPlaybackModels(problem)
        // 软件解码被拒时区分「设备没有可用的软件解码器」与「本集没有可解码档位」，前者只能改回硬件解码。
        val rejectedTrack = generateSequence(problem) { it.cause }.take(8)
            .filterIsInstance<NoPlayableQualityException>().firstNotNullOfOrNull { it.track }
        val softwareUnavailable = rejectedTrack != null &&
            decoderMode(detail?.episodes?.getOrNull(episodeIndex)) == VideoDecoderMode.SOFTWARE_ONLY &&
            !hasSoftwareVideoDecoder(rejectedTrack.videoFormat())
        lastPlaybackFailure = playbackFailureSummary(problem, softwareUnavailable)
        lastPlaybackDetail = diagnosticDetail(problem)
        retryPosition = currentPosition().coerceAtLeast(0)
        retryAutoplay = requestedAutoplay && !sleepStopped
        saveProgress()
        cancelRecovery()
        cancelPrefetch()
        // Only an online session may leave a damaged cache. Keep the file for explicit cleanup.
        if (playingLocal && offlinePlaybackEpisode == 0 && problem is PlaybackException &&
            problem.errorCode in 2000..3999 && playbackEpisodeId.isNotBlank() &&
            bypassCache != playbackEpisodeId && networkAvailable() && foreground && !sleepStopped) {
            bypassCache = playbackEpisodeId
            Toast.makeText(this, "本地缓存读取失败，正在切换在线播放", Toast.LENGTH_SHORT).show()
            playEpisode(episodeIndex, retryPosition, retryAutoplay, recovering = true, recreateView = true)
            return
        }
        // 确定性失败（本集无任何可解码档，bytevc2 锁定集）：重试与降档都只会得到同一结果，
        // 不再进入自动恢复预算，不给降档按钮；手动重试保留（供给可能随服务端转码翻转）。
        val noPlayableQuality =
            generateSequence(problem) { it.cause }.take(8).any { it is NoPlayableQualityException }
        // A failure belongs to this episode and decoder mode; profile, level and bitstream damage
        // can differ between two videos with the same codec and dimensions.
        if (!noPlayableQuality && isVideoDecoderFailure(problem)) {
            val id = detail?.episodes?.getOrNull(episodeIndex)
            val failedFormat = player?.videoFormat ?: playerDiagnostics?.lastVideoFormat ?: currentTrack?.videoFormat()
            if (id != null && decoderRecovery.trySoftware(id, library.videoDecoderMode,
                    problem as PlaybackException, playerDiagnostics?.lastVideoDecoder,
                    hasSoftwareVideoDecoder(failedFormat))) {
                android.util.Log.w("HGPlayback", "Hardware video failed; retrying software once at bounded quality")
                playEpisode(episodeIndex, retryPosition, retryAutoplay, autoDowngrade = true, recreateView = true)
                return
            }
            val track = currentTrack
            val rendition = currentRendition
            val failureScope = id?.let(::decoderScope)
            when {
                track != null ->
                    CodecCapabilities.learnFailure(track.fourcc, track.width, track.height, failureScope)
                rendition != null ->
                    CodecCapabilities.learnFailure(
                        rendition.codec,
                        rendition.width,
                        rendition.height,
                        failureScope,
                    )
            }
            if (id != null && relaySessionId == null && autoDowngrades < 2 &&
                qualityRecovery.reduceAfterDecoderFailure(id, attemptedQuality, track)
            ) {
                autoDowngrades++
                android.util.Log.w(
                    "HongguoTV",
                    "Auto downgrading after decoder failure (attempt $autoDowngrades, was ${attemptedQuality}P)",
                )
                playEpisode(episodeIndex, retryPosition, retryAutoplay, autoDowngrade = true, recreateView = true)
                return
            }
        }
        // 伴机兜底：bytevc2 锁定集（阶梯耗尽）或硬解失败时，面板展示前先试一次局域网伴机
        // 转码；成功则把当前播放器切到伴机 HLS，失败原样落入下方错误面板，行为向后兼容。
        val relayEligible =
            noPlayableQuality ||
                (problem is PlaybackException && problem.errorCode in 3000..4999)
        if (!relayAttempted && relayStore.enabled && relayEligible) {
            relayAttempted = true
            attemptRelayPlayback(retryPosition, retryAutoplay)
            return
        }
        playError = true
        player?.pause()
        if (video != null && problem is PlaybackException &&
            (problem.errorCode in 2000..2999 || problem.errorCode == PlaybackException.ERROR_CODE_TIMEOUT)
        ) {
            // Keep the existing retry budget and never override an explicitly fixed quality.
            if (recovery.attempts > 0 && !networkReduced && library.autoQualityDowngrade &&
                networkAvailable() && relaySessionId == null && !playingLocal && playbackEpisodeId.isNotEmpty() &&
                qualityRecovery.reduce(playbackEpisodeId, attemptedQuality, currentTrack, currentTiers) {
                    playbackSafety.accepts(it) && CodecCapabilities.supports(it, decoderScope(playbackEpisodeId))
                }) {
                networkReduced = true
                lastPlaybackFailure += " · 重试将使用较低清晰度"
            }
            // An index probe can still succeed on a source that stalled later in the episode.
            detail?.episodes?.getOrNull(episodeIndex)?.let { recentPlaybackSources.forget(it, currentRendition) }
            player?.stop()
            video?.close()
            video = null
        }
        setTouchOverlayVisible(touchControls)
        hud.visibility = View.VISIBLE
        controls.removeAllViews()
        controls.visibility = View.VISIBLE
        panel = true
        val decoding = isVideoDecoderFailure(problem)
        val retryable =
            if (problem is PlaybackException)
                problem.errorCode in 2000..2999 ||
                    problem.errorCode == PlaybackException.ERROR_CODE_TIMEOUT
            else problem is java.io.IOException && !noPlayableQuality
        // 按钮直接指向阶梯里真实存在的更低档：没有就明说，不再让用户循环点一个必然重放
        // 同一流（如本集仅剩电视解不了的 1080P）的按钮。
        val lowerTier =
            if (noPlayableQuality) null else nextLowerQuality(attemptedQuality, currentTiers)
        playbackText.text =
            when {
                noPlayableQuality && !library.autoQualityDowngrade -> "已关闭自动降低清晰度，当前档位无法播放，可手动切换清晰度或解码方式。"
                noPlayableQuality -> lastPlaybackFailure
                decoding && lowerTier != null -> "电视无法解码当前视频，可尝试更低清晰度。"
                decoding -> "当前解码方式无法播放本集，可尝试切换解码方式。"
                else -> "$lastPlaybackFailure · 可手动重试"
            }
        val actions = row()
        controls.addView(actions)
        val retryButton = addButton(actions, "立即重试") { playEpisode(episodeIndex, retryPosition, retryAutoplay) }
        if (recovery.attempts == 0) retryButton.requestFocus()
        lowerTier?.let { lower ->
            addButton(actions, "尝试 ${lower}P") {
                library.maxQuality = lower
                playEpisode(episodeIndex, retryPosition, retryAutoplay)
            }
        }
        if (decoding || noPlayableQuality) {
            if (!library.autoQualityDowngrade) {
                lateinit var qualityButton: TextView
                qualityButton = addButton(actions, "切换清晰度") { showQualityPicker(qualityButton, true) }
            }
            lateinit var decoderButton: TextView
            decoderButton = addButton(actions, "切换解码方式") { showVideoDecoderPicker(decoderButton, true) }
        }
        addButton(actions, "返回选集") { returnToDetail(true) }
        addButton(actions, "查看错误详情") { showDiagnostics(currentFocus) }
        if (retryable && !sleepStopped) {
            recoveryAction = addButton(controls, "停止自动重试") {
                if (autoRecovery) {
                    cancelRecovery()
                    playbackText.text = "$lastPlaybackFailure\n自动恢复已停止，观看位置已保留。"
                    recoveryAction?.text = "继续等待恢复"
                } else {
                    allowSlowRecovery = true
                    autoRecovery = true
                    recoveryAction?.text = "停止自动重试"
                    scheduleRecovery()
                }
            }
            autoRecovery = true
            scheduleRecovery()
        }
        android.util.Log.w(
            "HongguoTV",
            "Playback failure: ${problem.javaClass.simpleName}; reason=$lastPlaybackFailure" +
                (if (problem is PlaybackException) " code=${problem.errorCodeName}" else ""),
        )
    }

    private fun fitPlaybackOverlay() {
        val side = dp(widthDp() * .05f)
        val bottom = (resources.displayMetrics.heightPixels * .05f).toInt()
        val feedPlayer = handset && phoneFeed != null
        hud.setPadding(side, dp(20), side, if (feedPlayer) dp(2) else bottom)
        playbackStatus?.let { status ->
            val params = status.layoutParams as FrameLayout.LayoutParams
            params.topMargin = bottom
            params.rightMargin = if (feedPlayer) 0 else side
            params.marginStart = if (feedPlayer) dp(16) else 0
            status.layoutParams = params
        }
    }

    private fun toggleTouchControls() {
        if (!foreground || screen != "player" || playerModalOpen()) return
        when {
            playError || recoveryDisplayActive -> setTouchOverlayVisible(true)
            episodePanel != null -> episodePanel?.dismiss()
            panel && touchControls -> if (waitingForFirstFrame) hidePanel() else hidePlaybackOverlay()
            else -> showPanel(touch = true)
        }
    }

    private fun setTouchOverlayVisible(touch: Boolean) {
        touchControls = touch
        val showSeek = touch && !playError && !recoveryDisplayActive
        if (!showSeek) touchSeekMediaId = null
        touchSeekBar?.visibility = if (showSeek) View.VISIBLE else View.GONE
        touchExit?.visibility = if (touch || playError || recoveryDisplayActive) View.VISIBLE else View.GONE
        remotePlaybackGuide?.visibility = if (touch || handset) View.GONE else View.VISIBLE
        if (::progressBar.isInitialized)
            progressBar.visibility = if (showSeek || playError) View.GONE else View.VISIBLE
    }

    private fun buildTouchSeekBar(): SeekBar =
        SeekBar(this).apply {
            max = 1000
            tag = "touch-playback-progress"
            contentDescription = "播放进度"
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(surface)
            thumbTintList = android.content.res.ColorStateList.valueOf(accent)
            isFocusable = false
            isEnabled = false
            visibility = View.GONE
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_CANCEL) touchSeekMediaId = null
                false
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) {
                    touchSeekMediaId = player?.currentMediaItem?.mediaId
                }

                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    if (touchSeekMediaId != null) updatePlaybackText()
                    else if (!bar.isPressed) seekFromTouch(bar)
                }

                override fun onStopTrackingTouch(bar: SeekBar) {
                    val mediaId = touchSeekMediaId
                    touchSeekMediaId = null
                    if (mediaId != null && player?.currentMediaItem?.mediaId == mediaId) seekFromTouch(bar)
                    else updatePlaybackText()
                }
            })
        }

    private fun seekFromTouch(bar: SeekBar) {
        if (bar !== touchSeekBar || !touchControls || !bar.isEnabled || !bar.isShown) return
        val duration = player?.duration ?: return
        seekTo(duration * bar.progress / bar.max)
    }

    private fun hidePlaybackOverlay() {
        main.removeCallbacks(hideHud)
        if (waitingForFirstFrame && !playError && !hideAutoplayOverlay) {
            hud.visibility = View.VISIBLE
            return
        }
        panel = false
        setTouchOverlayVisible(false)
        controls.visibility = View.GONE
        controls.clearFocus()
        hud.visibility = View.GONE
        updatePersistentProgress()
        updateClock()
    }

    private fun waitForEpisodeFrame(resetRetry: Boolean) {
        waitingForFirstFrame = true
        resetFirstFrameObservation()
        stallGuard.suspendObservation()
        if (resetRetry) firstFrameRetried = false
    }

    private fun resetFirstFrameObservation() {
        firstFrameWaitSince = null
        firstFrameProgress = null
    }

    private fun recoverStalledFirstFrame(
        p: ExoPlayer,
        now: Long,
        counters: DecoderCounters?,
        videoFrameSequence: Long,
    ): Boolean {
        val state = p.playbackState
        if (!waitingForFirstFrame || playError || video == null || relaySessionId != null ||
            !p.playWhenReady || p.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE ||
            episodePanel != null || playerModalOpen() || pendingSeek != null || pendingEpisodeTarget != null ||
            p.currentMediaItem?.mediaId != detail?.episodes?.getOrNull(episodeIndex) ||
            (state != Player.STATE_BUFFERING && state != Player.STATE_READY)
        ) {
            resetFirstFrameObservation()
            return false
        }
        // Keep a short baseline because the playhead and the renderer can advance on different ticks.
        val previous = firstFrameProgress
        val current = FirstFrameProgress(
            counters, counters?.renderedOutputBufferCount ?: 0, videoFrameSequence, p.currentPosition, now,
        )
        if (previous == null || current.positionMs < previous.positionMs ||
            now - previous.sampledAt > FIRST_FRAME_PROGRESS_WINDOW_MILLIS
        ) {
            firstFrameProgress = current
        } else {
            val countersAdvanced = counters != null && counters === previous.counters && current.frames > previous.frames
            val videoFramesAdvanced = current.videoFrameSequence - previous.videoFrameSequence >= 2
            if (current.positionMs > previous.positionMs && (countersAdvanced || videoFramesAdvanced)) {
                android.util.Log.i("HGPlayback", "Video progress confirmed without first-frame callback episode=${episodeIndex + 1}")
                playbackFirstFrame()
                return false
            }
        }
        val buffered = p.bufferedPosition
        val since = firstFrameWaitSince
        if (since == null || (state == Player.STATE_BUFFERING && buffered > firstFrameBufferedPosition)) {
            firstFrameWaitSince = now
            firstFrameBufferedPosition = buffered
            return false
        }
        if (now - since < FIRST_FRAME_STALL_MILLIS) return false

        // A reused renderer can retain the previous frame even when Media3 reports READY.
        // Retry the same episode once with a fresh decoder and the original start position.
        val failure = "视频首帧超时"
        playbackReady = false
        if (firstFrameRetried) {
            playerFailure(PlaybackException(failure, null, PlaybackException.ERROR_CODE_TIMEOUT))
        } else {
            firstFrameRetried = true
            lastPlaybackFailure = failure
            playbackPreparationUntil = now + PLAYBACK_PREPARATION_MILLIS
            android.util.Log.w("HGPlayback", "Restarting episode=${episodeIndex + 1} after first-frame stall state=$state")
            playEpisode(episodeIndex, startPosition, recovering = true, recreateView = true)
        }
        return true
    }

    private fun recoverStalledBuffering(p: ExoPlayer, now: Long): Boolean {
        val eligible = playbackReady && !waitingForFirstFrame && !playError && !sleepStopped &&
            video != null && relaySessionId == null && p.playbackState == Player.STATE_BUFFERING &&
            p.playWhenReady && p.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
            pendingSeek == null && pendingEpisodeTarget == null && episodePanel == null && !playerModalOpen() &&
            p.currentMediaItem?.mediaId == detail?.episodes?.getOrNull(episodeIndex)
        if (!stallGuard.bufferingStalled(now, p.currentPosition, p.bufferedPosition, eligible)) return false
        playerFailure(PlaybackException(
            "视频缓冲超时", PlaybackDiagnosticException("stage=media-buffer"), PlaybackException.ERROR_CODE_TIMEOUT,
        ))
        return true
    }

    // 收到首帧回调或观测到视频实际出帧后，结束起播等待。
    private fun playbackFirstFrame() {
        waitingForFirstFrame = false
        resetFirstFrameObservation()
        recoveryDisplayActive = false
        allowSlowRecovery = false
        waitForEmptyPlaybackModels = false
        if (!panel) {
            controls.removeAllViews()
            controls.visibility = View.GONE
        }
        if (autoRecoveredPlay) {
            autoRecoveredPlay = false
            Toast.makeText(this, "已恢复播放", Toast.LENGTH_SHORT).show()
        }
        if ((hideAutoplayOverlay || handset && phoneFeed != null) && !panel && !playerModalOpen()) {
            hideAutoplayOverlay = false
            hidePlaybackOverlay()
        } else showHud()
    }

    private fun stopPreparingPlayback() {
        invalidatePage()
        cancelRecovery()
        player?.stop()
        video?.close()
        video = null
        waitingForFirstFrame = false
        recoveryDisplayActive = false
        playError = true
        setTouchOverlayVisible(touchControls)
        playbackText.text = "$lastPlaybackFailure\n恢复已取消，观看位置已保留。"
        controls.removeAllViews()
        addButton(controls, "立即重试") { playEpisode(episodeIndex, retryPosition, retryAutoplay) }
        addButton(controls, "返回选集") { returnToDetail(true) }
    }

    private fun updateClock() {
        playbackClock?.visibility = if (screen == "player" && library.clockMode != 0 &&
            (library.clockMode == 2 || hud.visibility == View.VISIBLE)) View.VISIBLE else View.GONE
    }

    private fun updatePlaybackNetworkSpeed(now: Long) {
        val label = playbackNetworkSpeed ?: return
        if (!library.showNetworkSpeed) {
            if (label.visibility != View.GONE) {
                label.visibility = View.GONE
                networkSpeed.reset()
            }
            return
        }
        label.visibility = View.VISIBLE
        networkSpeed.sample(now) { TrafficStats.getUidRxBytes(android.os.Process.myUid()) }?.let {
            if (label.text != it) label.text = it
        }
    }

    private fun showHud() {
        if (screen != "player") return
        hideSeekHint()
        hideAutoplayOverlay = false
        hud.visibility = View.VISIBLE
        updateClock()
        updatePlaybackText()
        main.removeCallbacks(hideHud)
        if (player?.isPlaying == true && !playerControlsOpen() && !playerModalOpen()) main.postDelayed(hideHud, 4500)
    }

    private fun updatePlaybackText() {
        updatePersistentProgress()
        val p = player
        transportPlay?.text = if (p?.playWhenReady ?: requestedAutoplay) "暂停" else "播放"
        sleepButton?.text = "定时 ${sleepTimer.label()}"
        if (screen != "player" || playError) return
        val duration = p?.duration?.coerceAtLeast(0) ?: 0L
        val touchSeek = touchSeekBar?.takeIf { it.visibility == View.VISIBLE }
        touchSeek?.apply {
            isEnabled = playbackReady && duration > 0 && p?.isCurrentMediaItemSeekable == true
            if (touchSeekMediaId == null) progress = PlaybackProgressDisplay.value(currentPosition(), duration)
        }
        fun status(message: String) {
            if (playbackText.text != message) playbackText.text = message
        }
        if (waitingForFirstFrame && !sleepStopped) {
            status(if (!requestedAutoplay && playbackReady)
                (if (recoveryDisplayActive) "$lastPlaybackFailure\n" else "") + "已准备好 · 保持暂停，按播放开始"
                else preparingPlaybackText(recoveryDisplayActive, lastPlaybackFailure, video != null || playingLocal))
            return
        }
        if (sleepStopped) {
            status("定时停止已生效 · 观看位置已保存 · 按播放可继续")
            return
        }
        if (!playbackReady) {
            status((if (!requestedAutoplay) "准备后保持暂停 · " else "") +
                (if (playingLocal) "正在读取本地缓存…" else if (video == null) "正在获取播放地址…" else "正在缓冲…"))
            return
        }
        if (p == null) return
        val position = if (touchSeek?.isEnabled == true && touchSeekMediaId != null &&
            touchSeekMediaId == p.currentMediaItem?.mediaId
        ) duration * touchSeek.progress / touchSeek.max else pendingSeek ?: p.currentPosition
        val state =
            when {
                p.playbackState == Player.STATE_BUFFERING -> "缓冲中"
                p.playbackState == Player.STATE_ENDED -> "本集已结束"
                !p.playWhenReady -> "已暂停"
                else -> "正在播放"
            }
        status("$state  ·  ${formatTime(position)} / ${formatTime(duration)}  ·  $quality  ·  ${PlaybackSpeed.label(p.playbackParameters.speed)}" +
            (if (sleepTimer.active) "  ·  定时 ${sleepTimer.label()}" else ""))
        if (!handset || !progressBar.isPressed) {
            progressBar.progress =
                if (duration > 0) (position * 1000 / duration).toInt().coerceIn(0, 1000) else 0
        }
    }

    private fun requestPlayback(play: Boolean) {
        rightKey.cancel()
        if (waitingForSeason) cancelNextSeason()
        requestedAutoplay = play
        pausedForLifecycle = !play
        if (play) sleepStopped = false
        if (!play) {
            player?.pause()
            retryAutoplay = false
            saveProgress()
        } else if (playError) {
            playEpisode(episodeIndex, retryPosition, true)
            return
        } else if (episodePanel == null) {
            if (player?.playbackState == Player.STATE_ENDED) player?.seekTo(0)
            player?.play()
        }
        if (!play) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showHud()
        updatePlaybackText()
        syncMediaSession()
        // Updating the label is sufficient; rebuilding here loses the focused control.
    }

    private fun togglePlayback() =
        requestPlayback(
            !(if (playbackReady) player?.playWhenReady ?: requestedAutoplay else requestedAutoplay)
        )

    private fun seekTo(position: Long) {
        val p = player ?: return
        if (!playbackReady || p.duration <= 0) return
        main.removeCallbacks(seekRunnable)
        pendingSeek = null
        p.seekTo(position.coerceIn(0, (p.duration - 500).coerceAtLeast(0)))
        updatePlaybackText()
        syncMediaSession()
        showHud()
    }

    private fun skipEpisode(direction: Int, pressedAt: Long = android.os.SystemClock.uptimeMillis()) {
        if (!foreground || screen != "player" || playerModalOpen() || episodePanel != null) return
        val data = detail ?: return
        // A queued key may predate the automatic transition already delivered on the main thread.
        val base = pendingEpisodeTarget ?: if (
            automaticEpisodeFrom >= 0 && pressedAt <= automaticEpisodeAt &&
            automaticEpisodeAt - pressedAt < 500
        ) automaticEpisodeFrom else episodeIndex
        val target = base + direction
        if (target !in data.episodes.indices) {
            Toast.makeText(this, if (direction < 0) "已经是第一集" else "已经是最后一集", Toast.LENGTH_SHORT).show()
            return
        }
        pendingEpisodeSwitch?.let(main::removeCallbacks)
        pendingEpisodeTarget = target
        val ticket = generation
        if (hud.visibility == View.VISIBLE) playbackText.text = "即将播放第 ${target + 1} 集"
        val switch = Runnable {
            pendingEpisodeSwitch = null
            pendingEpisodeTarget = null
            if (foreground && screen == "player" && generation == ticket && detail === data) {
                if (target != episodeIndex) playEpisode(target)
                else {
                    if (panel) showPanel() else updatePlaybackText()
                }
            }
        }
        pendingEpisodeSwitch = switch
        // Coalesce taps before starting network/decoder work, not after starting each episode.
        main.postDelayed(switch, 160)
    }

    private fun syncMediaSession() {
        if (!foreground || screen != "player") {
            mediaSession.deactivate()
            return
        }
        val data = detail ?: return
        val p = player
        val state =
            when {
                playError -> android.media.session.PlaybackState.STATE_ERROR
                sleepStopped || !requestedAutoplay || (p != null && !p.playWhenReady) ->
                    android.media.session.PlaybackState.STATE_PAUSED
                p == null || !playbackReady || p.playbackState == Player.STATE_BUFFERING ->
                    android.media.session.PlaybackState.STATE_BUFFERING
                p.playbackState == Player.STATE_ENDED ->
                    android.media.session.PlaybackState.STATE_STOPPED
                p.isPlaying -> android.media.session.PlaybackState.STATE_PLAYING
                else -> android.media.session.PlaybackState.STATE_PAUSED
            }
        mediaSession.update(
            data.series.title,
            episodeIndex,
            p?.duration?.coerceAtLeast(0) ?: 0,
            currentPosition(),
            library.playbackSpeed,
            state,
            episodeIndex > 0,
            episodeIndex < data.episodes.lastIndex,
        )
    }

    private fun stopForSleep() {
        rightKey.cancel()
        cancelEpisodeSwitch()
        cancelNextSeason()
        sleepStopped = true
        requestedAutoplay = false
        retryAutoplay = false
        pausedForLifecycle = true
        cancelRecovery()
        cancelPrefetch()
        player?.pause()
        saveProgress()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        playbackText.text = "定时停止已生效 · 观看位置已保存 · 按播放可继续"
        showHud()
        if (!playError && episodePanel == null) showPanel()
        syncMediaSession()
        Toast.makeText(this, "定时停止已生效", Toast.LENGTH_LONG).show()
    }

    private fun showSleepPicker(anchor: TextView) {
        val labels =
            listOf("关闭定时停止", "15 分钟后", "30 分钟后", "60 分钟后", "90 分钟后", "本集播完", "再播完 3 集", "再播完 5 集")
        tvTools.choose(
            "定时停止 · ${sleepTimer.label()}",
            labels,
            anchor,
            { choice ->
                when (choice) {
                    0 -> sleepTimer.cancel()
                    in 1..4 -> sleepTimer.afterMinutes(listOf(15, 30, 60, 90)[choice - 1])
                    else -> sleepTimer.afterEpisodes(listOf(1, 3, 5)[choice - 5])
                }
                if (sleepTimer.episodesLeft == 1) cancelPrefetch()
                if (anchor.tag != "playback-settings") anchor.text = "定时 ${sleepTimer.label()}"
                updatePlaybackText()
                showHud()
            },
            onBack = if (anchor.tag == "playback-settings") ({ showPlaybackSettings(anchor) }) else null,
        )
    }

    private fun applyVideoRotation() {
        val view = playerView ?: return
        if (root.width <= 0 || root.height <= 0) return
        val rotation = if (handset) 0 else library.videoRotation
        val canvas = if (rotation % 180 != 0) VideoRotation.canvas(root.width, root.height, rotation) else null
        val width = canvas?.width ?: ViewGroup.LayoutParams.MATCH_PARENT
        val height = canvas?.height ?: ViewGroup.LayoutParams.MATCH_PARENT
        val params = view.layoutParams as FrameLayout.LayoutParams
        if (params.width != width || params.height != height) {
            params.width = width
            params.height = height
            view.layoutParams = params
        }
        view.rotation = rotation.toFloat()
    }
    private fun showRotationPicker(anchor: TextView) {
        tvTools.choose("画面旋转 · 仅旋转视频",VideoRotation.options.map { "${it}°" },anchor,{ index ->
            val previous=library.videoRotation; val next=VideoRotation.options[index]
            if(previous==next) return@choose
            val rebuild=screen=="player" && playerView!=null &&
                PlaybackSurface.requiresRebuild(previous,next,PlaybackSurface.deviceForcesTexture)
            val selectedEpisode=episodeIndex; val position=currentPosition()
            val autoplay=if(playbackReady) player?.playWhenReady ?: requestedAutoplay else requestedAutoplay
            val ticket=generation
            library.videoRotation=next
            if(rebuild) {
                // Let the picker finish dismissal before replacing its anchor and the video view.
                // Rebuild only for a SurfaceView/TextureView transition, never on a layout callback.
                main.post {
                    if(screen=="player" && generation==ticket)
                        playEpisode(selectedEpisode,position,autoplay,recreateView=true)
                }
            } else applyVideoRotation()
            if(anchor.tag!="playback-settings") anchor.text="画面旋转  ·  ${library.videoRotation}°"
        }, onBack = if (anchor.tag == "playback-settings") ({ showPlaybackSettings(anchor) }) else null)
    }
    private fun updatePersistentProgress() {
        val bar = persistentBar ?: return
        if (!library.isLoaded) return
        val visible = PlaybackProgressDisplay.visible(library.alwaysShowProgress, screen == "player", hud.visibility == View.VISIBLE, playError)
        bar.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) bar.progress = PlaybackProgressDisplay.value(currentPosition(), player?.duration ?: 0L)
    }

    private fun hideSeekHint() {
        seekHint?.apply {
            animate().cancel()
            visibility = View.GONE
        }
    }

    private fun frameResizeMode() =
        when (library.frameMode) {
            VideoFrameMode.FIT -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            VideoFrameMode.ZOOM -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            VideoFrameMode.FILL -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
        }

    private fun showFramePicker(anchor: TextView, inPlayer: Boolean) {
        tvTools.choose(
            "全局画面模式",
            listOf("完整画面 · 保留比例与全部内容", "等比铺满 · 会裁掉部分画面与字幕", "拉伸铺满 · 画面比例会改变"),
            anchor,
            { index ->
                library.frameMode = VideoFrameMode.entries[index]
                playerView?.resizeMode = frameResizeMode()
                if (anchor.tag != "playback-settings")
                    anchor.text = (if (inPlayer) "画面 " else "画面模式  ·  ") + library.frameMode.label
            },
            selected = library.frameMode.ordinal,
            onBack = if (inPlayer && anchor.tag == "playback-settings") ({ showPlaybackSettings(anchor) }) else null,
        )
    }

    private val segment = PlaybackLoop()
    private val repeatSegment = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (screen != "player" || segment.end == null || !foreground) return
            if (p.isPlaying && pendingSeek == null && pendingEpisodeTarget == null)
                segment.target(p.currentPosition)?.let { p.seekTo(it) }
            main.postDelayed(this, 100)
        }
    }

    private fun clearSegment() {
        main.removeCallbacks(repeatSegment)
        segment.clear()
    }

    private fun showSegmentMenu(anchor: TextView) {
        val from = segment.start
        val to = segment.end
        val label = if (from == null) "先设置起点 A" else "A ${formatTime(from)} · B ${to?.let { formatTime(it) } ?: "未设置"}"
        tvTools.choose("片段循环 · $label", listOf("当前位置设为 A", "当前位置设为 B 并循环", "清除循环"),
            anchor, { choice ->
                val p = player ?: return@choose
                val message = when (choice) {
                    0 -> {
                        clearSegment()
                        segment.markStart(currentPosition())
                        "已设 A，播放到终点后再设 B"
                    }
                    1 -> if (segment.markEnd(currentPosition())) {
                        main.removeCallbacks(repeatSegment)
                        p.seekTo(checkNotNull(segment.start))
                        main.post(repeatSegment)
                        "正在循环，切集后自动清除"
                    } else "请先设 A，B 需要比 A 晚至少 1 秒"
                    else -> { clearSegment(); "已清除片段循环" }
                }
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                hidePanel()
            }, onBack = { showPlaybackSettings(anchor) })
    }

    private fun showSeekSteps(anchor: TextView, inPlayer: Boolean) {
        val current = library.seekSteps
        val back = if (inPlayer) ({ showPlaybackSettings(anchor) }) else null
        tvTools.choose("遥控器快进快退", listOf(
            "单按  ·  ${current.tap} 秒", "连续跳转步长  ·  ${current.hold} 秒",
            "播放中长按右键  ·  ${current.boostLabel}", "恢复默认",
        ), anchor, { mode ->
            fun applySteps(steps: SeekSteps) {
                library.seekSteps = steps
                if (!inPlayer) anchor.text = steps.label
                showSeekSteps(anchor, inPlayer)
            }
            if (mode == 3) applySteps(SeekSteps())
            else if (mode == 2) {
                val boosts = listOf(2, 3, 0)
                tvTools.choose("长按右键 · 松开恢复原速", boosts.map { current.copy(boost = it).boostLabel },
                    anchor, { applySteps(current.copy(boost = boosts[it])) },
                    selected = boosts.indexOf(current.boost), onBack = { showSeekSteps(anchor, inPlayer) })
            }
            else {
                val tap = mode == 0
                val options = SeekSteps.options
                tvTools.choose(if (tap) "单按步长" else "长按步长（连续重复 5 次后）",
                    options.map { "$it 秒" }, anchor, { index ->
                        applySteps(if (tap) current.copy(tap = options[index]) else current.copy(hold = options[index]))
                    }, selected = options.indexOf(if (tap) current.tap else current.hold),
                    onBack = { showSeekSteps(anchor, inPlayer) })
            }
        }, onBack = back)
    }

    private val rightKey = RightKeyGesture(main, tap = { seek(1, 0) }, boost = {
        val p = player
        if (p != null && p.isPlaying && !playerControlsOpen()) {
            val speed = maxOf(library.playbackSpeed, library.seekSteps.boost.toFloat())
            p.setPlaybackSpeed(speed)
            seekHint?.apply {
                animate().cancel()
                alpha = 1f
                text = "快放  ${PlaybackSpeed.label(speed)}  ·  松开恢复"
                visibility = View.VISIBLE
            }
        }
    }, restore = {
        player?.setPlaybackSpeed(library.playbackSpeed)
        hideSeekHint()
    })

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) rightKey.cancel()
        super.onWindowFocusChanged(hasFocus)
    }

    private fun seek(direction: Int, repeat: Int) {
        val p = player ?: return
        if (!playbackReady) return
        val duration = p.duration
        if (duration <= 0) return
        val step = library.seekSteps.millis(repeat)
        val target =
            ((pendingSeek ?: p.currentPosition) + direction * step).coerceIn(
                0,
                (duration - 500).coerceAtLeast(0),
            )
        main.removeCallbacks(seekRunnable)
        pendingSeek = target
        main.postDelayed(seekRunnable, 250)
        if (hud.visibility == View.VISIBLE) {
            updatePlaybackText()
            return
        }
        updatePersistentProgress()
        seekHint?.apply {
            animate().cancel()
            alpha = 1f
            text = formatTime(target)
            visibility = View.VISIBLE
            animate().alpha(0f).setStartDelay(900).setDuration(180)
                .withEndAction { visibility = View.GONE }.start()
        }
    }

    private fun showPanel(touch: Boolean = touchControls) {
        rightKey.cancel()
        seasonBanner?.visibility = View.GONE
        if (playError || recoveryDisplayActive) return
        if (handset && phoneFeed != null) { showHud(); return }
        if (episodePanel != null) { showHud(); return }
        cancelEpisodeSwitch()
        val focusedTag = controls.findFocus()?.tag
        panel = true
        setTouchOverlayVisible(touch || handset)
        showHud()
        controls.visibility = View.VISIBLE
        controls.removeAllViews()
        if (handset) {
            showPhonePlaybackControls()
            return
        }
        val primary = row()
        controls.addView(primary)
        val rows = mutableListOf(primary)
        val compact = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT || widthDp() < 640
        val secondary = if (compact) {
            row().also {
                controls.addView(it)
                rows += it
            }
        } else primary
        fun item(row: LinearLayout, title: String, key: String, action: () -> Unit): TextView =
            PlaybackIconButton(this, key).apply {
                text = title
                tag = key
                // Focusable-in-touch-mode views can spend the first tap acquiring focus.
                if (touch) isFocusableInTouchMode = false
                setOnClickListener { action() }
                val params = if (compact) lp(0, dp(52)).apply { weight = 1f }
                    else lp(dp(64), dp(52)).apply { rightMargin = dp(16) }
                row.addView(this, params)
            }
        val play = item(primary, if (requestedAutoplay) "暂停" else "播放", "transport-play") {
            val play = !(player?.playWhenReady ?: requestedAutoplay)
            episodePanel?.dismiss()
            requestPlayback(play)
            if (!touch) hidePanel()
        }.also { transportPlay = it }
        lateinit var episodes: TextView
        episodes = item(primary, "选集", "episodes") { showEpisodePanel(episodes) }
        lateinit var speed: TextView
        speed = item(primary, "倍速 ${PlaybackSpeed.label(library.playbackSpeed)}", "speed") { showSpeedPicker(speed) }
        lateinit var qualityButton: TextView
        qualityButton = item(primary, "清晰度", "quality") { showQualityPicker(qualityButton, true) }
        if (!library.kidsMode) {
            lateinit var danmaku: TextView
            danmaku = item(secondary, "弹幕设置", "danmaku") { social.settings(danmaku) }
            lateinit var comments: TextView
            comments = item(secondary, "本集评论", "comments") { social.showComments(comments) }
        }
        lateinit var more: TextView
        more = item(secondary, "更多设置", "playback-settings") { showPlaybackSettings(more) }
        val upcoming = nextSeriesCandidate
        if (upcoming != null || nextSeasonWork != null || waitingForSeason) {
            val seasonal = row()
            controls.addView(seasonal)
            rows += seasonal
            if (upcoming != null) {
                addButton(seasonal, "直接播放《${upcoming.title}》") {
                    saveProgress()
                    releasePlayer()
                    openDetail(upcoming, resume = true, fromRelated = true)
                }.apply { tag = "play-next-series" }
                if (!library.kidsMode && library.seriesAutoplay && library.autoNext) {
                    addButton(seasonal, "取消本次接播") {
                        suppressedNextSeriesId = detail?.series?.id
                        cancelNextSeries()
                        showPanel()
                    }.apply { tag = "cancel-next-series" }
                }
            }
            if (nextSeasonWork != null || waitingForSeason) {
                addButton(seasonal, "取消本次跨季连播") {
                    if (waitingForSeason) playbackText.text = "已取消跨季连播"
                    seasonSuppressed = true
                    cancelNextSeason()
                    showPanel()
                }.apply { tag = "cancel-next-season" }
            }
            for (i in 0 until seasonal.childCount) {
                val button = seasonal.getChildAt(i) as TextView
                button.setSingleLine(true)
                button.ellipsize = TextUtils.TruncateAt.END
                if (compact) {
                    button.layoutParams = (button.layoutParams as LinearLayout.LayoutParams).apply {
                        width = 0
                        weight = 1f
                    }
                } else button.maxWidth = dp(300)
            }
        }
        maybePrepareSeries()
        // Explicit paths keep focus inside the menu; episode shortcuts belong to fullscreen playback.
        val buttons = rows.map { row -> (0 until row.childCount).map { row.getChildAt(it) }.filter { it.isFocusable } }
        buttons.forEachIndexed { r, cells -> cells.forEachIndexed { c, view ->
            view.nextFocusLeftId = cells[maxOf(0, c - 1)].id
            view.nextFocusRightId = cells[minOf(cells.lastIndex, c + 1)].id
            view.nextFocusUpId = buttons[maxOf(0, r - 1)].let { it[minOf(c, it.lastIndex)].id }
            view.nextFocusDownId = buttons[minOf(buttons.lastIndex, r + 1)].let { it[minOf(c, it.lastIndex)].id }
        } }
        (buttons.flatten().firstOrNull { it.tag == focusedTag } ?: play).requestFocus()
        showHud()
    }

    private fun phoneVideoSurface(feedPlayer: Boolean): View = View(this).apply {
        if (!feedPlayer) {
            contentDescription = "显示或收起播放控件"
            setOnClickListener { toggleTouchControls() }
            installEpisodeSwipe { direction, downTime -> skipEpisode(direction, downTime) }
            isFocusable = false
            return@apply
        }

        contentDescription = "播放画面，轻点暂停或继续"
        setOnClickListener { if (!playError && !recoveryDisplayActive) togglePlayback() }
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                val feed = phoneFeed ?: return
                info.isScrollable = feed.hasPrevious || feed.hasNext
                if (feed.hasPrevious) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
                if (feed.hasNext) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                when (action) {
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.id ->
                        if (phoneFeed?.hasNext == true) { movePhoneFeed(1); return true }
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.id ->
                        if (phoneFeed?.hasPrevious == true) { movePhoneFeed(-1); return true }
                }
                return super.performAccessibilityAction(host, action, args)
            }
        }
        var tracking = false
        var startX = 0f
        var startY = 0f
        val tapSlop = ViewConfiguration.get(context).scaledTouchSlop
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x
                    startY = event.y
                    tracking = true
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> tracking = false
                MotionEvent.ACTION_UP -> if (tracking) {
                    tracking = false
                    val dy = event.y - startY
                    val dx = kotlin.math.abs(event.x - startX)
                    val distance = kotlin.math.abs(dy)
                    if (distance >= dp(48) && distance > dx * 1.25f) {
                        movePhoneFeed(if (dy < 0) 1 else -1)
                    } else if (dx < tapSlop && distance < tapSlop &&
                        event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()) {
                        view.performClick()
                    }
                }
            }
            true
        }
    }

    private fun phoneFeedFooter(overlay: View) = column().apply {
        addView(overlay, lp(-1, -2))
        addView(column().apply {
            setPadding(dp(16), dp(8), dp(16), dp(16))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(122, 11, 15, 21), Color.argb(240, 11, 15, 21)),
            )
            playbackTitle.textSize = 18f
            addView(playbackTitle)
            val footer = row()
            footer.addView(phoneUi.action("查看短剧", primary = true) { returnToDetail(true) }, lp(0, dp(48)).apply { weight = 1f })
            footer.addView(phoneUi.action("推荐偏好") { personal().preferences(detail?.series, footer) },
                lp(0, dp(48)).apply { weight = 1f; leftMargin = dp(8) })
            addView(footer, lp(-1, dp(48)).apply { topMargin = dp(8) })
        })
    }

    private fun showPhonePlaybackControls() {
        val data = detail ?: return
        val playback = row()
        val actions = if (resources.configuration.screenWidthDp >= 360) playback else row()
        controls.addView(playback)
        if (actions !== playback) controls.addView(actions)
        fun control(line: LinearLayout, title: String, key: String, run: () -> Unit): TextView {
            val button = phoneUi.playbackAction(title, key, run)
            line.addView(button, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                setMargins(dp(3), 0, dp(3), dp(6))
            })
            return button
        }
        transportPlay = control(playback, if (requestedAutoplay) "暂停" else "播放", "transport-play") { togglePlayback() }
        control(playback, "选集", "episodes") {
            phoneUi.showEpisodePicker(data.episodes.size, episodeIndex) { index ->
                if (screen == "player" && detail === data) {
                    if (index == episodeIndex) hidePanel() else playEpisode(index, library.insights.episode(data.series.id, data.episodes[index])?.position ?: 0, autoplay = requestedAutoplay)
                }
            }
        }
        lateinit var speed: TextView
        speed = control(playback, "倍速 ${PlaybackSpeed.label(library.playbackSpeed)}", "speed") { showSpeedPicker(speed) }
        if (!library.kidsMode) {
            lateinit var danmaku: TextView
            danmaku = control(actions, "弹幕设置", "danmaku") { social.settings(danmaku, touch = true) }
            lateinit var comments: TextView
            comments = control(actions, "本集评论", "comments") { social.showComments(comments) }
        }
        lateinit var more: TextView
        more = control(actions, "播放设置", "playback-settings") { showPlaybackSettings(more) }
        showHud()
    }

    private fun seasonLabel(work: RelatedWork): String {
        val series = work.series
        val progress = library.progress(series.id)
        val status = when {
            work.upcoming -> "待上线"
            alreadyFinished(series) -> "已看完"
            progress != null -> "看到第 ${progress.episodeIndex + 1} 集"
            else -> "已上线"
        }
        return listOf(work.season, series.title, status).filter { it.isNotBlank() }.joinToString("  ·  ")
    }

    private fun chooseSeason(anchor: TextView) {
        val current = detail ?: return
        if (waitingForSeason) cancelNextSeason()
        Toast.makeText(this, "正在读取选季列表…", Toast.LENGTH_SHORT).show()
        io.execute {
            val rows = runCatching {
                RelatedWorks.ordered(current.series, repository.related(current.series.id))
                    .filterNot { it.series.id == current.series.id }
            }.getOrNull()
            main.post {
                if (!foreground || detail !== current || screen != "player" || !anchor.isAttachedToWindow ||
                    tvTools.showing || library.kidsMode) return@post
                if (rows.isNullOrEmpty()) {
                    tvTools.info("选季与相关剧集", if (rows == null) "加载失败，请稍后重试" else "暂无其他季或相关剧集", anchor)
                    return@post
                }
                tvTools.choose("当前 · ${current.series.title} · 第 ${playingEpisodeNumber()} 集",
                    rows.map(::seasonLabel), anchor, { index ->
                        val row = rows[index]
                        if (row.upcoming) Toast.makeText(this, "本季尚未上线", Toast.LENGTH_SHORT).show()
                        else if (detail === current) {
                            saveProgress()
                            releasePlayer()
                            openDetail(row.series, resume = true, fromRelated = true)
                        }
                    }, onBack = { showPlaybackSettings(anchor) })
            }
        }
    }

    private fun showPlaybackSettings(anchor: TextView) {
        val choices = buildList<Pair<String, () -> Unit>> {
            if (handset) phoneFeed?.let { feed ->
                add("随心看分类 · ${feed.category.label}" to {
                    val categories = DramaCategory.entries
                    AlertDialog.Builder(this@MainActivity).setTitle("随心看分类")
                        .setSingleChoiceItems(categories.map { it.label }.toTypedArray(), feed.category.ordinal) { dialog, index ->
                            dialog.dismiss()
                            if (categories[index] != feed.category) startPhoneFeed(categories[index])
                        }.setNegativeButton("取消", null).show()
                })
                add("倍速 ${PlaybackSpeed.label(library.playbackSpeed)}" to { showSpeedPicker(anchor) })
                add("弹幕设置" to { social.settings(anchor, touch = true) })
                add("本集评论" to { social.showComments(anchor) })
            }
            add("清晰度上限 ${library.maxQuality}P" to { showQualityPicker(anchor, true) })
            add("解码方式 ${library.videoDecoderMode.label}" to { showVideoDecoderPicker(anchor, true) })
            add("播放线路 ${library.playbackRoute.label}" to { showRoutePicker(anchor, true) })
            add("画面 ${library.frameMode.label}" to { showFramePicker(anchor, true) })
            add("定时 ${sleepTimer.label()}" to { showSleepPicker(anchor) })
            add("从头播放" to { seekTo(0); hidePanel() })
            add("高级设置" to { showAdvancedPlaybackSettings(anchor) })
            if (!handset) add("画面旋转 ${library.videoRotation}°" to { showRotationPicker(anchor) })
            add("常驻播放进度 ${if (library.alwaysShowProgress) "开启" else "关闭"}" to {
                library.alwaysShowProgress = !library.alwaysShowProgress
                updatePersistentProgress()
                showPlaybackSettings(anchor)
            })
            add("播放信息与诊断" to { showDiagnostics(anchor) })
            add("自动降低清晰度 ${if (library.autoQualityDowngrade) "开启" else "关闭"}" to {
                setAutoQualityDowngrade(!library.autoQualityDowngrade, true)
            })
            add("播放方向 ${if (library.portraitPlayback) "竖屏" else "横屏"}" to {
                library.portraitPlayback = !library.portraitPlayback
                applyPlaybackOrientation()
            })
            add("显示网速 ${if (library.showNetworkSpeed) "开启" else "关闭"}" to {
                library.showNetworkSpeed = !library.showNetworkSpeed
                updatePlaybackNetworkSpeed(android.os.SystemClock.elapsedRealtime())
                showPlaybackSettings(anchor)
            })
            if (!library.kidsMode && offlinePlaybackEpisode == 0 && phoneFeed == null) {
                add("选季与相关剧集" to { chooseSeason(anchor) })
                add("跨季自动连播  ·  ${if (library.seasonAutoplay && library.autoNext) "开" else "关"}" to {
                    val enable = !(library.seasonAutoplay && library.autoNext)
                    if (enable) library.autoNext = true
                    library.seasonAutoplay = enable
                    seasonSuppressed = false
                    cancelNextSeason()
                    showPlaybackSettings(anchor)
                })
            }
            add("片段循环 A–B" + (if (segment.end != null) " · 已开启" else "") to { showSegmentMenu(anchor) })
            add(library.seekSteps.label to { showSeekSteps(anchor, true) })
            if (!library.kidsMode && offlinePlaybackEpisode == 0)
                add("批量缓存 · 多选剧集" to { batchDownload(anchor) })
            add(offlineMenuLabel() to { togglePlaybackOffline(); if (!tvTools.showing) showPlaybackSettings(anchor) })
            if (handset && phoneFeed == null) add("返回剧集详情" to { returnToDetail(true) })
        }
        tvTools.choose("更多设置", choices.map { it.first }, anchor, { choice ->
            main.post {
                if (screen == "player" && anchor.isAttachedToWindow) choices[choice].second()
            }
        })
    }

    /**
     * 线路切换：默认「自动」按健康度轮换；固定某条线路后全部播放请求只走该线路。
     * 标签实时标注每条线路的健康状态，正在播放时切换立即重载当前集。
     */
    private fun showRoutePicker(anchor: TextView, inPlayer: Boolean) {
        val tags = PlaybackRouteTag.entries
        val session = PlaybackDeviceSession.shared
        val labels = tags.map { tag ->
            if (tag == PlaybackRouteTag.AUTO) tag.label
            else {
                val health = when (session.routeHealthy(tag)) {
                    true -> "可用"
                    false -> "暂时不可用"
                    null -> "待检测"
                }
                "${tag.label}  ·  $health"
            }
        }
        fun selectRoute(tag: PlaybackRouteTag) {
            if (tag == library.playbackRoute) return
            library.playbackRoute = tag
            recentPlaybackSources.clear()
            if (!inPlayer) anchor.text = "播放线路  ·  ${tag.label}"
            else if (screen == "player" && anchor.isAttachedToWindow) {
                cancelPrefetchState(keepPrepared = false)
                playEpisode(episodeIndex, if (playError) retryPosition else currentPosition(),
                    if (playError) retryAutoplay else player?.playWhenReady ?: requestedAutoplay, recreateView = true)
            }
        }
        tvTools.choose("播放线路", labels + "线路健康与重新检测", anchor, { index ->
            if (index < tags.size) selectRoute(tags[index])
            else tvTools.confirm("线路健康 · 本次会话", session.routeReport(playbackEpisodeId) +
                "\n清除统计和冷却？下次取流时重新检测，保留手动选择。", anchor) {
                session.resetRoutes()
            }
        },
            selected = library.playbackRoute.ordinal,
            extra = if (library.playbackRoute != PlaybackRouteTag.AUTO) "恢复自动" else null,
            onExtra = { selectRoute(PlaybackRouteTag.AUTO) },
            onBack = if (inPlayer) ({ showPlaybackSettings(anchor) }) else null)
    }

    /**
     * 出口协议切换：默认「自动」沿用系统解析；「仅 IPv4」用于路由器下发
     * IPv6 前缀但上游不通的家庭网络。切换即保存并对新建连接生效；同时
     * 清理目录客户端的空闲连接，避免复用旧协议的存活连接。
     */
    private fun showEgressPicker(anchor: TextView) {
        val modes = EgressMode.entries
        tvTools.choose("网络出口", modes.map { it.label }, anchor, { choice ->
            val mode = modes[choice]
            if (mode != library.egressMode) {
                library.egressMode = mode
                repository.http.connectionPool.evictAll()
                anchor.text = "网络出口  ·  ${mode.label}"
            }
        }, selected = library.egressMode.ordinal)
    }

    private fun showAdvancedPlaybackSettings(anchor: TextView) {
        tvTools.choose("高级设置", listOf(
            "伴机代解码 ${if (relayStore.enabled) "开" else "关"}", "重置设备能力记录",
        ), anchor, { choice ->
            main.post {
                if (screen == "player" && anchor.isAttachedToWindow) when (choice) {
                    0 -> showRelaySettings(anchor) { showAdvancedPlaybackSettings(anchor) }
                    1 -> {
                        val count = CodecCapabilities.learnedCount()
                        CodecCapabilities.resetLearned()
                        playbackText.text = if (count > 0) "已清除 $count 条设备能力记录" else "暂无设备能力记录"
                    }
                }
            }
        }, onBack = { showPlaybackSettings(anchor) })
    }

    private fun setAutoQualityDowngrade(enabled: Boolean, inPlayer: Boolean) {
        if (library.autoQualityDowngrade == enabled) return
        library.autoQualityDowngrade = enabled
        qualityRecovery.clear()
        recentPlaybackSources.clear()
        cancelPrefetch()
        if (inPlayer && screen == "player") {
            detail?.episodes?.getOrNull(episodeIndex)?.let(decoderRecovery::clear)
            playEpisode(episodeIndex, if (playError) retryPosition else currentPosition(),
                if (playError) retryAutoplay else player?.playWhenReady ?: requestedAutoplay, recreateView = true)
        }
    }

    private fun showVideoDecoderPicker(anchor: TextView, inPlayer: Boolean) {
        val modes = VideoDecoderMode.entries
        tvTools.choose("解码方式", modes.map { it.label }, anchor, { choice ->
            val mode = modes[choice]
            val id = detail?.episodes?.getOrNull(episodeIndex)
            if (mode != library.videoDecoderMode || inPlayer && mode != decoderMode(id)) {
                library.videoDecoderMode = mode
                id?.let(decoderRecovery::clear)
                qualityRecovery.clear()
                if (!inPlayer) {
                    anchor.text = "解码方式  ·  ${mode.label}"
                } else if (screen == "player" && anchor.isAttachedToWindow) {
                    playEpisode(episodeIndex, if (playError) retryPosition else currentPosition(),
                        if (playError) retryAutoplay else player?.playWhenReady ?: requestedAutoplay, recreateView = true)
                }
            }
        }, selected = library.videoDecoderMode.ordinal,
            onBack = if (inPlayer) ({ showPlaybackSettings(anchor) }) else null)
    }

    private fun showSpeedPicker(anchor: TextView, inPlayer: Boolean = true) {
        val speeds = PlaybackSpeed.options
        tvTools.choose("全局默认倍速", speeds.map(PlaybackSpeed::label), anchor, { index ->
            library.playbackSpeed = speeds[index]
            if (inPlayer) player?.setPlaybackSpeed(library.playbackSpeed)
            if (anchor.tag != "playback-settings")
                anchor.text = (if (inPlayer) "倍速 " else "默认倍速  ·  ") + PlaybackSpeed.label(library.playbackSpeed)
            if (inPlayer) { updatePlaybackText(); showHud() }
        }, selected = speeds.indexOf(library.playbackSpeed))
    }

    private fun showQualityPicker(anchor: TextView, inPlayer: Boolean) {
        val options = PlaybackQuality.options
        tvTools.choose("全局清晰度上限", options.map { "${it}P" }, anchor, { index ->
            val target = options[index]
            val retryFullHd = target == 1080 && currentRendition?.quality?.let { it in 1 until target } == true
            val changed = library.maxQuality != target ||
                (inPlayer && (playError || retryFullHd || qualityRecovery.limited(detail?.episodes?.getOrNull(episodeIndex))))
            qualityRecovery.clear()
            recentPlaybackSources.clear()
            library.maxQuality = target
            if (!inPlayer) anchor.text = "默认清晰度  ·  ${target}P"
            if (inPlayer && changed)
                playEpisode(episodeIndex, if (playError) retryPosition else currentPosition(),
                    if (playError) retryAutoplay else player?.playWhenReady ?: requestedAutoplay)
        }, selected = options.indexOf(library.maxQuality),
            onBack = if (inPlayer && anchor.tag == "playback-settings") ({ showPlaybackSettings(anchor) }) else null)
    }

    private fun playSelectedEpisode(index: Int) {
        val data = detail ?: return
        if (index !in data.episodes.indices) return
        val saved = detailProgress(data)
        val key = data.episodes[index]
        val position = if (saved?.episodeId == key) {
            if (saved.completed) 0L else saved.position
        } else library.insights.episode(data.series.id, key)?.position ?: 0L
        playEpisode(index, position)
    }

    private fun showEpisodePanel(anchor: View) {
        val data = detail ?: return
        if (episodePanel != null) { episodePanel?.dismiss(); return }
        val ticket = generation
        val overlayWasVisible = hud.visibility == View.VISIBLE
        requestedAutoplay = player?.playWhenReady ?: requestedAutoplay
        player?.pause()
        saveProgress()
        var resumeOnClose = true
        val next =
            EpisodePanel(
                this,
                data.episodes.size,
                episodeIndex,
                { current, view, located ->
                    tvTools.episodePicker(data.episodes.size, current, view, located)
                },
                { selected ->
                    if (selected == episodeIndex) episodePanel?.dismiss()
                    else {
                        resumeOnClose = false
                        episodePanel?.dismiss()
                        playSelectedEpisode(selected)
                    }
                },
                {
                    episodePanel = null
                    if (resumeOnClose && foreground && generation == ticket && screen == "player") {
                        if (requestedAutoplay && !sleepStopped && !pausedForLifecycle)
                            player?.play()
                        if (anchor.isAttachedToWindow) anchor.requestFocus()
                        if (overlayWasVisible) showHud() else hidePlaybackOverlay()
                    }
                },
                lastWatched =
                    library.progress(data.series.id)?.let {
                        data.episodes.indexOf(it.episodeId).takeIf { n -> n >= 0 }
                    },
                lastCompleted = library.progress(data.series.id)?.completed == true,
                episodeStatus = { library.insights.episode(data.series.id, data.episodes[it])?.label },
                columns = if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) 5 else 10,
                touchMode = touchControls,
            )
        episodePanel = next
        next.show(controls, anchor)
        showHud()
    }

    private fun hidePanel() {
        if (playError) return
        episodePanel?.dismiss()
        panel = false
        setTouchOverlayVisible(false)
        controls.visibility = View.GONE
        controls.clearFocus()
        showHud()
    }

    private fun formatTime(millis: Long): String {
        val seconds = (millis.coerceAtLeast(0) / 1000)
        return "%02d:%02d".format(seconds / 60, seconds % 60)
    }

    // 正式播放器与首页均写入同一本机片库，并复用账户上传节流。
    private fun saveProgress(completed: Boolean = false) {
        val p = player ?: return
        val data = detail ?: return
        if (!playbackReady || episodeIndex !in data.episodes.indices) return
        val progress =
            WatchProgress(
                data.series,
                data.episodes[episodeIndex],
                playingEpisodeNumber() - 1,
                p.currentPosition.coerceAtLeast(0),
                p.duration.coerceAtLeast(0),
                completed || p.playbackState == Player.STATE_ENDED,
                System.currentTimeMillis(),
            )
        library.save(progress)
        // A local one-item directory cannot supply the actual episode count to cloud history.
        if (offlinePlaybackEpisode > 0) return
        cloudAccount.upload(
            CloudProgress(
                progress.series,
                progress.episodeId,
                progress.episodeIndex,
                progress.position,
                progress.duration,
                progress.updatedAt,
            ),
            data.episodes.size,
            completed || !p.isPlaying || !foreground,
        )
    }

    private fun cancelNextSeason() {
        seasonScope?.cancel()
        seasonScope = null
        waitingForSeason = false
        seasonGeneration++
        seasonPending = false
        seasonBanner?.let { (it.parent as? ViewGroup)?.removeView(it) }
        seasonBanner = null
        nextSeasonWork = null
    }

    private fun maybePrepareSeason() {
        val current = detail ?: return
        val p = player ?: return
        if (episodeIndex == current.episodes.lastIndex && p.duration > 0 &&
            (p.currentPosition >= p.duration / 2 || p.duration - p.currentPosition <= 30_000) && p.isPlaying && !playError) offerNextSeason(current)
    }

    private fun updateSeasonBanner() {
        seasonBanner?.visibility = if (screen == "player" && !panel &&
            episodePanel == null && !tvTools.showing && !playError && !sleepStopped) View.VISIBLE else View.GONE
    }

    private fun offerNextSeason(current: Detail) {
        if (handset && phoneFeed != null) return
        if (offlinePlaybackEpisode > 0 || library.kidsMode || !library.seasonAutoplay || !library.autoNext || seasonSuppressed || seasonPending || !foreground) return
        seasonPending = true
        val token = ++seasonGeneration
        val scope = RequestScope()
        seasonScope = scope
        io.execute {
            val result = runCatching {
                scope.run {
                    RequestScope.withDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(8)) {
                        RelatedWorks.nextSeason(current.series, repository.related(current.series.id)) { repository.related(it) }
                    }
                }
            }
            main.post {
                if (token != seasonGeneration || seasonScope !== scope) return@post
                seasonScope = null
                if (!foreground || screen != "player" || detail !== current) return@post
                val next = result.getOrNull()
                nextSeasonWork = next
                if (waitingForSeason) {
                    waitingForSeason = false
                    if (player?.playbackState != Player.STATE_ENDED || pendingEpisodeTarget != null) return@post
                    if (next != null) finishSeason(current)
                    else if (!finishSeries(current)) {
                        showPanel()
                        playbackText.text = if (result.isFailure) "下一季查询失败，可在更多设置中选季" else "本季已结束"
                    }
                    return@post
                }
                if (next != null) {
                    val banner = text("本季结束后播放《${next.series.title}》 · 取消请按菜单键，或确认打开菜单", 13f).apply {
                        setPadding(dp(14), dp(9), dp(14), dp(9))
                        setSingleLine(true)
                        ellipsize = TextUtils.TruncateAt.END
                        background = TvStyle.shape(this@MainActivity, Color.argb(175, 12, 18, 28))
                    }
                    seasonBanner = banner
                    root.addView(banner, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                        setMargins(dp(24), 0, dp(24), dp(20))
                    })
                    updateSeasonBanner()
                }
            }
        }
    }

    private fun finishSeason(current: Detail): Boolean {
        if (!foreground || seasonSuppressed || !library.seasonAutoplay || !library.autoNext ||
            library.kidsMode || offlinePlaybackEpisode > 0 || (handset && phoneFeed != null) ||
            sleepStopped || pausedForLifecycle || detail !== current || episodeIndex != current.episodes.lastIndex) return false
        // A seek to the end can overtake the background lookup or bypass prefetch altogether.
        if (!seasonPending) offerNextSeason(current)
        if (seasonScope != null) {
            waitingForSeason = true
            showPanel()
            playbackText.text = "正在查找下一季…"
            return true
        }
        val next = nextSeasonWork ?: return false
        waitingForSeason = true
        val token = seasonGeneration
        playbackText.text = "正在加载下一季…"
        work({ repository.detail(next.series) }, { result ->
            if (token == seasonGeneration && foreground && !seasonSuppressed && detail === current &&
                player?.playbackState == Player.STATE_ENDED && pendingEpisodeTarget == null) {
                // The outgoing player still points at the previous finale until playEpisode replaces it.
                playbackReady = false
                detailCloudProgress = null
                detail = result
                episodeIndex = 0
                group = 0
                playEpisode(0, 0, true)
            }
        }, { if (token == seasonGeneration) {
            cancelNextSeason()
            playbackText.text = "下一季暂时无法加载，请稍后手动选择"
            showPanel()
        } })
        return true
    }

    private fun cancelNextSeries() {
        nextSeriesScope?.cancel()
        nextSeriesScope = null
        nextSeriesCandidate = null
        nextSeriesFor = null
        nextSeriesResolved = false
        retryNextSeriesAt = 0L
    }

    /** Resolve related works after startup, without replacing foreground playback work. */
    private fun maybePrepareSeries() {
        val current = detail ?: return
        val p = player ?: return
        if (offlinePlaybackEpisode > 0 || library.kidsMode || !library.seriesAutoplay || !library.autoNext || !foreground || screen != "player" ||
            !playbackReady || waitingForFirstFrame || playError || pendingEpisodeTarget != null ||
            suppressedNextSeriesId == current.series.id
        ) return
        val bufferNeeded = minOf(5_000L, (p.duration - p.currentPosition).coerceAtLeast(0L))
        if (!panel && (!p.isPlaying || p.totalBufferedDuration < bufferNeeded)) return
        if (nextSeriesFor != current.series.id) {
            cancelNextSeries()
            nextSeriesFor = current.series.id
        }
        if (nextSeriesResolved || nextSeriesScope != null ||
            android.os.SystemClock.elapsedRealtime() < retryNextSeriesAt
        ) return
        val scope = RequestScope()
        nextSeriesScope = scope
        io.submit {
            val result = runCatching {
                scope.run {
                    RequestScope.withDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(5)) {
                        repository.related(current.series.id)
                    }
                }
            }
            main.post {
                if (nextSeriesScope !== scope) return@post
                nextSeriesScope = null
                if (!foreground || screen != "player" || detail?.series?.id != current.series.id) return@post
                result.onSuccess { rows ->
                    nextSeriesResolved = true
                    nextSeriesCandidate = RelatedWorks.nextSeries(
                        current.series, rows.filterNot { alreadyFinished(it.series) },
                    )?.series
                    if (nextSeriesCandidate != null && panel && !playerModalOpen() && pendingEpisodeTarget == null)
                        showPanel()
                }.onFailure {
                    retryNextSeriesAt = android.os.SystemClock.elapsedRealtime() + 60_000
                }
            }
        }
    }

    private fun alreadyFinished(series: Series): Boolean {
        if (library.watched(series.id)) return true
        val total = EpisodeSummary.total(series.badge)
        val progress = library.progress(series.id) ?: return false
        return total > 0 && progress.completed && progress.episodeIndex + 1 >= total
    }

    /** 整部播完且跨季没有接手时，继续播放相关剧单中的候选。 */
    private fun finishSeries(current: Detail): Boolean {
        val next = nextSeriesCandidate ?: return false
        if (offlinePlaybackEpisode > 0 || library.kidsMode || !library.seriesAutoplay || !library.autoNext || seasonSuppressed ||
            !foreground || sleepStopped || pausedForLifecycle ||
            suppressedNextSeriesId == current.series.id || alreadyFinished(next) ||
            detail?.series?.id != current.series.id) return false
        releasePlayer()
        openDetail(next, resume = true, fromRelated = true)
        return true
    }

    private fun releasePlayer(keepPrepared: Boolean = false) {
        clearSegment()
        rightKey.cancel()
        cancelNextSeason()
        cancelNextSeries()
        social.reset()
        cancelRecovery()
        cancelPrefetchState(keepPrepared)
        relayStopAsync()
        cancelEpisodeSwitch()
        mediaSession.deactivate()
        tvTools.close()
        val wasForeground = foreground
        foreground = false
        val oldPanel = episodePanel
        episodePanel = null
        oldPanel?.dismiss()
        foreground = wasForeground
        hideSeekHint()
        main.removeCallbacks(hideHud)
        main.removeCallbacks(seekRunnable)
        pendingSeek = null
        touchSeekMediaId = null
        playerListener?.let { player?.removeListener(it) }
        playerListener = null
        player?.removeListener(bufferingIndicator)
        bufferingIndicator.clear()
        // Retire the codec while its Surface is still attached. Detaching first can race vendor
        // buffer allocation and block Surface.forceScopedDisconnect on the UI thread (#148).
        player?.release()
        playerView?.player = null
        playerView = null
        seekHint = null
        persistentBar = null
        playbackStatus?.visibility = View.GONE
        playbackStatus = null
        playbackClock = null
        playbackNetworkSpeed = null
        networkSpeed.reset()
        player = null
        video?.close()
        video = null
        playerDiagnostics = null
        playbackReady = false
        transportPlay = null
        sleepButton = null
        closeTransport(playbackHttp)
        playbackHttp = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun returnToDetail(forceDetail: Boolean = false) {
        homePlayback = false
        if (handset && forceDetail) phoneFeed = null
        sleepTimer.cancel()
        sleepStopped = false
        saveProgress()
        library.flush()
        invalidatePage()
        releasePlayer()
        if ((!handset && library.seniorMode && !forceDetail) || offlinePlaybackEpisode > 0 || (directPlayback && !forceDetail && !phonePlayback)) showCatalog()
        else {
            directPlayback = false
            phonePlayback = false
            showDetail(true)
        }
    }

    private fun confirmExit() {
        tvTools.confirm("退出应用", "确定退出？", currentFocus) { finish() }
    }

    private fun goBack() {
        if (!library.isLoaded) {
            finish()
            return
        }
        if (screen == "senior") {
            if (seniorHeader?.hasFocus() == true) confirmExit() else seniorHeader?.requestFocus()
            return
        }
        if (screen == "kids") {
            tvTools.confirm("退出hongguoTV", "确定退出？", currentFocus) { finish() }
            return
        }
        if (handset && screen == "phone-feed") {
            showPhoneCatalog()
            return
        }
        if (handset && screen == "phone") {
            if (phoneSettingsOpen) {
                phoneSettingsOpen = false
                showPhoneCatalog()
            } else if (!phoneUi.back()) finish()
            return
        }
        if (screen == "catalog" && collection != null) {
            leaveCollection()
            showCatalog()
            return
        }
        // Navigation is the outermost level on every page, including the scan action.
        if (screen == "catalog" && catalogShell?.hasNavigationFocus == true) {
            confirmExit()
            return
        }
        if (screen == "catalog" && tab == 6) {
            if (settingsRows.any { it.hasFocus() }) { settingsSidebar.getOrNull(settingsGroup)?.requestFocus(); return }
            if (settingsSidebar.any { it.hasFocus() }) { nav[6].requestFocus(); return }
        }
        if (screen == "catalog" && tab == 8 && !nav[8].hasFocus()) {
            if (homeFeed?.back() == true) return
            nav[8].requestFocus()
            return
        }
        if (screen == "catalog" && tab == 7 && tvSearchPanel != null && !nav[7].hasFocus()) {
            if (tvSearchPanel?.back() == true) return
            nav[7].requestFocus()
            return
        }
        if (screen == "catalog" && tab == 1 && !nav[1].hasFocus()) {
            nav[1].requestFocus()
            return
        }
        if (screen == "catalog" && tab == 2 && !nav[2].hasFocus()) {
            rankingScreen?.backToTop()
            nav[2].requestFocus()
            return
        }
        when (screen) {
            "player" ->
                if (episodePanel != null) episodePanel?.dismiss()
                else if (panel && !playError) {
                    if (waitingForFirstFrame) hidePanel() else hidePlaybackOverlay()
                }
                else if (handset && phoneFeed != null) returnToDetail()
                else if (handset || homePlayback || phonePlayback) returnToDetail(forceDetail = true)
                else if (waitingForFirstFrame) returnToDetail()
                else if (hud.visibility == View.VISIBLE && !playError) hidePlaybackOverlay()
                else returnToDetail()
            "detail" -> {
                val previous = detailTrail.pollLast()
                if (previous == null) showCatalog()
                else {
                    detail = previous.detail
                    detailCloudProgress = previous.cloudProgress
                    detailCloudScope = previous.cloudScope
                    episodeIndex = previous.episode
                    group = previous.group
                    showDetail(false)
                }
            }
            else ->
                if (tab == 7 && query.isNotBlank()) clearSearch()
                else if (collection != null) {
                    leaveCollection()
                    showCatalog()
                } else nav.getOrNull(tab)?.requestFocus()
        }
    }

    @Deprecated("TV remote back is handled through the activity")
    override fun onBackPressed() = goBack()

    override fun onUserInteraction() {
        super.onUserInteraction()
        gradualPreloader?.yieldToUser()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val key = event.keyCode
        if (screen == "player" && rightKey.handle(event,
                key == KeyEvent.KEYCODE_DPAD_RIGHT && !playerControlsOpen() &&
                    player?.isPlaying == true && library.seekSteps.boost > 0)) return true
        if (key in playerShortcutKeys) {
            if (event.action == KeyEvent.ACTION_UP) playerShortcutKeys.remove(key)
            // A fresh non-repeat down also handles remotes that lost an earlier up event.
            if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return true
            playerShortcutKeys.remove(key)
        }
        if (event.action == KeyEvent.ACTION_DOWN) gradualPreloader?.yieldToUser()
        if ((screen == "catalog" || screen == "senior") && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) goBack()
            return true
        }
        if (screen == "player") {
            if (key == KeyEvent.KEYCODE_MENU) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                    !playerModalOpen() && !playerControlsOpen()
                ) showPanel()
                return true
            }
            if (playerModalOpen()) {
                if (key == KeyEvent.KEYCODE_BACK) playerBackPress = null
                return super.dispatchKeyEvent(event)
            }
            if (panel && !playError && event.action == KeyEvent.ACTION_DOWN) showHud()
            if (key == KeyEvent.KEYCODE_BACK) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                        playerBackPress = PlayerBackPress(event.downTime, event.deviceId, event.source)
                    }
                    KeyEvent.ACTION_UP -> {
                        val press = playerBackPress
                        if (press != null && event.deviceId == press.deviceId && event.source == press.source) {
                            // CEC and some TV remote drivers timestamp each edge independently.
                            val separateRelease = event.downTime == event.eventTime &&
                                event.eventTime >= press.downTime &&
                                (event.isFromSource(InputDevice.SOURCE_HDMI) ||
                                    (event.isFromSource(InputDevice.SOURCE_KEYBOARD) &&
                                        event.flags and KeyEvent.FLAG_FROM_SYSTEM != 0 &&
                                        event.eventTime - press.downTime <= 2000L))
                            if (event.downTime == press.downTime || separateRelease) {
                                playerBackPress = null
                                if (!event.isCanceled) goBack()
                            }
                        }
                    }
                }
                return true
            }
            if (
                key in
                    listOf(
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_PLAY,
                        KeyEvent.KEYCODE_MEDIA_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_NEXT,
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                        KeyEvent.KEYCODE_MEDIA_STOP,
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                        KeyEvent.KEYCODE_MEDIA_REWIND,
                    )
            ) {
                val seekKey = key == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || key == KeyEvent.KEYCODE_MEDIA_REWIND
                if (event.action == KeyEvent.ACTION_DOWN && (event.repeatCount == 0 || seekKey))
                    when (key) {
                        KeyEvent.KEYCODE_MEDIA_PLAY -> requestPlayback(true)
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> requestPlayback(false)
                        KeyEvent.KEYCODE_MEDIA_NEXT -> skipEpisode(1, event.downTime)
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> skipEpisode(-1, event.downTime)
                        KeyEvent.KEYCODE_MEDIA_STOP -> returnToDetail()
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seek(1, event.repeatCount)
                        KeyEvent.KEYCODE_MEDIA_REWIND -> seek(-1, event.repeatCount)
                        else -> togglePlayback()
                    }
                return true
            }
            if (!playerControlsOpen()) {
                if (
                    key in
                        listOf(
                            KeyEvent.KEYCODE_DPAD_LEFT,
                            KeyEvent.KEYCODE_DPAD_RIGHT,
                            KeyEvent.KEYCODE_DPAD_CENTER,
                            KeyEvent.KEYCODE_ENTER,
                            KeyEvent.KEYCODE_DPAD_UP,
                            KeyEvent.KEYCODE_DPAD_DOWN,
                        )
                ) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (key !in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT))
                            playerShortcutKeys.add(key)
                        when (key) {
                            KeyEvent.KEYCODE_DPAD_LEFT -> seek(-1, event.repeatCount)
                            KeyEvent.KEYCODE_DPAD_RIGHT -> seek(1, event.repeatCount)
                            KeyEvent.KEYCODE_DPAD_CENTER,
                            KeyEvent.KEYCODE_ENTER -> if (event.repeatCount == 0) {
                                togglePlayback()
                                showPanel()
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN -> if (event.repeatCount == 0) skipEpisode(1, event.downTime)
                            KeyEvent.KEYCODE_DPAD_UP -> if (event.repeatCount == 0) skipEpisode(-1, event.downTime)
                            else -> showHud()
                        }
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun applyPlaybackOrientation() {
        val orientation = when {
            handset && screen != "player" -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            screen == "player" && library.portraitPlayback -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            handset -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            else -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        if (requestedOrientation != orientation) requestedOrientation = orientation
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!library.isLoaded) return
        if (handset) {
            if (screen == "player") {
                fitPlaybackOverlay()
                if (panel) showPanel(touch = true)
                return
            }
            if (screen == "phone") phoneUi.rememberPosition()
        }
        when (screen) {
            "player" -> {
                fitPlaybackOverlay()
                if (panel && !playerModalOpen()) {
                    episodePanel?.dismiss()
                    showPanel()
                }
            }
            "detail" -> if (detail != null) showDetail(false)
            else -> showCatalog()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (::updater.isInitialized) updater.onStoragePermissionResult(requestCode, grantResults)
    }

    override fun onResume() {
        super.onResume()
        if (library.isLoaded && !library.kidsMode) phoneConsole.resume()
        foreground = true
        startGradualPreloading()
        gradualPreloader?.resume()
        social.foreground(true)
        main.removeCallbacks(tick)
        main.post(tick)
        updater.resume()
        if (library.isLoaded) {
            if (initialCatalogPending) showCatalog(load = true)
            else if (restoreStoppedPage) {
                restoreStoppedPage = false
                when (screen) {
                    "player" -> playEpisode(episodeIndex, startPosition, autoplay = false)
                    "detail" ->
                        if (detail != null) showDetail(false)
                        else
                            pendingDetail?.let {
                                // 后台期间详情请求可能被取消；重试时保留显式云端续播来源。
                                val cloud = detailCloudProgress
                                if (
                                    directPlayback &&
                                        cloud != null &&
                                        (!cloudAccount.signedIn ||
                                            detailCloudScope != cloudAccount.historyScope)
                                ) {
                                    showCatalog()
                                } else {
                                    openDetail(
                                        it,
                                        directPlayback,
                                        autoplay = false,
                                        cloudProgress = cloud.takeIf { directPlayback },
                                        fromPhone = phonePlayback,
                                    )
                                }
                            } ?: showCatalog()
                    else ->
                        showCatalog(
                            load =
                                !localCatalog() &&
                                    catalog.isEmpty() &&
                                    (tab == 0 || tab == 2 || tab == 7 && query.isNotBlank())
                        )
                }
            } else {
                val waiting = deferredWork
                deferredWork = null
                waiting?.apply?.invoke()
            }
            homeFeed?.resume()
            if (screen == "catalog" && tab != 0 && tab != 8) favoriteMonitor.check()
            if (screen == "player") syncMediaSession()
        } else libraryLoadError?.let(::showLibraryError)
    }

    override fun onPause() {
        clearSegment()
        rightKey.cancel()
        cancelEpisodeSwitch()
        playerShortcutKeys.clear()
        playerBackPress = null
        gradualPreloader?.pause()
        stallGuard.suspendObservation()
        resetFirstFrameObservation()
        cancelNextSeason()
        cancelNextSeries()
        searchSuggestions?.cancel()
        social.foreground(false)
        updater.pause()
        homeFeed?.pause()
        foreground = false
        main.removeCallbacks(tick)
        networkSpeed.reset()
        cancelRecovery()
        cancelPrefetch()
        mediaSession.deactivate()
        sleepTimer.cancel()
        favoriteMonitor.stop()
        detailAutoplay = false
        requestedAutoplay = false
        pausedForLifecycle = true
        player?.pause()
        saveProgress()
        library.flush()
        super.onPause()
    }

    // 应用离开前台时暂停播放及后台活动，防止页面不可见时继续消耗资源。
    override fun onStop() {
        phoneConsole.stop()
        homeFeed?.close()
        homeFeed = null
        restoreStoppedPage = true
        generation++
        cancelWork()
        tvTools.close()
        if (screen == "player") {
            startPosition = currentPosition()
            saveProgress()
            releasePlayer()
        }
        artwork.cancelPage(clearMemory = true)
        library.flush()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) gradualPreloader?.pause()
        if (::artwork.isInitialized) artwork.trimMemory(level)
        if (::library.isInitialized) library.insights.trimCache()
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) cancelPrefetch()
    }

    // 页面销毁时释放播放器、请求和工作线程，避免资源继续持有旧 Activity。
    override fun onDestroy() {
        phoneConsole.stop()
        gradualPreloader?.close()
        generation++
        cancelWork()
        if (networkRegistered) connectivity.unregisterNetworkCallback(networkCallback)
        social.destroy()
        favoriteMonitor.destroy()
        tvTools.destroy()
        updater.destroy()
        saveProgress()
        cloudAccount.destroy()
        releasePlayer()
        library.close()
        artwork.close()
        releaseCatalogViews()
        mediaSession.release()
        main.removeCallbacksAndMessages(null)
        io.shutdownNow()
        rankWorker.shutdownNow()
        prefetchWorker.shutdownNow()
        networkCleanup.shutdown()
        Thread(
                {
                    repository.http.dispatcher.cancelAll()
                    repository.http.connectionPool.evictAll()
                    repository.http.dispatcher.executorService.shutdown()
                },
                "hongguotv-network-cleanup",
            )
            .start()
        super.onDestroy()
    }
}
