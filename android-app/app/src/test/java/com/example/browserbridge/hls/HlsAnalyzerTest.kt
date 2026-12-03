package com.example.browserbridge.hls

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [HlsAnalyzer] covering model construction, JSON serialisation,
 * and live-stream analysis via the public [HlsAnalyzer.analyze] API.
 *
 * Network-dependent tests are skipped when internet is unavailable so that
 * CI runs remain deterministic.
 */
class HlsAnalyzerTest {

    lateinit var analyzer: HlsAnalyzer

    /** Path to bundled HLS test manifests under app/src/test/resources/hls/ */
    private val testAssetsDir = File("src/test/resources/hls")

    @Before
    fun setup() {
        analyzer = HlsAnalyzer(HlsAnalyzer.sharedClient)
    }

    // ── Model construction ──────────────────────────────────────────────

    @Test
    fun `HlsAnalysisResult defaults allow no-arg construction`() {
        val result = HlsAnalysisResult()
        assertEquals("", result.url)
        assertFalse(result.isMasterPlaylist)
        assertTrue(result.variants.isEmpty())
        assertTrue(result.audioTracks.isEmpty())
        assertNull(result.error)
    }

    @Test
    fun `HlsAnalysisResult accepts named params for url and isMasterPlaylist`() {
        val result = HlsAnalysisResult(
            url = "http://example.com/master.m3u8",
            isMasterPlaylist = true,
            variants = listOf(
                HlsVariant(url = "http://example.com/low.m3u8", bandwidth = 500000)
            )
        )
        assertEquals("http://example.com/master.m3u8", result.url)
        assertTrue(result.isMasterPlaylist)
        assertEquals(1, result.variants.size)
        assertEquals(500000, result.variants[0].bandwidth)
    }

    @Test
    fun `error variant sets error field`() {
        val result = HlsAnalysisResult(
            url = "http://example.com/bad.m3u8",
            isMasterPlaylist = false,
            error = "Connection refused"
        )
        assertEquals("Connection refused", result.error)
    }

    @Test
    fun `HlsVariant supports all codec fields`() {
        val v = HlsVariant(
            url = "http://example.com/stream.m3u8",
            bandwidth = 2560000,
            averageBandwidth = 2400000,
            resolution = "1280x720",
            videoCodec = "avc1.42e01e",
            audioCodec = "mp4a.40.2",
            framesPerSecond = 30f,
            videoRange = "SDR",
            associatedAudio = listOf(HlsAudioTrack(url = null, name = "English")),
            associatedSubtitles = emptyList()
        )
        assertEquals("1280x720", v.resolution)
        assertEquals("avc1.42e01e", v.videoCodec)
        assertEquals("mp4a.40.2", v.audioCodec)
        assertEquals(30f, v.framesPerSecond!!)
        assertEquals("SDR", v.videoRange)
        assertEquals(1, v.associatedAudio.size)
        assertNull(v.associatedAudio[0].url)
    }

    @Test
    fun `HlsAudioTrack nullable url`() {
        val track = HlsAudioTrack(url = null, name = "Instream", instreamId = "CC1")
        assertNull(track.url)
        assertEquals("CC1", track.instreamId)
    }

    @Test
    fun `HlsSubtitleTrack nullable url and boolean flags`() {
        val track = HlsSubtitleTrack(url = null, name = "Forced EN", isForced = true)
        assertNull(track.url)
        assertTrue(track.isForced)
    }

    // ── Analyzer instantiation ──────────────────────────────────────────

    @Test
    fun `sharedClient exists and can instantiate analyzer`() {
        val client = HlsAnalyzer.sharedClient
        assertNotNull(client)
        HlsAnalyzer(client) // should not throw
    }

    @Test
    fun `HlsAnalysisResult url defaults to empty string`() {
        val r = HlsAnalysisResult(isMasterPlaylist = false, variants = emptyList())
        assertEquals("", r.url)
    }

    // ── Full analyze with unknown host — should return error, not throw ─

    @Test
    fun `analyze unknown host returns error rather than throwing`() {
        val result = analyzer.analyze("http://this-host-does-not-resolve.invalid/test.m3u8")
        assertNotNull(result.error)
        assertFalse(result.isMasterPlaylist)
        assertTrue(result.variants.isEmpty())
    }

    @Test
    fun `analyze empty URL returns error`() {
        val result = analyzer.analyze("")
        assertNotNull(result.error)
    }

    // ── Live HLS stream analysis (skipped on offline / CI) ─────────────

