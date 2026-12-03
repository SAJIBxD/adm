package com.example.browserbridge.hls

import org.junit.Before
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class HlsAnalyzerTest {

    lateinit var analyzer: HlsAnalyzer

    @Before
    fun setup() {
        analyzer = HlsAnalyzer(HlsAnalyzer.sharedClient)
    }

    // ── Media playlist parsing ──

    @Test
    fun `parse media playlist with segments and aggregate duration`() {
        val content = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-TARGETDURATION:10
            #EXT-X-MEDIA-SEQUENCE:0
            #EXTINF:9.0,
            seg1.ts
            #EXTINF:9.0,
            seg2.ts
            #EXTINF:9.0,
            seg3.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/master.m3u8", content)

        assertFalse("Should be a media playlist, not master", result.isMasterPlaylist)
        assertEquals(3, result.segmentUrls.size)
        assertEquals("http://example.com/seg1.ts", result.segmentUrls[0])
        assertEquals("http://example.com/seg2.ts", result.segmentUrls[1])
        assertEquals("http://example.com/seg3.ts", result.segmentUrls[2])
        assertNotNull("durationSeconds should not be null", result.durationSeconds)
        assertEquals(27.0, result.durationSeconds!!, 0.001)
    }

    @Test
    fun `multiple EXTINF durations aggregate correctly`() {
        val content = """
            #EXTM3U
            #EXTINF:4.5,
            seg1.ts
            #EXTINF:3.25,
            seg2.ts
            #EXTINF:8.75,
            seg3.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/master.m3u8", content)

        assertFalse("Should be a media playlist, not master", result.isMasterPlaylist)
        assertNotNull("durationSeconds should not be null", result.durationSeconds)
        assertEquals(16.5, result.durationSeconds!!, 0.001)
    }

    @Test
    fun `media playlist without EXTINF has null duration`() {
        val content = """
            #EXTM3U
            #EXT-X-ENDLIST
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/master.m3u8", content)

        assertFalse(result.isMasterPlaylist)
        assertNull(result.durationSeconds)
        assertTrue(result.segmentUrls.isEmpty())
    }

    // ── Master playlist parsing ──

    @Test
    fun `parse master playlist with variants`() {
        val content = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-STREAM-INF:BANDWIDTH=1280000,RESOLUTION=640x360,CODECS="avc1.42e01e,mp4a.40.2"
            low/stream.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2560000,RESOLUTION=960x540,CODECS="avc1.42e01e,mp4a.40.2"
            medium/stream.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5120000,RESOLUTION=1280x720,CODECS="avc1.42e01e,mp4a.40.2"
            high/stream.m3u8
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/master.m3u8", content)

        assertTrue(result.isMasterPlaylist)
        assertEquals(3, result.variants.size)
        assertEquals(1280000, result.variants[0].bandwidth)
        assertEquals("640x360", result.variants[0].resolution)
        assertEquals("http://example.com/low/stream.m3u8", result.variants[0].url)
        assertEquals("avc1.42e01e", result.variants[0].videoCodec)
        assertEquals("mp4a.40.2", result.variants[0].audioCodec)
        assertEquals(2560000, result.variants[1].bandwidth)
        assertEquals("960x540", result.variants[1].resolution)
        assertEquals("http://example.com/medium/stream.m3u8", result.variants[1].url)
        assertEquals(5120000, result.variants[2].bandwidth)
        assertEquals("1280x720", result.variants[2].resolution)
        assertEquals("http://example.com/high/stream.m3u8", result.variants[2].url)
    }

    @Test
    fun `parse master playlist with AV1 and HEVC codecs`() {
        val content = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,CODECS="av01.0.05M.08,mp4a.40.2"
            av1.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,CODECS="hev1.1.6.L93.90,ac-3"
            hevc.m3u8
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/master.m3u8", content)

        assertTrue(result.isMasterPlaylist)
        assertEquals(2, result.variants.size)
        assertEquals("av01.0.05M.08", result.variants[0].videoCodec)
        assertEquals("mp4a.40.2", result.variants[0].audioCodec)
        assertEquals("hev1.1.6.L93.90", result.variants[1].videoCodec)
        assertEquals("ac-3", result.variants[1].audioCodec)
    }

    // ── Relative URL resolution ──

    @Test
    fun `parse relative segment URLs`() {
        val content = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-TARGETDURATION:10
            #EXT-X-MEDIA-SEQUENCE:0
            #EXTINF:9.0,
            relative/seg1.ts
            #EXTINF:9.0,
            ../seg2.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/master.m3u8", content)

        assertEquals(2, result.segmentUrls.size)
        assertEquals("http://example.com/relative/seg1.ts", result.segmentUrls[0])
        // ../seg2.ts from master dir goes up one level
        assertEquals("http://example.com/seg2.ts", result.segmentUrls[1])
    }

    @Test
    fun `resolve parent directory relative path`() {
        // base http://example.com/dir/master.m3u8, ../relative/path.m3u8
        val result = analyzer.resolveUrl("http://example.com/dir/master.m3u8", "../relative/path.m3u8")
        assertEquals("http://example.com/relative/path.m3u8", result)
    }

    @Test
    fun `resolve current directory relative path`() {
        val result = analyzer.resolveUrl("http://example.com/dir/master.m3u8", "./seg.ts")
        assertEquals("http://example.com/dir/seg.ts", result)
    }

    @Test
    fun `resolve absolute path URL`() {
        val result = analyzer.resolveUrl("http://example.com/master.m3u8", "/absolute/seg.ts")
        assertEquals("http://example.com/absolute/seg.ts", result)
    }

    @Test
    fun `resolve fully qualified URL`() {
        val result = analyzer.resolveUrl("http://example.com/master.m3u8", "http://other.com/seg.ts")
        assertEquals("http://other.com/seg.ts", result)
    }

    @Test
    fun `manifest URL with query parameters is handled`() {
        val content = """
            #EXTM3U
            #EXTINF:5.0,
            seg.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/manifest.m3u8?token=abc123", content)

        assertFalse(result.isMasterPlaylist)
        assertEquals(1, result.segmentUrls.size)
        assertEquals("http://example.com/seg.ts", result.segmentUrls[0])
    }

    // ── Audio / subtitle tracks ──

    @Test
    fun `parse audio tracks from master`() {
        val content = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-MEDIA:TYPE=AUDIO,NAME="English",LANGUAGE="en",CHARACTERISTICS="public.accessibility.descriptiveVideoService",URI="audio_en.m3u8",GROUP-ID="aac",DEFAULT=YES,AUTOSELECT=YES
            #EXT-X-MEDIA:TYPE=AUDIO,NAME="Spanish",LANGUAGE="es",URI="audio_es.m3u8",GROUP-ID="aac"
            #EXT-X-STREAM-INF:BANDWIDTH=128000,CODECS="mp4a.40.2",AUDIO="aac"
            low_audio.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=256000,CODECS="mp4a.40.2",AUDIO="aac"
            high_audio.m3u8
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/master.m3u8", content)

        assertTrue(result.isMasterPlaylist)
        assertTrue(result.audioTracks.size >= 2)
        assertTrue(result.audioTracks.any { it.name == "English" })
        assertTrue(result.audioTracks.any { it.language == "es" })
        assertTrue(result.audioTracks.any { it.groupId == "aac" })
        assertTrue(result.audioTracks.any { it.isDefault })
    }

    @Test
    fun `parse subtitle tracks from master`() {
        val content = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-MEDIA:TYPE=SUBTITLES,NAME="English Subs",LANGUAGE="en",CHARACTERISTICS="public.accessibility.caption",URI="subs_en.vtt",GROUP-ID="subs"
            #EXT-X-MEDIA:TYPE=SUBTITLES,NAME="French Subs",LANGUAGE="fr",URI="subs_fr.vtt",GROUP-ID="subs"
            #EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS="vtt",SUBTITLES="subs"
            english_subs.m3u8
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/master.m3u8", content)

        assertTrue(result.isMasterPlaylist)
        assertTrue(result.subtitleTracks.size >= 2)
        assertTrue(result.subtitleTracks.any { it.name == "English Subs" })
        assertTrue(result.subtitleTracks.any { it.language == "fr" })
    }

    @Test
    fun `EXT-X-MEDIA with URI attribute is parsed`() {
        val content = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,NAME="English",LANGUAGE="en",URI="audio_en.m3u8",GROUP-ID="audio"
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/master.m3u8", content)

        assertTrue(result.isMasterPlaylist)
        assertEquals(1, result.audioTracks.size)
        assertEquals("http://example.com/audio_en.m3u8", result.audioTracks[0].url)
        assertEquals("English", result.audioTracks[0].name)
        assertEquals("en", result.audioTracks[0].language)
        assertEquals("audio", result.audioTracks[0].groupId)
    }

    @Test
    fun `EXT-X-MEDIA without URI attribute is handled`() {
        // Instream audio rendition without a URI
        val content = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,NAME="Instream",LANGUAGE="en",INSTREAM-ID="CC1"
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/master.m3u8", content)

        assertTrue(result.isMasterPlaylist)
        assertEquals(1, result.audioTracks.size)
        assertNull(result.audioTracks[0].url)
        assertEquals("CC1", result.audioTracks[0].instreamId)
    }

    // ── Attribute parsing ──

    @Test
    fun `parse quoted CODECS attribute containing commas`() {
        val tag = "#EXT-X-STREAM-INF:BANDWIDTH=2560000,RESOLUTION=960x540,CODECS=\"avc1.42e01e,mp4a.40.2\""
        val codecs = analyzer.parseAttribute(tag, "CODECS")
        assertEquals("avc1.42e01e,mp4a.40.2", codecs)
    }

    @Test
    fun `parse unquoted attribute`() {
        val tag = "#EXT-X-STREAM-INF:BANDWIDTH=2560000,RESOLUTION=960x540"
        assertEquals("2560000", analyzer.parseAttribute(tag, "BANDWIDTH"))
        assertEquals("960x540", analyzer.parseAttribute(tag, "RESOLUTION"))
    }

    @Test
    fun `parse missing attribute returns null`() {
        val tag = "#EXT-X-STREAM-INF:BANDWIDTH=2560000"
        assertNull(analyzer.parseAttribute(tag, "CODECS"))
        assertNull(analyzer.parseAttribute(tag, "AUDIO"))
    }

    // ── Validation ──

    @Test
    fun `manifest without EXTM3U header is invalid`() {
        val content = "this is not a valid m3u8 file at all"

        val result = analyzer.analyze("http://example.com/bad.m3u8", content)

        assertFalse(result.isMasterPlaylist)
        assertTrue(result.segmentUrls.isEmpty())
        assertTrue(result.variants.isEmpty())
        assertTrue(result.audioTracks.isEmpty())
        assertTrue(result.subtitleTracks.isEmpty())
        assertNotNull("error should not be null", result.error)
        assertTrue(result.error!!.contains("missing #EXTM3U"))
    }

    @Test
    fun `empty manifest is invalid`() {
        val content = ""

        val result = analyzer.analyze("http://example.com/empty.m3u8", content)

        assertFalse(result.isMasterPlaylist)
        assertTrue(result.segmentUrls.isEmpty())
        assertNotNull("error should not be null", result.error)
        assertTrue(result.error!!.contains("missing #EXTM3U"))
    }

    // ── EXT-X-MAP parsing ──

    @Test
    fun `parse media playlist with EXT X MAP detects segment map`() {
        val content = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:5.5,
            clip1.ts
            #EXTINF:6.0,
            clip2.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/media.m3u8", content)

        assertFalse(result.isMasterPlaylist)
        assertEquals(2, result.segmentCount)
        assertTrue(result.hasSegmentMap)
        assertEquals("http://example.com/clip1.ts", result.segmentUrls[0])
        assertEquals("http://example.com/clip2.ts", result.segmentUrls[1])
        assertNotNull(result.durationSeconds)
    }

    // ── EXT-X-BYTERANGE parsing ──

    @Test
    fun `parse media playlist with EXT X BYTERANGE detects byterange`() {
        val content = """
            #EXTM3U
            #EXT-X-TARGETDURATION:10
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:10.0,
            seg1.ts
            #EXT-X-BYTERANGE:8232@0
            #EXTINF:10.0,
            seg2.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/media.m3u8", content)

        assertFalse(result.isMasterPlaylist)
        assertEquals(2, result.segmentCount)
        assertTrue(result.hasByterange)
    }

    // ── EXT-X-DISCONTINUITY parsing ──

    @Test
    fun `parse media playlist with EXT X DISCONTINUITY counts boundaries`() {
        val content = """
            #EXTM3U
            #EXT-X-TARGETDURATION:10
            #EXTINF:5.5,
            clip1.ts
            #EXTINF:6.0,
            clip2.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:6.0,
            clip6.ts
            #EXTINF:5.0,
            clip7.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:4.0,
            clip8.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/media.m3u8", content)

        assertFalse(result.isMasterPlaylist)
        assertEquals(2, result.discontinuityCount)
        assertEquals(5, result.segmentCount)
        assertNotNull(result.durationSeconds)
        assertEquals(26.5, result.durationSeconds!!, 0.001)
    }

    // ── Combined complex manifest ──

    @Test
    fun `parse complex media playlist with map discont byterange and endlist`() {
        val content = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-INDEPENDENT-SEGMENTS
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:5.5,
            clip1.ts
            #EXTINF:6.0,
            clip2.ts
            #EXTINF:4.5,
            clip3.ts
            #EXTINF:5.0,
            clip4.ts
            #EXTINF:3.5,
            clip5.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:6.0,
            clip6.ts
            #EXTINF:5.0,
            clip7.ts
            #EXT-X-BYTERANGE:1234@0
            #EXTINF:4.0,
            clip8.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/media.m3u8", content)

        assertFalse(result.isMasterPlaylist)
        assertTrue(result.hasSegmentMap)
        assertTrue(result.hasByterange)
        assertEquals(1, result.discontinuityCount)
        assertEquals(8, result.segmentCount)
        assertNotNull(result.durationSeconds)
        assertEquals(39.5, result.durationSeconds!!, 0.001)
    }

    // ── JSON serialization ──

    @Test
    fun `toJson includes analysis metadata fields`() {
        val content = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:6
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:5.5,
            clip1.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-BYTERANGE:1234@0
            #EXTINF:4.0,
            clip2.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/media.m3u8", content)

        val json = HlsAnalyzer.toJson(result)
        assertTrue(json.contains("\"hasSegmentMap\":true"))
        assertTrue(json.contains("\"hasByterange\":true"))
        assertTrue(json.contains("\"discontinuityCount\":1"))
        assertTrue(json.contains("\"segmentCount\":2"))
    }

    // ── Shared OkHttpClient test ──

    @Test
    fun `sharedClient exists and can instantiate analyzer`() {
        val client = HlsAnalyzer.sharedClient
        assertNotNull(client)
        val analyzerWithShared = HlsAnalyzer(client)
        val result = analyzerWithShared.analyze(
            "http://example.com/master.m3u8",
            """
                #EXTM3U
                #EXT-X-VERSION:6
                #EXTINF:5.0,
                seg.ts
                #EXT-X-ENDLIST
            """.trimIndent()
        )
        assertFalse(result.isMasterPlaylist)
        assertEquals(1, result.segmentCount)
    }
}
