package com.example.browserbridge.hls

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [HlsSegmentParser]: media-playlist parsing for the download
 * subsystem — ordered segments, EXTINF durations, EXT-X-MAP init segments,
 * EXT-X-BYTERANGE, EXT-X-DISCONTINUITY, encryption detection, and relative
 * URL resolution.
 */
class HlsSegmentParserTest {

    /** Path to bundled HLS test manifests under app/src/test/resources/hls/ */
    private val testAssetsDir = File("src/test/resources/hls")

    private fun fixture(name: String): String = File(testAssetsDir, name).readText()

    // ── Basic media playlist (existing fixture) ─────────────────────────

    @Test
    fun `parses simple media playlist with ordered segments`() {
        val playlist = HlsSegmentParser.parseMediaPlaylist(
            fixture("media_simple.m3u8"),
            "https://cdn.example.com/video/playlist.m3u8"
        )
        assertEquals(3, playlist.segments.size)
        assertEquals("https://cdn.example.com/video/seg1.ts", playlist.segments[0].url)
        assertEquals("https://cdn.example.com/video/seg2.ts", playlist.segments[1].url)
        assertEquals("https://cdn.example.com/video/seg3.ts", playlist.segments[2].url)
        // Order preserved from manifest order.
        assertEquals(listOf(9.0, 9.0, 9.0), playlist.segments.map { it.durationSeconds })
    }

    @Test
    fun `simple playlist metadata - target duration, VOD flag, total duration`() {
        val playlist = HlsSegmentParser.parseMediaPlaylist(
            fixture("media_simple.m3u8"),
            "https://cdn.example.com/video/playlist.m3u8"
        )
        assertEquals(10, playlist.targetDurationSeconds)
        assertTrue(playlist.isVod)
        assertEquals(27.0, playlist.totalDurationSeconds, 0.001)
        assertFalse(playlist.isFmp4)
        assertNull(playlist.initSegmentUrl)
        assertNull(playlist.encryptionMethod)
    }

    // ── Relative URL resolution (the analyzer's weak spot) ──────────────

    @Test
    fun `resolves subdirectory-relative segment URIs`() {
        // A variant playlist at .../video/high/stream.m3u8 with segment "chunk-1.ts"
        // must resolve to .../video/high/chunk-1.ts — not .../video/chunk-1.ts.
        val text = """
            #EXTM3U
            #EXTINF:9.0,
            chunk-1.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val playlist = HlsSegmentParser.parseMediaPlaylist(
            text, "https://cdn.example.com/video/high/stream.m3u8"
        )
        assertEquals(
            "https://cdn.example.com/video/high/chunk-1.ts",
            playlist.segments[0].url
        )
    }

    @Test
    fun `resolves parent-directory-relative URIs`() {
        val text = """
            #EXTM3U
            #EXTINF:9.0,
            ../seg1.ts
        """.trimIndent()
        val playlist = HlsSegmentParser.parseMediaPlaylist(
            text, "https://cdn.example.com/video/high/stream.m3u8"
        )
        assertEquals("https://cdn.example.com/video/seg1.ts", playlist.segments[0].url)
    }

    @Test
    fun `resolves root-relative and absolute URIs`() {
        val text = """
            #EXTM3U
            #EXTINF:9.0,
            /abs/seg1.ts
            #EXTINF:9.0,
            https://other.example.com/seg2.ts
        """.trimIndent()
        val playlist = HlsSegmentParser.parseMediaPlaylist(
            text, "https://cdn.example.com/video/high/stream.m3u8"
        )
        assertEquals("https://cdn.example.com/abs/seg1.ts", playlist.segments[0].url)
        assertEquals("https://other.example.com/seg2.ts", playlist.segments[1].url)
    }

    @Test
    fun `resolveUrl preserves query strings on playlist URL`() {
        // Some CDNs sign playlist URLs; segment resolution must keep the path
        // (but the query lives on the playlist, not propagated to segments).
        assertEquals(
            "https://cdn.example.com/v/h/seg1.ts",
            HlsSegmentParser.resolveUrl("seg1.ts", "https://cdn.example.com/v/h/stream.m3u8?token=abc")
        )
    }

    // ── fMP4 support (EXT-X-MAP) ────────────────────────────────────────

    @Test
    fun `parses fMP4 playlist with init segment`() {
        val text = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-TARGETDURATION:6
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:5.0,
            seg1.m4s
            #EXTINF:5.0,
            seg2.m4s
            #EXT-X-ENDLIST
        """.trimIndent()
        val playlist = HlsSegmentParser.parseMediaPlaylist(
            text, "https://cdn.example.com/live/media.m3u8"
        )
        assertTrue(playlist.isFmp4)
        assertEquals("https://cdn.example.com/live/init.mp4", playlist.initSegmentUrl)
        assertEquals(2, playlist.segments.size)
        assertEquals("https://cdn.example.com/live/seg1.m4s", playlist.segments[0].url)
        assertNull(playlist.initSegmentByterangeStart)
        assertNull(playlist.initSegmentByterangeLength)
    }

