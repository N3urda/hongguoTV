// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Test

class ArtworkSourcesTest {
    private val path = "/novel-pic/abc123~tplv-81nmtwyey9-superreso-aifit:400:0"
    private val original = "https://p3-reading-sign.fqnovelpic.com$path.heic?x-signature=test"
    private val jpeg = "https://p3-novel.byteimg.com$path.jpeg"

    @Test fun legacyPrefersJpegAndModernCanRecoverFromDecodeFailure() {
        assertEquals(listOf(jpeg, original), artworkSources(original, 23))
        assertEquals(listOf(original, jpeg), artworkSources(original, 34))
    }

    @Test fun otherImagesStayOnTheirOriginalHost() {
        for (url in listOf(jpeg, original.replace("fqnovelpic.com", "example.org"),
            original.replace("novel-pic", "other"), original.replace(".heic", ".webp"))) {
            assertEquals(listOf(url), artworkSources(url, 23))
        }
    }
}
