package com.example.browserbridge.http

import com.example.browserbridge.DownloadJobController
import com.example.browserbridge.DownloadManager
import com.example.browserbridge.HttpServer
import com.example.browserbridge.database.DownloadJobEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import android.content.Context
import org.json.JSONObject

/**
 * Integration tests for [HttpServer] using a minimal in-memory Context stub.
 * All tests run on the JVM without the Android framework.
 */
class HttpServerTest {

    private var port = 0
    private lateinit var server: HttpServer
    private lateinit var fakeJobs: FakeDownloadJobController

    @Before
    fun setUp() {
        port = findFreePort()
        fakeJobs = FakeDownloadJobController()
        server = HttpServer(TestContext(), port, downloadManager = fakeJobs)
        server.start()
    }

    @After
    fun tearDown() {
        if (::server.isInitialized && server.isRunning) {
            try { server.stop(); Thread.sleep(300) } catch (_: Exception) {}
        }
    }

    // ── OPTIONS preflight ──────────────────────────────────────────────

    @Test
    fun `OPTIONS returns CORS headers`() {
        val (_, code, headers) = sendOptions("http://127.0.0.1:$port/bootstrap")
        assertEquals(200, code)
        assertTrue(headers.containsKey("access-control-allow-origin"))
        assertTrue(headers.keys.any { it == "access-control-allow-methods" })
        assertTrue(headers.keys.any { it == "access-control-allow-headers" })
    }

    @Test
    fun `OPTIONS on each known endpoint returns 200`() {
        for (ep in listOf("/bootstrap", "/pair/init", "/pair", "/message", "/health", "/status")) {
            val (_, code, _) = sendOptions("http://127.0.0.1:$port$ep")
            assertEquals("endpoint $ep", 200, code)
        }
    }

    // ── Bootstrap ──────────────────────────────────────────────────────

    @Test
    fun `bootstrap returns nonce with valid extension origin`() {
        val body = fetchGet("http://127.0.0.1:$port/bootstrap", mapOf("origin" to "moz-extension://test"))
        val obj = JSONObject(body)
        assertEquals("ok", obj.getString("status"))
        assertNotNull(obj.getString("pairingNonce"))
    }

    @Test
    fun `bootstrap rejects non-extension origin`() {
        val (_, code, _) = fetchGetWithCode("http://127.0.0.1:$port/bootstrap", mapOf("origin" to "https://evil.com"))
        assertEquals(403, code)
    }

    @Test
    fun `bootstrap accepts chrome-extension origin`() {
        val body = fetchGet("http://127.0.0.1:$port/bootstrap", mapOf("origin" to "chrome-extension://abc"))
        val obj = JSONObject(body)
        assertTrue(obj.optBoolean("success") || obj.has("pairingNonce"))
    }

    // ── Auth guard ─────────────────────────────────────────────────────

    @Test
    fun `status without auth returns 401`() {
        val (_, code, _) = fetchGetWithCode("http://127.0.0.1:$port/status")
        assertEquals(401, code)
    }

    @Test
    fun `status with wrong token returns 401`() {
        val (_, code, _) = fetchGetWithCode("http://127.0.0.1:$port/status", authToken = "wrong-token")
        assertEquals(401, code)
    }

    @Test
    fun `message POST without auth returns 401`() {
        val (_, code, _) = fetchPostWithCode(
            "http://127.0.0.1:$port/message",
            """{"id":"t1","type":"ping"}""",
            authToken = null
        )
        assertEquals(401, code)
    }

    @Test
    fun `message POST with invalid JSON returns 400`() {
        val (_, code, _) = fetchPostWithCode(
            "http://127.0.0.1:$port/message",
            """not-json""",
            authToken = "dummy"
        )
        assertEquals(400, code)
    }

    @Test
    fun `message POST missing id returns 400`() {
        // Server validates auth before request shape (correct: no info leak to
        // unauthenticated callers), so a real credential is required to reach the
        // missing-id check.
        val cred = doPairingFlow()
        val (_, code, _) = fetchPostWithCode(
            "http://127.0.0.1:$port/message",
            """{"type":"ping"}""",
            authToken = cred
        )
        assertEquals(400, code)
    }

    // ── Pairing end-to-end ─────────────────────────────────────────────

    @Test
    fun `full pairing flow bootstrap-init-approve-pair succeeds`() {
        // 1. Bootstrap
        val bootstrapBody = fetchGet("http://127.0.0.1:$port/bootstrap", mapOf("origin" to "moz-extension://test"))
        val nonce = JSONObject(bootstrapBody).getString("pairingNonce")

        // 2. Pair init — nonce goes PENDING_APPROVAL, notification callback fires
        fetchPost(
            "http://127.0.0.1:$port/pair/init",
            """{"clientNonce":"$nonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test")
        )
        assertEquals(nonce, server.pairingManager.getPendingNonce())

        // 3. Explicit user approval (notification button)
        assertTrue(server.approvePairingNonce(nonce))

        // 4. Pair (consume → get credential)
        val pairBody = fetchPost(
            "http://127.0.0.1:$port/pair",
            """{"clientNonce":"$nonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test")
        )
        val pairObj = JSONObject(pairBody)
        assertTrue(pairObj.getBoolean("success"))
        val cred = pairObj.getString("credential")
        assertNotNull(cred)

        // 5. Use credential
        val statusBody = fetchGet("http://127.0.0.1:$port/status", authToken = cred)
        assertTrue(statusBody.contains("\"running\":true"))
    }

