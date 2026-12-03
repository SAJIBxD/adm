package com.example.browserbridge

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.example.browserbridge.hls.HlsAnalyzer
import com.example.browserbridge.hls.HlsAnalysisResult
import com.example.browserbridge.database.DownloadJobEntity
import com.example.browserbridge.security.PairingManager
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import org.json.JSONArray
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Lightweight HTTP server bound exclusively to 127.0.0.1.
 * Provides /health, /status, and /message endpoints for Firefox Android extensions.
 *
 * Security:
 * - /health exposes only non-sensitive availability info.
 * - /status requires Bearer authentication (constant-time comparison).
 * - /bootstrap issues a pairing nonce via PairingManager (single source of truth).
 * - /pair exchanges an approved nonce for a credential — never leaks credentials
 *   through public endpoints.
 * - /message requires valid Bearer token.
 * - Server is bound to localhost only.
 * - Connection and request-size limits are applied.
 * - Bootstrap endpoint is origin-restricted to extension origins.
 * - HLS analysis runs on a bounded thread pool so the dispatcher thread is never blocked.
 */
class HttpServer(
    private val context: Context,
    private val port: Int = 8765,
    /** Socket read timeout in milliseconds (default 10s). */
    private val socketReadTimeout: Int = 10_000,
    /**
     * Invoked on a NanoHTTPD worker thread when a client requests pairing and the
     * nonce is awaiting user approval. ServerService sets this to show the
     * approval notification. MUST show the notification before returning —
     * there is no second notification path.
     */
    private val onPairingRequested: (nonce: String) -> Unit = {},
    /**
     * Download controller. Defaults to the app-wide [DownloadManager]
     * singleton; tests inject a fake here because the real one requires
     * Room (a Context-backed database the test stub cannot provide).
     */
    val downloadManager: DownloadJobController = DownloadManager.getInstance(context)
) : NanoHTTPD("127.0.0.1", port) {

    private val sharedPrefs: SharedPreferences =
        context.getSharedPreferences("browser_bridge_prefs", android.content.Context.MODE_PRIVATE)

    /** Regular auth token, persisted in SharedPreferences. */
    private var _authToken: String = sharedPrefs.getString("auth_token", "") ?: ""

    /** Get current auth token */
    val authToken: String get() = _authToken

    /** Set auth token (for pairing flow) */
    fun setAuthToken(token: String) {
        _authToken = token
        sharedPrefs.edit().putString("auth_token", token).apply()
        Log.i(TAG, "Auth token updated")
    }

    private var _running = false
    val isRunning: Boolean get() = _running

    /** Single source of truth for pairing nonces — thread-safe state machine. */
    val pairingManager = PairingManager()

    /**
     * Bounded thread pool for HLS analysis.
     * Core=1, max=4, keep-alive=60s, queue capacity=10.
     */
    private val analysisExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 4,
        60L, TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(10),
        java.util.concurrent.ThreadFactory { r ->
            val t = Thread(r, "HlsAnalysis-${java.util.UUID.randomUUID().toString().take(4)}")
            t.isDaemon = true
            t
        }
    )

    override fun start() {
        super.start(socketReadTimeout)
        _running = true
        android.util.Log.i(TAG, "HttpServer started on 127.0.0.1:$port")
    }

    override fun stop() {
        super.stop()
        _running = false
        android.util.Log.i(TAG, "HttpServer stopped")
    }

    /** Get the server port */
    val serverPort: Int get() = port

    /**
     * Override the serve() from NanoHTTPD 2.3.1.
     * Signature: serve(session: IHTTPSession): Response?
     */
    override fun serve(session: NanoHTTPD.IHTTPSession): Response? {
        return try {
            val method = session.method.toString()
            val uri = session.uri
            val headers = session.headers
            val parms = session.parms

            when {
                uri == "/bootstrap" && method.equals("GET", ignoreCase = true) -> handleBootstrap(headers)
                uri == "/pair/init" && method.equals("POST", ignoreCase = true) -> handlePairInit(headers, session)
                uri == "/pair" && method.equals("POST", ignoreCase = true) -> handlePair(headers, session)
                uri == "/health" && method.equals("GET", ignoreCase = true) -> handleHealth(headers)
                uri == "/status" && method.equals("GET", ignoreCase = true) -> handleStatus(headers)
                uri == "/message" && method.equals("POST", ignoreCase = true) -> handleMessagePost(headers, parms, session)
                (uri == "/message" || uri == "/pair" || uri == "/pair/init" || uri == "/bootstrap" || uri == "/health" || uri == "/status") &&
                    method.equals("OPTIONS", ignoreCase = true) -> handleCorsPreflight()
                else -> newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not Found")
            }
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Error handling request", e)
            newFixedLengthResponse(
                NanoHTTPD.Response.Status.INTERNAL_ERROR,
                "application/json",
                "{\"error\":\"Internal Server Error\"}"
            )
        }
    }

    // ── Public helpers for ServerService / UI ────────────────────────

    /** Returns a freshly generated nonce ready for the extension to present. */
    fun generatePairingNonce(): String = pairingManager.generateNonce()

    /** Approves the current pending nonce so /pair can succeed. Called after user taps notification. */
    fun approvePairingNonce(nonce: String): Boolean = pairingManager.approveNonce(nonce)

    /** Rejects the current pending nonce. */
    fun rejectPairingNonce() = pairingManager.rejectNonce()

    /** Invalidates (expires without consuming) the current nonce. */
    fun invalidatePairingNonce() = pairingManager.invalidateNonce()

    /** Clears all pairing state for a fresh attempt. */
    fun clearPairingState() = pairingManager.clearAll()

    /**
     * Bootstrap endpoint: confirms availability and issues a pairing nonce.
     * Accessible only from extension origins. Never exposes the credential.
     */
    private fun handleBootstrap(headers: Map<String, String>): Response {
        if (!checkCorsOrigin(headers)) {
            return createCorsErrorResponse()
        }

        val nonce = pairingManager.generateNonce()

        val json = JSONObject()
        json.put("status", "ok")
        json.put("pairingNonce", nonce)

        val resp = newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json", json.toString())
        resp.addHeader("Access-Control-Allow-Origin", "*")
        return resp
    }

    /**
     * Pair-init endpoint: receives the client nonce from the extension and stores it in the
     * PairingManager so Android can show a pairing approval notification.
     */
    private fun handlePairInit(headers: Map<String, String>, session: NanoHTTPD.IHTTPSession): Response {
        if (!checkCorsOrigin(headers)) return createCorsErrorResponse()

        val contentLength = headers["content-length"]?.toIntOrNull() ?: -1
        val maxBytes = minOf(contentLength.takeIf { it > 0 } ?: 4096, 4096)
        val buffer = ByteArray(maxBytes)
        var totalRead = 0
        while (totalRead < maxBytes) {
            val n = session.getInputStream().read(buffer, totalRead, maxBytes - totalRead)
            if (n <= 0) break
            totalRead += n
        }
        val jsonString = String(buffer, 0, totalRead, java.nio.charset.StandardCharsets.UTF_8)

        val json: JSONObject = try { JSONObject(jsonString) } catch (e: Exception) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Invalid JSON")
        }

        val clientNonce = json.optString("clientNonce", "").trim()
        if (clientNonce.isEmpty()) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Missing clientNonce")
        }

        // Security: /pair/init must never approve anything by itself. The nonce enters
        // PENDING_APPROVAL and stays there until the user explicitly approves it via the
        // approval notification. If this nonce was never issued by /bootstrap, reissue.
        val pending = pairingManager.getPendingNonce()
        if (pending == null || pending != clientNonce) {
            // Client presents a nonce we didn't issue (or an older one) — accept it as the
            // new pairing candidate and notify the user for approval.
            pairingManager.adoptClientNonce(clientNonce)
        }

        Log.i(TAG, "Pair init received – nonce pending user approval: $clientNonce")

        // Show the approval notification synchronously. The nonce remains PENDING_APPROVAL
        // until the user taps Approve (-> validateAndConsume) or Reject.
        try {
            onPairingRequested(clientNonce)
        } catch (e: Exception) {
            Log.e(TAG, "Pairing notification callback failed", e)
        }

        val resp = JSONObject()
        resp.put("ok", true)
        return newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK, "application/json", resp.toString()
        ).also { r -> r.addHeader("Access-Control-Allow-Origin", "*") }
    }

    /**
     * Pairing endpoint: extension POSTs its client nonce.
     * Succeeds only if the nonce was explicitly approved by the Android user.
     * Returns the newly minted credential on success.
     */
    private fun handlePair(headers: Map<String, String>, session: NanoHTTPD.IHTTPSession): Response {
        if (!checkCorsOrigin(headers)) return createCorsErrorResponse()

        // Read body
        val contentLength = headers["content-length"]?.toIntOrNull() ?: -1
        val maxBytes = minOf(contentLength.takeIf { it > 0 } ?: 4096, 4096)
        val buffer = ByteArray(maxBytes)
        var totalRead = 0
        while (totalRead < maxBytes) {
            val n = session.getInputStream().read(buffer, totalRead, maxBytes - totalRead)
            if (n <= 0) break
            totalRead += n
        }
        val jsonString = String(buffer, 0, totalRead, java.nio.charset.StandardCharsets.UTF_8)

        val json: JSONObject = try { JSONObject(jsonString) } catch (e: Exception) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Invalid JSON")
        }

        val clientNonce = json.optString("clientNonce", "").trim()
        if (clientNonce.isEmpty()) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Missing clientNonce")
        }

        // PairingManager enforces expiry, single-use, and explicit approval atomically.
        if (!pairingManager.validateAndConsume(clientNonce)) {
            return errorResponse(
                NanoHTTPD.Response.Status.UNAUTHORIZED,
                "Nonce invalid, expired, or not approved — call /bootstrap again"
            )
        }

        // Generate fresh paired credential and persist it.
        val pairedCred = UUID.randomUUID().toString()
        setAuthToken(pairedCred)

        Log.i(TAG, "Pairing successful – credential established")
        val resp = JSONObject()
        resp.put("success", true)
        resp.put("credential", pairedCred)
        val response = newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK, "application/json", resp.toString()
        )
        response.addHeader("Access-Control-Allow-Origin", "*")
        return response
    }

    /** Handle /health endpoint — no auth, no sensitive data. */
    private fun handleHealth(headers: Map<String, String>): Response {
        if (!checkCorsOrigin(headers)) return createCorsErrorResponse()
        val json = JSONObject()
        json.put("status", "running")
        json.put("port", port)
        val resp = newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json", json.toString())
        resp.addHeader("Access-Control-Allow-Origin", "*")
        return resp
    }

    /** Handle /status endpoint — REQUIRES valid Bearer token. */
    private fun handleStatus(headers: Map<String, String>): Response {
        if (!checkCorsOrigin(headers)) return createCorsErrorResponse()
        if (!requireAuth(headers)) {
            return errorResponse(NanoHTTPD.Response.Status.UNAUTHORIZED, "Unauthorized")
        }
        val json = JSONObject()
        json.put("running", true)
        json.put("port", port)
        val allStreams = DetectedStreamStore.streams.value
        val streamsArray = JSONArray()
        for (s in allStreams) {
            val obj = JSONObject()
            obj.put("id", s.id)
            obj.put("url", s.url)
            obj.put("pageUrl", s.pageUrl)
            obj.put("detectedAt", s.detectedAt)
            obj.put("status", s.status)
            s.error?.let { obj.put("error", it) }
            val variantsArray = JSONArray()
            for (v in s.variants) {
                val vo = JSONObject()
                vo.put("url", v.url ?: "")
                vo.put("bandwidth", v.bandwidth)
                vo.put("resolution", v.resolution ?: "")
                vo.put("averageBandwidth", v.averageBandwidth ?: 0)
                variantsArray.put(vo)
            }
            obj.put("variants", variantsArray)
            val audioArray = JSONArray()
            for (a in s.audioTracks) {
                val ao = JSONObject()
                ao.put("name", a.name)
                ao.put("language", a.language ?: "")
                ao.put("groupId", a.groupId ?: "")
                ao.put("default", a.isDefault)
                ao.put("autoselect", a.isAutoselect)
                ao.put("forced", a.isForced)
                ao.put("url", a.url ?: "")
                audioArray.put(ao)
            }
            obj.put("audioTracks", audioArray)
            val subsArray = JSONArray()
            for (sub in s.subtitleTracks) {
                val subo = JSONObject()
                subo.put("name", sub.name)
                subo.put("language", sub.language ?: "")
                subo.put("groupId", sub.groupId ?: "")
                subo.put("default", sub.isDefault)
                subo.put("forced", sub.isForced)
                subo.put("url", sub.url ?: "")
                subsArray.put(subo)
            }
            obj.put("subtitleTracks", subsArray)
            streamsArray.put(obj)
        }
        json.put("detectedStreams", streamsArray)

        // Download jobs (HLS downloads). Failure of this projection must not
        // take the whole /status response down — fall back to an empty array.
        val jobsArray = JSONArray()
        try {
            for (job in runBlocking { downloadManager.snapshot() }) {
                val jo = JSONObject()
                jo.put("id", job.id)
                jo.put("streamUrl", job.streamUrl)
                jo.put("pageUrl", job.pageUrl)
                jo.put("fileName", job.fileName)
                jo.put("status", job.status)
                jo.put("completedSegments", job.completedSegments)
                jo.put("totalSegments", job.totalSegments)
                job.phase?.let { jo.put("phase", it) }
                job.outputPath?.let { jo.put("outputPath", it) }
                job.error?.let { jo.put("error", it) }
                jo.put("createdAt", job.createdAt)
                jo.put("updatedAt", job.updatedAt)
                jobsArray.put(jo)
            }
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Failed to project download jobs to /status", e)
        }
        json.put("downloadJobs", jobsArray)
        val resp = newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json", json.toString())
        resp.addHeader("Access-Control-Allow-Origin", "*")
        return resp
    }

    /** Handle /message POST — requires valid Bearer token. */
    private fun handleMessagePost(
        headers: Map<String, String>,
        parms: Map<String, String>,
        session: NanoHTTPD.IHTTPSession
    ): Response {
        if (!checkCorsOrigin(headers)) return createCorsErrorResponse()

        // Validate Content-Type
        val contentType = headers["content-type"]?.lowercase() ?: ""
        if ("application/json" !in contentType) {
            return errorResponse(NanoHTTPD.Response.Status.FORBIDDEN, "Content-Type must be application/json")
        }

        // Read request body
        val contentLength = headers["content-length"]?.toIntOrNull() ?: -1
        val maxBytes = minOf(contentLength.takeIf { it > 0 } ?: 1024 * 1024, 1024 * 1024)
        val buffer = ByteArray(maxBytes)
        var totalRead = 0
        while (totalRead < maxBytes) {
            val n = session.getInputStream().read(buffer, totalRead, maxBytes - totalRead)
            if (n <= 0) break
            totalRead += n
        }
        val jsonString = String(buffer, 0, totalRead, java.nio.charset.StandardCharsets.UTF_8)

        // Enforce ~1 MB size limit
        if (jsonString.length > 1024 * 1024) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Request too large (max 1MB)")
        }

        // Parse JSON
        val json: JSONObject = try {
            JSONObject(jsonString)
        } catch (e: Exception) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Invalid JSON: ${e.message}")
        }

        // Require auth token in Authorization header (constant-time comparison)
        val authHeader = headers["authorization"] ?: ""
        val token = authHeader.removePrefix("Bearer ").trim()
        if (token.isEmpty() || !constantTimeEquals(token, _authToken)) {
            return errorResponse(NanoHTTPD.Response.Status.UNAUTHORIZED, "Unauthorized")
        }

        // Extract fields — id required
        val id = json.optString("id", "")
        if (id.isEmpty()) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Missing required field 'id'")
        }

        // Log received message (avoid logging secrets)
        android.util.Log.d(TAG, "Received message: id=$id type=${json.optString("type")}")

        // Handle analyze_hls type requests — dispatch to bounded executor, return 202 immediately.
        val msgType = json.optString("type", "")
        if (msgType == "analyze_hls") {
            return handleAnalyzeHlsAsync(id, json)
        }
        if (msgType == "download_hls") {
            return handleDownloadHls(id, json)
        }

        // Build response for other message types
        val responseJson = JSONObject()
        responseJson.put("success", true)
        responseJson.put("id", id)
        responseJson.put("message", "Hello from Android")
        responseJson.put("timestamp", System.currentTimeMillis())

        val resp = newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json", responseJson.toString(2))
        resp.addHeader("Access-Control-Allow-Origin", "*")
        return resp
    }

    /**
     * Dispatches HLS analysis to the bounded thread pool.
     * Returns 202 Accepted immediately; the result is posted to DetectedStreamStore
     * when the background task finishes.
     */
    private fun handleAnalyzeHlsAsync(
        id: String,
        json: JSONObject
    ): Response {
        val payload = json.optJSONObject("payload")
        if (payload == null) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Missing payload")
        }

        val streamUrl = payload.optString("url", "").trim()
        if (streamUrl.isEmpty()) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Missing required field 'url' in payload")
        }

        if (!streamUrl.startsWith("http://") && !streamUrl.startsWith("https://")) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Unsupported URL scheme: only http:// and https:// are allowed")
        }

        // Extract optional headers and enforce allowlist
        val allowedHeaders = setOf(
            "user-agent", "referer", "origin", "accept",
            "accept-language", "accept-encoding"
        )
        val headersJson = payload.optJSONObject("headers") ?: JSONObject()
        val headersMap = mutableMapOf<String, String>()
        val keys = headersJson.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.lowercase() in allowedHeaders) {
                headersMap[key] = headersJson.getString(key)
            } else {
                android.util.Log.w(TAG, "Dropped disallowed header: $key")
            }
        }

        val jobId = UUID.randomUUID().toString()
        android.util.Log.i(TAG, "Analyzing HLS stream (async job=$jobId): $streamUrl")

        try {
            analysisExecutor.execute {
            try {
                val analyzer = HlsAnalyzer(HlsAnalyzer.sharedClient)
                val result: HlsAnalysisResult = analyzer.analyze(streamUrl, headersMap)

                DetectedStreamStore.addOrUpdate(DetectedStream(
                    id = id,
                    url = streamUrl,
                    pageUrl = payload.optString("pageUrl", ""),
                    detectedAt = System.currentTimeMillis(),
                    variants = result.variants,
                    audioTracks = result.audioTracks,
                    subtitleTracks = result.subtitleTracks,
                    status = if (result.error == null) "analyzed" else "failed",
                    error = result.error
                ))

                android.util.Log.i(TAG, "HLS analysis complete job=$jobId url=$streamUrl error=${result.error}")
            } catch (e: Exception) {
                android.util.Log.e(TAG, "HLS analysis failed job=$jobId: ${e.message}", e)
                DetectedStreamStore.addOrUpdate(DetectedStream(
                    id = id,
                    url = streamUrl,
                    pageUrl = payload.optString("pageUrl", ""),
                    detectedAt = System.currentTimeMillis(),
                    variants = emptyList(),
                    audioTracks = emptyList(),
                    subtitleTracks = emptyList(),
                    status = "failed",
                    error = "Analysis failed: ${e.message}"
                ))
            }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            // Pool saturated (4 threads + 10 queued). A queue-full here would
            // otherwise surface as an uncaught 500; the client should retry
            // later, so report 503 instead.
            android.util.Log.w(TAG, "HLS analysis queue full — returning 503 (job=$jobId)")
            return errorResponse(NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE,
                "HLS analysis queue is full — try again later")
        }

        // Return 202 Accepted immediately
        val respJson = JSONObject()
        respJson.put("success", true)
        respJson.put("id", id)
        respJson.put("type", "hls_analysis_queued")
        respJson.put("jobId", jobId)
        respJson.put("timestamp", System.currentTimeMillis())
        val resp = newFixedLengthResponse(
            httpStatus(202, "Accepted"),
            "application/json",
            respJson.toString(2)
        )
        resp.addHeader("Access-Control-Allow-Origin", "*")
        return resp
    }

    /**
     * Handles `download_hls`: enqueues an HLS download job via
     * [DownloadJobController] and returns 202 with the job id. The download
     * runs inside the Android app (DownloadManager workers); progress is
     * observable through /status's `downloadJobs` array.
     *
     * Mirrors handleAnalyzeHlsAsync's validation: payload required, url
     * required, http/https only, header allowlist.
     */
    private fun handleDownloadHls(id: String, json: JSONObject): Response {
        val payload = json.optJSONObject("payload")
        if (payload == null) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Missing payload")
        }

        val streamUrl = payload.optString("url", "").trim()
        if (streamUrl.isEmpty()) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Missing required field 'url' in payload")
        }

        if (!streamUrl.startsWith("http://") && !streamUrl.startsWith("https://")) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Unsupported URL scheme: only http:// and https:// are allowed")
        }

        // Same header allowlist as analysis: only browser-safe headers reach the CDN.
        val allowedHeaders = setOf(
            "user-agent", "referer", "origin", "accept",
            "accept-language", "accept-encoding"
        )
        val headersJson = payload.optJSONObject("headers") ?: JSONObject()
        val headersMap = mutableMapOf<String, String>()
        val keys = headersJson.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.lowercase() in allowedHeaders) {
                headersMap[key] = headersJson.getString(key)
            } else {
                android.util.Log.w(TAG, "Dropped disallowed header: $key")
            }
        }

        // Soft cap: refuse when the download queue is already loaded so the
        // extension can back off instead of piling up invisible work.
        val activeCount = try {
            runBlocking { downloadManager.activeJobCount() }
        } catch (e: Exception) {
            android.util.Log.e(TAG, "activeJobCount failed", e)
            0
        }
        if (activeCount >= DownloadJobController.MAX_ACTIVE_DOWNLOADS) {
            android.util.Log.w(TAG, "Download queue full ($activeCount active) — returning 503")
            return errorResponse(NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE,
                "Download queue is full — try again later")
        }

        val job: DownloadJobEntity? = try {
            runBlocking { downloadManager.enqueue(streamUrl, payload.optString("pageUrl", ""), headersMap) }
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Download enqueue failed for $streamUrl", e)
            null
        }
        if (job == null) {
            // enqueue returns null only on an active-duplicate for the same URL.
            val existing = runBlocking {
                downloadManager.snapshot().firstOrNull {
                    it.streamUrl == streamUrl && it.status in ACTIVE_STATUSES
                }
            }
            val respJson = JSONObject()
            respJson.put("success", false)
            respJson.put("id", id)
            respJson.put("type", "hls_download_duplicate")
            respJson.put("error", "A download for this stream is already queued or running")
            existing?.let { respJson.put("jobId", it.id) }
            respJson.put("timestamp", System.currentTimeMillis())
            val resp = newFixedLengthResponse(
                httpStatus(409, "Conflict"),
                "application/json",
                respJson.toString(2)
            )
            resp.addHeader("Access-Control-Allow-Origin", "*")
            return resp
        }

        android.util.Log.i(TAG, "HLS download queued job=${job.id} url=$streamUrl")
        val respJson = JSONObject()
        respJson.put("success", true)
        respJson.put("id", id)
        respJson.put("type", "hls_download_queued")
        respJson.put("jobId", job.id)
        respJson.put("fileName", job.fileName)
        respJson.put("timestamp", System.currentTimeMillis())
        val resp = newFixedLengthResponse(
            httpStatus(202, "Accepted"),
            "application/json",
            respJson.toString(2)
        )
        resp.addHeader("Access-Control-Allow-Origin", "*")
        return resp
    }

    // ── CORS / Auth helpers ───────────────────────────────────────────

    private fun handleCorsPreflight(): Response {
        val resp = newFixedLengthResponse(NanoHTTPD.Response.Status.OK, MIME_PLAINTEXT, "")
        resp.addHeader("Access-Control-Allow-Origin", "*")
        resp.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        resp.addHeader("Access-Control-Allow-Headers", "Content-Type, Authorization")
        resp.addHeader("Access-Control-Max-Age", "86400")
        return resp
    }

    private fun checkCorsOrigin(headers: Map<String, String>): Boolean {
        val origin = headers["origin"]
        if (origin.isNullOrEmpty()) return true
        if (origin.startsWith("chrome-extension://") || origin.startsWith("moz-extension://")) return true
        android.util.Log.w(TAG, "Rejected cross-origin request from: $origin")
        return false
    }

    private fun createCorsErrorResponse(): Response {
        val resp = newFixedLengthResponse(
            NanoHTTPD.Response.Status.FORBIDDEN,
            "application/json",
            """{"error":"Cross-origin requests not allowed"}"""
        )
        resp.addHeader("Access-Control-Allow-Origin", "*")
        resp.addHeader("WWW-Authenticate", "Bearer realm=\"browser-bridge\"")
        return resp
    }

    /**
     * Returns true when the Authorization header contains a valid Bearer token
     * matching [_authToken], using constant-time comparison to prevent timing attacks.
     */
    private fun requireAuth(headers: Map<String, String>): Boolean {
        val authHeader = headers["authorization"] ?: ""
        val token = authHeader.removePrefix("Bearer ").trim()
        if (token.isEmpty()) return false
        return constantTimeEquals(token, _authToken)
    }

    private fun errorResponse(status: NanoHTTPD.Response.IStatus, message: String): Response {
        val json = JSONObject()
        json.put("success", false)
        json.put("message", message)
        json.put("timestamp", System.currentTimeMillis())
        val resp = newFixedLengthResponse(status, "application/json", json.toString(2))
        resp.addHeader("Access-Control-Allow-Origin", "*")
        resp.addHeader("WWW-Authenticate", "Bearer realm=\"browser-bridge\"")
        return resp
    }

    /**
     * Custom status for non-standard codes (e.g. 202 Accepted).
     * NanoHTTPD writes only getDescription() into the status line ("HTTP/1.1 <desc>"),
     * so the code MUST be included in the description or the response is unparseable.
     */
    private fun httpStatus(code: Int, description: String): NanoHTTPD.Response.IStatus =
        object : NanoHTTPD.Response.IStatus {
            override fun getRequestStatus(): Int = code
            override fun getDescription(): String = "$code $description"
        }

    /** Constant-time string equality to defend against timing side-channel attacks. */
    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    companion object {
        const val TAG = "BrowserBridge"

        /** Download job statuses that count as active for dedup checks. */
        val ACTIVE_STATUSES = setOf(
            DownloadManager.STATUS_QUEUED, DownloadManager.STATUS_RUNNING
        )
    }
}
