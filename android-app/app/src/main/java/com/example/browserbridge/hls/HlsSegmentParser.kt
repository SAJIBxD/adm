package com.example.browserbridge.hls

import java.net.URI

/**
 * One segment entry from a media playlist, in playback order.
 *
 * [url] is absolute (resolved against the playlist URL). [byterangeStart]/
 * [byterangeLength] are set when EXT-X-BYTERANGE applies to this segment —
 * the download then requests only that byte window.
 */
data class HlsSegment(
    val url: String,
    val durationSeconds: Double,
    val byterangeStart: Long? = null,
    val byterangeLength: Long? = null,
    /** True when an EXT-X-DISCONTINUITY tag directly precedes this segment. */
    val discontinuity: Boolean = false
)

/**
 * Parsed media playlist — everything the downloader needs:
 * ordered segments, the fMP4 init segment (EXT-X-MAP), encryption state,
 * and VOD/live status.
 */
data class HlsMediaPlaylist(
    /** The URL this playlist was fetched from. */
    val url: String,
    /** #EXT-X-TARGETDURATION value (seconds). */
    val targetDurationSeconds: Int,
    /** Segments in playback order. */
    val segments: List<HlsSegment>,
    /** EXT-X-MAP init segment URI (absolute), present for fMP4 streams. */
    val initSegmentUrl: String? = null,
    /** Init segment byte range, when the MAP declares one. */
    val initSegmentByterangeStart: Long? = null,
    val initSegmentByterangeLength: Long? = null,
    /** True when #EXT-X-ENDLIST is present (complete recording — downloadable). */
    val isVod: Boolean,
    /** Sum of EXTINF durations. */
    val totalDurationSeconds: Double,
    /**
     * EXT-X-KEY method if any segment is encrypted: "AES-128" or "SAMPLE-AES".
     * Null when all segments are unencrypted (METHOD=NONE or no KEY tag).
     * Encrypted streams are rejected by the downloader — no DRM circumvention.
     */
    val encryptionMethod: String? = null
) {
    /** True when segments are fMP4 (init segment) rather than MPEG-TS. */
    val isFmp4: Boolean get() = initSegmentUrl != null
}

/**
 * One EXT-X-STREAM-INF entry from a master playlist.
 */
data class HlsMasterVariant(
    val url: String,
    val bandwidth: Int,
    val averageBandwidth: Int? = null,
    val resolution: String? = null,
    val codecs: String? = null
) {
    /** Converts to the shared [HlsVariant] model (codec string split heuristically). */
    fun toHlsVariant(): HlsVariant {
        val codecList = codecs?.split(',')?.map { it.trim() }.orEmpty()
        return HlsVariant(
            url = url,
            bandwidth = bandwidth,
            averageBandwidth = averageBandwidth,
            resolution = resolution,
            videoCodec = codecList.firstOrNull(),
            audioCodec = codecList.getOrNull(1)
        )
    }
}

/**
 * Parsed master playlist — the variant list quality selection chooses from.
 */
data class HlsMasterPlaylist(
    val url: String,
    val variants: List<HlsMasterVariant>
)

/**
 * Parser for HLS master playlists: extracts EXT-X-STREAM-INF variants with
 * proper relative-URI resolution. Pure function over manifest text — no
 * network, fully unit-testable.
 */
object HlsMasterParser {

    /**
     * Parse a master playlist.
     *
     * @param text raw manifest text
     * @param playlistUrl absolute URL the manifest was fetched from
     * @throws IllegalArgumentException when the text is not a plausible M3U8
     */
    fun parse(text: String, playlistUrl: String): HlsMasterPlaylist {
        val lines = text.lines().map { it.trim() }
        if (lines.none { it == "#EXTM3U" }) {
            throw IllegalArgumentException("Not an HLS playlist: missing #EXTM3U")
        }

        val variants = mutableListOf<HlsMasterVariant>()
        var pending: HlsMasterVariant? = null
        for (line in lines) {
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    val attrs = line.substringAfter(':')
                    pending = HlsMasterVariant(
                        url = "",
                        bandwidth = Regex("""(?<![A-Z-])BANDWIDTH=(\d+)""").find(attrs)
                            ?.groupValues?.get(1)?.toIntOrNull() ?: 0,
                        averageBandwidth = Regex("""AVERAGE-BANDWIDTH=(\d+)""").find(attrs)
                            ?.groupValues?.get(1)?.toIntOrNull(),
                        resolution = Regex("""RESOLUTION=([\d]+x[\d]+)""").find(attrs)
                            ?.groupValues?.get(1),
                        codecs = Regex("""CODECS="([^"]+)""").find(attrs)
                            ?.groupValues?.get(1)
                    )
                }

                // URI line following an EXT-X-STREAM-INF tag completes the variant.
                line.isNotEmpty() && !line.startsWith("#") && pending != null -> {
                    variants += pending.copy(
                        url = HlsSegmentParser.resolveUrl(line, playlistUrl)
                    )
                    pending = null
                }

                else -> if (!line.startsWith("#") && line.isNotEmpty()) {
                    // Media playlist content inside a "master" — not a master;
                    // stop so the caller falls back to media-playlist parsing.
                    if (variants.isEmpty() && pending == null) {
                        throw IllegalArgumentException("Playlist has no EXT-X-STREAM-INF variants")
                    }
                }
            }
        }
        if (variants.isEmpty()) {
            throw IllegalArgumentException("Playlist has no EXT-X-STREAM-INF variants")
        }
        return HlsMasterPlaylist(url = playlistUrl, variants = variants)
    }
}