    @Test
    fun `pair with unapproved nonce returns 401`() {
        val (_, code, _) = fetchPostWithCode(
            "http://127.0.0.1:$port/pair",
            """{"clientNonce":"nonexistent-nonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test")
        )
        assertEquals(401, code)
    }

    // ── Regression: /pair/init must never auto-approve (Phase 1a) ──────

    @Test
    fun `pair init does not auto-approve - pair before approval returns 401`() {
        val bootstrapBody = fetchGet("http://127.0.0.1:$port/bootstrap", mapOf("origin" to "moz-extension://test"))
        val nonce = JSONObject(bootstrapBody).getString("pairingNonce")

        fetchPost("http://127.0.0.1:$port/pair/init", """{"clientNonce":"$nonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test"))

        // Nonce is pending but NOT approved — /pair must fail without user action.
        assertEquals(nonce, server.pairingManager.getPendingNonce())
        val (_, code, _) = fetchPostWithCode(
            "http://127.0.0.1:$port/pair",
            """{"clientNonce":"$nonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test")
        )
        assertEquals(401, code)
    }

    @Test
    fun `pair init fires pairing-request callback with pending nonce`() {
        val requested = java.util.Collections.synchronizedList(mutableListOf<String>())
        server.stop()
        port = findFreePort()
        server = HttpServer(TestContext(), port, onPairingRequested = { requested.add(it) },
            downloadManager = FakeDownloadJobController())
        server.start()

        val bootstrapBody = fetchGet("http://127.0.0.1:$port/bootstrap", mapOf("origin" to "moz-extension://test"))
        val nonce = JSONObject(bootstrapBody).getString("pairingNonce")

        fetchPost("http://127.0.0.1:$port/pair/init", """{"clientNonce":"$nonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test"))

        // The notification path is the ONLY approval path — it must be invoked.
        synchronized(requested) {
            assertEquals(listOf(nonce), requested.toList())
        }
    }

    @Test
    fun `adoptClientNonce adopts unknown client nonce but keeps it pending`() {
        // Simulates app restart: client kept its old nonce, server has none pending.
        server.clearPairingState()
        val staleClientNonce = "stale-client-nonce-after-restart"

        fetchPost("http://127.0.0.1:$port/pair/init", """{"clientNonce":"$staleClientNonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test"))

        // Adopted, pending — but pairing still requires explicit approval.
        assertEquals(staleClientNonce, server.pairingManager.getPendingNonce())
        val (_, code, _) = fetchPostWithCode(
            "http://127.0.0.1:$port/pair",
            """{"clientNonce":"$staleClientNonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test")
        )
        assertEquals(401, code)

        // Explicit approval unlocks pairing.
        assertTrue(server.approvePairingNonce(staleClientNonce))
        val pairBody = fetchPost(
            "http://127.0.0.1:$port/pair",
            """{"clientNonce":"$staleClientNonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test")
        )
        assertTrue(JSONObject(pairBody).getBoolean("success"))
    }

    @Test
    fun `rejected nonce returns 401 and approval after reject fails`() {
        val bootstrapBody = fetchGet("http://127.0.0.1:$port/bootstrap", mapOf("origin" to "moz-extension://test"))
        val nonce = JSONObject(bootstrapBody).getString("pairingNonce")
        fetchPost("http://127.0.0.1:$port/pair/init", """{"clientNonce":"$nonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test"))

        // User taps Reject
        server.rejectPairingNonce()

        val (_, code, _) = fetchPostWithCode(
            "http://127.0.0.1:$port/pair",
            """{"clientNonce":"$nonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test")
        )
        assertEquals(401, code)
        // Reject consumed the pending state — late approval cannot resurrect it.
        assertFalse(server.approvePairingNonce(nonce))
    }

    @Test
    fun `pair with consumed nonce returns 401 on reuse`() {
        val bootstrapBody = fetchGet("http://127.0.0.1:$port/bootstrap", mapOf("origin" to "moz-extension://test"))
        val nonce = JSONObject(bootstrapBody).getString("pairingNonce")
        fetchPost("http://127.0.0.1:$port/pair/init", """{"clientNonce":"$nonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test"))
        server.approvePairingNonce(nonce)
        fetchPost("http://127.0.0.1:$port/pair", """{"clientNonce":"$nonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test"))
        // reuse fails
        val (_, code, _) = fetchPostWithCode(
            "http://127.0.0.1:$port/pair",
            """{"clientNonce":"$nonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test")
        )
        assertEquals(401, code)
    }

    // ── analyze_hls submission ─────────────────────────────────────────

    @Test
    fun `analyze_hls POST returns 202`() {
        val cred = doPairingFlow()
        val body = """{"id":"test-hls-1","type":"analyze_hls","payload":{"url":"http://example.com/stream.m3u8"}}"""
        val (_, respCode, _) = fetchPostWithCode("http://127.0.0.1:$port/message", body, authToken = cred)
        assertEquals(202, respCode)
    }