    /**
     * Uses a well-known public non-DRM HLS endpoint.  Skipped if unreachable
     * so that offline builds remain green.
     */
    @Test
    fun `analyze live mux dev master playlist returns variants`() {
        assumeNetworkAvailable()
        val result = analyzer.analyze("https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8")
        assertNotNull(result)
        assertNull(result.error) // expected to succeed
        assertTrue(result.isMasterPlaylist)
        assertTrue(result.variants.isNotEmpty())
        // At least one variant must have a non-empty URL
        val hasUrl = result.variants.any { it.url.isNotEmpty() }
        assertTrue("At least one variant should have a URL", hasUrl)
    }

    @Test
    fun `analyze live mux dev HLS stream preserves original URL in result`() {
        assumeNetworkAvailable()
        val inputUrl = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
        val result = analyzer.analyze(inputUrl)
        assertEquals(inputUrl, result.url)
    }

    @Test
    fun `analyze live mux dev HLS variant bandwidth is positive`() {
        assumeNetworkAvailable()
        val result = analyzer.analyze("https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8")
        val validVariants = result.variants.filter { it.bandwidth > 0 }
        assertTrue("Expected at least one variant with positive bandwidth", validVariants.isNotEmpty())
    }

    @Test
    fun `analyze media-only playlist returns isMasterPlaylist false`() {
        assumeNetworkAvailable()
        val result = analyzer.analyze(
            "https://test-streams.mux.dev/x36xhzz/url_6/193039199_mp4_h264_aac_hq_7.m3u8"
        )
        assertNull(result.error)
        assertFalse(result.isMasterPlaylist)
        assertTrue(result.variants.isNotEmpty())
    }

    // ── toJson serialization round-trip ────────────────────────────────

    @Test
    fun `toJson includes success false when error is set`() {
        val result = HlsAnalysisResult(url = "http://fail.local/x.m3u8", error = "timeout")
        val json = analyzer.toJson(result)
        assertTrue(json.contains("\"success\": false"))
        assertTrue(json.contains("\"error\": \"timeout\""))
    }

    @Test
    fun `toJson includes success true when no error`() {
        val result = HlsAnalysisResult(
            url = "http://ok.local/x.m3u8",
            isMasterPlaylist = true,
            variants = listOf(HlsVariant(url = "http://ok.local/v.m3u8", bandwidth = 500000))
        )
        val json = analyzer.toJson(result)
        assertTrue(json.contains("\"success\": true"))
        assertTrue(json.contains("\"variants\""))
    }

    @Test
    fun `toJson serializes variant fields correctly`() {
        val result = HlsAnalysisResult(
            url = "http://test.local/m.m3u8",
            isMasterPlaylist = true,
            variants = listOf(
                HlsVariant(
                    url = "http://test.local/v1.m3u8",
                    bandwidth = 1200000,
                    resolution = "1280x720",
                    averageBandwidth = 1100000
                )
            ),
            audioTracks = listOf(
                HlsAudioTrack(url = null, name = "English", language = "en", groupId = "audio", isDefault = true)
            ),
            subtitleTracks = listOf(
                HlsSubtitleTrack(url = null, name = "EN", language = "en", groupId = "subs", isForced = false)
            )
        )
        val json = analyzer.toJson(result)
        assertTrue(json.contains("\"resolution\": \"1280x720\""))
        assertTrue(json.contains("\"bandwidth\": 1200000"))
        assertTrue(json.contains("\"name\": \"English\""))
        assertTrue(json.contains("\"language\": \"en\""))
        assertTrue(json.contains("\"groupId\": \"audio\""))
        assertTrue(json.contains("\"groupId\": \"subs\""))
    }

    @Test
    fun `toJson serializes empty tracks as empty arrays`() {
        val result = HlsAnalysisResult(
            url = "http://test.local/m.m3u8",
            isMasterPlaylist = false,
            variants = emptyList(),
            audioTracks = emptyList(),
            subtitleTracks = emptyList()
        )
        val json = analyzer.toJson(result)
        assertTrue(json.contains("\"audio_tracks\": ["))
        assertTrue(json.contains("\"subtitle_tracks\": ["))
    }

    // ── Helpers ─────────────────────────────────────────────────────────

    private fun assumeNetworkAvailable() {
        val ok = try {
            val conn = java.net.URL("https://www.google.com").openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 2000
            conn.requestMethod = "HEAD"
            conn.connect()
            true
        } catch (_: Exception) {
            false
        }
        org.junit.Assume.assumeTrue("Skipping — no network available", ok)
    }
}
