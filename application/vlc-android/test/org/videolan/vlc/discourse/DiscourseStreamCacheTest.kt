package org.videolan.vlc.discourse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.BitSet

class DiscourseStreamCacheTest {

    @Test
    fun parsesStandardOpenAndSuffixHttpRanges() {
        assertEquals(HttpByteRange(0L, 1023L), parseHttpRange("bytes=0-1023", 10_000L))
        assertEquals(HttpByteRange(500L, 9_999L), parseHttpRange("bytes=500-", 10_000L))
        assertEquals(HttpByteRange(0L, 9_999L), parseHttpRange("bytes=0-999999", 10_000L))
        assertEquals(HttpByteRange(9_000L, 9_999L), parseHttpRange("bytes=-1000", 10_000L))
        assertNull(parseHttpRange("bytes=20000-25000", 10_000L))
        assertNull(parseHttpRange("bytes=500-400", 10_000L))
        assertNull(parseHttpRange("items=0-10", 10_000L))
        assertNull(parseHttpRange(null, 10_000L))
    }

    @Test
    fun parsesContentRangeTotalLength() {
        assertEquals(123_456L, parseContentRangeTotal("bytes 0-1023/123456"))
        assertNull(parseContentRangeTotal("bytes 0-1023/*"))
        assertNull(parseContentRangeTotal(null))
    }

    @Test
    fun computesContiguousBufferedBytesAndPercent() {
        val chunkSize = 1000
        val total = 4500L
        val chunks = BitSet().apply {
            set(0)
            set(1)
            set(3) // gap at chunk 2
        }
        assertEquals(2000L, contiguousBufferedBytes(chunks, 0L, total, chunkSize))
        assertEquals(44, contiguousBufferedPercent(chunks, 0L, total, chunkSize))

        chunks.set(2)
        assertEquals(4000L, contiguousBufferedBytes(chunks, 1500L, total, chunkSize))
        assertEquals(88, contiguousBufferedPercent(chunks, 1500L, total, chunkSize))

        chunks.set(4)
        assertEquals(4500L, contiguousBufferedBytes(chunks, 0L, total, chunkSize))
        assertEquals(100, contiguousBufferedPercent(chunks, 0L, total, chunkSize))
    }

    @Test
    fun computesTimeBasedReadAheadWithByteSafetyCaps() {
        // 60-minute (3600s) 24 MB track: 5 min playing = 2 MB, 2 min paused = 800 KB
        val size24Mb = 24L * 1024 * 1024
        val duration60m = 3_600_000L
        assertEquals(2L * 1024 * 1024, computeReadAheadBytes(size24Mb, duration60m, playing = true))
        assertEquals(819_200L, computeReadAheadBytes(size24Mb, duration60m, playing = false))

        // High-bitrate 240 MB 60-min track clamps to 8 MB cap while playing
        assertEquals(8L * 1024 * 1024, computeReadAheadBytes(240L * 1024 * 1024, duration60m, playing = true))

        // Tiny track clamps to 512 KB minimum
        assertEquals(512L * 1024, computeReadAheadBytes(100_000L, duration60m, playing = true))

        // Unknown duration falls back to 2 MB playing / 1 MB paused
        assertEquals(2L * 1024 * 1024, computeReadAheadBytes(size24Mb, 0L, playing = true))
        assertEquals(1L * 1024 * 1024, computeReadAheadBytes(size24Mb, 0L, playing = false))
    }
}