    @Test
    fun `analyze_hls rejects ftp URL scheme`() {
        val cred = doPairingFlow()
        val body = """{"id":"bad","type":"analyze_hls","payload":{"url":"ftp://bad.url/m.m3u8"}}"""
        val (_, respCode, _) = fetchPostWithCode("http://127.0.0.1:$port/message", body, authToken = cred)
        assertEquals(400, respCode)
    }

    @Test
    fun `analyze_hls missing payload returns 400`() {
        val cred = doPairingFlow()
        val body = """{"id":"no-payload","type":"analyze_hls"}"""
        val (_, respCode, _) = fetchPostWithCode("http://127.0.0.1:$port/message", body, authToken = cred)
        assertEquals(400, respCode)
    }

    // ── download_hls submission (Phase 3) ──────────────────────────────

    @Test
    fun `download_hls POST returns 202 with job id and file name`() {
        val cred = doPairingFlow()
        val body = """{"id":"dl-1","type":"download_hls","payload":{"url":"http://example.com/stream.m3u8","pageUrl":"http://example.com/page"}}"""
        val (_, respCode, _) = fetchPostWithCode("http://127.0.0.1:$port/message", body, authToken = cred)
        assertEquals(202, respCode)
        assertEquals(1, fakeJobs.enqueued.size)
        val req = fakeJobs.enqueued.single()
        assertEquals("http://example.com/stream.m3u8", req.first)
        assertEquals("http://example.com/page", req.second)
    }

    @Test
    fun `download_hls missing payload returns 400`() {
        val cred = doPairingFlow()
        val body = """{"id":"dl-no-payload","type":"download_hls"}"""
        val (_, respCode, _) = fetchPostWithCode("http://127.0.0.1:$port/message", body, authToken = cred)
        assertEquals(400, respCode)
        assertEquals(0, fakeJobs.enqueued.size)
    }

    @Test
    fun `download_hls missing url returns 400`() {
        val cred = doPairingFlow()
        val body = """{"id":"dl-no-url","type":"download_hls","payload":{"pageUrl":"http://example.com"}}"""
        val (_, respCode, _) = fetchPostWithCode("http://127.0.0.1:$port/message", body, authToken = cred)
        assertEquals(400, respCode)
        assertEquals(0, fakeJobs.enqueued.size)
    }

    @Test
    fun `download_hls rejects ftp URL scheme`() {
        val cred = doPairingFlow()
        val body = """{"id":"dl-bad","type":"download_hls","payload":{"url":"ftp://bad.url/m.m3u8"}}"""
        val (_, respCode, _) = fetchPostWithCode("http://127.0.0.1:$port/message", body, authToken = cred)
        assertEquals(400, respCode)
        assertEquals(0, fakeJobs.enqueued.size)
    }

    @Test
    fun `download_hls duplicate returns 409`() {
        val cred = doPairingFlow()
        fakeJobs.forceDuplicate = true
        val body = """{"id":"dl-dup","type":"download_hls","payload":{"url":"http://example.com/stream.m3u8"}}"""
        val (respBody, respCode, _) = fetchPostWithCode("http://127.0.0.1:$port/message", body, authToken = cred)
        assertEquals(409, respCode)
        val obj = JSONObject(respBody)
        assertEquals("hls_download_duplicate", obj.getString("type"))
    }

    @Test
    fun `download_hls returns 503 when the queue is saturated`() {
        val cred = doPairingFlow()
        fakeJobs.activeCountOverride = DownloadJobController.MAX_ACTIVE_DOWNLOADS
        val body = """{"id":"dl-full","type":"download_hls","payload":{"url":"http://example.com/stream.m3u8"}}"""
        val (respBody, respCode, _) = fetchPostWithCode("http://127.0.0.1:$port/message", body, authToken = cred)
        assertEquals(503, respCode)
        assertEquals(0, fakeJobs.enqueued.size)
        assertTrue(JSONObject(respBody).getString("message").contains("full"))
    }

    @Test
    fun `download_hls drops disallowed headers and forwards allowlisted ones`() {
        val cred = doPairingFlow()
        val payload = mapOf(
            "url" to "http://example.com/stream.m3u8",
            "headers" to mapOf(
                "user-agent" to "Mozilla/5.0 Test",
                "referer" to "http://example.com/page",
                "cookie" to "session=should-not-pass",
                "authorization" to "Bearer should-not-pass"
            )
        )
        val payloadJson = JSONObject(payload as Map<*, *>).toString()
        val body = """{"id":"dl-hdr","type":"download_hls","payload":$payloadJson}"""
        val (_, respCode, _) = fetchPostWithCode("http://127.0.0.1:$port/message", body, authToken = cred)
        assertEquals(202, respCode)
        val headers = fakeJobs.enqueued.single().third
        assertEquals("Mozilla/5.0 Test", headers["user-agent"])
        assertEquals("http://example.com/page", headers["referer"])
        assertFalse(headers.containsKey("cookie"))
        assertFalse(headers.containsKey("authorization"))
    }

