// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/** Android packages the library. Plain JVM consumers can still run the common rules. */
object RustPlaybackCore {
    val available: Boolean by lazy {
        try {
            System.loadLibrary("hongguo_playback")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    internal fun resume(count: Int, matched: Int, position: Long, completed: Boolean): ResumeTarget? {
        if (!available) return null
        val target = nativeResume(count, matched, position, completed) ?: return null
        return ResumeTarget(target[0].toInt(), target[1])
    }

    internal fun select(rows: List<Rendition>, supported: BooleanArray, maximum: Int): Int? {
        if (!available || rows.isEmpty()) return null
        val packed = IntArray(rows.size * 2)
        rows.forEachIndexed { index, row ->
            packed[index * 2] = row.quality
            packed[index * 2 + 1] = (if (row.isAvc) 1 else 0) or (if (supported[index]) 2 else 0)
        }
        return nativeSelect(packed, maximum).takeIf { it in rows.indices }
    }

    /** A nonnegative result is the total length. Negative codes describe an invalid response. */
    fun rangeTotal(header: String, start: Long, end: Long, expected: Long): Long? =
        if (available) nativeRangeTotal(header, start, end, expected) else null

    /** Null indicates that this JVM does not package the native library. */
    fun catalog(arguments: String, response: String): String? =
        if (available) checkNotNull(nativeCatalog(arguments, response)) { "目录核心调用失败" } else null

    fun videoDecoderOrder(flags: IntArray): IntArray? =
        if (available) nativeVideoDecoderOrder(flags) else null

    fun providerEnabled(): Boolean = available && nativeProviderEnabled()

    fun providerFeed(): String? = if (available) nativeProviderFeed() else null

    fun providerRevision(directory: String): Long =
        if (available) nativeProviderRevision(directory) else 0

    fun providerStatus(directory: String): String? =
        if (available) nativeProviderStatus(directory) else null

    fun selectProvider(directory: String, revision: Long): Boolean =
        available && nativeSelectProvider(directory, revision)

    fun stageProvider(directory: String, artifact: ByteArray): Long =
        if (available) nativeStageProvider(directory, artifact) else -1

    fun providerStep(directory: String, revision: Long, payload: ByteArray): ByteArray? =
        if (available) nativeProviderStep(directory, revision, payload) else null

    fun providerRegistrationEpoch(directory: String, revision: Long = 0): Long =
        if (available) nativeProviderRegistrationEpoch(directory, revision) else 1

    private external fun nativeProviderRegistrationEpoch(directory: String, revision: Long): Long

    fun providerAcquire(directory: String): Long =
        if (available) nativeProviderAcquire(directory) else 0

    fun providerRelease(directory: String, revision: Long) {
        if (available) nativeProviderRelease(directory, revision)
    }

    fun providerRegisterStep(directory: String, revision: Long, payload: ByteArray): ByteArray? =
        if (available) nativeProviderRegisterStep(directory, revision, payload) else null

    private external fun nativeProviderAcquire(directory: String): Long
    private external fun nativeProviderRelease(directory: String, revision: Long)
    private external fun nativeProviderRegisterStep(directory: String, revision: Long, payload: ByteArray): ByteArray?

    fun rejectProvider(directory: String, revision: Long) {
        if (available) nativeRejectProvider(directory, revision)
    }

    private external fun nativeProviderFeed(): String?
    private external fun nativeProviderEnabled(): Boolean
    private external fun nativeProviderRevision(directory: String): Long
    private external fun nativeProviderStatus(directory: String): String?
    private external fun nativeSelectProvider(directory: String, revision: Long): Boolean
    private external fun nativeStageProvider(directory: String, artifact: ByteArray): Long
    private external fun nativeProviderStep(directory: String, revision: Long, payload: ByteArray): ByteArray?
    private external fun nativeRejectProvider(directory: String, revision: Long)
    private external fun nativeResume(count: Int, matched: Int, position: Long, completed: Boolean): LongArray?
    private external fun nativeSelect(packed: IntArray, maximum: Int): Int
    private external fun nativeRangeTotal(header: String, start: Long, end: Long, expected: Long): Long
    private external fun nativeCatalog(arguments: String, response: String): String?
    private external fun nativeVideoDecoderOrder(flags: IntArray): IntArray?
}

internal actual fun nativeResumeTarget(count: Int, matched: Int, position: Long, completed: Boolean) =
    RustPlaybackCore.resume(count, matched, position, completed)

internal actual fun nativeRenditionIndex(rows: List<Rendition>, supported: BooleanArray, maximum: Int) =
    RustPlaybackCore.select(rows, supported, maximum)
