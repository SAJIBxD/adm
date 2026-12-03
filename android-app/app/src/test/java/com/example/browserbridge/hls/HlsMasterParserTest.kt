package com.example.browserbridge.hls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Unit tests for [HlsMasterParser] — pure parsing, no network.
 */
class HlsMasterParserTest {

    @Test
    fun `parses variants with bandwidth resolution and codecs`() {
        val text = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1280000,RESOLUTION=640x360,CODECS="avc1.4d401f,mp4a.40.2"
            v360.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5120000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2"
            v1080.m3u8
        """.trimIndent()
        val master = HlsMasterParser.parse(text, "https://cdn.example.com/video/master.m3u8")
        assertEquals(2, master.variants.size)
        val (low, high) = master.variants
        assertEquals(1_280_000, low.bandwidth)
        assertEquals("640x360", low.resolution)
        assertEquals("avc1.4d401f,mp4a.40.2", low.codecs)
        assertEquals(5_120_000, high.bandwidth)
    }

    @Test
    fun `resolves relative variant urls against master url`() {
        val text = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000000
            rendition/720p/index.m3u8
        """.trimIndent()
        val master = HlsMasterParser.parse(text, "https://cdn.example.com/video/master.m3u8")
        assertEquals(
            "https://cdn.example.com/video/rendition/720p/index.m3u8",
            master.variants[0].url
        )
    }

    @Test
    fun `resolves root-relative and absolute urls`() {
        val text = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000000
            /hls/720p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000000
            https://other-cdn.example.net/abs.m3u8
        """.trimIndent()
        val master = HlsMasterParser.parse(text, "https://cdn.example.com/video/master.m3u8")
        assertEquals("https://cdn.example.com/hls/720p/index.m3u8", master.variants[0].url)
        assertEquals("https://other-cdn.example.net/abs.m3u8", master.variants[1].url)
    }

    @Test
    fun `parses average bandwidth when present`() {
        val text = """
            #EXTM3U
            #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=900000,BANDWIDTH=1200000
            v.m3u8
        """.trimIndent()
        val master = HlsMasterParser.parse(text, "https://cdn.example.com/master.m3u8")
        assertEquals(1_200_000, master.variants[0].bandwidth)
        assertEquals(900_000, master.variants[0].averageBandwidth)
    }

    @Test
    fun `audio rendition lines between stream-inf tags do not break parsing`() {
        val text = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,URI="audio/eng.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,AUDIO="aud"
            video/720p.m3u8
        """.trimIndent()
        val master = HlsMasterParser.parse(text, "https://cdn.example.com/master.m3u8")
        assertEquals(1, master.variants.size)
        assertEquals("https://cdn.example.com/video/720p.m3u8", master.variants[0].url)
    }

    @Test
    fun `missing EXTM3U throws`() {
        assertThrows(IllegalArgumentException::class.java) {
            HlsMasterParser.parse("not a playlist", "https://cdn.example.com/x.m3u8")
        }
    }

    @Test
    fun `media playlist without stream-inf throws`() {
        val text = """
            #EXTM3U
            #EXT-X-TARGETDURATION:10
            #EXTINF:9.0,
            seg1.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        assertThrows(IllegalArgumentException::class.java) {
            HlsMasterParser.parse(text, "https://cdn.example.com/media.m3u8")
        }
    }
}