    @Test
    fun `download_hls without auth returns 401 and never enqueues`() {
        val body = """{"id":"dl-unauth","type":"download_hls","payload":{"url":"http://example.com/stream.m3u8"}}"""
        val (_, respCode, _) = fetchPostWithCode("http://127.0.0.1:$port/message", body, authToken = null)
        assertEquals(401, respCode)
        assertEquals(0, fakeJobs.enqueued.size)
    }

    @Test
    fun `status projects downloadJobs array from the controller`() {
        val cred = doPairingFlow()
        fakeJobs.emit(listOf(
            DownloadJobEntity(
                id = "job-1", streamUrl = "http://example.com/s.m3u8", pageUrl = "http://example.com/",
                fileName = "hls_abc", status = DownloadManager.STATUS_RUNNING, phase = "DOWNLOADING",
                completedSegments = 3, totalSegments = 10, createdAt = 1L, updatedAt = 2L
            )
        ))
        val statusBody = fetchGet("http://127.0.0.1:$port/status", authToken = cred)
        val obj = JSONObject(statusBody)
        assertTrue(obj.has("downloadJobs"))
        val job = obj.getJSONArray("downloadJobs").getJSONObject(0)
        assertEquals("job-1", job.getString("id"))
        assertEquals("RUNNING", job.getString("status"))
        assertEquals(3, job.getInt("completedSegments"))
        assertEquals(10, job.getInt("totalSegments"))
    }

    // ── Expiry / state management ───────────────────────────────────────

    @Test
    fun `invalidateNonce prevents pairing`() {
        server.invalidatePairingNonce()
        val bootstrapBody = fetchGet("http://127.0.0.1:$port/bootstrap", mapOf("origin" to "moz-extension://test"))
        val nonce = JSONObject(bootstrapBody).getString("pairingNonce")
        val (_, code, _) = fetchPostWithCode(
            "http://127.0.0.1:$port/pair",
            """{"clientNonce":"$nonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test")
        )
        assertEquals(401, code)
    }

    @Test
    fun `clearPairingState gives new nonce after bootstrap`() {
        val bootstrapBody = fetchGet("http://127.0.0.1:$port/bootstrap", mapOf("origin" to "moz-extension://test"))
        val nonce1 = JSONObject(bootstrapBody).getString("pairingNonce")
        server.clearPairingState()
        val nextBody = fetchGet("http://127.0.0.1:$port/bootstrap", mapOf("origin" to "moz-extension://test"))
        val nonce2 = JSONObject(nextBody).getString("pairingNonce")
        assertNotEquals(nonce1, nonce2)
    }

    // ── Helpers ─────────────────────────────────────────────────────────

    private fun doPairingFlow(): String {
        val b = fetchGet("http://127.0.0.1:$port/bootstrap", mapOf("origin" to "moz-extension://test"))
        val nonce = JSONObject(b).getString("pairingNonce")
        fetchPost("http://127.0.0.1:$port/pair/init", """{"clientNonce":"$nonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test"))
        // Explicit user approval — /pair/init no longer auto-approves (Phase 1a fix).
        assertTrue("server.approvePairingNonce must accept a pending nonce", server.approvePairingNonce(nonce))
        val p = fetchPost("http://127.0.0.1:$port/pair", """{"clientNonce":"$nonce"}""",
            extraHeaders = mapOf("origin" to "moz-extension://test"))
        return JSONObject(p).getString("credential")
    }

    private fun findFreePort(): Int {
        try {
            val s = java.net.ServerSocket(0)
            val p = s.localPort; s.close(); return p
        } catch (_: Exception) { return 18765 }
    }

    private fun fetchGet(url: String, extraHeaders: Map<String, String> = emptyMap(), authToken: String? = null): String =
        fetchGetWithCode(url, extraHeaders, authToken).first

    private fun fetchGetWithCode(url: String, extraHeaders: Map<String, String> = emptyMap(), authToken: String? = null): Triple<String, Int, Map<String, String>> {
        val conn = openConn(url, "GET", null, extraHeaders, authToken)
        val code = conn.responseCode
        val stream = if (code >= 400) conn.errorStream else conn.inputStream
        // errorStream may be null for body-less error responses; don't fall back to
        // inputStream — getInputStream() throws for 4xx/5xx codes.
        val body = stream?.bufferedReader(Charsets.UTF_8)?.readText() ?: ""
        val hdrs = mutableMapOf<String, String>()
        (1..100).forEach { i ->
            val k = conn.getHeaderFieldKey(i); val v = conn.getHeaderField(i)
            if (k != null) hdrs[k.lowercase()] = v ?: ""
        }
        conn.disconnect()
        return Triple(body, code, hdrs)
    }

    private fun fetchPost(url: String, body: String, extraHeaders: Map<String, String> = emptyMap(), authToken: String? = null): String =
        fetchPostWithCode(url, body, extraHeaders, authToken).first

    private fun fetchPostWithCode(url: String, body: String, extraHeaders: Map<String, String> = emptyMap(), authToken: String? = null): Triple<String, Int, Map<String, String>> {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val conn = openConn(url, "POST", bytes, extraHeaders, authToken)
        val code = conn.responseCode
        val stream = if (code >= 400) conn.errorStream else conn.inputStream
        val responseBody = stream?.bufferedReader(Charsets.UTF_8)?.readText() ?: ""
        val hdrs = mutableMapOf<String, String>()
        (1..100).forEach { i ->
            val k = conn.getHeaderFieldKey(i); val v = conn.getHeaderField(i)
            if (k != null) hdrs[k.lowercase()] = v ?: ""
        }
        conn.disconnect()
        return Triple(responseBody, code, hdrs)
    }

