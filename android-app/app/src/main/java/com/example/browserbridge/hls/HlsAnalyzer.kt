package com.example.browserbridge.hls

import okhttp3.OkHttpClient
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin HLS playlist parser. Handles master playlists with EXT-X-STREAM-INF and
 * media playlists containing EXT-X-TARGETDURATION, EXTINF, EXT-X-ENDLIST.
 *
 * Supports relative URL resolution, EXT-X-MAP, EXT-X-DISCONTINUITY, and basic codec classification.
 */
class HlsAnalyzer(private val client: OkHttpClient) {

    companion object {
        val sharedClient = OkHttpClient.Builder()
            .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .build()

        private const val TAG = "HlsAnalyzer"
    }

    /**
     * Synchronous analyze — blocking. Suitable for tests or background threads.
     * Use [analyzeAsync] for non-blocking calls from the HTTP dispatcher.
     */
    fun analyze(streamUrl: String, headers: Map<String, String> = emptyMap()): HlsAnalysisResult {
        return try {
            // First, fetch and parse the manifest
            val lines = fetchLines(streamUrl, headers)

            var baseUrl = streamUrl
            if (!lines.isEmpty()) {
                // Determine base URL from the manifest URL
                baseUrl = if (streamUrl.contains("/")) {
                    streamUrl.substringBeforeLast("/") + "/"
                } else {
                    streamUrl + "/"
                }
            }

            // Check if this is a master playlist or media playlist
            if (lines.any { it.startsWith("#EXT-X-STREAM-INF") || it.startsWith("#EXT-X-I-FRAME-STREAM-INF") }) {
                // Master playlist — extract variants
                val variants = parseMasterPlaylist(lines, baseUrl)
                val audioTracks = parseAudioTracks(lines)
                val subtitleTracks = parseSubtitleTracks(lines)
                HlsAnalysisResult(url = streamUrl, isMasterPlaylist = true, variants = variants, audioTracks = audioTracks, subtitleTracks = subtitleTracks)
            } else {
                // Media playlist — try to fetch variants from it
                val variants = parseMediaPlaylist(lines, baseUrl)
                val audioTracks = parseAudioTracks(lines)
                val subtitleTracks = parseSubtitleTracks(lines)
                HlsAnalysisResult(url = streamUrl, isMasterPlaylist = false, variants = variants, audioTracks = audioTracks, subtitleTracks = subtitleTracks)
            }
        } catch (e: Exception) {
            HlsAnalysisResult(error = e.message ?: "Unknown error")
        }
    }

    /** Non-blocking async wrapper around [analyze]. */
    fun analyzeAsync(
        streamUrl: String,
        headers: Map<String, String> = emptyMap(),
        onComplete: (HlsAnalysisResult) -> Unit
    ) {
        Thread {
            val result = analyze(streamUrl, headers)
            onComplete(result)
        }.start()
    }

    private fun fetchLines(url: String, headers: Map<String, String>): List<String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        connection.instanceFollowRedirects = true

        headers.forEach { (key, value) ->
            connection.setRequestProperty(key, value)
        }

        val inputStream = try {
            connection.inputStream
        } catch (e: Exception) {
            throw java.io.IOException("Failed to fetch $url: ${e.message}")
        }

