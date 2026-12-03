package com.example.browserbridge.hls

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Parses HLS M3U8 manifests and extracts stream information.
 *
 * Features:
 * - Master playlist and media playlist parsing
 * - EXT-X-STREAM-INF variant extraction (bandwidth, resolution, codecs, fps)
 * - EXT-X-MEDIA audio/subtitle rendition extraction (with URI attribute)
 * - EXTINF duration extraction and aggregation across segments
 * - Relative URL resolution using java.net.URI.resolve()
 * - Codec classification for AVC, HEVC, AV1, AAC, AC-3 and other common identifiers
 * - Attribute parsing with quoted values containing commas
 * - Empty and malformed playlist validation
 */
class HlsAnalyzer(private val client: OkHttpClient) {

    companion object {
        const val TAG = "HlsAnalyzer"

        /** Shared OkHttpClient used across all analyzer instances to reuse connections. */
        val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
        }

        fun toJson(result: HlsAnalysisResult): String {
            val sb = StringBuilder()
            sb.append("{")
            sb.append("\"url\":${quote(result.url)},")
            sb.append("\"isMasterPlaylist\":${result.isMasterPlaylist},")
            sb.append("\"contentType\":${quote(result.contentType)},")
            sb.append("\"segmentUrls\":[${result.segmentUrls.joinToString(",") { quote(it) }}],")
            sb.append("\"durationSeconds\":${if (result.durationSeconds != null) result.durationSeconds else "null"},")
            sb.append("\"error\":${if (result.error != null) quote(result.error) else "null"},")
            sb.append("\"hasSegmentMap\":${result.hasSegmentMap},")
            sb.append("\"hasByterange\":${result.hasByterange},")
            sb.append("\"discontinuityCount\":${result.discontinuityCount},")
            sb.append("\"segmentCount\":${result.segmentCount},")
            // variants
            sb.append("\"variants\":[")
            result.variants.forEachIndexed { i, v ->
                if (i > 0) sb.append(",")
                sb.append("{")
                sb.append("\"url\":${quote(v.url)},")
                sb.append("\"bandwidth\":${v.bandwidth},")
                sb.append("\"averageBandwidth\":${v.averageBandwidth ?: "null"},")
                sb.append("\"resolution\":${v.resolution?.let { quote(it) } ?: "null"},")
                sb.append("\"videoCodec\":${v.videoCodec?.let { quote(it) } ?: "null"},")
                sb.append("\"audioCodec\":${v.audioCodec?.let { quote(it) } ?: "null"},")
                sb.append("\"framesPerSecond\":${v.framesPerSecond ?: "null"},")
                sb.append("\"videoRange\":${v.videoRange?.let { quote(it) } ?: "null"},")
                sb.append("\"audioGroup\":${v.audioGroup?.let { quote(it) } ?: "null"},")
                sb.append("\"subtitleGroup\":${v.subtitleGroup?.let { quote(it) } ?: "null"}")
                sb.append("}")
            }
            sb.append("],")
            // audioTracks
            sb.append("\"audioTracks\":[")
            result.audioTracks.forEachIndexed { i, t ->
                if (i > 0) sb.append(",")
                sb.append("{")
                sb.append("\"name\":${quote(t.name)},")
                sb.append("\"language\":${t.language?.let { quote(it) } ?: "null"},")
                sb.append("\"groupId\":${t.groupId?.let { quote(it) } ?: "null"},")
                sb.append("\"default\":${t.isDefault},")
                sb.append("\"autoselect\":${t.isAutoselect},")
                sb.append("\"forced\":${t.isForced}")
                sb.append("}")
            }
            sb.append("],")
            // subtitleTracks
            sb.append("\"subtitleTracks\":[")
            result.subtitleTracks.forEachIndexed { i, t ->
                if (i > 0) sb.append(",")
                sb.append("{")
                sb.append("\"name\":${quote(t.name)},")
                sb.append("\"language\":${t.language?.let { quote(it) } ?: "null"},")
                sb.append("\"groupId\":${t.groupId?.let { quote(it) } ?: "null"},")
                sb.append("\"default\":${t.isDefault},")
                sb.append("\"autoselect\":${t.isAutoselect},")
                sb.append("\"forced\":${t.isForced}")
                sb.append("}")
            }
            sb.append("]")
            sb.append("}")
            return sb.toString()
        }

