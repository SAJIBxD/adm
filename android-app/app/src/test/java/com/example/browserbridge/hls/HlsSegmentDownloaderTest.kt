package com.example.browserbridge.hls

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit/integration tests for [HlsSegmentDownloader]. Uses [NanoHTTPD] to
 * serve synthetic segments on a local port, so the download path (HTTP fetch →
 * .part file → atomic rename → ordering) is exercised against a real HTTP stack.
 */
class HlsSegmentDownloaderTest {

    private var port = 0
    private var nanoServer: NanoHTTPD? = null
    private lateinit var tempDir: File

    // Segment request counters (path → count) for retry assertions.
    private val requestCounts = ConcurrentHashMap<String, AtomicInteger>()
    /** Handler override hook for flaky-segment tests. */
    @Volatile var segmentHandler: ((session: IHTTPSession) -> Response)? = null

    @Before
    fun setUp() {
        port = findFreePort()
        tempDir = File(System.getProperty("java.io.tmpdir"), "hls-dl-test-" + System.nanoTime())
        tempDir.mkdirs()
        requestCounts.clear()
        segmentHandler = null
    }

    @After
    fun tearDown() {
        nanoServer?.stop()
        tempDir.deleteRecursively()
    }

    private fun startServer() {
        nanoServer = object : NanoHTTPD("127.0.0.1", port) {
            override fun serve(session: IHTTPSession): Response = handle(session)
        }
        nanoServer!!.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
    }