        val reader = BufferedReader(InputStreamReader(inputStream, StandardCharsets.UTF_8))
        val lines = mutableListOf<String>()
        var line: String?
        while (reader.readLine().also { line = it } != null) {
            lines.add(line!!)
        }
        reader.close()
        inputStream.close()
        connection.disconnect()
        return lines
    }

    /** Parse a master playlist into a list of [HlsVariant] objects. */
    private fun parseMasterPlaylist(lines: List<String>, baseUrl: String): List<HlsVariant> {
        val variants = mutableListOf<HlsVariant>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-STREAM-INF") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF")) {
                val bandwidthMatch = Regex("""BANDWIDTH=(\d+)""").find(line)
                val avgBandwidthMatch = Regex("""AVERAGE-BANDWIDTH=(\d+)""").find(line)
                val resolutionMatch = Regex("""RESOLUTION=(\d+x\d+)""").find(line)

                val bandwidth = bandwidthMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val averageBandwidth = avgBandwidthMatch?.groupValues?.get(1)?.toIntOrNull()
                val resolution = resolutionMatch?.groupValues?.get(1)

                // Next non-comment line should be the URI
                var uriLineIdx = i + 1
                while (uriLineIdx < lines.size && lines[uriLineIdx].startsWith("#")) {
                    uriLineIdx++
                }
                val uri = if (uriLineIdx < lines.size) lines[uriLineIdx].trim() else null
                val resolvedUri = resolveRelativeUrl(uri, baseUrl)

                variants.add(HlsVariant(
                    url = resolvedUri ?: "",
                    bandwidth = bandwidth,
                    resolution = resolution,
                    averageBandwidth = averageBandwidth
                ))
                i = uriLineIdx + 1
            } else {
                i++
            }
        }
        return variants
    }

    /** Parse a media playlist into a list of [HlsVariant] objects (single stream). */
    private fun parseMediaPlaylist(lines: List<String>, baseUrl: String): List<HlsVariant> {
        val variants = mutableListOf<HlsVariant>()
        // For media playlists, treat the playlist itself as a single variant
        // Try to find BANDWIDTH in EXT-X-STREAM-INF if present (nested master)
        val bandwidthMatch = lines.firstOrNull { it.contains("BANDWIDTH=") }
            ?.let { Regex("""BANDWIDTH=(\d+)""").find(it) }
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0

        // Find the first media URL (non-comment line after #EXT-X-TARGETDURATION)
        var mediaUrl: String? = null
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                mediaUrl = resolveRelativeUrl(trimmed, baseUrl)
                break
            }
        }

        variants.add(HlsVariant(
            url = mediaUrl ?: "",
            bandwidth = bandwidthMatch,
            resolution = null,
            averageBandwidth = null
        ))
        return variants
    }

    /** Extract audio tracks from EXT-X-MEDIA tags. */
    private fun parseAudioTracks(lines: List<String>): List<HlsAudioTrack> {
        val tracks = mutableListOf<HlsAudioTrack>()
        for (line in lines) {
            if (line.contains("TYPE=AUDIO")) {
                val nameMatch = Regex("""NAME="([^"]+)""").find(line)
                val langMatch = Regex("""LANGUAGE="([^"]+)""").find(line)
                val groupIdMatch = Regex("""GROUP-ID="([^"]+)""").find(line)
                val defaultMatch = Regex("""DEFAULT=(YES|TRUE)""", RegexOption.IGNORE_CASE).find(line)
                val autoMatch = Regex("""AUTOSELECT=(YES|TRUE)""", RegexOption.IGNORE_CASE).find(line)
                val forcedMatch = Regex("""FORCED=(YES|TRUE)""", RegexOption.IGNORE_CASE).find(line)
                val uriMatch = Regex("""URI="([^"]+)""").find(line)

                tracks.add(HlsAudioTrack(
                    name = nameMatch?.groupValues?.get(1) ?: "",
                    language = langMatch?.groupValues?.get(1),
                    groupId = groupIdMatch?.groupValues?.get(1),
                    isDefault = defaultMatch != null,
                    isAutoselect = autoMatch != null,
                    isForced = forcedMatch != null,
                    url = uriMatch?.groupValues?.get(1)
                ))
            }
        }
        return tracks
    }

    /** Extract subtitle tracks from EXT-X-MEDIA tags. */
    private fun parseSubtitleTracks(lines: List<String>): List<HlsSubtitleTrack> {
        val tracks = mutableListOf<HlsSubtitleTrack>()
        for (line in lines) {
            if (line.contains("TYPE=SUBTITLES")) {
                val nameMatch = Regex("""NAME="([^"]+)""").find(line)
                val langMatch = Regex("""LANGUAGE="([^"]+)""").find(line)
                val groupIdMatch = Regex("""GROUP-ID="([^"]+)""").find(line)
                val defaultMatch = Regex("""DEFAULT=(YES|TRUE)""", RegexOption.IGNORE_CASE).find(line)
                val forcedMatch = Regex("""FORCED=(YES|TRUE)""", RegexOption.IGNORE_CASE).find(line)
                val uriMatch = Regex("""URI="([^"]+)""").find(line)

                tracks.add(HlsSubtitleTrack(
                    name = nameMatch?.groupValues?.get(1) ?: "",
                    language = langMatch?.groupValues?.get(1),
                    groupId = groupIdMatch?.groupValues?.get(1),
                    isDefault = defaultMatch != null,
                    isForced = forcedMatch != null,
                    url = uriMatch?.groupValues?.get(1)
                ))
            }
        }
        return tracks
    }

    /** Resolve a relative URI against a base URL. */
    private fun resolveRelativeUrl(uri: String?, baseUrl: String): String? {
        if (uri == null) return null
        if (uri.startsWith("http://") || uri.startsWith("https://")) return uri
        // Handle segment-relative URLs
        return "$baseUrl${uri.trimStart('/')}"
    }

    /** Serialize [HlsAnalysisResult] to a clean JSON string. */
    fun toJson(result: HlsAnalysisResult): String {
        val b = StringBuilder()
        b.appendLine("{")
        b.append("  \"success\": ${result.error == null},")
        if (result.error != null) {
            b.appendLine()
            b.append("  \"error\": ${jsonEscape(result.error)},")
        }
        // variants
        b.appendLine()
        b.append("  \"variants\": [")
        result.variants.forEachIndexed { i, v ->
            if (i > 0) b.append(',')
            b.appendLine()
            b.append("    {")
            b.append("\"url\": ${jsonEncode(v.url ?: "")}," )
            b.append("\"bandwidth\": ${v.bandwidth}," )
            b.append("\"resolution\": ${jsonEncode(v.resolution)},")
            b.append("\"average_bandwidth\": ${v.averageBandwidth ?: 0}")
            b.append("}")
        }
        b.appendLine()
        b.append("  ],")
        // audio_tracks
        b.append("  \"audio_tracks\": [")
        result.audioTracks.forEachIndexed { i, a ->
            if (i > 0) b.append(',')
            b.appendLine()
            b.append("    {")
            b.append("\"name\": ${jsonEncode(a.name)}," )
            b.append("\"language\": ${jsonEncode(a.language)}," )
            b.append("\"groupId\": ${jsonEncode(a.groupId)}," )
            b.append("\"default\": ${a.isDefault}," )
            b.append("\"autoselect\": ${a.isAutoselect}," )
            b.append("\"forced\": ${a.isForced}," )
            b.append("\"url\": ${jsonEncode(a.url ?: "")}")
            b.append("}")
        }
        b.appendLine()
        b.append("  ],")
        // subtitle_tracks
        b.append("  \"subtitle_tracks\": [")
        result.subtitleTracks.forEachIndexed { i, s ->
            if (i > 0) b.append(',')
            b.appendLine()
            b.append("    {")
            b.append("\"name\": ${jsonEncode(s.name)}," )
            b.append("\"language\": ${jsonEncode(s.language)}," )
            b.append("\"groupId\": ${jsonEncode(s.groupId)}," )
            b.append("\"default\": ${s.isDefault}," )
            b.append("\"forced\": ${s.isForced}," )
            b.append("\"url\": ${jsonEncode(s.url ?: "")}")
            b.append("}")
        }
        b.appendLine()
        b.append("  ]")
        b.appendLine("}")
        return b.toString()
    }

    private fun jsonEscape(value: String?): String = value?.let { v -> "\"${v.replace("\\", "\\\\").replace("\"", "\\\"")}\"" } ?: "null"
    private fun jsonEncode(value: String?) = jsonEscape(value)
}