    private fun sendOptions(url: String): Triple<String, Int, Map<String, String>> {
        val conn = openConn(url, "OPTIONS", null, emptyMap(), null)
        val code = conn.responseCode
        conn.disconnect()
        val hdrs = mutableMapOf<String, String>()
        (1..100).forEach { i ->
            val k = conn.getHeaderFieldKey(i); val v = conn.getHeaderField(i)
            if (k != null) hdrs[k.lowercase()] = v ?: ""
        }
        return Triple("", code, hdrs)
    }

    private fun openConn(
        urlString: String, method: String, bodyBytes: ByteArray?,
        extraHeaders: Map<String, String>, authToken: String?
    ): HttpURLConnection {
        val url = URL(urlString)
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.doOutput = (method == "POST" && bodyBytes != null)
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        // All headers MUST be set before writing the body — writing to outputStream
        // connects the socket, after which setRequestProperty throws.
        authToken?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
        extraHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        if (conn.doOutput) {
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Content-Length", bodyBytes!!.size.toString())
            conn.outputStream.write(bodyBytes)
            conn.outputStream.flush()
        }
        return conn
    }

    private fun assertNotEquals(a: Any?, b: Any?) {
        assertTrue("Expected $a ≠ $b", a != b)
    }
}

// ── Minimal Android Context stub ──────────────────────────────────────

private class TestContext : Context() {
    private val prefs = InMemoryPrefs()

    // The only two Context methods HttpServer actually calls:
    override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences = prefs
    override fun sendBroadcast(intent: android.content.Intent) {}
    override fun sendBroadcast(intent: android.content.Intent, perm: String?) {}

