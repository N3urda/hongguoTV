// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.qtbridge

import com.hongguotv.core.Rendition
import com.hongguotv.core.StreamLadder
import com.hongguotv.core.VideoTracks
import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class QtPlaybackQualityTest {
    private val sd = Rendition(480, "h264", 480, 854, "https://fixture.invalid/sd", null)
    private val hd = Rendition(720, "h264", 720, 1280, "https://fixture.invalid/hd", null)
    private val fullHd = Rendition(1080, "h265", 1080, 1920, "https://fixture.invalid/full", null)
    private val twoRoutes = StreamLadder(listOf(sd, hd), listOf(fullHd))

    private fun box(type: String, data: ByteArray = byteArrayOf()): ByteArray =
        ByteBuffer.allocate(data.size + 8).putInt(data.size + 8).put(type.toByteArray()).put(data).array()

    private fun track(width: Int, height: Int): VideoTracks.Track? {
        val sample = ByteBuffer.allocate(40).apply {
            position(24)
            putShort(width.toShort())
            putShort(height.toShort())
        }.array()
        val stsd = box("stsd", ByteArray(8) + box("avc1", sample))
        return VideoTracks.videoTrack(box("ftyp") + box("moov",
            box("trak", box("mdia", box("minf", box("vmhd") + box("stbl", stsd))))))
    }

    private fun prepare(source: Rendition) = QtBackend.Companion.Prepared(source.url, track(source.width!!, source.height!!))

    @Test fun upgradeFromSeparateRouteIsPlayableAndShownInTheMenu() {
        val selected = QtBackend.choosePlayback(twoRoutes, 1080, false, ::prepare)!!
        assertEquals(fullHd.url, selected.media)
        assertEquals(listOf(1080, 720, 480), selected.qualities)
        assertEquals(1080, selected.rendition.width)
        assertEquals(1920, selected.rendition.height)
    }

    @Test fun falseFullHdLabelAndUnavailableUpgradeDoNotDisplaceWorking720() {
        for (fakeHdr in listOf(false, true)) {
            val selected = QtBackend.choosePlayback(twoRoutes, 1080, false) {
                if (it == fullHd && !fakeHdr) throw IOException("Fixture unavailable")
                if (it == fullHd) QtBackend.Companion.Prepared(it.url, track(1280, 720))
                else prepare(it)
            }!!
            assertEquals(hd.url, selected.media)
            assertEquals(listOf(720, 480), selected.qualities)
        }
    }

    @Test fun explicit720KeepsTheValidated1080OptionSelectable() {
        val selected = QtBackend.choosePlayback(twoRoutes, 720, false, ::prepare)!!
        assertEquals(hd.url, selected.media)
        assertEquals(listOf(1080, 720, 480), selected.qualities)
    }

    @Test fun aLandscapeFullHdSourceAlsoUsesItsShortEdge() {
        val landscape = fullHd.copy(width = 1920, height = 1080)
        val selected = QtBackend.choosePlayback(StreamLadder(listOf(landscape)), 1080, false, ::prepare)!!
        assertEquals(1080, selected.rendition.quality)
        assertEquals(1920, selected.rendition.width)
    }

    @Test fun opaquePrimaryRemainsPlayableWithoutAdvertisingUnverifiedFullHd() {
        val selected = QtBackend.choosePlayback(StreamLadder(listOf(fullHd)), 1080, false) {
            QtBackend.Companion.Prepared(it.url, null)
        }!!
        assertEquals(fullHd.url, selected.media)
        assertFalse(1080 in selected.qualities)
        assertEquals(0, selected.rendition.quality)
    }

    @Test fun a720OnlyLadderDoesNotInventHigherQuality() {
        val selected = QtBackend.choosePlayback(StreamLadder(listOf(hd)), 1080, false, ::prepare)!!
        assertFalse(1080 in selected.qualities)
        assertEquals(720, selected.rendition.quality)
    }

    @Test fun lowerLabelWithSameCodedSizeIsNotARecovery() {
        val attempted = mutableListOf<Int>()
        val selected = QtBackend.chooseCompatible(twoRoutes, 719, false, true, {
            StreamLadder(listOf(sd.copy(quality = 360, width = 360, height = 640, url = "alternate")))
        }) {
            attempted.add(it.quality)
            if (it == sd) QtBackend.Companion.Prepared(it.url, track(720, 1280)) else prepare(it)
        }!!
        assertEquals(listOf(480, 360), attempted)
        assertEquals(360, selected.rendition.quality)
    }

    @Test fun failedOrOpaqueSourcesDoNotBlockVerifiedLowerTier() {
        for (opaque in listOf(true, false)) {
            val selected = QtBackend.chooseCompatible(twoRoutes, 1079, false, true, { error("unnecessary fallback") }) {
                if (it == hd && !opaque) throw IOException("unavailable")
                if (it == hd) QtBackend.Companion.Prepared(it.url, null) else prepare(it)
            }!!
            assertEquals(sd.url, selected.media)
        }
    }

    @Test fun speculativeRequestsDoNotFetchAnotherLadder() {
        assertEquals(null, QtBackend.chooseCompatible<String>(StreamLadder(listOf(hd)),1080,true,false,
            { error("prefetch must stay bounded") }) { throw IOException("fixture") })
    }

    @Test fun alternateCodecDoesNotReopenFailedUrl() {
        val alternate = hd.copy(codec="h265", url="alternative")
        val attempts = mutableListOf<String>()
        val selected = QtBackend.chooseCompatible(StreamLadder(listOf(hd)), 1079, false, true,
            { StreamLadder(listOf(hd,alternate)) }) {
            attempts.add(it.url)
            if (it == hd) throw IOException("blocked")
            prepare(it)
        }!!
        assertEquals(listOf(hd.url, alternate.url), attempts)
        assertEquals(alternate.url, selected.media)
    }
}
