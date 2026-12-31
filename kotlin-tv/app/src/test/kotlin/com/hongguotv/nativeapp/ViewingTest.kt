// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class ViewingTest {
    private val disk = mutableMapOf<String, Any?>()
    private fun load() = Viewing { key, get -> disk[key] = get() }.apply { load(disk) }
    private val a = Series("a", "甲", tags = "都市")
    private val b = Series("b", "乙", tags = "古装")
    private val c = Series("c", "丙", tags = "都市 漫剧")
    private val page = CatalogPage(listOf(a, b, c), true)
    private fun mark(n: Int, done: Boolean) = WatchProgress(a, "ep$n", n, 40000, 50000, done, 1)

    @Test fun jumpingNeverCompletesMissingEpisodesAndClearingRemovesCheckpoints() {
        val data = load()
        data.save(mark(0, true))
        data.save(mark(2, true))
        data.save(mark(1, false))
        val restored = load()
        assertFalse(restored.caughtUp("a", 3))
        assertEquals(40000L, restored.episode("a", "ep1")?.position)
        restored.save(mark(1, true))
        assertTrue(restored.caughtUp("a", 3))
        restored.retain(emptySet())
        assertNull(load().episode("a", "ep1"))
    }

    @Test fun updatesAreDayScopedAndSeasonChoiceIsIndependent() {
        val data = load()
        data.observe("a", 2, 1000)
        data.observe("a", 1, 1000)
        data.toggleSeason("a")
        assertEquals(3, load().added("a", 1000))
        assertEquals(0, load().added("a", 86401000))
        assertTrue(load().season("a"))
    }

    @Test fun feedbackIsStableAndDoesNotLeakIntoEarlierSnapshots() {
        val data = load()
        val before = data.ranker(listOf(b), emptyList(), emptySet(), emptySet())
        data.signal(b, "less")
        data.change { put("prefer", "漫剧") }
        assertEquals(listOf(b, a, c), before(page).items)
        assertEquals(listOf(c, a, b), load().ranker(emptyList(), listOf(mark(0, false)), emptySet(), emptySet())(page).items)
    }

    @Test fun filtersApplyTogetherAndPreservePagination() {
        val data = load()
        data.change { put("词:古装", true); put("演员:演员甲", JSONObject().put("c", true)) }
        val result = load().ranker(emptyList(), emptyList(), emptySet(), setOf("a"))(page)
        assertTrue(result.items.isEmpty())
        assertTrue(result.hasMore)
        val state = DramaFeedState()
        state.append(result, 1, filtered = true)
        assertTrue(state.hasMore)
    }
}