    // All remaining abstract members are unreachable from HttpServer — throw instead of stubbing.
    override fun getAssets(): android.content.res.AssetManager = throw java.lang.UnsupportedOperationException("stub")
    override fun getResources(): android.content.res.Resources = throw java.lang.UnsupportedOperationException("stub")
    override fun getPackageManager(): android.content.pm.PackageManager = throw java.lang.UnsupportedOperationException("stub")
    override fun getContentResolver(): android.content.ContentResolver = throw java.lang.UnsupportedOperationException("stub")
    override fun getMainLooper(): android.os.Looper = throw java.lang.UnsupportedOperationException("stub")
    override fun getApplicationContext(): android.content.Context = throw java.lang.UnsupportedOperationException("stub")
    override fun setTheme(p0: Int) { throw java.lang.UnsupportedOperationException("stub") }
    override fun getTheme(): android.content.res.Resources.Theme = throw java.lang.UnsupportedOperationException("stub")
    override fun getClassLoader(): java.lang.ClassLoader = throw java.lang.UnsupportedOperationException("stub")
    override fun getPackageName(): String = throw java.lang.UnsupportedOperationException("stub")
    override fun getApplicationInfo(): android.content.pm.ApplicationInfo = throw java.lang.UnsupportedOperationException("stub")
    override fun getPackageResourcePath(): String = throw java.lang.UnsupportedOperationException("stub")
    override fun getPackageCodePath(): String = throw java.lang.UnsupportedOperationException("stub")
    override fun moveSharedPreferencesFrom(p0: android.content.Context, p1: String): Boolean = throw java.lang.UnsupportedOperationException("stub")
    override fun deleteSharedPreferences(p0: String): Boolean = throw java.lang.UnsupportedOperationException("stub")
    override fun openFileInput(p0: String): java.io.FileInputStream = throw java.lang.UnsupportedOperationException("stub")
    override fun openFileOutput(p0: String, p1: Int): java.io.FileOutputStream = throw java.lang.UnsupportedOperationException("stub")
    override fun deleteFile(p0: String): Boolean = throw java.lang.UnsupportedOperationException("stub")
    override fun getFileStreamPath(p0: String): java.io.File = throw java.lang.UnsupportedOperationException("stub")
    override fun getDataDir(): java.io.File = throw java.lang.UnsupportedOperationException("stub")
    override fun getFilesDir(): java.io.File = throw java.lang.UnsupportedOperationException("stub")
    override fun getNoBackupFilesDir(): java.io.File = throw java.lang.UnsupportedOperationException("stub")
    override fun getExternalFilesDir(p0: String?): java.io.File? = throw java.lang.UnsupportedOperationException("stub")
    override fun getExternalFilesDirs(p0: String): Array<java.io.File> = throw java.lang.UnsupportedOperationException("stub")
    override fun getObbDir(): java.io.File = throw java.lang.UnsupportedOperationException("stub")
    override fun getObbDirs(): Array<java.io.File> = throw java.lang.UnsupportedOperationException("stub")
    override fun getCacheDir(): java.io.File = throw java.lang.UnsupportedOperationException("stub")
    override fun getCodeCacheDir(): java.io.File = throw java.lang.UnsupportedOperationException("stub")
    override fun getExternalCacheDir(): java.io.File? = throw java.lang.UnsupportedOperationException("stub")
    override fun getExternalCacheDirs(): Array<java.io.File> = throw java.lang.UnsupportedOperationException("stub")
    override fun getExternalMediaDirs(): Array<java.io.File> = throw java.lang.UnsupportedOperationException("stub")
    override fun fileList(): Array<String> = throw java.lang.UnsupportedOperationException("stub")
    override fun getDir(p0: String, p1: Int): java.io.File = throw java.lang.UnsupportedOperationException("stub")
    override fun openOrCreateDatabase(p0: String, p1: Int, p2: android.database.sqlite.SQLiteDatabase.CursorFactory): android.database.sqlite.SQLiteDatabase = throw java.lang.UnsupportedOperationException("stub")
    override fun openOrCreateDatabase(p0: String, p1: Int, p2: android.database.sqlite.SQLiteDatabase.CursorFactory, p3: android.database.DatabaseErrorHandler?): android.database.sqlite.SQLiteDatabase = throw java.lang.UnsupportedOperationException("stub")
    override fun moveDatabaseFrom(p0: android.content.Context, p1: String): Boolean = throw java.lang.UnsupportedOperationException("stub")
    override fun deleteDatabase(p0: String): Boolean = throw java.lang.UnsupportedOperationException("stub")
    override fun getDatabasePath(p0: String): java.io.File = throw java.lang.UnsupportedOperationException("stub")
    override fun databaseList(): Array<String> = throw java.lang.UnsupportedOperationException("stub")
    override fun getWallpaper(): android.graphics.drawable.Drawable = throw java.lang.UnsupportedOperationException("stub")
    override fun peekWallpaper(): android.graphics.drawable.Drawable = throw java.lang.UnsupportedOperationException("stub")
    override fun getWallpaperDesiredMinimumWidth(): Int = throw java.lang.UnsupportedOperationException("stub")
    override fun getWallpaperDesiredMinimumHeight(): Int = throw java.lang.UnsupportedOperationException("stub")
    override fun setWallpaper(p0: android.graphics.Bitmap) { throw java.lang.UnsupportedOperationException("stub") }
    override fun setWallpaper(p0: java.io.InputStream) { throw java.lang.UnsupportedOperationException("stub") }
    override fun clearWallpaper() { throw java.lang.UnsupportedOperationException("stub") }
    override fun startActivity(p0: android.content.Intent) { throw java.lang.UnsupportedOperationException("stub") }
    override fun startActivity(p0: android.content.Intent, p1: android.os.Bundle?) { throw java.lang.UnsupportedOperationException("stub") }
    override fun startActivities(p0: Array<android.content.Intent>) { throw java.lang.UnsupportedOperationException("stub") }
    override fun startActivities(p0: Array<android.content.Intent>, p1: android.os.Bundle) { throw java.lang.UnsupportedOperationException("stub") }
    override fun startIntentSender(p0: android.content.IntentSender, p1: android.content.Intent?, p2: Int, p3: Int, p4: Int) { throw java.lang.UnsupportedOperationException("stub") }
    override fun startIntentSender(p0: android.content.IntentSender, p1: android.content.Intent?, p2: Int, p3: Int, p4: Int, p5: android.os.Bundle?) { throw java.lang.UnsupportedOperationException("stub") }
    override fun sendOrderedBroadcast(p0: android.content.Intent, p1: String?) { throw java.lang.UnsupportedOperationException("stub") }
    override fun sendOrderedBroadcast(p0: android.content.Intent, p1: String?, p2: android.content.BroadcastReceiver?, p3: android.os.Handler?, p4: Int, p5: String?, p6: android.os.Bundle?) { throw java.lang.UnsupportedOperationException("stub") }
    override fun sendBroadcastAsUser(p0: android.content.Intent, p1: android.os.UserHandle) { throw java.lang.UnsupportedOperationException("stub") }
    override fun sendBroadcastAsUser(p0: android.content.Intent, p1: android.os.UserHandle, p2: String?) { throw java.lang.UnsupportedOperationException("stub") }
    override fun sendOrderedBroadcastAsUser(p0: android.content.Intent, p1: android.os.UserHandle, p2: String?, p3: android.content.BroadcastReceiver, p4: android.os.Handler?, p5: Int, p6: String?, p7: android.os.Bundle?) { throw java.lang.UnsupportedOperationException("stub") }
    override fun sendStickyBroadcast(p0: android.content.Intent) { throw java.lang.UnsupportedOperationException("stub") }
    override fun sendStickyOrderedBroadcast(p0: android.content.Intent, p1: android.content.BroadcastReceiver, p2: android.os.Handler?, p3: Int, p4: String?, p5: android.os.Bundle?) { throw java.lang.UnsupportedOperationException("stub") }
    override fun removeStickyBroadcast(p0: android.content.Intent) { throw java.lang.UnsupportedOperationException("stub") }
    override fun sendStickyBroadcastAsUser(p0: android.content.Intent, p1: android.os.UserHandle) { throw java.lang.UnsupportedOperationException("stub") }
    override fun sendStickyOrderedBroadcastAsUser(p0: android.content.Intent, p1: android.os.UserHandle, p2: android.content.BroadcastReceiver, p3: android.os.Handler?, p4: Int, p5: String?, p6: android.os.Bundle?) { throw java.lang.UnsupportedOperationException("stub") }
    override fun removeStickyBroadcastAsUser(p0: android.content.Intent, p1: android.os.UserHandle) { throw java.lang.UnsupportedOperationException("stub") }
    override fun registerReceiver(p0: android.content.BroadcastReceiver?, p1: android.content.IntentFilter): android.content.Intent? = throw java.lang.UnsupportedOperationException("stub")
    override fun registerReceiver(p0: android.content.BroadcastReceiver?, p1: android.content.IntentFilter, p2: Int): android.content.Intent? = throw java.lang.UnsupportedOperationException("stub")
    override fun registerReceiver(p0: android.content.BroadcastReceiver, p1: android.content.IntentFilter, p2: String?, p3: android.os.Handler?): android.content.Intent? = throw java.lang.UnsupportedOperationException("stub")
    override fun registerReceiver(p0: android.content.BroadcastReceiver, p1: android.content.IntentFilter, p2: String?, p3: android.os.Handler?, p4: Int): android.content.Intent? = throw java.lang.UnsupportedOperationException("stub")
    override fun unregisterReceiver(p0: android.content.BroadcastReceiver) { throw java.lang.UnsupportedOperationException("stub") }
    override fun startService(p0: android.content.Intent): android.content.ComponentName? = throw java.lang.UnsupportedOperationException("stub")
    override fun startForegroundService(p0: android.content.Intent): android.content.ComponentName? = throw java.lang.UnsupportedOperationException("stub")
    override fun stopService(p0: android.content.Intent): Boolean = throw java.lang.UnsupportedOperationException("stub")
    override fun bindService(p0: android.content.Intent, p1: android.content.ServiceConnection, p2: Int): Boolean = throw java.lang.UnsupportedOperationException("stub")
    override fun unbindService(p0: android.content.ServiceConnection) { throw java.lang.UnsupportedOperationException("stub") }
    override fun startInstrumentation(p0: android.content.ComponentName, p1: String?, p2: android.os.Bundle?): Boolean = throw java.lang.UnsupportedOperationException("stub")
    override fun getSystemService(p0: String): Any = throw java.lang.UnsupportedOperationException("stub")
    override fun getSystemServiceName(p0: Class<*>): String? = throw java.lang.UnsupportedOperationException("stub")
    override fun checkPermission(p0: String, p1: Int, p2: Int): Int = throw java.lang.UnsupportedOperationException("stub")
    override fun checkCallingPermission(p0: String): Int = throw java.lang.UnsupportedOperationException("stub")
    override fun checkCallingOrSelfPermission(p0: String): Int = throw java.lang.UnsupportedOperationException("stub")
    override fun checkSelfPermission(p0: String): Int = throw java.lang.UnsupportedOperationException("stub")
    override fun enforcePermission(p0: String, p1: Int, p2: Int, p3: String?) { throw java.lang.UnsupportedOperationException("stub") }
    override fun enforceCallingPermission(p0: String, p1: String?) { throw java.lang.UnsupportedOperationException("stub") }
    override fun enforceCallingOrSelfPermission(p0: String, p1: String?) { throw java.lang.UnsupportedOperationException("stub") }
    override fun grantUriPermission(p0: String, p1: android.net.Uri, p2: Int) { throw java.lang.UnsupportedOperationException("stub") }
    override fun revokeUriPermission(p0: android.net.Uri, p1: Int) { throw java.lang.UnsupportedOperationException("stub") }
    override fun revokeUriPermission(p0: String, p1: android.net.Uri, p2: Int) { throw java.lang.UnsupportedOperationException("stub") }
    override fun checkUriPermission(p0: android.net.Uri, p1: Int, p2: Int, p3: Int): Int = throw java.lang.UnsupportedOperationException("stub")
    override fun checkCallingUriPermission(p0: android.net.Uri, p1: Int): Int = throw java.lang.UnsupportedOperationException("stub")
    override fun checkCallingOrSelfUriPermission(p0: android.net.Uri, p1: Int): Int = throw java.lang.UnsupportedOperationException("stub")
    override fun checkUriPermission(p0: android.net.Uri?, p1: String?, p2: String?, p3: Int, p4: Int, p5: Int): Int = throw java.lang.UnsupportedOperationException("stub")
    override fun enforceUriPermission(p0: android.net.Uri, p1: Int, p2: Int, p3: Int, p4: String) { throw java.lang.UnsupportedOperationException("stub") }
    override fun enforceCallingUriPermission(p0: android.net.Uri, p1: Int, p2: String) { throw java.lang.UnsupportedOperationException("stub") }
    override fun enforceCallingOrSelfUriPermission(p0: android.net.Uri, p1: Int, p2: String) { throw java.lang.UnsupportedOperationException("stub") }
    override fun enforceUriPermission(p0: android.net.Uri?, p1: String?, p2: String?, p3: Int, p4: Int, p5: Int, p6: String?) { throw java.lang.UnsupportedOperationException("stub") }
    override fun createPackageContext(p0: String, p1: Int): android.content.Context = throw java.lang.UnsupportedOperationException("stub")
    override fun createContextForSplit(p0: String): android.content.Context = throw java.lang.UnsupportedOperationException("stub")
    override fun createConfigurationContext(p0: android.content.res.Configuration): android.content.Context = throw java.lang.UnsupportedOperationException("stub")
    override fun createDisplayContext(p0: android.view.Display): android.content.Context = throw java.lang.UnsupportedOperationException("stub")
    override fun createDeviceProtectedStorageContext(): android.content.Context = throw java.lang.UnsupportedOperationException("stub")
    override fun isDeviceProtectedStorage(): Boolean = throw java.lang.UnsupportedOperationException("stub")
}

