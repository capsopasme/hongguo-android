package com.hongguo.android

import androidx.media3.common.PlaybackException
import com.hongguo.api.service.ProgressiveMedia
import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundPlaybackRulesTest {
    @Test fun sleepTimerOffersTheSevenChoicesInOrder() {
        assertEquals(listOf(0, 15, 30, 45, 60, 90, 120), SleepTimerChoices)
        assertEquals(3_000L, SleepFadeMillis)
    }

    @Test fun sleepTimerLabelsShowWhatIsLeftOnlyForTheRunningChoice() {
        assertEquals("不开启", sleepTimerLabel(0))
        assertEquals("不开启", sleepTimerLabel(0, 5_000))
        assertEquals("45 分钟", sleepTimerLabel(45))
        assertEquals("30 分钟 · 剩 12:05", sleepTimerLabel(30, 12 * 60_000L + 5_000))
        assertEquals("120 分钟 · 剩 1:59:59", sleepTimerLabel(120, 2 * 3_600_000L - 1_000))
    }

    @Test fun remainingTimeRoundsUpAndNeverGoesNegative() {
        assertEquals("0:01", sleepTimerRemainingText(1))
        assertEquals("0:01", sleepTimerRemainingText(1_000))
        assertEquals("0:02", sleepTimerRemainingText(1_001))
        assertEquals("0:00", sleepTimerRemainingText(0))
        assertEquals("0:00", sleepTimerRemainingText(-500))
        assertEquals("1:00:00", sleepTimerRemainingText(3_600_000))
    }

    @Test fun reconnectsBackOffAndStayBounded() {
        assertEquals(3, PlaybackRecoveryAttempts)
        assertEquals(listOf(1_500L, 3_000L, 6_000L), (1..PlaybackRecoveryAttempts).map(::playbackRecoveryDelayMillis))
        assertEquals(1_500L, playbackRecoveryDelayMillis(0))
        assertEquals(24_000L, playbackRecoveryDelayMillis(50))
    }

    @Test fun onlyNetworkReadFailuresAreRetried() {
        assertTrue(isRecoverablePlaybackError(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, terminalSource = false))
        assertTrue(isRecoverablePlaybackError(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, terminalSource = false))
        assertTrue(isRecoverablePlaybackError(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, terminalSource = false))
        // A file that will not decode, a missing local file, or a source that cannot be fixed by reloading.
        assertFalse(isRecoverablePlaybackError(PlaybackException.ERROR_CODE_DECODING_FAILED, terminalSource = false))
        assertFalse(isRecoverablePlaybackError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, terminalSource = false))
        assertFalse(isRecoverablePlaybackError(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, terminalSource = false))
        assertFalse(isRecoverablePlaybackError(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, terminalSource = true))
    }

    @Test fun terminalSourceFailuresAreFoundAnywhereInTheCauseChain() {
        val unsupported = ProgressiveMedia.UnsupportedException("本集暂不支持边播边下")
        assertTrue(ProgressiveMedia.isTerminal(unsupported))
        assertTrue(ProgressiveMedia.isTerminal(IOException("wrapped", IOException("again", unsupported))))
        assertFalse(ProgressiveMedia.isTerminal(SocketTimeoutException("slow")))
        assertFalse(ProgressiveMedia.isTerminal(null))
    }

    @Test fun softwareDecodersDoNotCountAsHardwareHevc() {
        assertTrue(isHardwareCodec("c2.qti.hevc.decoder", null))
        assertTrue(isHardwareCodec("OMX.qcom.video.decoder.hevc", null))
        assertFalse(isHardwareCodec("c2.android.hevc.decoder", null))
        assertFalse(isHardwareCodec("OMX.google.hevc.decoder", null))
        assertFalse(isHardwareCodec("OMX.ffmpeg.hevc.decoder", null))
        // From Android 10 the codec's own answer wins over its name.
        assertFalse(isHardwareCodec("c2.qti.hevc.decoder", false))
        assertTrue(isHardwareCodec("c2.vendor.hevc.decoder", true))
    }
}
