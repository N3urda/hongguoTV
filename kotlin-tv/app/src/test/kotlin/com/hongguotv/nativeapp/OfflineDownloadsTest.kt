// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.StreamInfo
import java.io.File
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class OfflineDownloadsTest {
    @Test fun queuedJobsResolveSeriallyAndCancelledWorkNeverOpens() {
        val cache = downloads
        val started = java.util.concurrent.CountDownLatch(1)
        val unblock = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val meta = mapOf("seriesId" to "show", "title" to "测试", "episode" to "2")
        try {
            assertEquals(true, cache.enqueue("a", meta) {
                started.countDown()
                unblock.await(5, java.util.concurrent.TimeUnit.SECONDS)
                null
            })
            assertEquals(true, started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(true, cache.enqueue("b", meta) { calls.incrementAndGet(); null })
            assertEquals(false, cache.enqueue("b", meta) { null })
            assertEquals(false, cache.enqueue("../x", meta) { null })
            assertEquals(true, cache.entries().single { it.id == "b" }.queued)
            cache.cancel("b")
            assertEquals(OfflineDownloads.State.IDLE, cache.status("b").state)
            cache.enqueue("c", meta) { finished.countDown(); null }
            unblock.countDown()
            assertEquals(true, finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(0, calls.get())
            assertEquals(OfflineDownloads.State.FAILED, cache.status("a").state)
        } finally {
            unblock.countDown()
        }
    }

    @Test fun libraryKeepsPartialAndDamagedEntriesManageableAndPrefersWatchedEpisode() {
        val cache = downloads
        for (n in 1..2) {
            cached("v$n")
            File(directory, "v$n.json").writeText("""{"seriesId":"s","episode":"$n","title":"示例"}""")
        }
        cached("v3")
        File(directory, "v3.json").writeText("{")
        File(directory, "v4.part").writeBytes(ByteArray(123))
        val items = cache.entries().associateBy { it.id }
        assertEquals("示例 · 第 2 集", items.getValue("v2").label)
        assertEquals(true, items.getValue("v2").playable)
        assertEquals(false, items.getValue("v3").playable)
        assertEquals(false, items.getValue("v4").playable)
        assertEquals(123L, items.getValue("v4").bytes)
        assertEquals("v2", cache.cachedEpisode("s", "v2"))
        assertEquals("v1", cache.cachedEpisode("s", "v1"))
        cache.remove("v1")
        cache.remove("v4")
        assertEquals("v2", cache.cachedEpisode("s", "v1"))
        assertEquals(false, cache.entries().any { it.id in listOf("v1", "v4") })
    }

    private val context get() = RuntimeEnvironment.getApplication()
    private val directory get() = File(context.filesDir, "offline")
    private val downloads get() = OfflineDownloads(context, OkHttpClient())

    private fun cached(id: String, size: Int = 4096): File =
        File(directory, "$id.mp4").apply {
            directory.mkdirs()
            writeBytes(ByteArray(size) { (it % 251).toByte() })
        }

    @Test
    fun episodePathsCannotLeaveOfflineDirectory() {
        val other = File(context.filesDir, "other.mp4").apply { writeText("other") }
        val cache = downloads
        assertNull(cache.file("../other"))
        cache.remove("../other")
        assertEquals("other", other.readText())
    }

    @Test
    fun unfinishedDownloadIsNeitherPlayableNorReportedAsDone() {
        File(directory, "ep-1.part").apply {
            directory.mkdirs()
            writeBytes(ByteArray(1024))
        }
        val offline = downloads
        assertNull(offline.file("ep-1"))
        assertEquals(OfflineDownloads.State.IDLE, offline.status("ep-1").state)
    }

    @Test
    fun finishedFileIsPlayableAndReportedAsDone() {
        val target = cached("ep-2")
        val offline = downloads
        assertEquals(target, offline.file("ep-2"))
        val status = offline.status("ep-2")
        assertEquals(OfflineDownloads.State.DONE, status.state)
        assertEquals(target.length(), status.total)
        assertEquals(100, status.percent)
    }

    @Test
    fun removeDeletesEveryFileOfTheEpisode() {
        cached("ep-3")
        File(directory, "ep-3.part").writeBytes(ByteArray(16))
        File(directory, "ep-3.size").writeText("4096")
        val offline = downloads
        assertNotNull(offline.file("ep-3"))
        offline.remove("ep-3")
        assertNull(offline.file("ep-3"))
        assertEquals(OfflineDownloads.State.IDLE, offline.status("ep-3").state)
        assertEquals(emptyList<String>(), directory.list()!!.filter { it.startsWith("ep-3") })
    }

    @Test
    fun cachedEpisodeFindsOnlyFinishedEpisodesOfThatSeries() {
        cached("ep-5")
        File(directory, "ep-5.json").writeText("""{"seriesId":"series-a","episode":"5"}""")
        cached("ep-6")
        File(directory, "ep-6.json").writeText("""{"seriesId":"series-b","episode":"1"}""")
        File(directory, "ep-7.part").writeBytes(ByteArray(16))
        File(directory, "ep-7.json").writeText("""{"seriesId":"series-c","episode":"2"}""")
        val offline = downloads
        assertEquals("ep-5", offline.cachedEpisode("series-a"))
        assertEquals("ep-6", offline.cachedEpisode("series-b"))
        assertNull(offline.cachedEpisode("series-c"))
        assertNull(offline.cachedEpisode("series-missing"))
    }

    @Test
    fun startingWithoutAPreparedStreamFailsInsteadOfDownloading() {
        val offline = downloads
        offline.start(
            "ep-4",
            RemoteVideo(OkHttpClient(), StreamInfo("https://example.invalid/ep-4.mp4", null, "720P")),
        )
        val status = offline.status("ep-4")
        assertEquals(OfflineDownloads.State.FAILED, status.state)
        assertEquals("视频尚未就绪", status.message)
        assertNull(offline.file("ep-4"))
    }
}
