package com.example.browserbridge

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.buffer
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.MalformedURLException
import java.net.URL
import java.util.Locale
import java.text.SimpleDateFormat

/**
 * Represents a single media variant (resolution + bandwidth combo) from an HLS master playlist.
 */
data class HlsVariant(
    /** URL of the variant playlist (absolute) */
    val url: String,
    /** Resolution as width x height; null if not specified */
    val resolution: Pair<Int, Int>? = null,
    /** Bandwidth in bits per second from #EXT-X-STREAM-INF */
    val bandwidth: Long = 0L,
    /** Average bandwidth in bits per second */
    val avgBandwidth: Long = 0L,
    /** Codecs string from #EXT-X-STREAM-INF, e.g. "avc1.42E01E,mp4a.40.2" */
    val codecs: String = "",
    /** Video profile string from #EXT-X-STREAM-INF, e.g. "hev1.2.4.L120.90" */
    val videoProfile: String = "",
    /** Video range from #EXT-X-STREAM-INF, e.g. "SDR" or "HDR" */
    val videoRange: String = ""
)

/**
 * Represents an audio or subtitle rendition track found in #EXT-X-MEDIA tags.
 */
data class HlsTrack(
    /** URL of the track playlist */
    val url: String,
    /** Track name from NAME= attribute */
    val name: String = "",
    /** Language code, e.g. "en", "fr", "es" */
    val language: String = "",
    /** Group-ID from #EXT-X-MEDIA tag */
    val groupId: String = "",
    /** CHARACTERISTICS from #EXT-X-MEDIA tag, e.g. "public.accessi descr" */
    val characteristics: String = ""
)

/**
 * Parsed result of an HLS manifest analysis.
 * Contains all extracted information from master and media playlists.
 */
data class HlsManifestResult(
    /** Source URL of the manifest */
    val sourceUrl: String,
    /** True if this was a master playlist (has #EXT-X-STREAM-INF) */
    val isMasterPlaylist: Boolean,
    /** List of video variants (resolution + bandwidth combos) */
    val variants: List<HlsVariant>,
    /** List of audio tracks from #EXT-X-MEDIA tags */
    val audioTracks: List<HlsTrack>,
    /** List of subtitle tracks from #EXT-X-MEDIA tags */
    val subtitleTracks: List<HlsTrack>,
    /** List of absolute segment URLs (from media playlist) */
    val segments: List<String> = emptyList(),
    /** Error message if parsing failed; null if successful */
    val errorMessage: String? = null
)

/**
 * Analyzes HLS (M3U8) manifests.
 * Fetches the manifest via OkHttp and parses variants, tracks, and segments.
 * All network operations are synchronous for simplicity within the NanoHTTPD bridge flow.
 */
class HlsAnalyzer private constructor() {

    /** Timeout for HTTP manifest fetch in milliseconds */
    private const val FETCH_TIMEOUT_MS = 15000

    /** Maximum manifest content size in bytes (1 MB) */
    private const val MAX_MANIFEST_SIZE = 1024 * 1024

    /** Regex to match EXT-X-STREAM-INF tag attributes */
    private val streamInfAttrRegex = """
        (?:
          BANDWIDTH=(\d+) |
          AVERAGE-BANDWIDTH=(\d+) |
          RESOLUTION=(\d+)x(\d+) |
          CODECS="([^"]*)" |
          VIDEO="([^"]*)" |
          VIDEO-RANGE="([^"]*)" |
          AVERAGE-BANDWIDTH=(\d+) |
          RESOLUTION=(\d+)x(\d+) |
          CODECS="([^"]*)" |
          VIDEO="([^"]*)" |
          VIDEO-RANGE="([^"]*)"
        )
        """.trimIndent()

