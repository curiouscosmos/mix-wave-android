package org.videolan.vlc

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioBoostTest {

    @Test
    fun cyclesAcrossAllFourLevelsAndWrapsToOff() {
        assertEquals(1, PlaybackService.nextAudioBoostLevel(0))
        assertEquals(2, PlaybackService.nextAudioBoostLevel(1))
        assertEquals(3, PlaybackService.nextAudioBoostLevel(2))
        assertEquals(0, PlaybackService.nextAudioBoostLevel(3))
    }

    @Test
    fun clampsOutOfRangeLevelsWhenCycling() {
        assertEquals(1, PlaybackService.nextAudioBoostLevel(-5))
        assertEquals(0, PlaybackService.nextAudioBoostLevel(99))
    }

    @Test
    fun mapsBoostLevelsToExpectedPreAmpDb() {
        assertEquals(0f, PlaybackService.boostPreAmpDbForLevel(0), 0.001f)
        assertEquals(6f, PlaybackService.boostPreAmpDbForLevel(1), 0.001f)
        assertEquals(12f, PlaybackService.boostPreAmpDbForLevel(2), 0.001f)
        assertEquals(18f, PlaybackService.boostPreAmpDbForLevel(3), 0.001f)
        assertEquals(0f, PlaybackService.boostPreAmpDbForLevel(-1), 0.001f)
        assertEquals(18f, PlaybackService.boostPreAmpDbForLevel(10), 0.001f)
    }
}
