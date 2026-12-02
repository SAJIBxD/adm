package com.example.browserbridge

import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.util.UUID

import com.example.browserbridge.hls.HlsAnalyzer
import com.example.browserbridge.hls.HlsAnalysisResult

/**
 * Lightweight HTTP server bound exclusively to 127.0.0.1.
 * Provides /health, /status, and /message endpoints for Firefox Android extensions.
 */
class HttpServer(
    private val port: Int = 8765,
    /** Socket read timeout in milliseconds (default 10s). */
    private val socketReadTimeout: Int = 10_000
) : NanoHTTPD("127.0.0.1", port) {

    val authToken: String = UUID.randomUUID().toString()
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
            android.util.Log.e(TAG, "Error handling request: ${e.message}", e)
            newFixedLengthResponse(
                NanoHTTPD.Response.Status.INTERNAL_ERROR,
                "application/json",
                "{\"error\":\"Internal Server Error\"}"
            )
        }
    }

    private fun handleHealth(headers: Map<String, String>): Response {
        if (!checkCorsOrigin(headers)) return createCorsErrorResponse()
        val json = JSONObject().apply {
            put("status", "running")
            put("port", port)
            put("authToken", authToken)
        }
        return newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json", json.toString())
    }

    private fun handleStatus(headers: Map<String, String>): Response {
        if (!checkCorsOrigin(headers)) return createCorsErrorResponse()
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

        // Log received message
        android.util.Log.d(TAG, "Received message: id=$id type=${json.optString("type")} payload=${json.optJSONObject("payload")}")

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
            // Use synchronous analyze without headers (headers can be captured from payload)
            val result = analyzer.analyze(streamUrl)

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

    companion object {
        const val TAG = "BrowserBridge"
    }
}
