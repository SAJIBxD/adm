package com.example.browserbridge.hls

/**
 * Represents a video/audio/subtitle variant from an HLS master playlist.
 */
data class HlsVariant(
    val url: String,
    val bandwidth: Int,
    val averageBandwidth: Int? = null,
    val resolution: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val framesPerSecond: Float? = null,
    val videoRange: String? = null,
    val audioGroup: String? = null,
    val subtitleGroup: String? = null,
    /** Audio renditions associated via AUDIO group reference. */
    val associatedAudio: List<HlsAudioTrack> = emptyList(),
    /** Subtitle renditions associated via SUBTITLES group reference. */
    val associatedSubtitles: List<HlsSubtitleTrack> = emptyList()
) {
    /** Horizontal resolution from [resolution] ("1280x720" → 1280), null when undeclared. */
    val width: Int? get() = resolution?.substringBefore('x')?.toIntOrNull()

    /** Vertical resolution from [resolution] ("1280x720" → 720), null when undeclared. */
    val height: Int? get() = resolution?.substringAfter('x')?.toIntOrNull()
}

/**
 * Represents an audio rendition (external or inline).
 */
data class HlsAudioTrack(
    val url: String?,
    val name: String,
    val language: String? = null,
    val characteristics: String? = null,
    val intrinsic: Boolean = false,
    /** EXT-X-MEDIA GROUP-ID value, used for associating with STREAM-INF AUDIO= references. */
    val groupId: String? = null,
    val isDefault: Boolean = false,
    val isAutoselect: Boolean = false,
    val isForced: Boolean = false,
    val instreamId: String? = null
)

/**
 * Represents a subtitle rendition.
 */
data class HlsSubtitleTrack(
    val url: String?,
    val name: String,
    val language: String? = null,
    val characteristics: String? = null,
    val intrinsic: Boolean = false,
    val groupId: String? = null,
    val isDefault: Boolean = false,
    val isAutoselect: Boolean = false,
    val isForced: Boolean = false,
    val instreamId: String? = null
)

/**
 * Result of analyzing an HLS manifest.
 */
data class HlsAnalysisResult(
    val url: String = "",
    val isMasterPlaylist: Boolean = false,
    val variants: List<HlsVariant> = emptyList(),
    val audioTracks: List<HlsAudioTrack> = emptyList(),
    val subtitleTracks: List<HlsSubtitleTrack> = emptyList(),
    val segmentUrls: List<String> = emptyList(),
    val durationSeconds: Double? = null,
    val contentType: String = "application/vnd.apple.mpegurl",
    /** Human-readable error message when analysis failed (network, parse, invalid manifest). */
    val error: String? = null,
    /** True if EXT-X-MAP was present (separate segment header/init segment required). */
    val hasSegmentMap: Boolean = false,
    /** True if EXT-X-BYTERANGE appeared on any segment line. */
    val hasByterange: Boolean = false,
    /** Count of EXT-X-DISCONTINUITY tags encountered. */
    val discontinuityCount: Int = 0,
    /** Number of segments parsed from media playlist. */
    val segmentCount: Int = 0
)