        private fun quote(s: String): String = "\"${s.replace("\\", "\\\\").replace("\"", "\\\"")}\""
    }

    /**
     * Analyzes an HLS manifest URL asynchronously.
     */
    fun analyzeAsync(url: String, headers: Map<String, String> = emptyMap(),
                     callback: (HlsAnalysisResult) -> Unit) {
        Thread {
            try {
                val result = analyze(url, headers)
                callback(result)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to analyze HLS stream: ${e.message}", e)
                callback(HlsAnalysisResult(
                    url = url,
                    isMasterPlaylist = false,
                    contentType = "",
                    segmentUrls = listOf(),
                    variants = listOf(),
                    audioTracks = listOf(),
                    subtitleTracks = listOf(),
                    durationSeconds = null,
                    error = "Analysis failed: ${e.message}"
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
            Log.e(TAG, "Failed to parse manifest content: ${e.message}")
            HlsAnalysisResult(
                url = url,
                isMasterPlaylist = false,
                contentType = "",
                segmentUrls = listOf(),
                variants = listOf(),
                audioTracks = listOf(),
                subtitleTracks = listOf(),
                durationSeconds = null,
                error = "Parse failed: ${e.message}"
            )
        }
    }

    /**
     * Synchronously analyzes an HLS manifest by fetching it with optional headers.
     * Supplied headers are preserved for fetching master manifests, variant manifests
     * and media playlists.
     */
    fun analyze(url: String, headers: Map<String, String> = emptyMap()): HlsAnalysisResult {
        return try {
            val response = fetchManifest(url, headers)
            if (!response.isSuccessful) {
                val contentType = response.header("Content-Type") ?: ""
                val message = "HTTP ${response.code}: ${response.message}"
                response.close()
                Log.w(TAG, "Manifest fetch failed: $url → $message")
                return HlsAnalysisResult(
                    url = url,
                    isMasterPlaylist = false,
                    contentType = contentType,
                    error = message
                )
            }
            val content = response.body?.string() ?: ""
            val contentType = response.header("Content-Type") ?: ""
            response.close()

            Log.d(TAG, "Fetched HLS manifest: $url (type=$contentType)")

            parseManifest(url, content, contentType)
        } catch (e: SocketTimeoutException) {
            Log.e(TAG, "Timeout fetching manifest: ${e.message}")
            HlsAnalysisResult(
                url = url,
                isMasterPlaylist = false,
                contentType = "",
                error = "Timeout fetching manifest: ${e.message}"
            )
        } catch (e: IOException) {
            Log.e(TAG, "Network failure fetching manifest: ${e.message}")
            HlsAnalysisResult(
                url = url,
                isMasterPlaylist = false,
                contentType = "",
                segmentUrls = listOf(),
                variants = listOf(),
                audioTracks = listOf(),
                subtitleTracks = listOf(),
                durationSeconds = null,
                error = "Network failure: ${e.message}"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch manifest: ${e.message}")
            HlsAnalysisResult(
                url = url,
                isMasterPlaylist = false,
                contentType = "",
                segmentUrls = listOf(),
                variants = listOf(),
                audioTracks = listOf(),
                subtitleTracks = listOf(),
                durationSeconds = null,
                error = "Fetch failed: ${e.message}"
            )
        }
    }

    private fun fetchManifest(url: String, headers: Map<String, String>): Response {
        val builder = Request.Builder().url(url)
        // Preserve caller-supplied headers; do not unconditionally override User-Agent
        for ((key, value) in headers) {
            builder.header(key, value)
        }
        // Only set a default User-Agent if none was supplied
        if (!headers.containsKey("User-Agent") && !headers.containsKey("user-agent")) {
            builder.header("User-Agent",
                "Mozilla/5.0 (Android; Mobile; rv:109.0) Gecko/20100101 Firefox/115.0")
        }
        return client.newCall(builder.build()).execute()
    }

    private fun parseManifest(baseUri: String, content: String, contentType: String): HlsAnalysisResult {
        // Convert to list to allow multiple iterations
        val lines = content.lines().toList()

        // Validate: must start with #EXTM3U (allowing leading whitespace/BOM)
        val hasExtM3u = lines.any { it.trim().startsWith("#EXTM3U") }
        if (!hasExtM3u) {
            // Not a valid HLS manifest
            return HlsAnalysisResult(
                url = baseUri,
                isMasterPlaylist = false,
                contentType = contentType,
                segmentUrls = emptyList(),
                variants = emptyList(),
                audioTracks = emptyList(),
                subtitleTracks = emptyList(),
                durationSeconds = null,
                error = "Invalid manifest: missing #EXTM3U header"
            )
        }

        // Check if it's a master playlist or media playlist.
        // Match the full tag name ("#EXT-X-MEDIA:") so that media-playlist tags such as
        // "#EXT-X-MEDIA-SEQUENCE:0" are not mistaken for renditions.
        val hasStreamInf = lines.any { it.trim().startsWith("#EXT-X-STREAM-INF:") }
        val hasMediaTag = lines.any { it.trim().startsWith("#EXT-X-MEDIA:") }
        val isMasterPlaylist = hasStreamInf || hasMediaTag

        return if (isMasterPlaylist) {
            parseMasterPlaylist(baseUri, lines, contentType)
        } else {
            parseMediaPlaylist(baseUri, lines, contentType)
        }
    }

    private fun parseMasterPlaylist(baseUrl: String, lines: List<String>, contentType: String): HlsAnalysisResult {
        val variants = mutableListOf<HlsVariant>()
        val audioTracks = mutableListOf<HlsAudioTrack>()
        val subtitleTracks = mutableListOf<HlsSubtitleTrack>()

        // Collect standalone EXT-X-MEDIA entries first (for rendition association)
        val mediaEntries = mutableMapOf<String, HlsAudioTrack>()
        val subtitleEntries = mutableMapOf<String, HlsSubtitleTrack>()

        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()

            if (line.startsWith("#EXT-X-MEDIA:")) {
                val type = parseAttribute(line, "TYPE")
                val uri = parseAttribute(line, "URI")
                val name = parseAttribute(line, "NAME") ?: "Unknown"
                val language = parseAttribute(line, "LANGUAGE")
                val characteristics = parseAttribute(line, "CHARACTERISTICS")
                val groupId = parseAttribute(line, "GROUP-ID")
                val defaultAttr = parseAttribute(line, "DEFAULT") ?: "NO"
                val autoselect = parseAttribute(line, "AUTOSELECT") ?: "NO"
                val forced = parseAttribute(line, "FORCED") ?: "NO"
                val instreamId = parseAttribute(line, "INSTREAM-ID")

                val resolvedUrl = if (uri != null) resolveUrl(baseUrl, uri) else null

                when (type) {
                    "AUDIO" -> {
                        val track = HlsAudioTrack(
                            url = resolvedUrl,
                            name = name,
                            language = language,
                            characteristics = characteristics,
                            intrinsic = false,
                            groupId = groupId,
                            isDefault = defaultAttr.equals("YES", ignoreCase = true),
                            isAutoselect = autoselect.equals("YES", ignoreCase = true),
                            isForced = forced.equals("YES", ignoreCase = true),
                            instreamId = instreamId
                        )
                        audioTracks.add(track)
                        if (groupId != null) {
                            mediaEntries[groupId] = track
                        }
                    }
                    "SUBTITLES" -> {
                        val track = HlsSubtitleTrack(
                            url = resolvedUrl,
                            name = name,
                            language = language,
                            characteristics = characteristics,
                            intrinsic = false,
                            groupId = groupId,
                            isDefault = defaultAttr.equals("YES", ignoreCase = true),
                            isAutoselect = autoselect.equals("YES", ignoreCase = true),
                            isForced = forced.equals("YES", ignoreCase = true),
                            instreamId = instreamId
                        )
                        subtitleTracks.add(track)
                        if (groupId != null) {
                            subtitleEntries[groupId] = track
                        }
                    }
                }
            }

            i++
        }

        // Second pass: parse EXT-X-STREAM-INF entries
        i = 0
        while (i < lines.size) {
            val line = lines[i].trim()

            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                // Parse attributes from the tag line itself
                val bandwidth = parseAttribute(line, "BANDWIDTH")?.toIntOrNull() ?: 0
                val avgBandwidth = parseAttribute(line, "AVERAGE-BANDWIDTH")?.toIntOrNull()
                val resolution = parseAttribute(line, "RESOLUTION")
                val codecs = parseAttribute(line, "CODECS")
                val videoCodec = classifyVideoCodec(codecs)
                val audioCodec = classifyAudioCodec(codecs)
                val fps = parseAttribute(line, "FRAME-RATE")?.toFloatOrNull()
                val audioGroup = parseAttribute(line, "AUDIO")
                val subtitleGroup = parseAttribute(line, "SUBTITLES")
                val videoRange = parseAttribute(line, "VIDEO-RANGE")

                // The variant URL is on the next non-comment, non-empty line
                val variantUrl = resolveUrl(baseUrl, getNextNonCommentLine(lines, i + 1))

                if (variantUrl != null) {
                    // Associate audio and subtitle renditions by group reference
                    var associatedAudio: List<HlsAudioTrack> = audioTracks
                    var associatedSubtitles: List<HlsSubtitleTrack> = subtitleTracks
                    if (audioGroup != null) {
                        associatedAudio = audioTracks.filter { it.groupId == audioGroup }
                    }
                    if (subtitleGroup != null) {
                        associatedSubtitles = subtitleTracks.filter { it.groupId == subtitleGroup }
                    }

                    variants.add(HlsVariant(
                        url = variantUrl,
                        bandwidth = bandwidth,
                        averageBandwidth = avgBandwidth,
                        resolution = resolution,
                        videoCodec = videoCodec,
                        audioCodec = audioCodec,
                        framesPerSecond = fps,
                        videoRange = videoRange,
                        audioGroup = audioGroup,
                        subtitleGroup = subtitleGroup,
                        associatedAudio = associatedAudio,
                        associatedSubtitles = associatedSubtitles
                    ))
                }

                // Skip past this STREAM-INF block: advance to the next tag or URL line
                var j = i + 1
                while (j < lines.size && !lines[j].trim().startsWith("#")) {
                    j++
                }
                i = j
                continue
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
        var totalDuration = 0.0
        var hasSegmentMap = false
        var hasByterange = false
        var discontinuityCount = 0
        var segmentCount = 0

        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()

            // Parse EXT-X-MAP for segment header URI
            if (line.startsWith("#EXT-X-MAP:")) {
                val mapUri = parseAttribute(line, "URI")
                if (mapUri != null) {
                    hasSegmentMap = true
                }
            }

            // Parse EXT-X-DISCONTINUITY tag
            if (line == "#EXT-X-DISCONTINUITY") {
                discontinuityCount++
            }

            // Parse EXT-X-BYTERANGE on the segment URL line or preceding tag
            if (line.startsWith("#EXT-X-BYTERANGE:")) {
                hasByterange = true
            }

            // Parse duration from #EXTINF:<duration>,<optional title>
            if (line.startsWith("#EXTINF:")) {
                val durationPart = line.substringAfter("#EXTINF:").substringBefore(",").trim()
                val dur = durationPart.toDoubleOrNull()
                if (dur != null) {
                    totalDuration += dur
                }
            }

            // Collect segment URLs (non-comment, non-empty lines)
            if (!line.startsWith("#") && line.isNotEmpty()) {
                val segmentUrl = resolveUrl(baseUrl, line)
                if (segmentUrl != null) {
                    segments.add(segmentUrl)
                    segmentCount++
                }
            }

            i++
        }

        return HlsAnalysisResult(
            url = baseUrl,
            isMasterPlaylist = false,
            segmentUrls = segments,
            durationSeconds = if (totalDuration > 0) totalDuration else null,
            contentType = contentType,
            hasSegmentMap = hasSegmentMap,
            hasByterange = hasByterange,
            discontinuityCount = discontinuityCount,
            segmentCount = segmentCount
        )
    }

    /**
     * Resolves a relative URL against a base URL using java.net.URI.resolve().
     * Handles ../, ./, absolute paths, and protocol-relative URLs.
     */
    internal fun resolveUrl(baseUrl: String, relativeUrl: String?): String? {
        if (relativeUrl == null || relativeUrl.isEmpty()) return null
        val trimmed = relativeUrl.trim()
        if (trimmed.isEmpty()) return null

        // Already absolute
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return trimmed
        }

        try {
            val baseUri = URI(baseUrl)
            val resolved = baseUri.resolve(trimmed)
            val result = resolved.toString()
            // java.net.URI.resolve() does not remove leading "../" segments that
            // would climb above the authority (e.g. http://example.com/../a.ts
            // stays literal). Normalize those so paths match RFC 3986 expectations.
            return normalizeDotSegments(result)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to resolve URL: $trimmed against $baseUrl", e)
            return trimmed
        }
    }

    /**
     * Removes leading "../" / "./" segments that survived URI.resolve().
     * Only applies to absolute http(s) URLs.
     */
    private fun normalizeDotSegments(url: String): String {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return url
        val schemeEnd = url.indexOf("://") + 3
        val authorityEnd = url.indexOf('/', schemeEnd).let { if (it < 0) return url else it }
        val schemeAndAuthority = url.substring(0, authorityEnd)
        val path = url.substring(authorityEnd)

        var changed = false
        val stack = ArrayDeque<String>()
        for (segment in path.split('/')) {
            when (segment) {
                ".." -> {
                    changed = true
                    // Never climb above the root: keep the leading empty
                    // segment that represents the path's leading "/".
                    if (stack.size > 1) stack.removeLast()
                }
                "." -> changed = true
                else -> stack.addLast(segment)
            }
        }
        if (!changed) return url
        return schemeAndAuthority + stack.joinToString("/")
    }

    /**
     * Parses an attribute value from a tag line.
     * Supports quoted values containing commas (e.g. CODECS="avc1.42e01e,mp4a.40.2")
     * and unquoted values.
     */
    internal fun parseAttribute(tag: String, attr: String): String? {
        // Quoted value: ATTR="value" — value may contain commas
        val quotedPattern = Regex("""$attr="([^"]*)"""")
        val quotedMatch = quotedPattern.find(tag)
        if (quotedMatch != null) {
            return quotedMatch.groupValues[1]
        }
        // Unquoted value: ATTR=value — value ends at comma or end of string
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

    // ── Codec classification ──────────────────────────────────────────────

    private fun classifyVideoCodec(codecs: String?): String? {
        if (codecs.isNullOrBlank()) return null
        // CODECS="avc1.42e01e,mp4a.40.2" — split on comma but respect quotes
        val parts = splitCodecs(codecs)
        return parts.firstOrNull { it.startsWith("avc1", ignoreCase = true) ||
            it.startsWith("avc3", ignoreCase = true) ||
            it.startsWith("hev1", ignoreCase = true) ||
            it.startsWith("hvc1", ignoreCase = true) ||
            it.startsWith("av01", ignoreCase = true) ||
            it.startsWith("vp9", ignoreCase = true) ||
            it.startsWith("vp8", ignoreCase = true) ||
            it.startsWith("dvh1", ignoreCase = true) ||
            it.startsWith("dvhe", ignoreCase = true) }
    }

    private fun classifyAudioCodec(codecs: String?): String? {
        if (codecs.isNullOrBlank()) return null
        val parts = splitCodecs(codecs)
        return parts.firstOrNull { it.startsWith("mp4a", ignoreCase = true) ||
            it.startsWith("aacl", ignoreCase = true) ||
            it.startsWith("ac-3", ignoreCase = true) ||
            it.startsWith("ac3", ignoreCase = true) ||
            it.startsWith("ec-3", ignoreCase = true) ||
            it.startsWith("ec3", ignoreCase = true) ||
            it.startsWith("opus", ignoreCase = true) ||
            it.startsWith("flac", ignoreCase = true) ||
            it.startsWith("mp3", ignoreCase = true) ||
            it.startsWith("vorbis", ignoreCase = true) }
    }

    /**
     * Splits a CODECS attribute value on commas, respecting quoted sections.
     * CODECS="avc1.42e01e,mp4a.40.2" → ["avc1.42e01e", "mp4a.40.2"]
     */
    private fun splitCodecs(codecs: String): List<String> {
        val result = mutableListOf<String>()
        var current = StringBuilder()
        var inQuotes = false
        for (ch in codecs) {
            when {
                ch == '"' -> inQuotes = !inQuotes
                ch == ',' && !inQuotes -> {
                    result.add(current.toString().trim())
                    current.setLength(0)
                }
                else -> current.append(ch)
            }
        }
        if (current.isNotEmpty()) {
            result.add(current.toString().trim())
        }
        return result
    }
}