    @Test
    fun `parses fMP4 init segment with byterange`() {
        val text = """
            #EXTM3U
            #EXT-X-MAP:URI="video-init.mp4",BYTERANGE="700@0"
            #EXTINF:5.0,
            video.m4s
        """.trimIndent()
        val playlist = HlsSegmentParser.parseMediaPlaylist(
            text, "https://cdn.example.com/media.m3u8"
        )
        assertEquals("https://cdn.example.com/video-init.mp4", playlist.initSegmentUrl)
        assertEquals(0L, playlist.initSegmentByterangeStart)
        assertEquals(700L, playlist.initSegmentByterangeLength)
    }

    // ── EXT-X-BYTERANGE ─────────────────────────────────────────────────

    @Test
    fun `parses byterange with explicit offset`() {
        val text = """
            #EXTM3U
            #EXTINF:9.0,
            #EXT-X-BYTERANGE:75232@0
            video.ts
            #EXTINF:9.0,
            #EXT-X-BYTERANGE:82112@752321
            video.ts
        """.trimIndent()
        val playlist = HlsSegmentParser.parseMediaPlaylist(text, "https://cdn.example.com/p.m3u8")
        assertEquals(2, playlist.segments.size)
        assertEquals(0L, playlist.segments[0].byterangeStart)
        assertEquals(75232L, playlist.segments[0].byterangeLength)
        assertEquals(752321L, playlist.segments[1].byterangeStart)
        assertEquals(82112L, playlist.segments[1].byterangeLength)
    }

    @Test
    fun `byterange without offset continues from previous range end`() {
        // Per RFC 8216 §4.3.2.2: an offset of 0 means "continue from where the
        // previous segment ended".
        val text = """
            #EXTM3U
            #EXTINF:9.0,
            #EXT-X-BYTERANGE:1000@0
            video.ts
            #EXTINF:9.0,
            #EXT-X-BYTERANGE:2000
            video.ts
            #EXTINF:9.0,
            #EXT-X-BYTERANGE:3000
            video.ts
        """.trimIndent()
        val playlist = HlsSegmentParser.parseMediaPlaylist(text, "https://cdn.example.com/p.m3u8")
        assertEquals(0L, playlist.segments[0].byterangeStart)
        assertEquals(1000L, playlist.segments[0].byterangeLength)
        assertEquals(1000L, playlist.segments[1].byterangeStart)
        assertEquals(2000L, playlist.segments[1].byterangeLength)
        assertEquals(3000L, playlist.segments[2].byterangeStart)
        assertEquals(3000L, playlist.segments[2].byterangeLength)
    }

    @Test
    fun `segments without byterange have null range fields`() {
        val playlist = HlsSegmentParser.parseMediaPlaylist(
            fixture("media_simple.m3u8"), "https://cdn.example.com/p.m3u8"
        )
        assertTrue(playlist.segments.all { it.byterangeStart == null && it.byterangeLength == null })
    }

    // ── Discontinuity ───────────────────────────────────────────────────

    @Test
    fun `marks discontinuity on the segment that follows the tag`() {
        val text = """
            #EXTM3U
            #EXTINF:9.0,
            before.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:9.0,
            after.ts
            #EXTINF:9.0,
            after2.ts
        """.trimIndent()
        val playlist = HlsSegmentParser.parseMediaPlaylist(text, "https://cdn.example.com/p.m3u8")
        assertFalse(playlist.segments[0].discontinuity)
        assertTrue(playlist.segments[1].discontinuity)
        assertFalse(playlist.segments[2].discontinuity)
    }

    // ── Encryption detection ────────────────────────────────────────────

    @Test
    fun `detects AES-128 encryption`() {
        val text = """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
            #EXTINF:9.0,
            seg1.ts
        """.trimIndent()
        val playlist = HlsSegmentParser.parseMediaPlaylist(text, "https://cdn.example.com/p.m3u8")
        assertEquals("AES-128", playlist.encryptionMethod)
    }

    @Test
    fun `detects SAMPLE-AES encryption`() {
        val text = """
            #EXTM3U
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://key65"
            #EXTINF:9.0,
            seg1.m4s
        """.trimIndent()
        val playlist = HlsSegmentParser.parseMediaPlaylist(text, "https://cdn.example.com/p.m3u8")
        assertEquals("SAMPLE-AES", playlist.encryptionMethod)
    }

    @Test
    fun `METHOD NONE does not flag encryption`() {
        val text = """
            #EXTM3U
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:9.0,
            seg1.ts
        """.trimIndent()
        val playlist = HlsSegmentParser.parseMediaPlaylist(text, "https://cdn.example.com/p.m3u8")
        assertNull(playlist.encryptionMethod)
    }

    // ── Rejection of non-playlists ──────────────────────────────────────

    @Test(expected = IllegalArgumentException::class)
    fun `rejects text without EXTM3U header`() {
        HlsSegmentParser.parseMediaPlaylist("<html>not a playlist</html>", "https://x.example.com/a")
    }

    // ── Live playlist handling ──────────────────────────────────────────

    @Test
    fun `live playlist without ENDLIST is not VOD`() {
        val text = """
            #EXTM3U
            #EXT-X-TARGETDURATION:10
            #EXT-X-MEDIA-SEQUENCE:2680
            #EXTINF:9.0,
            seg2681.ts
        """.trimIndent()
        val playlist = HlsSegmentParser.parseMediaPlaylist(text, "https://cdn.example.com/live.m3u8")
        assertFalse(playlist.isVod)
        assertEquals(1, playlist.segments.size)
    }
}
