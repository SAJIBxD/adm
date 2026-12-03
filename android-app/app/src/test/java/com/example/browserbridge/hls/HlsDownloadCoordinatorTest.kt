package com.example.browserbridge.hls

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import java.io.ByteArrayInputStream
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * End-to-end tests for [HlsDownloadCoordinator] against a local NanoHTTPD
 * server: master playlist → variant selection → media playlist → segment
 * download → (remux step reached; remux itself needs Android framework
 * classes, so stage progression and failure paths are asserted here).
 */
class HlsDownloadCoordinatorTest {

    private var port = 0
    private var nanoServer: NanoHTTPD? = null
    private lateinit var tempDir: File

    /** Paths the server has served → request count. */
    private val servedPaths = ConcurrentHashMap<String, Int>()
    /** Request headers the server observed. */
    private val seenHeaders = ConcurrentHashMap<String, String>()

    @Volatile var handler: ((IHTTPSession) -> Response)? = null

    @Before
    fun setUp() {
        port = ServerSocket(0).use { it.localPort }
        tempDir = File(System.getProperty("java.io.tmpdir"), "hls-coord-test-" + System.nanoTime())
        tempDir.mkdirs()
        servedPaths.clear()
        seenHeaders.clear()
        handler = null
    }

    @After
    fun tearDown() {
        nanoServer?.stop()
        tempDir.deleteRecursively()
    }

    private fun startServer() {
        nanoServer = object : NanoHTTPD("127.0.0.1", port) {
            override fun serve(session: IHTTPSession): Response {
                // Record every request, regardless of which handler serves it.
                servedPaths.merge(session.uri, 1, Int::plus)
                for (name in listOf("user-agent", "referer")) {
                    session.headers[name]?.let { seenHeaders[name] = it }
                }
                return (handler ?: ::defaultHandler)(session)
            }
        }
        nanoServer!!.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
    }

    /** Serves the master → media → segment chain. */
    private fun defaultHandler(session: IHTTPSession): Response {
        return when (val uri = session.uri) {
            "/master.m3u8" -> text(
                """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=500000,RESOLUTION=640x360
                low/media.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080
                high/media.m3u8
                """.trimIndent()
            )

            "/low/media.m3u8", "/high/media.m3u8", "/media.m3u8" -> text(
                """
                #EXTM3U
                #EXT-X-TARGETDURATION:10
                #EXTINF:9.0,
                seg1.ts
                #EXTINF:9.0,
                seg2.ts
                #EXT-X-ENDLIST
                """.trimIndent()
            )

            else -> bytes("$uri-payload".toByteArray())
        }
    }

    private fun text(body: String): Response =
        NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK, "application/vnd.apple.mpegurl", body
        )

    private fun bytes(payload: ByteArray): Response =
        NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK, "video/mp2t",
            ByteArrayInputStream(payload), payload.size.toLong()
        )

    @Test
    fun `end-to-end selects best variant downloads segments and reaches remux`() = runBlocking {
        startServer()
        val progress = mutableListOf<HlsDownloadProgress>()
        val coordinator = HlsDownloadCoordinator(
            client = OkHttpClient(),
            requestHeaders = mapOf(
                "Referer" to "https://page.example.com/watch",
                "User-Agent" to "TestAgent/1.0"
            ),
            onProgress = { p -> synchronized(progress) { progress.add(p) } }
        )
        val result = coordinator.download(
            "http://127.0.0.1:$port/master.m3u8",
            outputDir = tempDir,
            fileName = "video1"
        )
        // On the JVM the remux step cannot run (no framework MediaMuxer), so the
        // result is the remux failure — but everything before it must have worked.
        assertFalse("remux should fail on JVM without framework classes", result.success)
        assertTrue(
            "unexpected reason: ${result.reason}",
            result.reason!!.contains("Remux failed") ||
                result.reason!!.contains("No video or audio tracks")
        )
        // Best variant (bandwidth=5000000) was chosen: its media playlist and
        // segments were fetched; the low-bandwidth variant never was.
        assertTrue(servedPaths.containsKey("/high/media.m3u8"))
        assertTrue(servedPaths.containsKey("/high/seg1.ts"))
        assertTrue(servedPaths.containsKey("/high/seg2.ts"))
        assertFalse(servedPaths.containsKey("/low/media.m3u8"))
        // Page headers were forwarded to segment fetches.
        assertEquals("TestAgent/1.0", seenHeaders["user-agent"])
        assertEquals("https://page.example.com/watch", seenHeaders["referer"])
        // Stage progression: ANALYZING → DOWNLOADING → REMUXING.
        val statuses = synchronized(progress) { progress.map { it.status } }
        assertTrue(statuses.contains(HlsDownloadStatus.ANALYZING))
        assertTrue(statuses.contains(HlsDownloadStatus.DOWNLOADING))
        assertTrue(statuses.contains(HlsDownloadStatus.REMUXING))
        // Both segments downloaded before remux.
        val downloading = synchronized(progress) {
            progress.filter { it.status == HlsDownloadStatus.DOWNLOADING }
        }
        assertTrue(downloading.any { it.completedSegments == 2 && it.totalSegments == 2 })
    }

    @Test
    fun `media playlist url is used directly without master parsing`() = runBlocking {
        startServer()
        val coordinator = HlsDownloadCoordinator(client = OkHttpClient())
        val result = coordinator.download(
            "http://127.0.0.1:$port/media.m3u8",
            outputDir = tempDir,
            fileName = "video2"
        )
        assertFalse(result.success)
        assertTrue(
            "unexpected reason: ${result.reason}",
            result.reason!!.contains("Remux failed") ||
                result.reason!!.contains("No video or audio tracks")
        )
        // Media playlist fetched directly; no master involved.
        assertTrue(servedPaths.containsKey("/media.m3u8"))
        assertFalse(servedPaths.containsKey("/master.m3u8"))
    }

    @Test
    fun `unreachable manifest reports failure with reason`() = runBlocking {
        // No server started — connection refused.
        val coordinator = HlsDownloadCoordinator(client = OkHttpClient())
        val result = coordinator.download(
            "http://127.0.0.1:9/none/master.m3u8",
            outputDir = tempDir,
            fileName = "video3"
        )
        assertFalse(result.success)
        assertTrue(result.reason!!.contains("Failed to fetch playlist"))
    }

    @Test
    fun `encrypted stream rejected before any segment fetch`() = runBlocking {
        startServer()
        handler = { _: IHTTPSession ->
            text(
                """
                #EXTM3U
                #EXT-X-TARGETDURATION:10
                #EXT-X-KEY:METHOD=AES-128,URI="https://cdn.example.com/key.bin"
                #EXTINF:9.0,
                seg1.ts
                #EXT-X-ENDLIST
                """.trimIndent()
            )
        }
        val coordinator = HlsDownloadCoordinator(client = OkHttpClient())
        val result = coordinator.download(
            "http://127.0.0.1:$port/enc.m3u8", tempDir, "video4"
        )
        assertFalse(result.success)
        assertTrue(result.reason!!.contains("encrypted"))
        // Only the manifest was fetched — no segments attempted.
        assertEquals(1, servedPaths.values.sum())
    }
}
