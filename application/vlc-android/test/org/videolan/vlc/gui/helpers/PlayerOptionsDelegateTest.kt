package org.videolan.vlc.gui.helpers

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.medialibrary.stubs.StubMediaWrapper
import org.videolan.vlc.discourse.DiscourseAudio
import org.videolan.vlc.util.TextUtils

class PlayerOptionsDelegateTest {

    private val audioAdapter = Moshi.Builder()
        .add(KotlinJsonAdapterFactory())
        .build()
        .adapter(DiscourseAudio::class.java)

    private fun media(
        title: String? = null,
        albumName: String? = null,
        artistName: String? = null,
        tag: String? = null
    ): MediaWrapper = object : StubMediaWrapper(
        null, 0L, 0f, 0L, MediaWrapper.TYPE_AUDIO, null, title,
        0L, 0L, artistName, null, 0L, albumName, artistName,
        0, 0, null, -2, -2, 0, 0, 0L, 0L, false, 0L
    ) {
        override fun getTitle(): String? = title
    }.apply {
        this.tag = tag
    }

    @Test
    fun buildShareTrackInfo_handlesNullAlbumAndArtistWithoutCrash() {
        val m = media(title = "Morning Chant", albumName = null, artistName = null)
        assertEquals("Morning Chant", buildShareTrackInfo(m))
    }

    @Test
    fun buildShareTrackInfo_handlesAllNullMetadataWithoutCrash() {
        val m = media(title = null, albumName = null, artistName = null)
        assertEquals("", buildShareTrackInfo(m))
    }

    @Test
    fun buildShareTrackInfo_handlesBlankMetadataWithoutCrash() {
        val m = media(title = "   ", albumName = "", artistName = "Osho")
        assertEquals("Osho", buildShareTrackInfo(m))
    }

    @Test
    fun buildShareTrackInfo_formatsFullLocalMetadata() {
        val m = media(title = "Track 1", albumName = "Album A", artistName = "Osho")
        assertEquals(
            "Track 1 ${TextUtils.SEPARATOR} Album A ${TextUtils.SEPARATOR} Osho",
            buildShareTrackInfo(m)
        )
    }

    @Test
    fun buildShareTrackInfo_restoresDiscourseNameAndUrlWhenAlbumIsNull() {
        val audio = DiscourseAudio(
            id = "audio-1",
            discourseId = "disc-1",
            discourseName = "The Mustard Seed",
            discourseThumbnailUrl = null,
            language = "english",
            title = "Chapter 1",
            audioUrl = "https://example.test/1.mp3",
            durationSeconds = 120.0,
            fileSize = 1024L,
            mimeType = "audio/mpeg",
            trackNumber = 1,
            createdAt = "",
            updatedAt = ""
        )
        val restoredTag = "osho_discourse:disc-1|audio-1|${audioAdapter.toJson(audio)}"
        val restoredWithNullAlbum = media(
            title = "Chapter 1",
            albumName = null,
            artistName = "Osho",
            tag = restoredTag
        )

        assertEquals(
            "Chapter 1 ${TextUtils.SEPARATOR} The Mustard Seed ${TextUtils.SEPARATOR} Osho\n" +
                "https://rajneeshdiscourse.com/discourses/disc-1/tracks/audio-1",
            buildShareTrackInfo(restoredWithNullAlbum)
        )
    }

    @Test
    fun buildShareTrackInfo_appendsDiscourseUrlEvenWhenTitleAndMetaMissing() {
        val m = media(
            title = null,
            albumName = null,
            artistName = null,
            tag = "osho_discourse:disc-9|audio-9"
        )
        assertEquals(
            "https://rajneeshdiscourse.com/discourses/disc-9/tracks/audio-9",
            buildShareTrackInfo(m)
        )
    }
}
