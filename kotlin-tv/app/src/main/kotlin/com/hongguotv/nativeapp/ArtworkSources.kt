// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// Some TV firmwares still lack HEIF decoding even on recent Android releases.
// Only map public novel covers. Never forward the original signed query to a different host.
private val signedCover = Regex(
    """https://p[0-9]+-reading-sign\.fqnovelpic\.com(/novel-pic/[A-Za-z0-9_~:.-]+)\.heic"""
)

internal fun artworkSources(url: String, sdk: Int): List<String> {
    val match = signedCover.matchEntire(url.substringBefore('?')) ?: return listOf(url)
    val jpeg = "https://p3-novel.byteimg.com${match.groupValues[1]}.jpeg"
    return if (sdk < 28) listOf(jpeg, url) else listOf(url, jpeg)
}
