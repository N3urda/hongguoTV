// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// Android 本机片库存储入口：加载收藏和观看记录，并协调持久化与首页缓存。

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.hongguotv.core.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// The backup and native library use the same immutable progress shape.
typealias WatchProgress = BackupProgress

/** Memory-only UI access; disk reads, JSON serialization and commits run on workers. */
class Library(context: Context) {
    private companion object {
        // A replacement Activity must not load before its predecessor's final checkpoint commits.
        val retiredWrites = mutableListOf<LatestWriteQueue<String, () -> Any?>>()
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val loader =
        Executors.newSingleThreadExecutor { task -> Thread(task, "hongguotv-library-load") }
    private val prefs by lazy {
        app.getSharedPreferences("native-library-v1", Context.MODE_PRIVATE)
    }
    private val homePrefs by lazy {
        app.getSharedPreferences("native-home-cache-v1", Context.MODE_PRIVATE)
    }
    private val writes =
        LatestWriteQueue<String, () -> Any?>(
            "hongguotv-library-write",
            write = { batch -> commit(prefs, batch) },
            failed = {
                Log.w(
                    "HongguoTV",
                    "Local library commit failed; pending changes retained for retry",
                )
            },
        )
    private val homeWrites =
        LatestWriteQueue<String, () -> Any?>(
            "hongguotv-home-write",
            write = { batch -> commit(homePrefs, batch) },
            failed = { Log.w("HongguoTV", "Home cache commit failed") },
        )
    private var index: LibraryIndex? = null
    @Volatile private var viewing = ViewingPreferences()

    var startupPage: Int
        get() = viewing.startupPage
        set(value) {
            viewing = viewing.copy(startupPage = value.coerceIn(0, 8))
            put("startupTab", viewing.startupPage)
        }
    var seasonAutoplay: Boolean
        get() = viewing.seasonAutoplay
        set(value) {
            viewing = viewing.copy(seasonAutoplay = value)
            put("seasonAutoplay", value)
        }
    /** 整部看完后自动播放相关剧单里的下一部。 */
    var seriesAutoplay: Boolean
        get() = viewing.seriesAutoplay
        set(value) {
            viewing = viewing.copy(seriesAutoplay = value)
            put("seriesAutoplay", value)
        }
    internal var videoDecoderMode: VideoDecoderMode
        get() = viewing.videoDecoderMode
        set(value) {
            viewing = viewing.copy(videoDecoderMode = value)
            put("videoDecoderMode", value.name)
        }
    var autoQualityDowngrade: Boolean
        get() = viewing.autoQualityDowngrade
        set(value) {
            viewing = viewing.copy(autoQualityDowngrade = value)
            put("autoQualityDowngrade", value)
        }
    var showNetworkSpeed: Boolean
        get() = viewing.showNetworkSpeed
        set(value) {
            viewing = viewing.copy(showNetworkSpeed = value)
            put("showNetworkSpeed", value)
        }
    var portraitPlayback: Boolean
        get() = viewing.portraitPlayback
        set(value) {
            viewing = viewing.copy(portraitPlayback = value)
            put("portraitPlayback", value)
        }
    /** 固定播放线路；AUTO 表示按健康度自动轮换。设置立即对所有会话生效。 */
    internal var playbackRoute: PlaybackRouteTag
        get() = viewing.playbackRoute
        set(value) {
            viewing = viewing.copy(playbackRoute = value)
            put("playbackRouteTag", value.name)
            PlaybackRoutePreference.pinned = value
        }
    /** 出口协议；IPV4 用于半残 IPv6 网络。新建连接立即按当前偏好解析。 */
    internal var egressMode: EgressMode
        get() = viewing.egressMode
        set(value) {
            viewing = viewing.copy(egressMode = value)
            put("egressMode", value.name)
            EgressPreference.mode = value
        }
    var homeAutoplay: Boolean
        get() = viewing.homeAutoplay
        set(value) {
            viewing = viewing.copy(homeAutoplay = value)
            put("homeAutoplay", value)
        }
    var clockMode: Int
        get() = viewing.clockMode
        set(value) {
            viewing = viewing.copy(clockMode = value.coerceIn(0, 2))
            put("clockMode", viewing.clockMode)
        }
    internal var seekSteps: SeekSteps
        get() = viewing.seekSteps
        set(value) {
            viewing = viewing.copy(seekSteps = value)
            put("seekTap", value.tap)
            put("seekHold", value.hold)
            put("rightBoost", value.boost)
        }

    internal var seniorMode: Boolean
        get() = viewing.seniorMode
        set(value) {
            viewing = viewing.copy(seniorMode = value)
            put("seniorMode", value)
        }

    internal var kidsMode: Boolean
        get() = viewing.kidsMode
        set(value) {
            if (value == viewing.kidsMode) return
            viewing = viewing.copy(kidsMode = value)
            put("kidsMode", value)
            flush()
        }
    fun initialTab() = viewing.initialTab()

    internal val insights = Viewing { key, value -> writes.submit(mapOf(key to value)) }
    private val homes = mutableMapOf<ContentType, CatalogPage>()
    private val homeSavedAt = mutableMapOf<ContentType, Long>()
    private var loading = false
    private var closed = false
    private val readyCallbacks = mutableListOf<() -> Unit>()
    private val errorCallbacks = mutableListOf<(Throwable) -> Unit>()
    val isLoaded
        get() = index != null

    /** Call before showing the first page. Successful/error callbacks run on the main thread. */
    fun loadAsync(
        onFailure: (Throwable) -> Unit = { Log.e("HongguoTV", "Local library failed to load", it) },
        onReady: () -> Unit,
    ) {
        check(!closed)
        if (isLoaded) {
            onReady()
            return
        }
        readyCallbacks += onReady
        errorCallbacks += onFailure
        if (loading) return
        loading = true
        loader.execute {
            val result = runCatching {
                val retired = synchronized(retiredWrites) { retiredWrites.toList() }
                retired.forEach {
                    check(it.awaitClosed(30, TimeUnit.SECONDS)) { "上次观看记录仍在保存，请稍后重试" }
                }
                synchronized(retiredWrites) { retiredWrites.removeAll(retired.toSet()) }
                val values = prefs.all
                val loaded = LibraryDisk.decode(values)
                insights.load(values)
                val now = System.currentTimeMillis()
                val cached = mutableMapOf<ContentType, CatalogPage>()
                val stamps = mutableMapOf<ContentType, Long>()
                val migration = homePrefs.edit()
                val oldKeys = mutableListOf<String>()
                ContentType.entries.forEach { type ->
                    val key = "home-${type.storedValue}"
                    val legacy = values[key] as? String
                    val raw = homePrefs.getString(key, null) ?: legacy.orEmpty()
                    CatalogSnapshot.decode(raw, now)?.let { page ->
                        cached[type] = page
                        stamps[type] = org.json.JSONObject(raw).getLong("savedAt")
                        if (!homePrefs.contains(key)) migration.putString(key, raw)
                    }
                    if (legacy != null) oldKeys += key
                }
                // Only remove legacy cache after the separate cache has been committed.
                if (oldKeys.isNotEmpty() && migration.commit()) {
                    prefs.edit().also { edit -> oldKeys.forEach(edit::remove) }.commit()
                }
                Triple(loaded to ViewingPreferences.decode(values), cached, stamps)
            }
            main.post {
                loading = false
                if (closed) {
                    readyCallbacks.clear()
                    errorCallbacks.clear()
                    return@post
                }
                val ready = readyCallbacks.toList()
                readyCallbacks.clear()
                val errors = errorCallbacks.toList()
                errorCallbacks.clear()
                result
                    .onSuccess { (loaded, cached, stamps) ->
                        index = loaded.first
                        viewing = loaded.second
                        PlaybackRoutePreference.pinned = viewing.playbackRoute
                        EgressPreference.mode = viewing.egressMode
                        homes.putAll(cached)
                        homeSavedAt.putAll(stamps)
                        ready.forEach { it() }
                    }
                    .onFailure { failure -> errors.forEach { it(failure) } }
            }
        }
    }

    private fun state(): LibraryIndex =
        checkNotNull(index) { "Load the local library before accessing it" }

    private fun put(key: String, value: Any?) {
        writes.submit(mapOf(key to { value }))
    }

    private fun persist(vararg keys: String) {
        val state = state()
        val batch = linkedMapOf<String, () -> Any?>()
        keys.forEach { key ->
            // Each lambda captures an immutable snapshot; JSON is built by the serial writer.
            batch[key] =
                when (key) {
                    "favorites" -> state.favorites().let { rows -> { LibraryDisk.series(rows) } }
                    "later" -> state.later().let { rows -> { LibraryDisk.series(rows) } }
                    "progress" -> state.history().let { rows -> { LibraryDisk.history(rows) } }
                    "favoriteUpdates" ->
                        state.updates().let { rows -> { LibraryDisk.updates(rows) } }
                    "searches" -> state.searches().let { rows -> { SearchHistory.encode(rows) } }
                    "watched" -> state.watched().let { ids -> { ids } }
                    "hidden" -> state.hidden().let { ids -> { ids } }
                    else -> error("Unknown library partition")
                }
        }
        writes.submit(batch)
    }

    fun favorites() = state().favorites()

    fun favorite(id: String) = state().favorite(id)

    fun later() = state().later()

    fun queued(id: String) = state().queued(id)

    fun history(): List<WatchProgress> = state().history()

    fun progress(id: String): WatchProgress? = state().progress(id)

    fun searches() = state().searches()

    fun watched(id: String) = state().watched(id)

    fun hidden() = state().hidden()

    internal fun updateSnapshot() = state().updates()

    fun favoriteUpdate(id: String) = state().favoriteUpdate(id)

    fun updatedFavorites() = state().updatedFavorites()

    fun favoriteLabel(id: String): String =
        favoriteUpdate(id)?.let {
            if (it.added > 0) "新增 ${it.added} 集 · 更新至 ${it.total} 集" else "更新至 ${it.total} 集"
        } ?: "尚未检查更新"

    fun toggle(series: Series) =
        state().toggle(series).also { persist("favorites", "favoriteUpdates") }

    fun toggleLater(series: Series) = state().toggleLater(series).also { persist("later") }

    fun save(progress: WatchProgress) {
        val previous = progress(progress.series.id)
        if (state().save(progress)) {
            if (previous != null && previous.episodeId != progress.episodeId) insights.save(previous)
            insights.save(progress)
            if (previous == null && history().size == 200) insights.retain(history().mapTo(hashSetOf()) { it.series.id })
            persist("progress")
        }
    }

    fun setWatched(id: String, value: Boolean) {
        if (state().setWatched(id, value)) persist("watched")
    }

    fun hide(id: String) {
        state().hide(id)
        persist("hidden")
    }

    fun unhideAll() {
        state().unhideAll()
        persist("hidden")
    }

    fun rememberSearch(query: String, type: ContentType) {
        state().rememberSearch(query, type)
        persist("searches")
    }

    fun clearSearches() {
        state().clearSearches()
        persist("searches")
    }

    fun removeHistory(id: String) = removeHistory(setOf(id))

    fun removeHistory(ids: Set<String>) {
        if (ids.isEmpty()) return
        state().removeHistory(ids)
        insights.retain(history().mapTo(hashSetOf()) { it.series.id })
        persist("progress", "watched")
    }

    fun clearHistory() {
        state().clearHistory()
        insights.retain(history().mapTo(hashSetOf()) { it.series.id })
        persist("progress", "watched")
    }

    fun observeFavorite(id: String, count: Int, now: Long, acknowledge: Boolean = false) {
        val baseline = favoriteUpdate(id)?.total
        if (state().observeFavorite(id, count, now, acknowledge)) {
            if (baseline != null && baseline > 0) insights.observe(id, count - baseline, now)
            persist("favoriteUpdates")
        }
    }

    fun cachedHome(type: ContentType): CatalogPage? {
        state()
        val age = System.currentTimeMillis() - (homeSavedAt[type] ?: return null)
        return homes[type].takeIf { age in 0..7 * 24 * 60 * 60 * 1000L }
    }

    fun cacheHome(type: ContentType, items: List<Series>, hasMore: Boolean) {
        state()
        if (items.isEmpty()) return
        val now = System.currentTimeMillis()
        val retained = items.take(30).map { it.copy(description = it.description.take(1500)) }
        homes[type] = CatalogPage(retained, hasMore)
        homeSavedAt[type] = now
        homeWrites.submit(
            mapOf("home-${type.storedValue}" to { CatalogSnapshot.encode(retained, hasMore, now) })
        )
    }

    var maxQuality: Int
        get() = state().settings.quality
        set(value) {
            val next = PlaybackQuality.normalize(value)
            if (next != maxQuality) {
                state().settings = state().settings.copy(quality = next)
                put("quality", next)
            }
        }

    var autoNext: Boolean
        get() = state().settings.autoNext
        set(value) {
            if (value != autoNext) {
                state().settings = state().settings.copy(autoNext = value)
                put("autoNext", value)
            }
        }

    var contentType: ContentType
        get() = state().settings.type
        set(value) {
            if (value != contentType) {
                state().settings = state().settings.copy(type = value)
                put("contentType", value.storedValue)
            }
        }

    var playbackSpeed: Float
        get() = state().settings.speed
        set(value) {
            val next = PlaybackSpeed.normalize(value)
            if (next != playbackSpeed) {
                state().settings = state().settings.copy(speed = next)
                put("playbackSpeed", next)
            }
        }

    var frameMode: VideoFrameMode
        get() = state().settings.frame
        set(value) {
            if (value != frameMode) {
                state().settings = state().settings.copy(frame = value)
                put("frameMode", value.name)
            }
        }

    var videoRotation: Int
        get() = state().settings.rotation
        set(value) { val next = VideoRotation.normalize(value); if (next != videoRotation) { state().settings = state().settings.copy(rotation = next); put("videoRotation", next) } }
    var alwaysShowProgress: Boolean
        get() = state().settings.alwaysShowProgress
        set(value) { if (value != alwaysShowProgress) { state().settings = state().settings.copy(alwaysShowProgress = value); put("alwaysShowProgress", value) } }
    fun snapshot() = state().snapshot()

    fun restore(incoming: BackupData, restoreSettings: Boolean) {
        val merged = LibraryBackup.merge(snapshot(), incoming, restoreSettings)
        index = LibraryIndex(merged, state().updates())
        persist(
            "favorites",
            "later",
            "progress",
            "watched",
            "hidden",
            "searches",
            "favoriteUpdates",
        )
        writes.submit(
            mapOf(
                "quality" to { merged.settings.quality },
                "playbackSpeed" to { merged.settings.speed },
                "autoNext" to { merged.settings.autoNext },
                "contentType" to { merged.settings.type.storedValue },
                "frameMode" to { merged.settings.frame.name },
                "videoRotation" to { merged.settings.rotation },
                "alwaysShowProgress" to { merged.settings.alwaysShowProgress },
            )
        )
        flush()
    }

    /** Requests prompt background commit, without lifecycle-thread disk waits. */
    fun flush() {
        writes.flush()
        homeWrites.flush()
    }

    /**
     * Drain pending commits after Activity destruction; abrupt process death is still a boundary.
     */
    fun close() {
        if (closed) return
        closed = true
        readyCallbacks.clear()
        errorCallbacks.clear()
        loader.shutdown()
        synchronized(retiredWrites) {
            writes.close()
            homeWrites.close()
            retiredWrites += writes
            retiredWrites += homeWrites
        }
    }

    private fun commit(target: SharedPreferences, values: Map<String, () -> Any?>): Boolean {
        val edit = target.edit()
        values.forEach { (key, encode) ->
            when (val value = encode()) {
                null -> edit.remove(key)
                is String -> edit.putString(key, value)
                is Int -> edit.putInt(key, value)
                is Float -> edit.putFloat(key, value)
                is Boolean -> edit.putBoolean(key, value)
                is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
                else -> error("Unsupported library value")
            }
        }
        return edit.commit()
    }
}
