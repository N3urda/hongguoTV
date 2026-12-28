package com.hongguotv.nativeapp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSurfaceTest {
    @Test fun mstarVideoDecodersAreDetectedByName() {
        assertTrue(PlaybackSurface.mstarVideoDecoders(listOf("OMX.google.vp9.decoder", "OMX.MS.HEVC.Decoder")))
        assertFalse(PlaybackSurface.mstarVideoDecoders(listOf("OMX.google.vp9.decoder", "OMX.qcom.video.decoder.hevc")))
        assertFalse(PlaybackSurface.mstarVideoDecoders(emptyList()))
    }

    @Test fun rotationOrDeviceHardwarePolicySelectsTextureView() {
        assertFalse(PlaybackSurface.usesTexture(0, forceTexture = false))
        assertTrue(PlaybackSurface.usesTexture(0, forceTexture = true))
        for (rotation in listOf(90, 180, 270)) {
            assertTrue(PlaybackSurface.usesTexture(rotation, forceTexture = false))
            assertTrue(PlaybackSurface.usesTexture(rotation, forceTexture = true))
        }
    }

    @Test fun forcedTextureViewNeverNeedsASurfaceRebuildWhenRotationChanges() {
        assertFalse(PlaybackSurface.requiresRebuild(0, 90, forceTexture = true))
        assertFalse(PlaybackSurface.requiresRebuild(90, 0, forceTexture = true))
        assertTrue(PlaybackSurface.requiresRebuild(0, 90, forceTexture = false))
        assertTrue(PlaybackSurface.requiresRebuild(180, 0, forceTexture = false))
        assertFalse(PlaybackSurface.requiresRebuild(270, 180, forceTexture = false))
        assertFalse(PlaybackSurface.requiresRebuild(90, 270, forceTexture = false))
        assertFalse(PlaybackSurface.requiresRebuild(90, 180, forceTexture = false))
    }
}
