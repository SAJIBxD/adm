package com.example.browserbridge

import android.content.Context
import android.content.SharedPreferences
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.util.UUID
import java.net.SocketTimeoutException

import com.example.browserbridge.hls.HlsAnalyzer
import com.example.browserbridge.hls.HlsAnalysisResult
/**
 * Lightweight HTTP server bound exclusively to 127.0.0.1.
 * Provides /health, /status, and /message endpoints for Firefox Android extensions.
 *
 * Security:
 * - /health and /status expose the auth token for auto-discovery by extensions.
 * - Authentication is required for sensitive operations (/message).
 * - Server is bound to localhost only.
 * - Connection and request-size limits are applied.
 * - Cookies, authorization headers and other secrets are not logged.
 */
class HttpServer(
    private val context: Context,
    private val port: Int = 8765,
    /** Socket read timeout in milliseconds (default 10s). */
    private val socketReadTimeout: Int = 10_000
) : NanoHTTPD("127.0.0.1", port) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("browser_bridge_prefs", Context.MODE_PRIVATE)

    /** Persistent auth token, loaded from SharedPreferences or generated on first run. */
    val authToken: String = prefs.getString("auth_token", null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString("auth_token", it).apply()
    }

    private var _running = false
    val isRunning: Boolean get() = _running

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
                uri == "/health" && method.equals("GET", ignoreCase = true) -> handleHealth(headers)
                uri == "/status" && method.equals("GET", ignoreCase = true) -> handleStatus(headers)
                uri == "/message" && method.equals("POST", ignoreCase = true) -> handleMessagePost(headers, parms, session)
                uri == "/message" && method.equals("OPTIONS", ignoreCase = true) -> handleCorsPreflight()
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

    private fun handleHealth(headers: Map<String, String>): Response {
        if (!checkCorsOrigin(headers)) return createCorsErrorResponse()
        // Expose authToken so extensions can auto-discover it
        val json = JSONObject().apply {
            put("status", "running")
            put("port", port)
            put("authToken", authToken)
        }
        return newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json", json.toString())
    }

    private fun handleStatus(headers: Map<String, String>): Response {
        if (!checkCorsOrigin(headers)) return createCorsErrorResponse()
        // Expose authToken so extensions can auto-discover it
        val json = JSONObject().apply {
            put("running", true)
            put("port", port)
            put("authToken", authToken)
        }
        return newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json", json.toString())
    }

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

        // Read request body — use Content-Length to avoid blocking readLine()
        val contentLength = headers["content-length"]?.toIntOrNull() ?: -1
        val maxBytes = minOf(contentLength.takeIf { it > 0 } ?: 1024 * 1024, 1024 * 1024)
        val buffer = ByteArray(maxBytes)
        var totalRead = 0
        while (totalRead < maxBytes) {
            val n = session.getInputStream().read(buffer, totalRead, maxBytes - totalRead)
            if (n <= 0) break
            totalRead += n
        }
        val jsonString = String(buffer, 0, totalRead, Charsets.UTF_8)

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

        // Require auth token in Authorization header
        val authHeader = headers["authorization"] ?: ""
        val token = authHeader.removePrefix("Bearer ").trim()
        if (token.isEmpty() || token != authToken) {
            return errorResponse(NanoHTTPD.Response.Status.UNAUTHORIZED, "Unauthorized")
        }

        // Extract fields — id required
        val id = json.optString("id", "")

        if (id.isEmpty()) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Missing required field 'id'")
        }

        // Log received message (avoid logging secrets)
        android.util.Log.d(TAG, "Received message: id=$id type=${json.optString("type")}")

        // Handle analyze_hls type requests
        val msgType = json.optString("type", "")
        if (msgType == "analyze_hls") {
            return handleAnalyzeHls(id, json)
        }

        // Build response for other message types
        val responseJson = JSONObject().apply {
            put("success", true)
            put("id", id)
            put("message", "Hello from Android")
            put("timestamp", System.currentTimeMillis())
        }

        return newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json", responseJson.toString(2))
    }

    private fun handleAnalyzeHls(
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

        // Validate URL scheme
        if (!streamUrl.startsWith("http://") && !streamUrl.startsWith("https://")) {
            return errorResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "Unsupported URL scheme: only http:// and https:// are allowed")
        }

        // Extract optional headers
        val headersJson = payload.optJSONObject("headers") ?: JSONObject()
        val headersMap = mutableMapOf<String, String>()
        val keys = headersJson.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            headersMap[key] = headersJson.getString(key)
        }

        android.util.Log.i(TAG, "Analyzing HLS stream: $streamUrl")

        try {
            val analyzer = HlsAnalyzer()
            // Pass headers into HlsAnalyzer.analyze() so they are preserved for
            // fetching master manifests, variant manifests and media playlists.
            val result: HlsAnalysisResult = analyzer.analyze(streamUrl, headersMap)

            // Update DetectedStreamStore when an analysis completes.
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

            // Distinguish error outcomes
            if (result.error != null) {
                val status = when {
                    result.error.contains("Network failure", ignoreCase = true) ->
                        httpStatus(502, "Bad Gateway")
                    result.error.contains("403", ignoreCase = true) ->
                        NanoHTTPD.Response.Status.FORBIDDEN
                    result.error.contains("404", ignoreCase = true) ->
                        NanoHTTPD.Response.Status.NOT_FOUND
                    result.error.contains("500", ignoreCase = true) ->
                        NanoHTTPD.Response.Status.INTERNAL_ERROR
                    result.error.contains("Timeout", ignoreCase = true) ||
                    result.error.contains("timeout", ignoreCase = true) ->
                        httpStatus(504, "Gateway Timeout")
                    result.error.contains("Invalid manifest", ignoreCase = true) ->
                        NanoHTTPD.Response.Status.BAD_REQUEST
                    result.error.contains("Unsupported", ignoreCase = true) ->
                        NanoHTTPD.Response.Status.BAD_REQUEST
                    else -> NanoHTTPD.Response.Status.INTERNAL_ERROR
                }
                val responseJson = JSONObject().apply {
                    put("success", false)
                    put("id", id)
                    put("type", "hls_analysis_result")
                    put("timestamp", System.currentTimeMillis())
                    put("error", result.error)
                    put("url", streamUrl)
                }
                return newFixedLengthResponse(status, "application/json", responseJson.toString(2))
            }

            val resultJson = HlsAnalyzer.toJson(result)

            val responseJson = JSONObject().apply {
                put("success", true)
                put("id", id)
                put("type", "hls_analysis_result")
                put("timestamp", System.currentTimeMillis())
                put("payload", resultJson)
            }

            return newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK,
                "application/json",
                responseJson.toString(2)
            )
        } catch (e: SocketTimeoutException) {
            android.util.Log.e(TAG, "Timeout analyzing HLS stream: ${e.message}", e)
            return errorResponse(
                httpStatus(504, "Gateway Timeout"),
                "Timeout analyzing HLS stream: ${e.message}"
            )
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Failed to analyze HLS stream: ${e.message}", e)
            return errorResponse(
                NanoHTTPD.Response.Status.INTERNAL_ERROR,
                "Failed to analyze HLS stream: ${e.message}"
            )
        }
    }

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

    private fun errorResponse(status: NanoHTTPD.Response.IStatus, message: String): Response {
        val json = JSONObject().apply {
            put("success", false)
            put("message", message)
            put("timestamp", System.currentTimeMillis())
        }
        val resp = newFixedLengthResponse(status, "application/json", json.toString(2))
        resp.addHeader("WWW-Authenticate", "Bearer realm=\"browser-bridge\"")
        return resp
    }

    private fun httpStatus(code: Int, description: String): NanoHTTPD.Response.IStatus =
        object : NanoHTTPD.Response.IStatus {
            override fun getRequestStatus(): Int = code
            override fun getDescription(): String = description
        }

    companion object {
        const val TAG = "BrowserBridge"
    }
}
