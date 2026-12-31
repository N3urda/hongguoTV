// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 随心看组件：组装分类栏、视频区和操作栏，并管理播放请求及遥控器焦点。

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.widget.*
import com.hongguotv.core.*
import java.io.Closeable
import java.util.concurrent.Executors

/** 首页连续播放，共享观看记录和播放偏好，保留独立的横向浏览状态。 */
internal class HomeFeedScreen(
    private val activity: Activity,
    private val state: DramaFeedState,
    private val nav: List<View>,
    private val watch: (Series) -> Unit,
    private val favorite: (Series, View) -> Unit,
    private val favoriteLabel: (String) -> String,
    private val backend: FeedBackend,
    private val playback: TrialPlayback,
    private val autoPreview: Boolean = true,
    private val backgroundBusy: () -> Boolean = { false },
    private val loadCover: (ImageView, String) -> Unit = { _, _ -> },
    private val related: (Series, View) -> Unit = { _, _ -> },
    private val autoNext: Boolean = true,
    private val restoreProgress: (String) -> WatchProgress? = { null },
    private val saveProgress: (WatchProgress, Int, Boolean) -> Unit = { _, _, _ -> },
    private val decoderMode: (String) -> VideoDecoderMode = { VideoDecoderMode.AUTOMATIC },
    private val autoQualityDowngrade: Boolean = true,
    private val createRanker: () -> (CatalogPage) -> CatalogPage = { { it } },
    private val feedback: ((Series?, View) -> Unit)? = null,
    private val skip: (Series) -> Unit = {},
) : LinearLayout(activity), Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newFixedThreadPool(2)
    private var generation = 0
    private var scope: RequestScope? = null
    private var job: java.util.concurrent.Future<*>? = null
    private var prefetchScope: RequestScope? = null
    private var prefetchJob: java.util.concurrent.Future<*>? = null
    private var prefetchTarget: String? = null

    private data class CachedTrial(
        val clip: TrialClip,
        val savedAt: Long = android.os.SystemClock.elapsedRealtime(),
    )

    private val cachedTrials = linkedMapOf<String, CachedTrial>()
    private val attemptedPrefetch = mutableSetOf<String>()
    private val prefetchFailures = mutableMapOf<String, Int>()
    private var nextEpisode: TrialClip? = null
    // Keep the ended source alive until its replacement is attached (or the user leaves).
    private var heldEpisode: TrialClip? = null
    private var nextEpisodeAttempts = 0
    private var nextEpisodeRetryAt = 0L
    private var prefetchGeneration = 0
    private val catalogWorker = Executors.newSingleThreadExecutor()
    private var catalogScope: RequestScope? = null
    private var catalogJob: java.util.concurrent.Future<*>? = null
    private var catalogGeneration = 0
    private var catalogRetryAt = 0L
    private var catalogFailed = false
    private var advanceWhenReady = false
    private var prefetchSeries: String? = null
    private var prefetchReadyAt = 0L
    private var clip: TrialClip? = null
    private var playbackReady = false
    private var buffering = false
    private var bufferingSince = 0L
    private var bufferingPosition = 0L
    private var bufferRecoveryKey: String? = null
    private var bufferRecoveryAttempts = 0
    private var restoredSeries: String? = null
    private var lastCheckpoint = 0L
    private var lastSaved: Triple<String, Long, Boolean>? = null
    private var closed = false
    private var active = false
    private var manuallyStarted: String? = null
    private var loading = false
    private var failed = false
    private val trialRecoveryBudget = RecoveryBudget(listOf(2000L, 5000L))
    private var trialPreparationUntil = 0L
    private var trialRecovery: Runnable? = null
    private val exhaustedCursors = mutableSetOf<RecommendationCursor>()
    private var lastPlaybackError: androidx.media3.common.PlaybackException? = null
    private var healTarget: String? = null
    private var healAttempts = 0
    private val stage = object : FrameLayout(activity), HandlesHorizontalKeys {}
    private val hero = FrameLayout(activity)
    private val poster = ImageView(activity).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK) }
    private var slideDirection = 1
    private val positionLabel = label("正在发现好剧", 12f, TvStyle.muted)
    private lateinit var relatedButton: TextView
    private var describedId: String? = null
    private val relatedCounts = linkedMapOf<String, Pair<Int, Int>>()
    private var relatedProbe: Runnable? = null
    private var relatedScope: RequestScope? = null
    private var relatedJob: java.util.concurrent.Future<*>? = null

    private fun probeRelated(series: Series?) {
        relatedProbe?.let(main::removeCallbacks)
        relatedScope?.cancel()
        relatedJob?.cancel(true)
        if (series == null || relatedCounts.containsKey(series.id)) return
        relatedProbe = Runnable {
            if (closed || !active || state.current?.id != series.id) return@Runnable
            val requestScope = RequestScope()
            relatedScope = requestScope
            relatedJob = worker.submit {
                val rows = runCatching { requestScope.run { backend.related(series) } }.getOrNull()
                main.post {
                    if (!closed && active && state.current?.id == series.id && relatedScope === requestScope && rows != null) {
                        relatedCounts[series.id] = rows.size to rows.count { it.upcoming }
                        while (relatedCounts.size > 12) relatedCounts.remove(relatedCounts.keys.first())
                        paintActions()
                    }
                }
            }
        }.also { main.postDelayed(it, 1000) }
    }
    private val title = label("发现下一部好剧", 25f)
    private val meta = label("随心看", 13f, TvVisual.accent)
    private val intro = label("左右换剧，当前作品自动连播。", 15f, TvStyle.muted)
    private val status = label("正在准备热门作品…", 15f)
    private val tag = label("热门发现", 12f, TvVisual.accent)
    private val info = LinearLayout(activity).apply { orientation = VERTICAL; gravity = Gravity.CENTER_VERTICAL }
    private val actions = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    private val buttons = mutableListOf<TextView>()
    private val watchButton: TextView
    private lateinit var favoriteButton: TextView
    private val recommendButton: TextView
    private val comicButton: TextView
    private val realButton: TextView

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun label(value: String, size: Float, color: Int = TvStyle.text) =
        TextView(activity).apply {
            text = value
            textSize = size
            setTextColor(color)
            includeFontPadding = false
        }

    private fun lp(w: Int = -1, h: Int = -2) = LayoutParams(w, h)

    private fun button(value: String, action: () -> Unit) =
        label(value, 14f).apply {
            id = View.generateViewId()
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            }
            minHeight = dp(44)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = TvStyle.card(activity, false)
            setOnFocusChangeListener { _, _ -> paintButton(this) }
            setOnClickListener { action() }
        }

    private fun paintButton(button: TextView) {
        button.background = TvStyle.card(activity, button.hasFocus(), button.isSelected)
        button.setTextColor(if (button.isSelected) TvVisual.accent else TvStyle.text)
        button.setTypeface(null, if (button.isSelected) Typeface.BOLD else Typeface.NORMAL)
    }

    // 组装首页布局和点击事件；分类栏、内容区、操作栏按纵向排列。
    init {
        orientation = VERTICAL
        stage.id = View.generateViewId()
        val types = LinearLayout(activity)
        recommendButton =
            button("推荐") {
                if (!state.recommendation) {
                    clearCurrent()
                    clearCache()
                    cancelCatalog()
                    state.recommend()
                    describe()
                    if (state.current != null) loadCurrent() else loadPage(false)
                }
            }
        comicButton = button("漫剧") { changeType(DramaCategory.COMIC) }
        realButton = button("真人剧") { changeType(DramaCategory.REAL) }
        val refresh =
            button("换一批") {
                clearCurrent()
                clearCache()
                val restart = exhaustedCursors.remove(state.recommendationCursor)
                cancelCatalog()
                state.refresh(restartCurrentSource = restart)
                describe()
                loadPage(false, resetSource = restart)
            }
        val typeChoices = listOf(recommendButton, comicButton, realButton, refresh)
        typeChoices.forEachIndexed { i, b ->
            types.addView(
                b,
                lp(0, dp(40)).apply {
                    weight = 1f
                    rightMargin = dp(8)
                },
            )
            b.nextFocusUpId = b.id
            b.nextFocusDownId = stage.id
            b.nextFocusLeftId = typeChoices.getOrNull(i - 1)?.id ?: b.id
            b.nextFocusRightId = typeChoices.getOrNull(i + 1)?.id ?: b.id
        }
        addView(types, lp(-1, dp(48)))
        val carousel = FrameLayout(activity).apply { clipChildren = false; clipToPadding = false }
        hero.background = TvVisual.panel(activity)
        hero.clipToOutline = true
        hero.elevation = 0f
        hero.setPadding(dp(2), dp(2), dp(2), dp(2))
        val body = LinearLayout(activity).apply { orientation = VERTICAL; setPadding(dp(8), dp(4), dp(8), dp(4)) }
        hero.addView(body, FrameLayout.LayoutParams(-1, -1))
        tag.setPadding(0, dp(5), 0, dp(8))
        tag.background = null

        val content = LinearLayout(activity).apply { setPadding(0, 0, 0, 0) }
        stage.isFocusable = true
        stage.isFocusableInTouchMode = false
        stage.isClickable = true
        stage.contentDescription = "左右换剧，确定暂停或继续，下键进入操作"
        stage.background = TvStyle.shape(activity, Color.BLACK, radius = 7)
        stage.clipToOutline = true
        stage.addView(playback.view, FrameLayout.LayoutParams(-1, -1))
        stage.addView(poster, FrameLayout.LayoutParams(-1, -1))
        info.addView(tag)
        status.gravity = Gravity.CENTER
        status.textSize = 12f
        status.setPadding(dp(8), dp(6), dp(8), dp(6))
        status.background = TvStyle.shape(activity, Color.argb(215, 11, 15, 21))
        content.addView(stage, lp(0, -1).apply { weight = 1f })
        title.typeface = Typeface.DEFAULT_BOLD
        title.textSize = 22f
        title.maxLines = 2
        title.ellipsize = TextUtils.TruncateAt.END
        info.addView(title)
        meta.maxLines = 1
        meta.ellipsize = TextUtils.TruncateAt.END
        meta.setPadding(0, dp(4), 0, dp(4))
        info.addView(meta)
        intro.maxLines = 2
        intro.textSize = 14f
        intro.ellipsize = TextUtils.TruncateAt.END
        info.addView(intro)
        info.setPadding(dp(12), dp(10), dp(12), dp(10))
        info.setBackgroundColor(TvStyle.surface)
        info.addView(status)
        content.addView(info, lp(dp(220), -1))
        body.addView(content, lp(-1, 0).apply { weight = 1f })
        carousel.addView(hero, FrameLayout.LayoutParams(-1, -1).apply {
            setMargins(0, dp(8), 0, dp(8))
        })
        addView(carousel, lp(-1, 0).apply { weight = 1f })
        watchButton =
            button("播放全集") { openCurrent() }
        favoriteButton =
            button("账户收藏") {
                state.current?.let {
                    state.userPaused = true
                    playback.pause()
                    remember(force = true)
                    paintActions()
                    favorite(it, favoriteButton)
                }
            }
        relatedButton = button("相关剧集 / 预约") {
            state.current?.let {
                state.userPaused = true
                playback.pause()
                remember(force = true)
                paintActions()
                related(it, relatedButton)
            }
        }
        buttons += listOf(watchButton, favoriteButton, relatedButton)
        if (feedback != null) buttons += button("推荐偏好") {
            state.userPaused = true
            playback.pause()
            remember(force = true)
            paintActions()
            feedback.invoke(state.current, stage)
        }
        buttons.forEachIndexed { index, b ->
            actions.addView(
                b,
                lp(0, dp(44)).apply {
                    weight = 1f
                    if (index < buttons.lastIndex) rightMargin = dp(10)
                },
            )
            b.nextFocusUpId = stage.id
            b.nextFocusDownId = b.id
        }
        actions.setPadding(0, dp(10), 0, 0)
        body.addView(actions)
        positionLabel.gravity = Gravity.CENTER
        positionLabel.setPadding(0, 0, 0, 0)
        addView(positionLabel, lp(-1, dp(24)))
        addView(label("← → 或滑动换剧    OK 或点按暂停 / 继续    ↓ 操作    ↑ 分类", 12f, TvStyle.muted).apply {
            gravity = Gravity.CENTER
        }, lp(-1, dp(24)))
        stage.nextFocusLeftId = stage.id
        stage.nextFocusRightId = stage.id
        stage.nextFocusUpId = recommendButton.id
        nav.forEach {
            it.nextFocusDownId =
                (if (state.recommendation) recommendButton
                    else if (state.category == DramaCategory.COMIC) comicButton else realButton)
                    .id
        }
        stage.setOnFocusChangeListener { _, focused ->
            hero.background = TvStyle.card(activity, focused)
        }
        stage.setOnClickListener { toggle() }
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        var startX = 0f
        var startY = 0f
        var tracking = false
        stage.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x
                    startY = event.y
                    tracking = true
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> tracking = false
                MotionEvent.ACTION_UP -> if (tracking) {
                    tracking = false
                    val dx = event.x - startX
                    val dy = event.y - startY
                    val x = kotlin.math.abs(dx)
                    val y = kotlin.math.abs(dy)
                    when {
                        x >= dp(48) && x > y * 1.25f -> move(if (dx < 0) 1 else -1)
                        y >= dp(48) && y > x * 1.25f -> move(if (dy < 0) 1 else -1)
                        x < slop && y < slop -> view.performClick()
                    }
                }
            }
            true
        }
        hero.setOnClickListener { toggle() }
        stage.setOnKeyListener { _, key, event ->
            when (key) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (event.action == KeyEvent.ACTION_DOWN) recommendButton.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN) showActions()
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                        move(if (key == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER -> {
                    if (event.action == KeyEvent.ACTION_UP) toggle()
                    true
                }
                else -> false
            }
        }
        playback.onError = { error -> lastPlaybackError = error }
        playback.onSoftwareOverload = {
            val current = clip
            if (autoQualityDowngrade && current != null) main.post {
                if (!closed && active && !state.userPaused && !state.ended && !failed && playbackReady &&
                    clip === current && backend.lowerSoftwareQuality(current)) {
                    cancelPrefetch()
                    clearCache()
                    loadCurrent("播放较卡，正在降低清晰度…")
                }
            }
        }
        playback.status = { value ->
            if (!closed && clip != null)
                when (value) {
                    TrialStatus.BUFFERING -> {
                        if (!buffering) {
                            bufferingSince = android.os.SystemClock.elapsedRealtime()
                            bufferingPosition = playback.position()
                        }
                        buffering = true
                        // Give the current episode both the connection and decoder budgets.
                        cancelPrefetch()
                        playback.suspendPrefetch()
                        status.visibility = View.VISIBLE
                        status.text = "正在加载当前集…"
                    }
                    TrialStatus.READY -> {
                        buffering = false
                        bufferingSince = 0L
                        playbackReady = true
                        poster.visibility = View.GONE
                        status.visibility = if (state.userPaused) View.VISIBLE else View.GONE
                        failed = false
                        status.text = if (state.userPaused) "播放已暂停" else "随心看 · 喜欢就看全集"
                        paintActions()
                        prefetchUpcoming()
                    }
                    TrialStatus.ENDED -> finishEpisode()
                    TrialStatus.ERROR -> {
                        buffering = false
                        poster.visibility = View.VISIBLE
                        playback.pause()
                        if (!selfHealTrial()) {
                            failed = true
                            status.visibility = View.VISIBLE
                            status.text = "播放暂不可用 · 可重试、换剧或查看全集"
                        }
                        paintActions()
                    }
                }
        }
        describe()
        paintActions()
    }

    // 设置进入首页时的初始焦点，并在应用位于前台时启动播放流程。
    fun start(foreground: Boolean, focusNav: Boolean) {
        if (focusNav) nav[0].requestFocus() else stage.requestFocus()
        if (foreground) resume()
    }

    private val prefetchPoll =
        object : Runnable {
            override fun run() {
                if (!active || closed) return
                val now = android.os.SystemClock.elapsedRealtime()
                checkBuffering(now)
                ensureNextWorks()
                prefetchUpcoming()
                if (now - lastCheckpoint >= 5000) { remember(); lastCheckpoint = now }
                main.postDelayed(this, 250)
            }
        }

    /** A buffering event has no built-in terminal callback when the loader stops making progress. */
    private fun checkBuffering(now: Long) {
        val current = clip ?: return
        if (!buffering || !active || closed || loading || failed || state.ended || state.userPaused) {
            bufferingSince = 0L
            return
        }
        val position = playback.position().coerceAtLeast(0)
        if (bufferingSince == 0L || position != bufferingPosition) {
            bufferingSince = now
            bufferingPosition = position
            return
        }
        if (now - bufferingSince < 15_000) return
        val key = current.detail.series.id + ":" + current.episodeId
        if (bufferRecoveryKey != key) {
            bufferRecoveryKey = key
            bufferRecoveryAttempts = 0
        }
        buffering = false
        cancelPrefetch()
        playback.suspendPrefetch()
        if (bufferRecoveryAttempts >= 2) {
            clearCurrent()
            clearCache()
            failed = true
            poster.visibility = View.VISIBLE
            status.visibility = View.VISIBLE
            status.text = "加载超时 · 按确定重试，或左右换剧"
            paintActions()
            return
        }
        bufferRecoveryAttempts++
        // Refresh the URL and reader, keeping the episode and its last playback position.
        // Do not reuse a preloaded source which may share the stalled request.
        state.position = position
        state.episodeIndex = current.trialEpisodeIndex - 1
        clearCache()
        loadCurrent("加载停滞，正在恢复播放 · $bufferRecoveryAttempts/2")
    }

    fun resume() {
        if (closed || active) return
        active = true
        probeRelated(state.current)
        main.removeCallbacks(prefetchPoll)
        main.postDelayed(prefetchPoll, 250)
        if (clip != null) {
            if (autoNext && state.ended && state.episodeIndex + 1 < clip!!.episodeCount) {
                state.ended = false
                finishEpisode()
                return
            }
            if (!state.userPaused && !state.ended) playback.resume()
            paintActions()
            prefetchUpcoming()
        } else if (state.current != null) loadCurrent() else loadPage(false)
    }

    fun pause() {
        if (closed) return
        remember(force = true)
        active = false
        bufferingSince = 0L
        playback.suspendPrefetch()
        cancelCatalog()
        main.removeCallbacks(prefetchPoll)
        relatedProbe?.let(main::removeCallbacks)
        relatedScope?.cancel()
        relatedJob?.cancel(true)
        playback.pause()
        cancelRequest()
        cancelPrefetch()
        paintActions()
    }

    fun back(): Boolean {
        if (!actions.hasFocus()) return false
        stage.requestFocus()
        return true
    }

    fun refreshAccountLabel() {
        if (!closed) paintActions()
    }

    fun currentPlayback(seriesId: String): TrialClip? {
        if (!playbackReady || failed || buffering || state.userPaused || state.ended || playback.position() <= 0) return null
        return clip?.takeIf { it.detail.series.id == seriesId }
    }

    private fun openCurrent() {
        state.current?.let { remember(force = true); pause(); watch(it) }
    }

    // 下键将焦点移到主卡底部操作栏。
    private fun showActions() {
        actions.visibility = View.VISIBLE
        paintActions()
        (buttons.firstOrNull { it.isEnabled } ?: stage).requestFocus()
    }

    // The related count arrives asynchronously and filters can leave only preferences enabled.
    private fun linkActions() {
        var previous: View? = null
        stage.nextFocusDownId = stage.id
        for (button in buttons) {
            if (!button.isEnabled) continue
            if (previous == null) stage.nextFocusDownId = button.id
            else previous.nextFocusRightId = button.id
            button.nextFocusLeftId = previous?.id ?: button.id
            button.nextFocusRightId = button.id
            previous = button
        }
    }

    private fun selectType(button: TextView, selected: Boolean) {
        if (button.isSelected == selected) return
        button.isSelected = selected
        paintButton(button)
    }

    private fun paintActions() {
        val primaryAction =
            when {
                trialRecovery != null -> "立即重试播放"
                loading -> "正在准备播放…"
                failed || state.current == null -> "重试播放"
                state.ended -> "重新播放"
                state.userPaused -> "继续播放"
                else -> "暂停播放"
            }
        stage.contentDescription = "左右换剧，下键进入操作，确定$primaryAction"
        watchButton.isEnabled = state.current != null
        favoriteButton.isEnabled = state.current != null
        val relatedCount = state.current?.id?.let { relatedCounts[it] }
        relatedButton.isEnabled = state.current != null && relatedCount?.first != 0
        val relatedLabel = when {
            relatedCount == null -> "相关剧集 / 预约"
            relatedCount.first == 0 -> "暂无相关剧集"
            relatedCount.second > 0 -> "相关 ${relatedCount.first} 部 · 可预约 ${relatedCount.second} 部"
            else -> "相关剧集 ${relatedCount.first} 部"
        }
        linkActions()
        if (relatedButton.text != relatedLabel) relatedButton.text = relatedLabel
        if (buttons.any { !it.isEnabled && it.hasFocus() }) (buttons.firstOrNull { it.isEnabled } ?: stage).requestFocus()
        val favoriteText = state.current?.let { favoriteLabel(it.id) } ?: "账户收藏"
        if (favoriteButton.text != favoriteText) favoriteButton.text = favoriteText
        selectType(recommendButton, state.recommendation)
        selectType(comicButton, !state.recommendation && state.category == DramaCategory.COMIC)
        selectType(realButton, !state.recommendation && state.category == DramaCategory.REAL)
        info.visibility = View.VISIBLE
        tag.visibility = info.visibility
        stage.keepScreenOn = active && clip != null && !state.userPaused && !state.ended && !failed
    }

    private fun describe() {
        val series = state.current
        if (describedId != series?.id) {
            describedId = series?.id
            probeRelated(series)
            poster.setImageDrawable(null)
            poster.visibility = View.VISIBLE
            series?.cover?.takeIf(String::isNotBlank)?.let { loadCover(poster, it) }
            hero.animate().cancel()
            hero.alpha = .75f
            hero.translationX = dp(24).toFloat() * slideDirection
            hero.animate().alpha(1f).translationX(0f).setDuration(240).start()
        }
        ensureNextWorks()
        positionLabel.text = if (series == null) "正在发现好剧" else "第 ${state.index + 1} 部 · 左右换剧 · ${if (autoNext) "自动连播下一集" else "播完本集停止"}"
        title.text = series?.title ?: "发现下一部好剧"
        meta.text =
            if (series == null) "随心看"
            else
                listOf("第 ${state.episodeIndex + 1} 集", series.badge, series.tags)
                    .filter(String::isNotBlank)
                    .joinToString(" · ")
        intro.text =
            series?.description?.ifBlank { "当前剧集自动连续播放，左右切换其他作品。" } ?: "选择漫剧或真人剧，左右换一部，找到想追的故事。"
        tag.text = if (state.recommendation) "推荐 · 随心看" else "${state.category.label}推荐 · 随心看"
        paintActions()
    }

    private fun remember(completed: Boolean = false, force: Boolean = false) {
        val current = clip ?: return
        state.position = playback.position()
        if (!playbackReady) return
        if (state.position <= 0 && !completed) return
        val stamp = Triple(current.episodeId, state.position, completed || state.ended)
        if (stamp == lastSaved && !force) return
        saveProgress(WatchProgress(current.detail.series, current.episodeId,
            current.trialEpisodeIndex - 1, state.position, playback.duration(),
            stamp.third, System.currentTimeMillis()), current.episodeCount, force || completed)
        lastSaved = stamp
    }

    private var pendingTrial: Runnable? = null

    private fun cancelRequest() {
        pendingTrial?.let(main::removeCallbacks)
        pendingTrial = null
        trialRecovery?.let(main::removeCallbacks)
        trialRecovery = null
        generation++
        scope?.cancel()
        scope = null
        job?.cancel(true)
        job = null
        loading = false
    }

    private fun cancelPrefetch() {
        prefetchGeneration++
        prefetchScope?.cancel()
        prefetchScope = null
        prefetchJob?.cancel(true)
        prefetchJob = null
        prefetchTarget = null
        attemptedPrefetch.clear()
        prefetchFailures.clear()
        nextEpisode?.close()
        nextEpisode = null
        nextEpisodeAttempts = 0
        nextEpisodeRetryAt = 0
        prefetchSeries = null
        prefetchReadyAt = 0
    }

    private fun closeCached(cached: CachedTrial) {
        playback.remove(cached.clip.detail.series.id)
        cached.clip.close()
    }

    private fun clearCache() {
        cachedTrials.values.forEach(::closeCached)
        cachedTrials.clear()
    }

    private fun clearCurrent(
        retain: Boolean = false,
        keepPlayer: Boolean = false,
        keepPrefetch: Boolean = false,
    ) {
        remember(force = true)
        buffering = false
        bufferingSince = 0L
        cancelRequest()
        if (!keepPrefetch) cancelPrefetch()
        if (!keepPlayer) {
            playback.clear()
            heldEpisode?.close()
            heldEpisode = null
        }
        clip?.let {
            if (keepPlayer && !retain) {
                heldEpisode?.close()
                heldEpisode = it
            } else if (retain && !failed && it.trialEpisodeIndex == 1) {
                cachedTrials.put(it.detail.series.id, CachedTrial(it))?.let(::closeCached)
            } else it.close()
        }
        clip = null
        playbackReady = false
    }

    private fun takeCached(id: String): TrialClip? {
        val cached = cachedTrials.remove(id) ?: return null
        if (android.os.SystemClock.elapsedRealtime() - cached.savedAt > 90_000) {
            closeCached(cached)
            return null
        }
        return cached.clip
    }

    // 播放自愈：解码类失败写入设备能力经验表并自动换低档重载（每剧至多 3 轮，且仅在学到
    // 新失败键时继续，同一键反复重载没有意义）。重载复用 loadCurrent（缓存/预取优先），与
    // 手动重试成本相同。bytevc2 锁定集学完 1080P 键后，重载即落入确定性报错，不无限循环。
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun selfHealTrial(): Boolean {
        val series = state.current ?: return false
        val current = clip ?: return false
        val error = lastPlaybackError ?: return false
        if (!isVideoDecoderFailure(error)) return false
        val track = current.track
        if (healTarget != series.id) {
            healTarget = series.id
            healAttempts = 0
        }
        if (healAttempts < TRIAL_SELF_HEAL_LIMIT && playback.trySoftwareFallback(current, error)) {
            healAttempts++
            // Cached/preloaded sources were selected for the previous decoder mode and may exceed
            // the software limit. Preserve position via clearCurrent(), but fetch a suitable tier.
            cancelPrefetch()
            clearCache()
            loadCurrent("正在尝试软件解码…")
            return true
        }
        if (
            !autoQualityDowngrade || !shouldSelfHealTrial(
                lastPlaybackError?.errorCode,
                track != null,
                healAttempts,
            )
        )
            return false
        val knownBefore = CodecCapabilities.learnedCount()
        CodecCapabilities.learnFailure(track!!.fourcc, track.width, track.height, "${current.episodeId}/${decoderMode(current.episodeId).name}")
        if (CodecCapabilities.learnedCount() == knownBefore) return false
        healAttempts += 1
        loadCurrent("设备不支持该清晰度，正在自动切换…")
        return true
    }

    // 当前作品两次快速恢复后，仅在主备播放接口都为空时使用有界退避。
    // 切换、暂停和关闭通过 cancelRequest 取消本集的恢复。
    private fun recoverEmptyTrial(problem: Throwable): Boolean {
        if (generateSequence(problem) { it.cause }.take(8).none { it is EmptyPlaybackResponseException }) return false
        val bothModelsEmpty = hasEmptyPlaybackModels(problem)
        val delay = trialRecoveryBudget.delayMillis ?: return false
        if (!bothModelsEmpty && (trialRecoveryBudget.slow ||
                trialPreparationUntil - android.os.SystemClock.elapsedRealtime() <= delay)) return false
        val target = state.current?.id ?: return false
        val token = generation
        trialRecoveryBudget.consume()
        val attempt = trialRecoveryBudget.attempts
        val total = if (bothModelsEmpty) trialRecoveryBudget.total else trialRecoveryBudget.fastAttempts
        val deadline = android.os.SystemClock.elapsedRealtime() + delay
        loading = true
        failed = false
        val retry = object : Runnable {
            override fun run() {
                if (closed || !active || token != generation || state.current?.id != target) return
                val remaining = deadline - android.os.SystemClock.elapsedRealtime()
                if (remaining <= 0) {
                    trialRecovery = null
                    if (bothModelsEmpty) trialPreparationUntil = android.os.SystemClock.elapsedRealtime() + 20_000
                    loadCurrent("正在恢复播放 · 第 $attempt/$total 次", recovering = true)
                } else {
                    status.visibility = View.VISIBLE
                    status.text = "播放信息暂时为空 · ${(remaining + 999) / 1000} 秒后自动恢复 $attempt/$total"
                    main.postDelayed(this, minOf(1000L, remaining))
                }
            }
        }
        trialRecovery = retry
        retry.run()
        paintActions()
        return true
    }

    // 后台发起请求，主线程更新界面；页面关闭、切换或暂停后丢弃过期结果。
    private fun <T> request(
        action: () -> T,
        discard: (T) -> Unit = {},
        recoverTrial: Boolean = false,
        done: (T) -> Unit,
    ) {
        cancelRequest()
        loading = true
        val token = generation
        val requestedCursor = state.recommendationCursor
        val requestScope = RequestScope()
        scope = requestScope
        job =
            worker.submit {
                try {
                    val result = requestScope.run {
                        if (!recoverTrial) action() else {
                            val remaining = trialPreparationUntil - android.os.SystemClock.elapsedRealtime()
                            if (remaining <= 0) throw java.net.SocketTimeoutException("播放准备超时")
                            RequestScope.withDeadline(System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(remaining), action)
                        }
                    }
                    main.post {
                        if (closed || token != generation || !active) discard(result)
                        else {
                            loading = false
                            done(result)
                        }
                    }
                } catch (error: Exception) {
                    main.post {
                        if (closed || token != generation || !active) return@post
                        loading = false
                        if (recoverTrial && recoverEmptyTrial(error)) return@post
                        failed = true
                        status.visibility = View.VISIBLE
                        val message = networkFailureReason(error)
                            ?: error.message.orEmpty().replace(Regex("https?://\\S+"), "[地址]").take(90)
                        if (error is NoNewRecommendationsException) {
                            exhaustedCursors += requestedCursor
                            status.text = "推荐接口未返回新作品 · 最近已去重 ${error.rememberedCount} 部\n可稍后换一批，或切换漫剧、真人剧继续发现"
                        } else if (recoverTrial && trialRecoveryBudget.attempts > 0) {
                            diagnosticDetail(error)?.take(640)?.let {
                                android.util.Log.i("HongguoTV", "Home playback recovery exhausted: $it")
                            }
                            status.text = "播放恢复未成功 · 可按确定重试，或按 ← → 换一部"
                        } else status.text = "暂时无法加载 · ${message.ifBlank { "请重试或换一部" }}"
                        paintActions()
                    }
                }
            }
    }

    // 按当前推荐模式请求下一页；结果写入状态后，再加载当前作品的播放资源。
    private fun loadPage(advance: Boolean, resetSource: Boolean = false, filteredPages: Int = 0) {
        if (!active || closed || loading) return
        if (state.page >= 100 || (!state.hasMore && state.current != null)) {
            status.visibility = View.VISIBLE
            status.text = "本批作品已看完，可切换类型继续发现"
            return
        }
        status.visibility = View.VISIBLE
        status.text = "正在读取热门作品…"
        val page = state.page + 1
        val category = state.category
        val recommendation = state.recommendation
        val cursor = state.recommendationCursor
        val rank = createRanker()
        request({
            if (resetSource) backend.resetRecommendations(if (recommendation) null else category)
            val raw = if (recommendation) backend.recommendations(page, cursor)
                else backend.categoryRecommendations(category, page, cursor)
            rank(raw) to raw.items.isNotEmpty()
        }) { (visible, hadItems) ->
            val filtered = visible.items.isEmpty() && hadItems
            state.append(visible, page, filtered)
            if (filtered && visible.hasMore && filteredPages < 3) {
                loadPage(advance, filteredPages = filteredPages + 1)
                return@request
            }
            if (advance) state.move(1)
            if (state.current == null) {
                status.text = if (filtered && feedback != null) "本批作品已被过滤，按下键调整推荐偏好"
                    else "暂时没有可播放的作品，可切换类型或重试"
                failed = true
                paintActions()
            } else loadCurrent()
        }
    }

    // 优先复用缓存或正在进行的预加载，避免为同一部作品重复请求。
    private fun loadCurrent(statusHint: String? = null, recovering: Boolean = false, settle: Boolean = false, continuingEpisode: Boolean = false) {
        val series = state.current ?: return
        if (restoredSeries != series.id) {
            restoredSeries = series.id
            restoreProgress(series.id)?.takeIf { !it.completed }?.let {
                state.episodeIndex = it.episodeIndex
                state.position = it.position
            }
        }
        val episodeIndex = state.episodeIndex
        if (!active || closed) return
        if (!recovering) {
            trialRecoveryBudget.reset()
            trialPreparationUntil = android.os.SystemClock.elapsedRealtime() + 20_000
        }
        // 记下展示过的作品：冷启动时用它跳过重复内容，而不是每次都从同一部开始。
        noteDisplayed(series)
        clearCurrent(keepPlayer = continuingEpisode, keepPrefetch = prefetchTarget == series.id)
        failed = false
        describe()
        status.visibility = View.VISIBLE
        status.text = statusHint ?: "正在准备随心看…"
        trimCache()
        val cached = if (state.episodeIndex == 0) takeCached(series.id) else null
        if (cached != null) attach(cached)
        else if (state.episodeIndex == 0 && prefetchTarget == series.id && prefetchJob != null) {
            // 将正在进行的预加载转为当前播放，不取消后再重复请求地址。
            loading = true
            android.util.Log.i("HongguoTV", "Home promoted in-flight preload")
        } else if (settle) {
            // 快速连刷只更新卡片，停留三百毫秒后才发起未缓存作品的播放准备。
            loading = true
            val token = generation
            val pending = Runnable {
                pendingTrial = null
                if (!closed && active && token == generation && state.current?.id == series.id)
                    request({ if (episodeIndex == 0) backend.trial(series) else backend.episode(series, episodeIndex) }, { it.close() }, recoverTrial = true, done = ::attach)
            }
            pendingTrial = pending
            main.postDelayed(pending, 300)
        } else request({ if (episodeIndex == 0) backend.trial(series) else backend.episode(series, episodeIndex) }, { it.close() }, recoverTrial = true, done = ::attach)
    }

    private fun attach(next: TrialClip) {
        val key = next.detail.series.id + ":" + next.episodeId
        if (bufferRecoveryKey != key) {
            bufferRecoveryKey = key
            bufferRecoveryAttempts = 0
        }
        if (!autoPreview && manuallyStarted != next.detail.series.id) state.userPaused = true
        playbackReady = false
        clip = next
        state.episodeIndex = next.trialEpisodeIndex - 1
        val series = next.detail.series
        val tags = series.tags.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""
        meta.text = "第 ${next.trialEpisodeIndex} 集 · 共 ${next.episodeCount} 集$tags"
        if (series.description.isNotBlank()) intro.text = series.description
        val autoplay = active && !state.userPaused && !state.ended
        playback.setCurrentIndex(state.offset + state.index)
        if (!playback.select(next, state.position, autoplay)) {
            playback.load(next, state.position, autoplay)
            cachedTrials.values.forEach { queueCached(it.clip) }
        }
        heldEpisode?.let {
            playback.removeClip(it)
            it.close()
        }
        heldEpisode = null
        paintActions()
    }

    private fun finishEpisode() {
        val finished = clip ?: return
        if (state.ended) return
        remember(completed = true)
        state.ended = true
        if (!autoNext || finished.trialEpisodeIndex >= finished.episodeCount) {
            state.userPaused = true
            status.visibility = View.VISIBLE
            status.text = if (finished.trialEpisodeIndex >= finished.episodeCount) "本剧已播完 · 左右换剧，或确定重播本集" else "本集已播完 · 已关闭自动下一集，可下键选集"
            paintActions()
            return
        }
        // Post outside the player callback; duplicate end notifications cannot advance twice.
        main.post {
            if (closed || !active || clip !== finished || !state.ended) return@post
            val warmed = nextEpisode?.takeIf {
                it.detail.series.id == finished.detail.series.id && it.trialEpisodeIndex == finished.trialEpisodeIndex + 1
            }
            if (warmed != null) nextEpisode = null
            clearCurrent(keepPlayer = true)
            state.episodeIndex = finished.trialEpisodeIndex
            state.position = 0
            state.ended = false
            state.userPaused = false
            if (warmed != null) attach(warmed) else loadCurrent(continuingEpisode = true)
        }
    }

    private fun noteDisplayed(series: Series) =
        backend.noteDisplayed(
            series,
            state.recommendationCursor,
            if (state.recommendation) null else state.category,
        )

    private fun queueCached(clip: TrialClip) {
        val index = state.items.indexOfFirst { it.id == clip.detail.series.id }
        if (index >= 0) playback.queue(clip, state.offset + index)
    }

    private fun trimCache() {
        val allowed =
            state.items
                .subList(
                    (state.index - 1).coerceAtLeast(0),
                    minOf(state.index + 4, state.items.size),
                )
                .map { it.id }
                .toSet()
        val now = android.os.SystemClock.elapsedRealtime()
        val stale =
            cachedTrials
                .filter { it.key !in allowed || now - it.value.savedAt > 90_000 }
                .keys
                .toList()
        stale.forEach { cachedTrials.remove(it)?.let(::closeCached) }
    }

    fun canWarmCatalog() = active && playbackReady && !buffering && !loading && !failed &&
        prefetchJob == null && (state.userPaused || playback.canPrefetch())

    /** 保留前一部与后三部缓存；当前稳定半秒后准备下一部，三秒、六秒后再扩展。 */
    private fun prefetchUpcoming() {
        if (
            closed ||
                !active ||
                clip == null ||
                buffering ||
                failed ||
                loading ||
                prefetchJob != null || backgroundBusy()
        )
            return
        if (!playback.canPrefetch()) {
            prefetchReadyAt = android.os.SystemClock.elapsedRealtime()
            return
        }
        trimCache()
        val now = android.os.SystemClock.elapsedRealtime()
        if (prefetchSeries != state.current?.id) {
            prefetchSeries = state.current?.id
            prefetchReadyAt = now
        }
        if (now - prefetchReadyAt < 500 || backend.shouldDeferPlaybackPrefetch()) return
        val current = clip ?: return
        if (autoNext && current.trialEpisodeIndex < current.episodeCount && nextEpisode == null &&
            playback.duration() > 0 && playback.duration() - playback.position() <= 8_000 &&
            nextEpisodeAttempts < 2 && now >= nextEpisodeRetryAt) {
            prefetchNextEpisode(current)
            return
        }
        val depth = when {
            now - prefetchReadyAt >= 6000 -> 3
            now - prefetchReadyAt >= 3000 -> 2
            else -> 1
        }
        val upcoming = state.items.drop(state.index + 1).take(3)
        val next = upcoming.take(depth).firstOrNull { it.id !in cachedTrials && it.id !in attemptedPrefetch }
        if (next == null) return
        attemptedPrefetch += next.id
        prefetchTarget = next.id
        val token = prefetchGeneration
        val requestScope = RequestScope()
        prefetchScope = requestScope
        prefetchJob =
            worker.submit {
                val prepared =
                    runCatching { requestScope.run {
                        RequestScope.withDeadline(System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)) {
                            backend.preload(next)
                        }
                    } }.getOrNull()
                main.post {
                    if (closed || !active || token != prefetchGeneration) prepared?.close()
                    else {
                        prefetchJob = null
                        prefetchScope = null
                        prefetchTarget = null
                        if (state.current?.id == next.id && clip == null) {
                            loading = false
                            if (prepared != null) attach(prepared) else loadCurrent(recovering = true)
                        } else if (prepared != null) {
                            cachedTrials.put(next.id, CachedTrial(prepared))?.let(::closeCached)
                            queueCached(prepared)
                        }
                        if (prepared == null && state.current?.id != next.id) {
                            val failures = (prefetchFailures[next.id] ?: 0) + 1
                            prefetchFailures[next.id] = failures
                            if (failures < 2) main.postDelayed({
                                if (!closed && active && token == prefetchGeneration) attemptedPrefetch.remove(next.id)
                            }, 15_000)
                        }
                    }
                }
            }
    }

    private fun prefetchNextEpisode(current: TrialClip) {
        val token = prefetchGeneration
        val request = RequestScope()
        prefetchScope = request
        nextEpisodeAttempts++
        nextEpisodeRetryAt = android.os.SystemClock.elapsedRealtime() + 20_000
        prefetchJob = worker.submit {
            val prepared = runCatching { request.run {
                RequestScope.withDeadline(System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)) {
                    backend.prefetchEpisode(current.detail.series, current.trialEpisodeIndex)
                }
            } }.getOrNull()
            main.post {
                if (closed || !active || token != prefetchGeneration || clip !== current) prepared?.close()
                else {
                    prefetchJob = null
                    prefetchScope = null
                    nextEpisode = prepared
                }
            }
        }
    }

    private fun cancelCatalog() {
        catalogGeneration++
        catalogScope?.cancel()
        catalogScope = null
        catalogJob?.cancel(true)
        catalogJob = null
        advanceWhenReady = false
        catalogRetryAt = 0L
        catalogFailed = false
    }

    /** Metadata has its own lane: a paused or failed video must not empty the carousel. */
    private fun ensureNextWorks(advance: Boolean = false, filteredPages: Int = 0) {
        if (!active || closed || state.current == null) return
        if (advance) { advanceWhenReady = true; catalogRetryAt = 0L }
        if (catalogJob != null || state.items.size - state.index - 1 > 5 ||
            android.os.SystemClock.elapsedRealtime() < catalogRetryAt) return
        val restart = !state.hasMore || state.page >= 100
        if (restart) state.continueBatch()
        val page = state.page + 1
        val cursor = state.recommendationCursor
        val category = state.category
        val recommendation = state.recommendation
        val token = catalogGeneration
        val request = RequestScope()
        catalogScope = request
        catalogFailed = false
        val rank = createRanker()
        catalogJob = catalogWorker.submit {
            val result = runCatching { request.run {
                if (restart) backend.resetRecommendations(if (recommendation) null else category)
                val raw = if (recommendation) backend.recommendations(page, cursor)
                    else backend.categoryRecommendations(category, page, cursor)
                rank(raw) to raw.items.isNotEmpty()
            } }
            main.post {
                if (closed || !active || token != catalogGeneration || cursor !== state.recommendationCursor) return@post
                catalogJob = null
                catalogScope = null
                val before = state.items.map { it.id }.toSet()
                val batch = result.getOrNull()?.first
                val filtered = batch != null && batch.items.isEmpty() && result.getOrNull()?.second == true
                if (batch != null && page == state.page + 1) state.append(batch, page, filtered)
                val added = batch?.items?.any { it.id !in before } == true
                if (filtered && batch?.hasMore == true && filteredPages < 3) {
                    ensureNextWorks(advanceWhenReady, filteredPages + 1)
                    return@post
                }
                if (!added) {
                    catalogFailed = true
                    catalogRetryAt = android.os.SystemClock.elapsedRealtime() + 20_000
                    if (result.exceptionOrNull() is NoNewRecommendationsException) state.continueBatch()
                }
                val advanceNow = advanceWhenReady && state.next != null
                advanceWhenReady = false
                describe()
                if (advanceNow) move(1)
            }
        }
    }

    private fun move(delta: Int) {
        if (closed || !active) return
        if (delta < 0 || state.next != null) advanceWhenReady = false
        slideDirection = delta
        if (delta < 0 && state.index == 0) {
            status.visibility = View.VISIBLE
            status.text = "已到本次浏览的最早作品"
            return
        }
        if (delta > 0 && state.next == null) {
            ensureNextWorks(advance = true)
            status.text = "下一部正在加载…"
            status.visibility = View.VISIBLE
            return
        }
        val target = state.items.getOrNull(state.index + delta) ?: return
        if (delta > 0 && playbackReady && playback.position() in 1L..3999L) state.current?.let(skip)
        val ready = if (restoreProgress(target.id)?.let { !it.completed && (it.episodeIndex > 0 || it.position > 0) } == true) null else takeCached(target.id)
        clearCurrent(
            retain = true,
            keepPlayer = ready != null,
            keepPrefetch = target.id == prefetchTarget,
        )
        if (state.move(delta)) {
            if (ready != null) {
                restoredSeries = target.id
                noteDisplayed(target)
                failed = false
                describe()
                status.visibility = View.VISIBLE
                status.text = "正在切换作品…"
                attach(ready)
                trimCache()
            } else loadCurrent(settle = true)
        }
    }

    private fun toggle() {
        if (loading && trialRecovery == null) return
        // 倒计时期间允许主动立即重试；取消旧定时任务，避免随后再次重复读取。
        if (trialRecovery != null) cancelRequest()
        manuallyStarted = state.current?.id
        if (failed || state.current == null || clip == null) {
            bufferRecoveryAttempts = 0
            if (state.current == null) state.refresh()
            state.userPaused = false
            state.ended = false
            if (state.current == null) loadPage(false) else loadCurrent()
            return
        } else if (state.ended) {
            state.position = 0
            state.ended = false
            state.userPaused = false
            playback.restart()
        } else {
            state.userPaused = !state.userPaused
            bufferingSince = 0L
            if (state.userPaused) {
                remember(force = true)
                playback.pause()
            } else if (active) playback.resume()
        }
        status.visibility = if (state.userPaused) View.VISIBLE else View.GONE
        status.text = if (state.userPaused) "播放已暂停" else "随心看 · 喜欢就看全集"
        paintActions()
    }

    private fun changeType(category: DramaCategory) {
        if (!state.recommendation && state.category == category) return
        clearCurrent()
        cancelCatalog()
        state.select(category)
        clearCache()
        describe()
        if (state.current != null) loadCurrent() else loadPage(false)
    }

    override fun close() {
        if (closed) return
        closed = true
        cancelCatalog()
        main.removeCallbacks(prefetchPoll)
        relatedProbe?.let(main::removeCallbacks)
        relatedScope?.cancel()
        relatedJob?.cancel(true)
        clearCurrent()
        clearCache()
        active = false
        info.visibility = View.VISIBLE
        tag.visibility = info.visibility
        stage.keepScreenOn = false
        playback.release()
        backend.close()
        worker.shutdownNow()
        catalogWorker.shutdownNow()
    }
}