private class InMemoryPrefs : android.content.SharedPreferences {
    private val data = ConcurrentHashMap<String, Any>()
    private val listeners = mutableListOf<android.content.SharedPreferences.OnSharedPreferenceChangeListener>()
    override fun getAll(): Map<String, *> = data.toMap()
    override fun contains(key: String) = data.containsKey(key)
    override fun getString(key: String, defValue: String?): String? = data[key] as? String ?: defValue
    override fun getStringSet(key: String, defValue: MutableSet<String>?): MutableSet<String>? = data[key] as? MutableSet<String> ?: defValue?.toMutableSet()
    override fun getInt(key: String, defValue: Int) = (data[key] as? Int) ?: defValue
    override fun getLong(key: String, defValue: Long) = (data[key] as? Long) ?: defValue
    override fun getFloat(key: String, defValue: Float) = (data[key] as? Float) ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = (data[key] as? Boolean) ?: defValue
    override fun edit(): android.content.SharedPreferences.Editor = Editor()
    override fun registerOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) { listeners.add(listener) }
    override fun unregisterOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) { listeners.remove(listener) }

    inner class Editor : android.content.SharedPreferences.Editor {
        @Suppress("UNCHECKED_CAST")
        override fun putString(key: String?, value: String?) = apply { if (key != null) { data[key] = value ?: ""; notify(key) } }
        override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) { @Suppress("UNCHECKED_CAST") data[key] = (values ?: emptySet()) as Any; notify(key) } }
        override fun putInt(key: String?, value: Int) = apply { if (key != null) { data[key] = value; notify(key) } }
        override fun putLong(key: String?, value: Long) = apply { if (key != null) { data[key] = value; notify(key) } }
        override fun putFloat(key: String?, value: Float) = apply { if (key != null) { data[key] = value; notify(key) } }
        override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) { data[key] = value; notify(key) } }
        override fun remove(key: String?) = apply { if (key != null) { data.remove(key); notify(key) } }
        override fun clear(): android.content.SharedPreferences.Editor {
            val keys = data.keys.toList(); data.clear()
            for (k in keys) notify(k)
            return this
        }
        override fun commit(): Boolean { return true }
        override fun apply() {}
        private fun notify(key: String?) {
            if (key != null) listeners.forEach { it.onSharedPreferenceChanged(this@InMemoryPrefs, key) }
        }
    }
}

