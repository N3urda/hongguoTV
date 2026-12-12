// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.qtbridge

import com.hongguotv.core.Detail
import com.hongguotv.core.Series
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QtBackendTest {
    @Test fun heicGetsTheExistingQtCoverFallbackOnlyForKnownCdnHosts() {
        assertEquals("https://p3-novel.byteimg.com/novel-pic/abc~tplv-shrink:640:0.image",
            QtBackend.coverFallback("https://p3-reading-sign.fqnovelpic.com/novel-pic/abc~preview.heic?sig=original"))
        assertNull(QtBackend.coverFallback("https://p3-reading-sign.fqnovelpic.com/novel-pic/abc~preview.jpg"))
        assertNull(QtBackend.coverFallback("https://unknown.example/novel-pic/abc~preview.heic"))
    }

    @Test fun playbackDirectoryKeepsOrderedOneBasedEpisodeIdsAsStrings() {
        val data = QtBackend.directoryPayload(Detail(Series("123", "Test"), listOf("7000000000000000001", "7000000000000000002")))
        assertEquals("123", data.getString("series_id"))
        assertEquals(2, data.getInt("episode_count"))
        val last = data.getJSONArray("episodes").getJSONObject(1)
        assertEquals(2, last.getInt("index"))
        assertEquals("7000000000000000002", last.get("video_id"))
    }

    @Test fun rangesCoverStandardMediaRequests() {
        assertEquals(0L..99L, QtBackend.parseRange(null, 100))
        assertEquals(0L..0L, QtBackend.parseRange("bytes=0-0", 100))
        assertEquals(40L..99L, QtBackend.parseRange("bytes=40-", 100))
        assertEquals(40L..99L, QtBackend.parseRange("bytes=40-200", 100))
        assertEquals(92L..99L, QtBackend.parseRange("bytes=-8", 100))
        assertEquals(0L..99L, QtBackend.parseRange("bytes=-200", 100))
    }

    @Test fun rejectsInvalidOrUnsupportedRanges() {
        for (header in listOf("bytes=-", "bytes=-0", "bytes=100-", "bytes=8-7",
                "bytes=0-1,3-4", "items=0-1", "bytes=999999999999999999999-")) {
            assertNull(header, QtBackend.parseRange(header, 100))
        }
        assertNull(QtBackend.parseRange(null, 0))
    }
}
