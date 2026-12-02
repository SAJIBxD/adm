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
    val framesPerSecond: Float? = null
)

/**
 * Represents an audio rendition (external or inline).
 */
data class HlsAudioTrack(
    val url: String?,
    val name: String,
    val language: String? = null,
    val characteristics: String? = null,
    val intrinsic: Boolean = false
)

/**
 * Represents a subtitle rendition.
 */
data class HlsSubtitleTrack(
    val url: String?,
    val name: String,
    val language: String? = null,
    val characteristics: String? = null,
    val intrinsic: Boolean = false
)

/**
 * Result of analyzing an HLS manifest.
 */
data class HlsAnalysisResult(
    val url: String,
    val isMasterPlaylist: Boolean,
    val variants: List<HlsVariant> = emptyList(),
    val audioTracks: List<HlsAudioTrack> = emptyList(),
    val subtitleTracks: List<HlsSubtitleTrack> = emptyList(),
    val segmentUrls: List<String> = emptyList(),
    val durationSeconds: Double? = null,
    val contentType: String = "application/vnd.apple.mpegurl"
)