// ── Fake DownloadJobController ─────────────────────────────────────────

/**
 * In-memory [DownloadJobController] for HTTP tests. Records enqueue requests,
 * exposes the job list as a StateFlow, and lets tests force the duplicate
 * (null enqueue result) and saturated-queue paths.
 */
private class FakeDownloadJobController : DownloadJobController {

    /** (streamUrl, pageUrl, headers) of every enqueue call, in call order. */
    val enqueued = mutableListOf<Triple<String, String, Map<String, String>>>()

    /** When true, enqueue returns null — the "active job already exists" path. */
    var forceDuplicate = false

    /** Overrides [activeJobCount] to test the 503 saturation path. */
    var activeCountOverride: Int = 0

    private val jobsFlow = MutableStateFlow<List<DownloadJobEntity>>(emptyList())

    override val jobs: Flow<List<DownloadJobEntity>> = jobsFlow

    override suspend fun snapshot(): List<DownloadJobEntity> = jobsFlow.value

    override suspend fun enqueue(
        streamUrl: String,
        pageUrl: String,
        headers: Map<String, String>
    ): DownloadJobEntity? {
        enqueued.add(Triple(streamUrl, pageUrl, headers))
        if (forceDuplicate) return null
        val job = DownloadJobEntity(
            id = "job-${enqueued.size}",
            streamUrl = streamUrl,
            pageUrl = pageUrl,
            fileName = "hls_test_${enqueued.size}",
            status = DownloadManager.STATUS_QUEUED,
            createdAt = 0L,
            updatedAt = 0L
        )
        jobsFlow.value = jobsFlow.value + job
        return job
    }

    override suspend fun activeJobCount(): Int = activeCountOverride

    override fun cancel(jobId: String) {
        jobsFlow.value = jobsFlow.value.map {
            if (it.id == jobId) it.copy(status = DownloadManager.STATUS_CANCELLED) else it
        }
    }

    /** Test hook: push a job list into the flow as if the DB had emitted it. */
    fun emit(jobs: List<DownloadJobEntity>) {
        jobsFlow.value = jobs
    }
}
