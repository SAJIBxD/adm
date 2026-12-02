package com.example.browserbridge.hls

import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Parses HLS M3U8 manifests and extracts stream information.
 */
class HlsAnalyzer(private val client: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(10, TimeUnit.SECONDS)
    .build()) {

    /**
     * Analyzes an HLS manifest URL asynchronously.
     */
    fun analyzeAsync(url: String, callback: (HlsAnalysisResult) -> Unit) {
        Thread {
            try {
                val result = analyze(url)
                callback(result)
            } catch (e: Exception) {
                callback(HlsAnalysisResult(
                    url = url,
                    isMasterPlaylist = false,
                    contentType = "",
                    segmentUrls = listOf(),
                    variants = listOf(),
                    audioTracks = listOf(),
                    subtitleTracks = listOf()
                ))
            }
        }.start()
    }

    /**
     * Synchronously analyzes an HLS manifest from raw content (for testing).
     */
    fun analyze(url: String, content: String): HlsAnalysisResult {
        return try {
            parseManifest(url, content, "")
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Failed to parse manifest content: ${e.message}")
            HlsAnalysisResult(
                url = url,
                isMasterPlaylist = false,
                contentType = "",
                segmentUrls = listOf(),
                variants = listOf(),
                audioTracks = listOf(),
                subtitleTracks = listOf(),
                durationSeconds = null
            )
        }
    }

    /**
     * Synchronously analyzes an HLS manifest.
     */
    fun analyze(url: String, headers: Map<String, String> = emptyMap()): HlsAnalysisResult {
        val requestHeaders = headers.toMutableMap()
        requestHeaders.putAll(mapOf("User-Agent" to "Mozilla/5.0 (Android; Mobile; rv:109.0) Gecko/20100101 Firefox/115.0"))

        val request = Request.Builder()
            .url(url)
            .apply {
                for ((key, value) in requestHeaders) {
                    header(key, value)
                }
            }
            .build()

        return try {
            val response = client.newCall(request).execute()
            val content = response.body?.string() ?: ""
            val contentType = response.header("Content-Type") ?: ""
            response.close()

            android.util.Log.d(TAG, "Fetched HLS manifest: $url (type=$contentType)")

            parseManifest(url, content, contentType)
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Failed to fetch manifest: ${e.message}")
            HlsAnalysisResult(
                url = url,
                isMasterPlaylist = false,
                contentType = headers["Content-Type"] ?: "",
                segmentUrls = listOf(),
                variants = listOf(),
                audioTracks = listOf(),
                subtitleTracks = listOf(),
                durationSeconds = null
            )
        }
    }

    private fun fetchManifest(url: String): Response {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Android; Mobile; rv:109.0) Gecko/20100101 Firefox/115.0")
            .build()
        return client.newCall(request).execute()
    }

    private fun parseManifest(baseUri: String, content: String, contentType: String): HlsAnalysisResult {
        // Convert to list to allow multiple iterations (content.lines() returns a single-use Sequence)
        val lines = content.lines().toList()

        // Check if it's a master playlist or media playlist
        // Master playlists have #EXT-X-STREAM-INF or #EXT-X-MEDIA tags
        // Media playlists have #EXTINF lines with durations
        val hasStreamInf = lines.any { it.trim().startsWith("#EXT-X-STREAM-INF") }
        val hasMediaTag = lines.any { it.trim().startsWith("#EXT-X-MEDIA") }

        // It's a master playlist if it has STREAM-INF or MEDIA tags
        // Otherwise default to media playlist (handles empty/malformed gracefully)
        val isMasterPlaylist = hasStreamInf || hasMediaTag

        if (isMasterPlaylist) {
            return parseMasterPlaylist(baseUri, lines, contentType)
        } else {
            return parseMediaPlaylist(baseUri, lines, contentType)
        }
    }

    private fun parseMasterPlaylist(baseUrl: String, lines: List<String>, contentType: String): HlsAnalysisResult {
        val variants = mutableListOf<HlsVariant>()
        val audioTracks = mutableListOf<HlsAudioTrack>()
        val subtitleTracks = mutableListOf<HlsSubtitleTrack>()

        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()

            // Parse EXT-X-STREAM-INF tag
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                val variantUrl = resolveUrl(baseUrl, getNextNonCommentLine(lines, i + 1))

                // Parse attributes
                val bandwidth = parseAttribute(line, "BANDWIDTH")?.toIntOrNull() ?: 0
                val avgBandwidth = parseAttribute(line, "AVERAGE-BANDWIDTH")?.toIntOrNull()
                val resolution = parseAttribute(line, "RESOLUTION")
                val videoCodec = parseAttribute(line, "CODECS")?.let { codecs ->
                    codecs.split(",").firstOrNull { c -> c.trim().startsWith("v") }
                }
                val audioCodec = parseAttribute(line, "CODECS")?.let { codecs ->
                    codecs.split(",").firstOrNull { c -> c.trim().startsWith("a") }
                }
                val fps = parseAttribute(line, "FRAME-RATE")?.toFloatOrNull()

                if (variantUrl != null) {
                    variants.add(HlsVariant(
                        url = variantUrl,
                        bandwidth = bandwidth,
                        averageBandwidth = avgBandwidth,
                        resolution = resolution,
                        videoCodec = videoCodec,
                        audioCodec = audioCodec,
                        framesPerSecond = fps
                    ))
                }

                // Look for Rendition tags in this STREAM-INF block
                var j = i + 1
                while (j < lines.size && !lines[j].trim().startsWith("#EXT-X-STREAM-INF") &&
                       !lines[j].trim().isEmpty() && !lines[j].trim().startsWith("#")) {
                    j++
                }
                i = j
                continue
            }

            // Parse standalone RENDITION tags
            if (line.startsWith("#EXT-X-MEDIA")) {
                val type = parseAttribute(line, "TYPE")
                val url = resolveUrl(baseUrl, getNextNonCommentLine(lines, i + 1))
                val name = parseAttribute(line, "NAME") ?: "Unknown"
                val language = parseAttribute(line, "LANGUAGE")
                val characteristics = parseAttribute(line, "CHARACTERISTICS")

                when (type) {
                    "AUDIO" -> audioTracks.add(HlsAudioTrack(
                        url = url,
                        name = name,
                        language = language,
                        characteristics = characteristics,
                        intrinsic = true
                    ))
                    "SUBTITLES" -> subtitleTracks.add(HlsSubtitleTrack(
                        url = url,
                        name = name,
                        language = language,
                        characteristics = characteristics,
                        intrinsic = true
                    ))
                }
            }

            i++
        }

        return HlsAnalysisResult(
            url = baseUrl,
            isMasterPlaylist = true,
            variants = variants,
            audioTracks = audioTracks,
            subtitleTracks = subtitleTracks,
            segmentUrls = emptyList(),
            contentType = contentType
        )
    }

    private fun parseMediaPlaylist(baseUrl: String, lines: List<String>, contentType: String): HlsAnalysisResult {
        val segments = mutableListOf<String>()
        var durationSeconds: Double? = null

        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()

            // Parse duration from #EXTINF
            if (line.startsWith("#EXTINF")) {
                val durStr = line.substringAfter(",").trim()
                durationSeconds = durStr.toDoubleOrNull()
            }

            // Collect segment URLs (non-comment, non-empty lines)
            if (!line.startsWith("#") && line.isNotEmpty()) {
                val segmentUrl = resolveUrl(baseUrl, line)
                if (segmentUrl != null) segments.add(segmentUrl)
            }

            i++
        }

        return HlsAnalysisResult(
            url = baseUrl,
            isMasterPlaylist = false,
            segmentUrls = segments,
            durationSeconds = durationSeconds,
            contentType = contentType
        )
    }

    internal fun resolveUrl(baseUrl: String, relativeUrl: String?): String? {
        if (relativeUrl == null || relativeUrl.isEmpty()) return null
        val trimmed = relativeUrl.trim()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return trimmed
        }
        try {
            val base = URL(baseUrl)
            val pathNoFile = base.path.replace("/${base.path.split('/').last()}", "")
            val path = if (trimmed.startsWith("/")) trimmed else "$pathNoFile/$trimmed"
            val portStr = if (base.port == -1 || base.port == 80 || base.port == 443) "" else ":${base.port}"
            return "${base.protocol}://${base.host}$portStr$path"
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Failed to resolve URL: $trimmed against $baseUrl")
            return trimmed
        }
    }

    internal fun parseAttribute(tag: String, attr: String): String? {
        // First try quoted values: ATTR="value"
        val quotedPattern = Regex("""$attr="([^"]+)"""")
        val quotedMatch = quotedPattern.find(tag)
        if (quotedMatch != null) {
            return quotedMatch.groupValues[1]
        }
        // Then try unquoted values: ATTR=value (handles alphanumeric, dots, x, etc.)
        val unquotedPattern = Regex("""$attr=([^,]+)""")
        val unquotedMatch = unquotedPattern.find(tag)
        if (unquotedMatch != null) {
            return unquotedMatch.groupValues[1].trim()
        }
        return null
    }

    private fun getNextNonCommentLine(lines: List<String>, start: Int): String? {
        for (i in start until lines.size) {
            val line = lines[i].trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) continue
            return line
        }
        return null
    }

    companion object {
        const val TAG = "HlsAnalyzer"

        /**
         * Converts an HlsAnalysisResult to a JSONObject.
         */
        fun toJson(result: HlsAnalysisResult): JSONObject {
            val json = JSONObject().apply {
                put("url", result.url)
                put("isMasterPlaylist", result.isMasterPlaylist)
                put("contentType", result.contentType)
                put("segmentUrls", result.segmentUrls.toList())
                put("variants", result.variants.joinToString(",") {
                    "url=${it.url},bandwidth=${it.bandwidth},codecs=${it.videoCodec?.takeIf { it != null } ?: ""}"
                })
                put("audioTracks", result.audioTracks.joinToString(",") {
                    "url=${it.url ?: ""},name=${it.name},lang=${it.language ?: ""}"
                })
                put("subtitleTracks", result.subtitleTracks.joinToString(",") {
                    "url=${it.url ?: ""},name=${it.name},lang=${it.language ?: ""}"
                })
                result.durationSeconds?.let { put("durationSeconds", it) }
            }
            return json
        }
    }
}
