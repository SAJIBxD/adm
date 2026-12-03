package com.example.browserbridge.hls

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
 * Overall status of a coordinated HLS download.
 */
enum class HlsDownloadStatus {
    /** Fetching and parsing the master/media playlist. */
    ANALYZING,
    /** Segments downloading. */
    DOWNLOADING,
    /** Remuxing segments into the final MP4. */
    REMUXING,
    /** Download complete — playable MP4 ready. */
    COMPLETED,
    /** Terminal failure (see [HlsDownloadProgress.reason]). */
    FAILED
}

/**
 * Progress event emitted while a coordinated download runs.
 */
data class HlsDownloadProgress(
    val status: HlsDownloadStatus,
    /** Segments fully downloaded so far (0 until DOWNLOADING completes). */
    val completedSegments: Int,
    val totalSegments: Int,
    /** Output MP4 when status is COMPLETED, null otherwise. */
    val output: File? = null,
    /** Human-readable failure reason when status is FAILED. */
    val reason: String? = null
)

/**
 * End-to-end HLS download orchestration: manifest fetch → quality selection →
 * parallel segment download → remux to a playable MP4.
 *
 * This is the single entry point Phase 3's bridge endpoint and download
 * service will call. Given only a stream URL (plus the page's request
 * headers, so CDNs that gate segment requests on Referer/User-Agent are
 * served correctly), it:
 *
 * 1. Fetches the manifest and parses it as a master playlist first
 *    ([HlsMasterParser]); a media playlist (no EXT-X-STREAM-INF) is treated
 *    as a single-variant stream.
 * 2. Selects a variant ([HlsQualitySelector], default: highest quality).
 * 3. Fetches the variant's media playlist ([HlsSegmentParser]).
 * 4. Downloads all segments with bounded parallelism, per-segment retries,
 *    `.part`+rename atomicity, and skip-existing resumption
 *    ([HlsSegmentDownloader]).
 * 5. Remuxes the ordered segments into MP4 ([HlsRemuxer]) — sample copy only,
 *    never transcodes.
 *
 * Never transcodes; never touches encrypted (AES-128/SAMPLE-AES) or live
 * streams — both are rejected with a clear reason before any segment fetch.
 */