    /** Companion object holds factory methods and shared OkHttp client */
    companion object {
        /** Factory function: fetch and parse an HLS manifest synchronously */
        suspend fun analyze(
            manifestUrl: String,
            headers: Map<String, String> = emptyMap()
        ): HlsManifestResult {
            return try {
                val urlObj = URL(manifestUrl)
                val request = Request.Builder()
                    .url(urlObj)
                    .addHeader("Accept", "application/vnd.apple.mpegurl, audio/mpegurl, */*")
                    .headers(headers.toHttpHeaders())
                    .build()

                val client = OkHttpClient.Builder()
                    .connectTimeout(FETCH_TIMEOUT_MS.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
                    .readTimeout(FETCH_TIMEOUT_MS.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
                    .build()

                val response = client.newCall(request).execute()
                if (!response.isSuccessful) {
                    return HlsManifestResult(
                        sourceUrl = manifestUrl,
                        isMasterPlaylist = false,
                        variants = emptyList(),
                        audioTracks = emptyList(),
                        subtitleTracks = emptyList(),
                        errorMessage = "HTTP ${response.code}: ${response.message}"
                    )
                }

                val body = response.body
                if (body == null) {
                    return HlsManifestResult(
                        sourceUrl = manifestUrl, isMasterPlaylist = false,
                        variants = emptyList(), audioTracks = emptyList(), subtitleTracks = emptyList(),
                        errorMessage = "Empty response body"
                    )
                }

                // Read content with size limit
                val buffer = buffer(body.source())
                val content: String
                try {
                    content = buffer.readUtf8()
                } catch (e: Exception) {
                    return HlsManifestResult(
                        sourceUrl = manifestUrl, isMasterPlaylist = false,
                        variants = emptyList(), audioTracks = emptyList(), subtitleTracks = emptyList(),
                        errorMessage = "Failed to read manifest: ${e.message}"
                    )
                }

                if (content.length > MAX_MANIFEST_SIZE) {
                    return HlsManifestResult(
                        sourceUrl = manifestUrl, isMasterPlaylist = false,
                        variants = emptyList(), audioTracks = emptyList(), subtitleTracks = emptyList(),
                        errorMessage = "Manifest too large (${content.length} bytes)"
                    )
                }

                parseManifest(content, manifestUrl)
            } catch (e: IOException) {
                HlsManifestResult(
                    sourceUrl = manifestUrl, isMasterPlaylist = false,
                    variants = emptyList(), audioTracks = emptyList(), subtitleTracks = emptyList(),
                    errorMessage = "Network error: ${e.message}"
                )
            } catch (e: Exception) {
                HlsManifestResult(
                    sourceUrl = manifestUrl, isMasterPlaylist = false,
                    variants = emptyList(), audioTracks = emptyList(), subtitleTracks = emptyList(),
                    errorMessage = "Analyzer error: ${e.message}"
                )
            }
        }

        /** Convert HlsManifestResult to a JSON object for sending over the bridge. */
        fun toJson(result: HlsManifestResult): JSONObject {
            val json = JSONObject().apply {
                put("sourceUrl", result.sourceUrl)
                put("isMasterPlaylist", result.isMasterPlaylist)
                if (result.errorMessage != null) put("error", result.errorMessage)
            }

            // Variants array
            val variantsArray = JSONArray()
            for (v in result.variants) {
                val obj = JSONObject()
                obj.put("url", v.url)
                obj.put("bandwidth", v.bandwidth)
                obj.put("avgBandwidth", v.avgBandwidth)
                obj.put("codecs", v.codecs)
                obj.put("videoProfile", v.videoProfile)
                obj.put("videoRange", v.videoRange)
                if (v.resolution != null) {
                    val resObj = JSONObject()
                    resObj.put("width", v.resolution.first)
                    resObj.put("height", v.resolution.second)
                    obj.put("resolution", resObj)
                }
                variantsArray.put(obj)
            }
            json.put("variants", variantsArray)

            // Audio tracks array
            val audioArray = JSONArray()
            for (t in result.audioTracks) {
                val obj = JSONObject()
                obj.put("url", t.url)
                obj.put("name", t.name)
                obj.put("language", t.language)
                obj.put("groupId", t.groupId)
                audioArray.put(obj)
            }
            json.put("audioTracks", audioArray)

            // Subtitle tracks array
            val subsArray = JSONArray()
            for (t in result.subtitleTracks) {
                val obj = JSONObject()
                obj.put("url", t.url)
                obj.put("name", t.name)
                obj.put("language", t.language)
                obj.put("groupId", t.groupId)
                subsArray.put(obj)
            }
            json.put("subtitleTracks", subsArray)

            // Segment URLs (up to 50 sample segments)
            if (result.segments.isNotEmpty()) {
                val segArray = JSONArray()
                result.segments.take(50).forEach { segArray.put(it) }
                json.put("segmentCount", result.segments.size)
                json.put("sampleSegments", segArray)
            } else {
                json.put("segmentCount", 0)
                json.put("sampleSegments", JSONArray())
            }

            return json
        }

        /** Core parsing entry point for M3U8 content. */
        private fun parseManifest(content: String, baseUrl: String): HlsManifestResult {
            val lines = content.lines().toMutableList()
            // Filter blank lines for data parsing; keep all for tag detection
            val dataLines = lines.filter { it.trim().isNotEmpty() && !it.trim().startsWith("#") }

            // Collect all comment/tag lines
            val tagLines = lines.filter { it.trim().startsWith("#") }

            // If no data lines at all, check if it's a master playlist
            if (dataLines.isEmpty()) {
                val isMaster = tagLines.any { it.contains("#EXT-X-STREAM-INF") }
                return HlsManifestResult(baseUrl, isMaster, emptyList(), emptyList(), emptyList())
            }

            // Determine manifest type
            val hasStreamInf = content.contains("#EXT-X-STREAM-INF")
            val hasMediaSequence = content.contains("#EXT-X-MEDIA-SEQUENCE")
            val hasTargetDuration = content.contains("#EXT-X-TARGETDURATION")

            if (hasStreamInf) {
                // Master playlist
                return parseMasterPlaylist(content, baseUrl, tagLines)
            } else if (hasMediaSequence || hasTargetDuration) {
                // Media playlist
                return parseMediaPlaylist(content, baseUrl, dataLines, tagLines)
            } else {
                // Unknown format - treat as media playlist with no segments detected
                return HlsManifestResult(baseUrl, false, emptyList(), emptyList(), emptyList())
            }
        }

        /** Parse a master playlist: extract variants, audio/subtitle groups. */
        private fun parseMasterPlaylist(
            content: String,
            baseUrl: String,
            tagLines: List<String>
        ): HlsManifestResult {
            val variants = mutableListOf<HlsVariant>()
            val audioGroups = mutableMapOf<String, MutableList<HlsTrack>>()
            val subtitleGroups = mutableMapOf<String, MutableList<HlsTrack>>()

            val lines = content.lines()
            var i = 0
            while (i < lines.size) {
                val line = lines[i].trim()

                // #EXT-X-STREAM-INF → next line is the variant URL
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    val variantUrl = if (i + 1 < lines.size) lines[i + 1].trim() else ""
                    val variant = parseStreamInf(line, variantUrl, baseUrl)
                    if (variant != null) variants.add(variant)
                    i += 2
                    continue
                }

                // #EXT-X-MEDIA → parse audio/subtitle track definitions
                if (line.startsWith("#EXT-X-MEDIA")) {
                    val parsed = parseMediaTag(line, baseUrl)
                    if (parsed.track != null) {
                        when (parsed.kind) {
                            HlsAnalyzer.MediaKind.AUDIO -> {
                                audioGroups.getOrPut(parsed.groupId) { mutableListOf() }.add(parsed.track)
                            }
                            HlsAnalyzer.MediaKind.SUBTITLES -> {
                                subtitleGroups.getOrPut(parsed.groupId) { mutableListOf() }.add(parsed.track)
                            }
                        }
                    }
                    i++
                    continue
                }

                i++
            }

            val allAudio = audioGroups.values.flatten()
            val allSubs = subtitleGroups.values.flatten()

            return HlsManifestResult(
                sourceUrl = baseUrl,
                isMasterPlaylist = true,
                variants = variants,
                audioTracks = allAudio,
                subtitleTracks = allSubs
            )
        }

        /** Parse a media playlist: extract segment URLs. */
        private fun parseMediaPlaylist(
            content: String,
            baseUrl: String,
            dataLines: List<String>,
            tagLines: List<String>
        ): HlsManifestResult {
            val segments = mutableListOf<String>()

            // Process data lines (non-# lines) as segment URLs or EXTINF entries
            // In a media playlist, data lines alternate: #EXTINF duration, then segment URL
            // But we only need the URLs
            var i = 0
            while (i < dataLines.size) {
                val segmentLine = dataLines[i].trim()
                if (segmentLine.isEmpty()) {
                    i++
                    continue
                }

                // Resolve relative URLs to absolute
                val absoluteUrl = resolveUrl(segmentLine, baseUrl)
                if (absoluteUrl != null) {
                    segments.add(absoluteUrl)
                }

                i++
            }

            return HlsManifestResult(
                sourceUrl = baseUrl,
                isMasterPlaylist = false,
                variants = emptyList(),
                audioTracks = emptyList(),
                subtitleTracks = emptyList(),
                segments = segments
            )
        }

        /** Parse an #EXT-X-STREAM-INF line into an HlsVariant. */
        private fun parseStreamInf(
            streamInfLine: String,
            playlistUrl: String,
            baseUrl: String
        ): HlsVariant? {
            // Must start with #EXT-X-STREAM-INF
            if (!streamInfLine.startsWith("#EXT-X-STREAM-INF")) return null

            // Extract attributes using regex groups
            val bandwidthMatch = """BANDWIDTH=(\d+)""".find(streamInfLine)
            val avgBandwidthMatch = """AVERAGE-BANDWIDTH=(\d+)""".find(streamInfLine)
            val resolutionMatch = """RESOLUTION=(\d+)x(\d+)""".find(streamInfLine)
            val codecsMatch = """CODECS="([^"]*)"""".find(streamInfLine)
            val videoProfileMatch = """VIDEO="([^"]*)"""".find(streamInfLine)
            val videoRangeMatch = """VIDEO-RANGE="([^"]*)"""".find(streamInfLine)

            val bandwidth = bandwidthMatch?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val avgBandwidth = avgBandwidthMatch?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val resolution = resolutionMatch?.let {
                Pair(it.groupValues[1].toInt(), it.groupValues[2].toInt())
            }
            val codecs = codecsMatch?.groupValues?.get(1) ?: ""
            val videoProfile = videoProfileMatch?.groupValues?.get(1) ?: ""
            val videoRange = videoRangeMatch?.groupValues?.get(1) ?: ""

            // Resolve the playlist URL (may be relative)
            val resolvedUrl = resolveUrl(playlistUrl, baseUrl) ?: playlistUrl

            return HlsVariant(
                url = resolvedUrl,
                resolution = resolution,
                bandwidth = bandwidth,
                avgBandwidth = avgBandwidth,
                codecs = codecs,
                videoProfile = videoProfile,
                videoRange = videoRange
            )
        }

        /** Parse an #EXT-X-MEDIA tag into a kind, groupId, and optional HlsTrack. */
        private fun parseMediaTag(line: String, baseUrl: String): MutablePair<MediaKind?, HlsTrack?> {
            val uriMatch = """URI="([^"]*)"""".find(line)
            val nameMatch = """NAME="([^"]*)"""".find(line)
            val languageMatch = """LANGUAGE="([^"]*)"""".find(line)
            val groupIdMatch = """GROUP-ID="([^"]*)"""".find(line)
            val characteristicsMatch = """CHARACTERISTICS="([^"]*)"""".find(line)

            val uri = uriMatch?.groupValues?.get(1) ?: ""
            val name = nameMatch?.groupValues?.get(1) ?: ""
            val language = languageMatch?.groupValues?.get(1) ?: ""
            val groupId = groupIdMatch?.groupValues?.get(1) ?: ""
            val characteristics = characteristicsMatch?.groupValues?.get(1) ?: ""

            val resolvedUri = resolveUrl(uri, baseUrl) ?: uri

            val kind = when {
                line.contains("TYPE=AUDIO") -> MediaKind.AUDIO
                line.contains("TYPE=SUBTITLES") -> MediaKind.SUBTITLES
                line.contains("TYPE=CLOSEDCAPTIONS") -> MediaKind.CLOSEDCAPTIONS
                else -> null
            }

            val track = if (kind != null) HlsTrack(
                url = resolvedUri,
                name = name,
                language = language,
                groupId = groupId,
                characteristics = characteristics
            ) else null

            return MutablePair(kind, track)
        }

        /**
         * Resolve a potentially relative URL against a base URL.
         * Supports: absolute URLs, paths starting with /, and relative paths.
         */
        private fun resolveUrl(relativeUrl: String, baseUrl: String): String? {
            if (relativeUrl.isBlank()) return null

            // Already absolute (http:// or https://)
            if (relativeUrl.startsWith("http://") || relativeUrl.startsWith("https://")) {
                return relativeUrl
            }

            // Path starting with / - construct from base host
            if (relativeUrl.startsWith("/")) {
                try {
                    val base = URL(baseUrl)
                    return "${base.protocol}://${base.host}${relativeUrl}"
                } catch (e: MalformedURLException) {
                    return relativeUrl
                }
            }

            // Relative path - resolve against base URL directory
            try {
                val baseDir = baseUrl.removeSuffix("/")
                val lastSlashIdx = baseDir.lastIndexOf('/')
                val dir = if (lastSlashIdx > 0) baseDir.substring(0, lastSlashIdx + 1) else "$baseDir/"
                return "$dir$relativeUrl"
            } catch (e: Exception) {
                return relativeUrl
            }
        }
    }

    /** Internal helper: convert OkHttp headers Map to Headers object. */
    private data class HeadersHelper(private val map: Map<String, String>) {
        val toHttpHeaders: okhttp3.Headers
            get() = okhttp3.Headers.of(map.keys.toTypedArray() { map[it] }.toTypedArray())
    }

    /** Internal helper inline extension for the companion. */
    private object HeadersExtension {
        inline fun Map<String, String>.toHttpHeaders(): okhttp3.Headers {
            return okhttp3.Headers.of(
                keys.toTypedArray() { this[it] }.toTypedArray()
            )
        }
    }
}

/** Simple extension to add to Map<String,String> for OkHttp headers */
private fun Map<String, String>.toHttpHeaders(): okhttp3.Headers {
    return okhttp3.Headers.of(
        keys.toTypedArray() { this[it] }.toTypedArray()
    )
}