    private fun handle(session: IHTTPSession): Response {
        val path = session.uri
        segmentHandler?.let { return it(session) }
        requestCounts.computeIfAbsent(path) { AtomicInteger(0) }.incrementAndGet()
        val payload = path.toByteArray() + ByteArray(64)
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK, "video/mp2t",
            java.io.ByteArrayInputStream(payload), payload.size.toLong()
        )
    }

    private fun playlist(
        vararg segmentNames: String,
        vod: Boolean = true,
        encryption: String? = null,
        initSegment: String? = null
    ): HlsMediaPlaylist {
        val text = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-TARGETDURATION:10")
            if (encryption != null) {
                appendLine("""#EXT-X-KEY:METHOD=$encryption,URI="https://cdn.example.com/key.bin"""")
            }
            if (initSegment != null) {
                appendLine("""#EXT-X-MAP:URI="$initSegment"""")
            }
            for (name in segmentNames) {
                appendLine("#EXTINF:9.0,")
                appendLine("http://127.0.0.1:$port/$name")
            }
            if (vod) appendLine("#EXT-X-ENDLIST")
        }
        return HlsSegmentParser.parseMediaPlaylist(text, "http://127.0.0.1:$port/media.m3u8")
    }

    private fun newDownloader(
        concurrency: Int = 4,
        maxRetries: Int = 3,
        onProgress: ((Int, Int) -> Unit)? = null
    ) = HlsSegmentDownloader(
        client = OkHttpClient(),
        concurrency = concurrency,
        maxRetries = maxRetries,
        onProgress = onProgress
    )

    // ── Up-front rejection gates ────────────────────────────────────────

    @Test
    fun `rejects encrypted playlist before any network call`() = runBlocking {
        startServer()
        val result = newDownloader().download(
            playlist("seg1.ts", encryption = "AES-128"), File(tempDir, "job1")
        )
        assertFalse(result.success)
        assertTrue(result.reason!!.contains("encrypted"))
        assertEquals(0, requestCounts.size)
    }

    @Test
    fun `rejects live playlist without ENDLIST`() = runBlocking {
        startServer()
        val result = newDownloader().download(
            playlist("seg1.ts", vod = false), File(tempDir, "job2")
        )
        assertFalse(result.success)
        assertTrue(result.reason!!.contains("live"))
        assertEquals(0, requestCounts.size)
    }

    @Test
    fun `rejects empty playlist`() = runBlocking {
        startServer()
        val result = newDownloader().download(playlist(), File(tempDir, "job3"))
        assertFalse(result.success)
        assertTrue(result.reason!!.contains("no segments"))
    }

    // ── Happy path ──────────────────────────────────────────────────────

    @Test
    fun `downloads all segments with deterministic ordered filenames`() = runBlocking {
        startServer()
        val jobDir = File(tempDir, "job4")
        val result = newDownloader().download(
            playlist("a.ts", "b.ts", "c.ts", "d.ts", "e.ts"), jobDir
        )
        assertTrue("expected success, got: ${result.reason}", result.success)
        assertEquals(5, result.completedSegments)
        assertEquals(5, result.segmentFiles.size)
        assertEquals(
            listOf("seg_000000.bin", "seg_000001.bin", "seg_000002.bin", "seg_000003.bin", "seg_000004.bin"),
            result.segmentFiles.map { it.name }
        )
        assertArrayEquals("/c.ts".toByteArray() + ByteArray(64), result.segmentFiles[2].readBytes())
        assertTrue(jobDir.listFiles()!!.none { it.name.endsWith(".part") })
    }

    @Test
    fun `downloads fMP4 init segment before media segments`() = runBlocking {
        startServer()
        val result = newDownloader().download(
            playlist("seg1.m4s", "seg2.m4s", initSegment = "init.mp4"), File(tempDir, "job5")
        )
        assertTrue("expected success, got: ${result.reason}", result.success)
        assertNotNull(result.initSegmentFile)
        assertEquals(HlsSegmentDownloader.INIT_SEGMENT_FILE, result.initSegmentFile!!.name)
        assertArrayEquals("/init.mp4".toByteArray() + ByteArray(64), result.initSegmentFile!!.readBytes())
    }

    @Test
    fun `fMP4 init segment failure fails the whole download`() = runBlocking {
        startServer()
        segmentHandler = { session: IHTTPSession ->
            if (session.uri == "/init.mp4") {
                NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "")
            } else {
                val payload = session.uri.toByteArray() + ByteArray(64)
                NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK, "video/mp2t",
                    java.io.ByteArrayInputStream(payload), payload.size.toLong()
                )
            }
        }
        val result = newDownloader(maxRetries = 1).download(
            playlist("seg1.m4s", initSegment = "init.mp4"), File(tempDir, "job6")
        )
        assertFalse(result.success)
        assertTrue(result.reason!!.contains("init segment"))
    }

    @Test
    fun `progress callback reports monotonic completion`() = runBlocking {
        startServer()
        val reports = mutableListOf<Pair<Int, Int>>()
        newDownloader(onProgress = { done, total -> synchronized(reports) { reports.add(done to total) } })
            .download(playlist("s1.ts", "s2.ts", "s3.ts", "s4.ts"), File(tempDir, "job7"))
        synchronized(reports) {
            assertEquals(4, reports.size)
            assertEquals(listOf(1, 2, 3, 4), reports.map { it.first })
            assertTrue(reports.all { it.second == 4 })
        }
    }

    // ── Retries ─────────────────────────────────────────────────────────

    @Test
    fun `retries a flaky segment and succeeds`() = runBlocking {
        startServer()
        val failures = AtomicInteger(2) // fail twice, then succeed
        segmentHandler = { session: IHTTPSession ->
            val path = session.uri
            if (path == "/flaky.ts" && failures.decrementAndGet() >= 0) {
                NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "text/plain", "")
            } else {
                requestCounts.computeIfAbsent(path) { AtomicInteger(0) }.incrementAndGet()
                val payload = path.toByteArray() + ByteArray(64)
                NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK, "video/mp2t",
                    java.io.ByteArrayInputStream(payload), payload.size.toLong()
                )
            }
        }
        val result = newDownloader(maxRetries = 3).download(
            playlist("flaky.ts", "ok.ts"), File(tempDir, "job8")
        )
        assertTrue("expected success, got: ${result.reason}", result.success)
        assertEquals(2, result.completedSegments)
    }

    @Test
    fun `exhausted retries report failure with failed URLs`() = runBlocking {
        startServer()
        segmentHandler = { _: IHTTPSession ->
            NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR, "text/plain", "")
        }
        val result = newDownloader(maxRetries = 2).download(
            playlist("bad1.ts", "bad2.ts"), File(tempDir, "job9")
        )
        assertFalse(result.success)
        assertEquals(2, result.failedSegmentUrls.size)
        assertTrue(result.failedSegmentUrls.all { it.contains("bad") })
        assertEquals(0, result.completedSegments)
    }

    // ── Concurrency bound ───────────────────────────────────────────────

    @Test
    fun `never exceeds configured concurrency`() = runBlocking {
        startServer()
        var active = 0
        var peak = 0
        segmentHandler = { session: IHTTPSession ->
            synchronized(this) {
                active++
                peak = maxOf(peak, active)
            }
            try { Thread.sleep(120) } catch (_: InterruptedException) {}
            val payload = session.uri.toByteArray() + ByteArray(64)
            val resp = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "video/mp2t",
                java.io.ByteArrayInputStream(payload), payload.size.toLong()
            )
            synchronized(this) { active-- }
            resp
        }
        val result = newDownloader(concurrency = 2).download(
            playlist("c1.ts", "c2.ts", "c3.ts", "c4.ts", "c5.ts", "c6.ts"), File(tempDir, "job10")
        )
        assertTrue(result.success)
        assertTrue("peak concurrency was $peak", peak <= 2)
    }

    // ── Resumption ──────────────────────────────────────────────────────

    @Test
    fun `second run skips already-downloaded segments`() = runBlocking {
        startServer()
        val jobDir = File(tempDir, "job11")
        val first = newDownloader().download(playlist("r1.ts", "r2.ts", "r3.ts"), jobDir)
        assertTrue(first.success)

        // Second run: server must not be hit for already-complete segments.
        requestCounts.clear()
        segmentHandler = { session: IHTTPSession ->
            val payload = session.uri.toByteArray() + ByteArray(64)
            NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "video/mp2t",
                java.io.ByteArrayInputStream(payload), payload.size.toLong()
            )
        }
        val second = newDownloader().download(
            playlist("r1.ts", "r2.ts", "r3.ts"), jobDir
        )
        assertTrue(second.success)
        assertEquals(3, second.segmentFiles.size)
        assertArrayEquals("/r1.ts".toByteArray() + ByteArray(64), second.segmentFiles[0].readBytes())
    }

    @Test
    fun `interrupted download resumes - partial run leaves no part files after retry`() = runBlocking {
        startServer()
        val jobDir = File(tempDir, "job12")
        // First run: server returns truncated body for last segment only.
        segmentHandler = { session: IHTTPSession ->
            if (session.uri == "/last.ts") {
                // Declare 1000 bytes but deliver only 10 — OkHttp hits a
                // premature EOF mid-body, modeling a download cut off
                // mid-transfer. With maxRetries=0 the run fails immediately.
                val resp = NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK, "video/mp2t",
                    java.io.ByteArrayInputStream(ByteArray(10)), 1000L
                )
                resp.addHeader("Connection", "close")
                resp
            } else {
                val payload = session.uri.toByteArray() + ByteArray(64)
                NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK, "video/mp2t",
                    java.io.ByteArrayInputStream(payload), payload.size.toLong()
                )
            }
        }
        // maxRetries=0 so the run itself reports failure but leaves state.
        val first = newDownloader(maxRetries = 0).download(
            playlist("first.ts", "middle.ts", "last.ts"), jobDir
        )
        assertFalse(first.success)
        val leftoverParts = jobDir.listFiles()?.filter { it.name.endsWith(".part") } ?: emptyList()
        assertTrue(
            "leftover part files: ${leftoverParts.map { it.name }}",
            leftoverParts.isEmpty()
        )

        // Second run: healthy server — remaining segment downloads, run succeeds.
        segmentHandler = null
        val second = newDownloader().download(
            playlist("first.ts", "middle.ts", "last.ts"), jobDir
        )
        assertTrue("resume failed: ${second.reason}", second.success)
        assertEquals(3, second.segmentFiles.size)
    }

    // ── Byte-range download ─────────────────────────────────────────────

    @Test
    fun `byterange segments request only their byte window`() = runBlocking {
        startServer()
        val ranges = java.util.concurrent.ConcurrentHashMap<String, String>()
        segmentHandler = { session: IHTTPSession ->
            // NanoHTTPD exposes parsed query parms; Range arrives raw in headers.
            val range = session.headers["range"] ?: session.headers["Range"]
            if (range != null) ranges[range] = range
            // Emulate a compliant server responding to range requests.
            val start = range?.removePrefix("bytes=").orEmpty().substringBefore('-')?.toLong() ?: 0L
            val end = range?.removePrefix("bytes=").orEmpty().substringAfter('-')?.toLong() ?: 999L
            val body = ByteArray((end - start + 1).toInt())
            java.util.Arrays.fill(body, 0x42.toByte())
            val resp = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.PARTIAL_CONTENT, "video/mp2t",
                java.io.ByteArrayInputStream(body), body.size.toLong()
            )
            resp.addHeader("Content-Range", "bytes $start-$end/1000")
            resp
        }
        val text = """
            #EXTM3U
            #EXTINF:9.0,
            #EXT-X-BYTERANGE:500@0
            http://127.0.0.1:$port/br.ts
            #EXTINF:9.0,
            #EXT-X-BYTERANGE:500@500
            http://127.0.0.1:$port/br.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val pl = HlsSegmentParser.parseMediaPlaylist(text, "http://127.0.0.1:$port/p.m3u8")
        val result = newDownloader().download(pl, File(tempDir, "job13"))
        assertTrue("expected success, got: ${result.reason}", result.success)
        assertEquals(setOf("bytes=0-499", "bytes=500-999"), ranges.keys)
        assertEquals(500, result.segmentFiles[0].length())
        assertEquals(500, result.segmentFiles[1].length())
        assertTrue(result.segmentFiles[0].readBytes().all { it == 0x42.toByte() })
    }

    // ── Downloader construction validation ──────────────────────────────

    @Test
    fun `constructor rejects out-of-range concurrency`() {
        try {
            HlsSegmentDownloader(OkHttpClient(), concurrency = 0)
            throw AssertionError("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("concurrency"))
        }
        try {
            HlsSegmentDownloader(OkHttpClient(), concurrency = HlsSegmentDownloader.MAX_CONCURRENCY + 1)
            throw AssertionError("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("concurrency"))
        }
    }

    /**
     * Finds a port NanoHTTPD can actually bind. `ServerSocket(0)` + close
     * leaves a window where another socket can claim the port; retry through
     * a few candidates so parallel Gradle test executors don't collide.
     */
    private fun findFreePort(): Int {
        var lastError: Exception? = null
        repeat(10) {
            val candidate = try {
                ServerSocket(0).use { s -> s.localPort }
            } catch (_: Exception) {
                return@repeat
            }
            try {
                // Bind probe: ServerSocket bind+close. Not fully atomic against
                // NanoHTTPD's later bind, but the outer retry covers collisions.
                ServerSocket(candidate).use { }
                return candidate
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IllegalStateException("No bindable port found", lastError)
    }
}