class HlsDownloadCoordinator(
    private val client: OkHttpClient,
    private val concurrency: Int = HlsSegmentDownloader.DEFAULT_CONCURRENCY,
    private val maxRetries: Int = HlsSegmentDownloader.DEFAULT_MAX_RETRIES,
    /** Request headers forwarded to manifest and segment fetches. */
    private val requestHeaders: Map<String, String> = emptyMap(),
    private val onProgress: ((HlsDownloadProgress) -> Unit)? = null
) {

    /**
     * Runs the full pipeline. Suspending; call from an IO-capable scope.
     *
     * @param streamUrl the master or media playlist URL detected by the extension
     * @param outputDir directory for segment files and the final MP4
     * @param fileName output MP4 name (without extension)
     * @return remux result; [HlsRemuxResult.output] is the playable MP4 on success
     */
    suspend fun download(
        streamUrl: String,
        outputDir: File,
        fileName: String
    ): HlsRemuxResult {
        onProgress?.invoke(HlsDownloadProgress(HlsDownloadStatus.ANALYZING, 0, 0))

        // 1–2. Manifest fetch + variant selection. resolveVariant returns the
        // media playlist URL, plus its fetched text when the URL is the stream
        // URL itself — so a media-playlist-only stream isn't fetched twice.
        val (mediaPlaylistUrl, fetchedText) = withContext(Dispatchers.IO) { resolveVariant(streamUrl) }
            .getOrElse { e ->
                return failureResult("Failed to fetch playlist: ${e.message}")
            }

        // 3. Media playlist fetch (already done for single-variant streams) + parse.
        val mediaPlaylistText = fetchedText ?: withContext(Dispatchers.IO) { fetchText(mediaPlaylistUrl) }
            .getOrElse { e ->
                return failureResult("Failed to fetch media playlist: ${e.message}")
            }
        val playlist = try {
            HlsSegmentParser.parseMediaPlaylist(mediaPlaylistText, mediaPlaylistUrl)
        } catch (e: Exception) {
            return failureResult("Failed to parse media playlist: ${e.message}")
        }

        // 4. Segment download.
        onProgress?.invoke(HlsDownloadProgress(HlsDownloadStatus.DOWNLOADING, 0, playlist.segments.size))
        val segmentDownloader = HlsSegmentDownloader(
            client = client,
            concurrency = concurrency,
            maxRetries = maxRetries,
            requestHeaders = requestHeaders,
            onProgress = { done, total ->
                onProgress?.invoke(HlsDownloadProgress(HlsDownloadStatus.DOWNLOADING, done, total))
            }
        )
        val jobDir = File(outputDir, "$fileName.segments")
        val segmentResult = segmentDownloader.download(playlist, jobDir)
        if (!segmentResult.success) {
            return failureResult(
                segmentResult.reason ?: "Segment download failed"
            )
        }

        // 5. Remux.
        onProgress?.invoke(HlsDownloadProgress(HlsDownloadStatus.REMUXING, segmentResult.totalSegments, segmentResult.totalSegments))
        val remuxer = HlsRemuxer()
        val outputMp4 = File(outputDir, "$fileName.mp4")
        val remuxResult = remuxer.remux(
            segmentFiles = segmentResult.segmentFiles,
            initSegmentFile = segmentResult.initSegmentFile,
            outputMp4 = outputMp4
        )
        if (remuxResult.success) {
            onProgress?.invoke(
                HlsDownloadProgress(
                    HlsDownloadStatus.COMPLETED,
                    segmentResult.totalSegments,
                    segmentResult.totalSegments,
                    output = outputMp4
                )
            )
            // Segments are inside the MP4 now — drop the intermediate directory
            // unless the caller wants the raw segments kept.
            jobDir.deleteRecursively()
        }
        return remuxResult
    }

    /**
     * Fetches [streamUrl]; if it is a master playlist, selects the
     * highest-quality variant (per [HlsQualitySelector]) and returns that
     * variant's media playlist URL. A media playlist returns as-is.
     *
     * Returns the media playlist URL paired with the fetched text when the URL
     * itself was fetched (single-variant streams) and null when a further
     * fetch is required (master playlists) — this avoids downloading the same
     * manifest twice for media-playlist-only streams.
     */
    private fun resolveVariant(streamUrl: String): Result<Pair<String, String?>> {
        val text = try {
            fetchText(streamUrl).getOrThrow()
        } catch (e: Exception) {
            return Result.failure(e)
        }
        val isMaster = text.lines().any { it.startsWith("#EXT-X-STREAM-INF") }
        if (!isMaster) return Result.success(streamUrl to text)

        return try {
            val master = HlsMasterParser.parse(text, streamUrl)
            if (master.variants.isEmpty()) {
                Result.failure(IllegalStateException("Master playlist declares no variants"))
            } else {
                val chosen = HlsQualitySelector.best(master.variants.map { it.toHlsVariant() })
                Result.success(chosen.url to null)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun fetchText(url: String): Result<String> = try {
        val builder = okhttp3.Request.Builder().url(url).get()
        requestHeaders.forEach { (k, v) -> builder.header(k, v) }
        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                return Result.failure(java.io.IOException("HTTP ${response.code} for $url"))
            }
            val body = response.body ?: return Result.failure(
                java.io.IOException("Empty response body for $url")
            )
            Result.success(body.string())
        }
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun failureResult(reason: String): HlsRemuxResult {
        onProgress?.invoke(HlsDownloadProgress(HlsDownloadStatus.FAILED, 0, 0, reason = reason))
        return HlsRemuxResult.failure(reason)
    }
}
