package org.videolan.vlc.discourse

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscourseOriginalAudioTest {

    private val moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
    private val audioAdapter = moshi.adapter(DiscourseAudio::class.java)

    private fun sampleAudio(originalUrl: String? = "https://cdn.example.com/orig.mp3") = DiscourseAudio(
        id = "audio-1",
        discourseId = "disc-1",
        discourseName = "Sample Discourse",
        discourseThumbnailUrl = null,
        language = "hindi",
        title = "Track 01",
        audioUrl = "https://cdn.example.com/clean.mp3",
        audioUrlOriginal = originalUrl,
        durationSeconds = 120.0,
        fileSize = 1024L,
        mimeType = "audio/mpeg",
        trackNumber = 1,
        createdAt = "2026-01-01T00:00:00Z",
        updatedAt = "2026-01-01T00:00:00Z"
    )

    @Test
    fun activeAudioUrlSelectsOriginalOnlyWhenAvailableAndEnabled() {
        val withOriginal = sampleAudio("https://cdn.example.com/orig.mp3")
        assertTrue(withOriginal.hasOriginalAudio)
        assertEquals("https://cdn.example.com/clean.mp3", withOriginal.activeAudioUrl(false))
        assertEquals("https://cdn.example.com/orig.mp3", withOriginal.activeAudioUrl(true))

        val withoutOriginal = sampleAudio(null)
        assertFalse(withoutOriginal.hasOriginalAudio)
        assertEquals("https://cdn.example.com/clean.mp3", withoutOriginal.activeAudioUrl(true))

        val blankOriginal = sampleAudio("   ")
        assertFalse(blankOriginal.hasOriginalAudio)
        assertEquals("https://cdn.example.com/clean.mp3", blankOriginal.activeAudioUrl(true))
    }

    @Test
    fun downloadKeysAndFilenamesSeparateCleanedAndOriginalVariants() {
        assertEquals("audio-1", downloadKey("audio-1", false))
        assertEquals("audio-1:original", downloadKey("audio-1", true))
        assertEquals("audio-1.audio", downloadFileName("audio-1", false))
        assertEquals("audio-1_original.audio", downloadFileName("audio-1", true))
        assertFalse(isOriginalDownloadKey("audio-1"))
        assertTrue(isOriginalDownloadKey("audio-1:original"))
        assertEquals("audio-1", baseAudioIdFromDownloadKey("audio-1"))
        assertEquals("audio-1", baseAudioIdFromDownloadKey("audio-1:original"))
    }

    @Test
    fun clipExportOptionsRoundTripsUseOriginalFlag() {
        val defaultOptions = ClipExportOptions.fromJson(ClipExportOptions().toJson())
        assertFalse(defaultOptions.useOriginal)

        val originalOptions = ClipExportOptions.fromJson(ClipExportOptions(useOriginal = true).toJson())
        assertTrue(originalOptions.useOriginal)
    }

    @Test
    fun moshiDeserializesAudioWithAndWithoutOriginalUrl() {
        val withOriginalJson = """
            {
              "id": "a1",
              "discourse_id": "d1",
              "discourse_name": "Discourse",
              "discourse_thumbnail_url": null,
              "language": "english",
              "title": "Talk 1",
              "audio_url": "clean/talk1.mp3",
              "audio_url_original": "raw/talk1.mp3",
              "duration_seconds": 60,
              "file_size": 500,
              "mime_type": "audio/mpeg",
              "track_number": 1,
              "created_at": "2026-01-01",
              "updated_at": "2026-01-01"
            }
        """.trimIndent()
        val parsedWith = audioAdapter.fromJson(withOriginalJson)!!
        assertEquals("raw/talk1.mp3", parsedWith.audioUrlOriginal)
        assertTrue(parsedWith.hasOriginalAudio)

        val legacyJson = """
            {
              "id": "a2",
              "discourse_id": "d1",
              "discourse_name": "Discourse",
              "discourse_thumbnail_url": null,
              "language": "english",
              "title": "Talk 2",
              "audio_url": "clean/talk2.mp3",
              "duration_seconds": 60,
              "file_size": 500,
              "mime_type": "audio/mpeg",
              "track_number": 2,
              "created_at": "2026-01-01",
              "updated_at": "2026-01-01"
            }
        """.trimIndent()
        val parsedLegacy = audioAdapter.fromJson(legacyJson)!!
        assertNull(parsedLegacy.audioUrlOriginal)
        assertFalse(parsedLegacy.hasOriginalAudio)
    }
}
