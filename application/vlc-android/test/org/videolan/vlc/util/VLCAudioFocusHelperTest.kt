package org.videolan.vlc.util

import android.app.Application
import android.content.SharedPreferences
import android.media.AudioManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.videolan.tools.AUDIO_DUCKING
import org.videolan.vlc.PlaybackService

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [28])
class VLCAudioFocusHelperTest {

    private fun createListener(service: PlaybackService): AudioManager.OnAudioFocusChangeListener {
        val helper = VLCAudioFocusHelper(service)
        return VLCAudioFocusHelper::class.java.getDeclaredField("audioFocusListener")
            .apply { isAccessible = true }
            .get(helper) as AudioManager.OnAudioFocusChangeListener
    }

    private fun mockService(volumeProvider: () -> Int): PlaybackService {
        val prefs = mockk<SharedPreferences>()
        every { prefs.getBoolean(AUDIO_DUCKING, true) } returns true
        val service = mockk<PlaybackService>(relaxed = true)
        every { service.isPlaying } returns true
        every { service.settings } returns prefs
        every { service.volume } answers { volumeProvider() }
        return service
    }

    @Test
    fun duckingBeforeAudioOutputInitializesDoesNotMuteMainPlayer() {
        val service = mockService { -1 }
        val listener = createListener(service)

        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)

        verify(exactly = 0) { service.setVolume(any()) }
    }

    @Test
    fun repeatedDuckEventsKeepOriginalVolumeAndRestoreOnGain() {
        var currentVolume = 100
        val service = mockService { currentVolume }
        every { service.setVolume(any()) } answers {
            currentVolume = firstArg()
            0
        }
        val listener = createListener(service)

        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)

        verify(exactly = 2) { service.setVolume(33) }
        verify(exactly = 1) { service.setVolume(100) }
    }

    @Test
    fun permanentFocusLossWhileDuckedRestoresVolume() {
        var currentVolume = 100
        val service = mockService { currentVolume }
        every { service.setVolume(any()) } answers {
            currentVolume = firstArg()
            0
        }
        val listener = createListener(service)

        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)

        verify(exactly = 1) { service.setVolume(33) }
        verify(exactly = 1) { service.setVolume(100) }
    }
}