/**
 * Parser for HLS media playlists focused on downloading: extracts segments in
 * order with durations/byte ranges, EXT-X-MAP init segments, and encryption
 * state. Pure function over manifest text — no network, fully unit-testable.
 *
 * Master playlists are detected and variant-selected by [HlsMasterParser] +
 * [HlsQualitySelector] upstream; this parser consumes the chosen media playlist.
 */
object HlsSegmentParser {

    /**
     * Parse a media playlist.
     *
     * @param text raw manifest text
     * @param playlistUrl absolute URL the manifest was fetched from, used to
     *   resolve relative segment URIs (handles ./, ../, and absolute paths)
     * @throws IllegalArgumentException when the text is not a plausible M3U8
     *   playlist (missing #EXTM3U)
     */
    fun parseMediaPlaylist(text: String, playlistUrl: String): HlsMediaPlaylist {
        val lines = text.lines().map { it.trim() }
        if (lines.none { it == "#EXTM3U" }) {
            throw IllegalArgumentException("Not an HLS playlist: missing #EXTM3U")
        }

        var targetDuration = 0
        var isVod = false
        var encryptionMethod: String? = null

        val segments = mutableListOf<HlsSegment>()
        // Pending EXTINF/flags accumulated until the URI line that follows them.
        var pendingDuration: Double? = null
        var pendingDiscontinuity = false
        var pendingByterangeStart: Long? = null
        var pendingByterangeLength: Long? = null
        // EXT-X-BYTERANGE without an offset continues from the previous range.
        var nextByterangeOffset = 0L
        var sawByterange = false

        var initSegmentUrl: String? = null
        var initByterangeStart: Long? = null
        var initByterangeLength: Long? = null

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-TARGETDURATION:") ->
                    targetDuration = line.substringAfter(':').trim().toIntOrNull() ?: 0

                line == "#EXT-X-ENDLIST" -> isVod = true

                line == "#EXT-X-DISCONTINUITY" -> pendingDiscontinuity = true

                line.startsWith("#EXTINF:") -> {
                    val raw = line.substringAfter(':').substringBefore(',').trim()
                    pendingDuration = raw.toDoubleOrNull()
                }

                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    val spec = line.substringAfter(':').trim()
                    val lengthPart = spec.substringBefore('@')
                    val offsetPart = spec.substringAfter('@', "")
                    val length = lengthPart.toLongOrNull()
                    if (length == null) continue
                    val start: Long
                    if (offsetPart.isNotEmpty()) {
                        start = offsetPart.toLongOrNull() ?: continue
                    } else {
                        // No offset: continues where the previous range ended.
                        start = if (sawByterange) nextByterangeOffset else 0L
                    }
                    nextByterangeOffset = start + length
                    sawByterange = true
                    pendingByterangeStart = start
                    pendingByterangeLength = length
                }

                line.startsWith("#EXT-X-MAP:") -> {
                    val uri = Regex("""URI="([^"]+)""").find(line)?.groupValues?.get(1)
                    if (uri != null) {
                        initSegmentUrl = resolveUrl(uri, playlistUrl)
                        val range = Regex("""BYTERANGE="([^"]+)""").find(line)?.groupValues?.get(1)
                        if (range != null) {
                            val lengthPart = range.substringBefore('@').toLongOrNull()
                            val offsetPart = range.substringAfter('@', "").toLongOrNull()
                            initByterangeLength = lengthPart
                            initByterangeStart = offsetPart ?: 0L
                        }
                    }
                }

                line.startsWith("#EXT-X-KEY:") -> {
                    val method = Regex("""METHOD=([A-Z0-9-]+)""").find(line)?.groupValues?.get(1)
                    // METHOD=NONE clears encryption for subsequent segments.
                    if (method != null && method != "NONE") {
                        encryptionMethod = method
                    }
                }

                // URI line: any non-empty, non-comment, non-tag line.
                line.isNotEmpty() && !line.startsWith("#") -> {
                    val duration = pendingDuration ?: 0.0
                    val start = pendingByterangeStart
                    val length = pendingByterangeLength
                    segments.add(
                        HlsSegment(
                            url = resolveUrl(line, playlistUrl),
                            durationSeconds = duration,
                            byterangeStart = start,
                            byterangeLength = length,
                            discontinuity = pendingDiscontinuity
                        )
                    )
                    pendingDuration = null
                    pendingDiscontinuity = false
                    pendingByterangeStart = null
                    pendingByterangeLength = null
                }
            }
        }

        return HlsMediaPlaylist(
            url = playlistUrl,
            targetDurationSeconds = targetDuration,
            segments = segments,
            initSegmentUrl = initSegmentUrl,
            initSegmentByterangeStart = initByterangeStart,
            initSegmentByterangeLength = initByterangeLength,
            isVod = isVod,
            totalDurationSeconds = segments.sumOf { it.durationSeconds },
            encryptionMethod = encryptionMethod
        )
    }

    /**
     * Resolve a possibly-relative URI against the playlist URL.
     * Uses java.net.URI resolution (handles ./, ../, root-relative),
     * unlike HlsAnalyzer's simple concatenation.
     */
    internal fun resolveUrl(uri: String, baseUrl: String): String {
        if (uri.startsWith("http://") || uri.startsWith("https://")) return uri
        return try {
            URI(baseUrl).resolve(uri.trim()).toString()
        } catch (e: Exception) {
            // Malformed base or URI — fall back to directory concatenation.
            val dir = baseUrl.substringBeforeLast('/') + "/"
            dir + uri.trimStart('/')
        }
    }
}
