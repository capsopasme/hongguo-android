package com.hongguo.android

import android.content.pm.ActivityInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerWindowModesTest {
    @Test fun onlyWidePicturesOfferFullScreen() {
        assertTrue(isLandscapeVideo(1920, 1080))
        assertFalse(isLandscapeVideo(1080, 1920))
        assertFalse(isLandscapeVideo(1080, 1080))
        assertFalse(isLandscapeVideo(0, 0))
    }

    @Test fun fullScreenButtonSitsJustUnderTheFittedPicture() {
        // 402 × 874 portrait screen, 16:9 picture: 226 tall, centred, so its bottom edge is at 550.
        assertEquals(550f + 14f, fullScreenButtonTop(402f, 874f, 1920, 1080, 14f), .5f)
        // Unknown size falls back to the middle of the screen.
        assertEquals(437f + 14f, fullScreenButtonTop(402f, 874f, 0, 0, 14f), .01f)
    }

    @Test fun fillCropMatchesCommonScreens() {
        // Xiaomi 13 class screen, 1080 × 2400 (20:9): a 9:16 drama loses 20% of its width in portrait,
        // a 16:9 episode 20% of its height in landscape.
        assertEquals(.2f, fillCropFraction(1080f, 2400f, 1080, 1920), .001f)
        assertEquals(.2f, fillCropFraction(2400f, 1080f, 1920, 1080), .001f)
        // A wide picture in a portrait window would lose three quarters.
        assertEquals(.747f, fillCropFraction(1080f, 2400f, 1920, 1080), .001f)
        assertEquals(0f, fillCropFraction(1080f, 2400f, 0, 0), 0f)
        assertEquals(0f, fillCropFraction(0f, 0f, 1080, 1920), 0f)
    }

    @Test fun fillIsOfferedOnlyWithinTheCropLimits() {
        assertTrue(fillAvailable(1080f, 2400f, 1080, 1920))
        assertTrue(fillAvailable(2400f, 1080f, 1920, 1080))
        assertFalse(fillAvailable(1080f, 2400f, 1920, 1080))   // wide episode in portrait
        assertFalse(fillAvailable(2400f, 1080f, 1080, 1920))   // vertical drama in landscape
        assertFalse(fillAvailable(1080f, 1920f, 1080, 1920))   // same shape: nothing to fill
        assertFalse(fillAvailable(1080f, 2400f, 0, 0))         // size not known yet
    }

    @Test fun pictureFillsOnlyWhenChosenAndNotInSmallWindow() {
        assertTrue(pictureFills(VideoScaleMode.FILL, 1080f, 2400f, 1080, 1920, inPictureInPicture = false))
        assertFalse(pictureFills(VideoScaleMode.FIT, 1080f, 2400f, 1080, 1920, inPictureInPicture = false))
        assertFalse(pictureFills(VideoScaleMode.FILL, 1080f, 2400f, 1080, 1920, inPictureInPicture = true))
        assertFalse(pictureFills(VideoScaleMode.FILL, 1080f, 2400f, 1920, 1080, inPictureInPicture = false))
    }

    @Test fun scaleModeKeysRoundTripAndDefaultToFill() {
        VideoScaleMode.entries.forEach { assertEquals(it, VideoScaleMode.fromKey(it.key)) }
        assertEquals(VideoScaleMode.FILL, VideoScaleMode.fromKey(null))
        assertEquals(VideoScaleMode.FILL, VideoScaleMode.fromKey("stretch"))
    }

    @Test fun smallWindowRatioStaysWithinPlatformLimits() {
        assertEquals(1080 to 1920, pictureInPictureRatio(1080, 1920))
        assertEquals(9 to 16, pictureInPictureRatio(0, 0))
        assertEquals(239 to 100, pictureInPictureRatio(3000, 1000))
        assertEquals(100 to 239, pictureInPictureRatio(400, 1000))
    }

    @Test fun backRestoresPortraitAfterExplicitFullScreen() {
        assertTrue(backReturnsToPortrait(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE))
        assertFalse(backReturnsToPortrait(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED))
        assertFalse(backReturnsToPortrait(ActivityInfo.SCREEN_ORIENTATION_USER))
        assertFalse(backReturnsToPortrait(ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT))
    }
}
