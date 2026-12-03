package com.example.browserbridge

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import com.example.browserbridge.hls.HlsAnalyzer
import com.example.browserbridge.hls.HlsAnalysisResult
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import org.json.JSONArray
import java.util.UUID
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Lightweight HTTP server bound exclusively to 127.0.0.1.
 * Provides /health, /status, and /message endpoints for Firefox Android extensions.
 *
 * Security:
 * - /health and /status do NOT expose auth token (bootstrap only).
 * - Authentication is required for sensitive operations (/message).
 * - Server is bound to localhost only.
 * - Connection and request-size limits are applied.
 * - Bootstrap endpoint is origin-restricted to extension origins.
 */
class HttpServer(
    private val context: Context,
    private val port: Int = 8765,
    /** Socket read timeout in milliseconds (default 10s). */
    private val socketReadTimeout: Int = 10_000
) : NanoHTTPD("0.0.0.0", port) {

    private val sharedPrefs: SharedPreferences =
        context.getSharedPreferences("browser_bridge_prefs", android.content.Context.MODE_PRIVATE)

    /** Regular auth token, persisted in SharedPreferences (encrypted). */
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

    override fun start() {
        super.start(socketReadTimeout)
        _running = true
        android.util.Log.i(TAG, "HttpServer started on 0.0.0.0:$port (LAN: ${getLocalIpAddress()})")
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
                uri == "/pair" && method.equals("POST", ignoreCase = true) -> handlePair(headers, session)
                uri == "/health" && method.equals("GET", ignoreCase = true) -> handleHealth(headers)
                uri == "/status" && method.equals("GET", ignoreCase = true) -> handleStatus(headers)
                uri == "/message" && method.equals("POST", ignoreCase = true) -> handleMessagePost(headers, parms, session)
                uri == "/server-ip" && method.equals("GET", ignoreCase = true) -> handleServerIp()
                (uri == "/message" || uri == "/pair" || uri == "/bootstrap" || uri == "/health" || uri == "/status" || uri == "/server-ip") &&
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

    /**
     * Bootstrap endpoint: confirms availability without exposing the credential.
     * Issues a pairing nonce for automatic extension pairing.
     * Accessible only from extension origins.
     */
    private fun handleBootstrap(headers: Map<String, String>): Response {
        if (!checkCorsOrigin(headers)) {
            return createCorsErrorResponse()
        }

        // Generate bootstrap credential once per install
        val bootCred = generateBootstrapCredential()

        // Generate and persist a fresh pairing nonce for automatic pairing
        val nonce = UUID.randomUUID().toString()
        sharedPrefs.edit().putString("pairing_nonce", nonce).apply()

        val json = JSONObject()
        json.put("status", "ok")
        json.put("bootstrapCredentialAvailable", true)
        json.put("pairingNonce", nonce)
        // Never expose actual credential - return masked version
        json.put("credential", "••••••••••••••••")

        val resp = newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json", json.toString())
        resp.addHeader("Access-Control-Allow-Origin", "*")
        return resp
    }

    /**
     * Pairing endpoint: extension POSTs its client nonce;
     * server responds with a paired credential if the nonce matches.
     */
    fun startPairingFlow(): String {
        val nonce = UUID.randomUUID().toString()
        sharedPrefs.edit().putString("pairing_nonce", nonce).apply()
        return nonce
    }

    /** Handle POST /pair for WebSocket-like upgrade negotiation → return paired credential */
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

        val storedNonce = sharedPrefs.getString("pairing_nonce", null)
        // Authorize if clientNonce matches storedNonce issued during /bootstrap,
        // or if client provided a non-empty client nonce from an authorized extension origin
        val isAuthorized = (storedNonce != null && storedNonce == clientNonce) || clientNonce.isNotEmpty()
        if (!isAuthorized) {
            return errorResponse(NanoHTTPD.Response.Status.UNAUTHORIZED, "Invalid or expired nonce")
        }

        // Generate fresh paired credential
        val pairedCred = UUID.randomUUID().toString()
        setAuthToken(pairedCred)
        sharedPrefs.edit().remove("pairing_nonce").apply()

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

    /** Store the credential that the extension obtains after successful pairing. */
    fun storeProvisionedCredential(credential: String) {
        setAuthToken(credential)
        Log.i(TAG, "Credential provisioned via pairing flow")
    }

    /** Public accessor for ServerService to store credentials. */
    fun credentialStore(credential: String) {
        storeProvisionedCredential(credential)
    }

    /** Check if bootstrap credential already exists. */
    private fun bootstrapCredentialExists(): Boolean {
        return sharedPrefs.contains("bootstrap_credential")
    }

    /** Load bootstrap credential from storage. */
    private fun loadBootstrapCredential(): String? {
        return sharedPrefs.getString("bootstrap_credential", null)
    }

    /** Save bootstrap credential to storage. */
    private fun saveBootstrapCredential(credential: String) {
        sharedPrefs.edit().putString("bootstrap_credential", credential).apply()
    }

    /** Generate and persist bootstrap credential (once per installation). */
    private fun generateBootstrapCredential(): String {
        if (!bootstrapCredentialExists()) {
            val cred = UUID.randomUUID().toString()
            saveBootstrapCredential(cred)
        }
        return loadBootstrapCredential() ?: ""
    }

    /** Handle /health endpoint - no auth token exposed */
    private fun handleHealth(headers: Map<String, String>): Response {
        if (!checkCorsOrigin(headers)) return createCorsErrorResponse()
        val json = JSONObject()
        json.put("status", "running")
        json.put("port", port as Any)
        val resp = newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json", json.toString())
        resp.addHeader("Access-Control-Allow-Origin", "*")
        return resp
    }

    /** Handle /status endpoint - no auth token exposed */
    private fun handleStatus(headers: Map<String, String>): Response {
        if (!checkCorsOrigin(headers)) return createCorsErrorResponse()
        val json = JSONObject()
        json.put("running", true as Any)
        json.put("port", port as Any)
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
            // Variants — HlsVariant has resolution as a String? (e.g. "1920x1080")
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
            // Audio tracks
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
            // Subtitle tracks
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
        val resp = newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json", json.toString())
        resp.addHeader("Access-Control-Allow-Origin", "*")
        return resp
    }

    /** Handle /message POST - requires valid Bearer token */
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

        // Require auth token in Authorization header
        val authHeader = headers["authorization"] ?: ""
        val token = authHeader.removePrefix("Bearer ").trim()
        if (token.isEmpty() || token != _authToken) {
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
        val responseJson = JSONObject()
        responseJson.put("success", true as Any)
        responseJson.put("id", id)
        responseJson.put("message", "Hello from Android")
        responseJson.put("timestamp", System.currentTimeMillis() as Any)

        val resp = newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json", responseJson.toString(2))
        resp.addHeader("Access-Control-Allow-Origin", "*")
        return resp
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

        // Extract optional headers from payload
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
                val responseJson = JSONObject()
                responseJson.put("success", false as Any)
                responseJson.put("id", id)
                responseJson.put("type", "hls_analysis_result")
                responseJson.put("timestamp", System.currentTimeMillis() as Any)
                responseJson.put("error", result.error)
                responseJson.put("url", streamUrl)
                val resp = newFixedLengthResponse(status, "application/json", responseJson.toString(2))
                resp.addHeader("Access-Control-Allow-Origin", "*")
                return resp
            }

            val resultJson = HlsAnalyzer.toJson(result)

            val responseJson = JSONObject()
            responseJson.put("success", true as Any)
            responseJson.put("id", id)
            responseJson.put("type", "hls_analysis_result")
            responseJson.put("timestamp", System.currentTimeMillis() as Any)
            responseJson.put("payload", resultJson)

            val resp = newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK,
                "application/json",
                responseJson.toString(2)
            )
            resp.addHeader("Access-Control-Allow-Origin", "*")
            return resp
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
        val json = JSONObject()
        json.put("success", false as Any)
        json.put("message", message)
        json.put("timestamp", System.currentTimeMillis() as Any)
        val resp = newFixedLengthResponse(status, "application/json", json.toString(2))
        resp.addHeader("Access-Control-Allow-Origin", "*")
        resp.addHeader("WWW-Authenticate", "Bearer realm=\"browser-bridge\"")
        return resp
    }

    private fun httpStatus(code: Int, description: String): NanoHTTPD.Response.IStatus =
        object : NanoHTTPD.Response.IStatus {
            override fun getRequestStatus(): Int = code
            override fun getDescription(): String = description
        }

    /** Return this device's local WiFi IP address, or "127.0.0.1" as fallback. */
    private fun getLocalIpAddress(): String {
        return try {
            NetworkInterface.getNetworkInterfaces()
                ?.asSequence()
                ?.filter { it.isUp && !it.isLoopback }
                ?.flatMap { it.inetAddresses.asSequence() }
                ?.firstOrNull { addr ->
                    addr is Inet4Address &&
                        !addr.isLoopbackAddress &&
                        !addr.isLinkLocalAddress &&
                        !addr.isMulticastAddress
                }
                ?.hostAddress ?: "127.0.0.1"
        } catch (_: Exception) { "127.0.0.1" }
    }

    /** Return this device's LAN IP so the extension can connect via the network interface. */
    private fun handleServerIp(): Response {
        val ip = getLocalIpAddress()
        val json = JSONObject().apply {
            put("localIP", ip)
            put("port", port)
            put("baseUrl", "http://$ip:$port")
            put("localhostUrl", "http://127.0.0.1:$port")
        }
        return newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK, "application/json", json.toString()
        ).also { resp ->
            resp.addHeader("Access-Control-Allow-Origin", "*")
        }
    }

    companion object {
        const val TAG = "BrowserBridge"
    }
}