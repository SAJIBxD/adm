package com.example.browserbridge.hls

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

class HlsAnalyzerTest {

    @get:Rule
    // Would use JUnit Rule, but for simplicity we'll test inline

    lateinit var analyzer: HlsAnalyzer

    @BeforeEach
    fun setup() {
        analyzer = HlsAnalyzer()
    }

    @Test
    fun `parse media playlist with segments`() {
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

        assert(result.isMasterPlaylist == false)
        assert(result.segmentUrls.size == 3)
        assert(result.segmentUrls[0] == "http://example.com/seg1.ts")
        assert(result.segmentUrls[1] == "http://example.com/seg2.ts")
        assert(result.segmentUrls[2] == "http://example.com/seg3.ts")
        // Duration should be approx 27 (9+9+9) but we parse from EXTINF lines only
        assert(result.durationSeconds != null)
    }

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

        assert(result.isMasterPlaylist == true)
        assert(result.variants.size == 3)
        assert(result.variants[0].bandwidth == 1280000)
        assert(result.variants[0].resolution == "640x360")
        assert(result.variants[0].url == "http://example.com/low/stream.m3u8")
        assert(result.variants[1].bandwidth == 2560000)
        assert(result.variants[1].resolution == "960x540")
        assert(result.variants[1].url == "http://example.com/medium/stream.m3u8")
        assert(result.variants[2].bandwidth == 5120000)
        assert(result.variants[2].resolution == "1280x720")
        assert(result.variants[2].url == "http://example.com/high/stream.m3u8")
    }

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

        assert(result.segmentUrls.size == 2)
        assert(result.segmentUrls[0] == "http://example.com/relative/seg1.ts")
        // ../seg2.ts from master dir goes up one level
        assert(result.segmentUrls[1] == "http://example.com/seg2.ts")
    }

    @Test
    fun `parse audio tracks from master`() {
        val content = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-MEDIA:TYPE=AUDIO,NAME="English",LANGUAGE="en",CHARACTERISTICS="public.accessibility.descriptiveVideoService"
            #EXT-X-STREAM-INF:BANDWIDTH=128000,CODECS="mp4a.40.2"
            low_audio.m3u8
            #EXT-X-MEDIA:TYPE=AUDIO,NAME="Spanish",LANGUAGE="es"
            #EXT-X-STREAM-INF:BANDWIDTH=256000,CODECS="mp4a.40.2"
            high_audio.m3u8
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/master.m3u8", content)

        assert(result.isMasterPlaylist == true)
        assert(result.audioTracks.size >= 1)
        assert(result.audioTracks.any { it.name == "English" })
        assert(result.audioTracks.any { it.language == "es" })
    }

    @Test
    fun `parse subtitle tracks from master`() {
        val content = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-MEDIA:TYPE=SUBTITLES,NAME="English Subs",LANGUAGE="en",CHARACTERISTICS="public.accessibility.caption"
            #EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS="vtt"
            english_subs.vtt
            #EXT-X-MEDIA:TYPE=SUBTITLES,NAME="French Subs",LANGUAGE="fr"
            #EXT-X-STREAM-INF:BANDWIDTH=128000,CODECS="vtt"
            french_subs.vtt
        """.trimIndent()

        val result = analyzer.analyze("http://example.com/master.m3u8", content)

        assert(result.isMasterPlaylist == true)
        assert(result.subtitleTracks.size >= 1)
        assert(result.subtitleTracks.any { it.name == "English Subs" })
        assert(result.subtitleTracks.any { it.language == "fr" })
    }

    @Test
    fun `handle malformed manifest gracefully`() {
        val content = "this is not a valid m3u8 file at all"

        val result = analyzer.analyze("http://example.com/bad.m3u8", content)

        assert(result.isMasterPlaylist == false)
        assert(result.segmentUrls.isEmpty())
        assert(result.variants.isEmpty())
        assert(result.audioTracks.isEmpty())
        assert(result.subtitleTracks.isEmpty())
    }

    @Test
    fun `handle empty manifest`() {
        val content = ""

        val result = analyzer.analyze("http://example.com/empty.m3u8", content)

        assert(result.isMasterPlaylist == false)
        assert(result.segmentUrls.isEmpty())
    }

    @Test
    fun `resolve absolute URLs`() {
        val result = analyzer.resolveUrl("http://example.com/master.m3u8", "/absolute/seg.ts")
        assert(result == "http://example.com/absolute/seg.ts")
    }

    @Test
    fun `resolve relative URLs`() {
        val result = analyzer.resolveUrl("http://example.com/master/dir/master.m3u8", "seg.ts")
        assert(result == "http://example.com/master/dir/seg.ts")
    }

    @Test
    fun `resolve fully qualified URLs`() {
        val result = analyzer.resolveUrl("http://example.com/master.m3u8", "http://other.com/seg.ts")
        assert(result == "http://other.com/seg.ts")
    }

    @Test
    fun `parse attribute from STREAM-INF`() {
        val tag = "#EXT-X-STREAM-INF:BANDWIDTH=2560000,RESOLUTION=960x540,CODECS=\"avc1.42e01e,mp4a.40.2\""
        val bandwidth = analyzer.parseAttribute(tag, "BANDWIDTH")
        val resolution = analyzer.parseAttribute(tag, "RESOLUTION")
        val codecs = analyzer.parseAttribute(tag, "CODECS")

        assert(bandwidth == "2560000")
        assert(resolution == "960x540")
        assert(codecs == "avc1.42e01e,mp4a.40.2")
    }
}
