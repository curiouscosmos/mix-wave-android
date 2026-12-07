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
    fun mapsBoostLevelsToExpectedLibVlcVolumes() {
        assertEquals(100, PlaybackService.boostVolumeForLevel(0))
        assertEquals(135, PlaybackService.boostVolumeForLevel(1))
        assertEquals(170, PlaybackService.boostVolumeForLevel(2))
        assertEquals(200, PlaybackService.boostVolumeForLevel(3))
        assertEquals(100, PlaybackService.boostVolumeForLevel(-1))
        assertEquals(200, PlaybackService.boostVolumeForLevel(10))
    }
}
