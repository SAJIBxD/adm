package com.example.browserbridge.hls

import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Result of downloading one media playlist's segments.
 *
 * [segmentFiles] is ordered by playlist position — the remuxer consumes it
 * directly. [initSegmentFile] is non-null for fMP4 playlists (EXT-X-MAP).
 */
data class HlsSegmentDownloadResult(
    val success: Boolean,
    val totalSegments: Int,
    val completedSegments: Int,
    /** Segment files in playback order (only fully-written files). */
    val segmentFiles: List<File>,
    /** Downloaded init segment for fMP4 streams, null for MPEG-TS. */
    val initSegmentFile: File?,
    val failedSegmentUrls: List<String>,
    val reason: String?
) {
    companion object {
        fun failure(reason: String): HlsSegmentDownloadResult =
            HlsSegmentDownloadResult(
                success = false,
                totalSegments = 0,
                completedSegments = 0,
                segmentFiles = emptyList(),
                initSegmentFile = null,
                failedSegmentUrls = emptyList(),
                reason = reason
            )
    }
}

/**
 * Downloads HLS media-playlist segments to a job directory on disk.
 *
 * Design:
 * - **Bounded parallelism**: up to [concurrency] segments download at once
 *   (kotlinx [Semaphore]); configurable per spec.
 * - **Ordering**: segment index → deterministic filename (`seg_000000.bin`…),
 *   so download completion order never affects playback order. The remuxer
 *   reads files by this ordering, never by mtime.
 * - **Interruption/resumption**: each segment is written to `NAME.part` and
 *   atomically renamed when complete. A re-run skips existing non-empty
 *   segment files, so an interrupted download resumes where it stopped —
 *   this file-existence check is the per-segment persisted state.
 * - **Retries**: per-segment exponential backoff ([retryBackoffMs] × 2^n,
 *   capped at ×16), up to [maxRetries] attempts.
 * - **fMP4**: the EXT-X-MAP init segment is downloaded first (`init.bin`);
 *   media segments (`.m4s`) download like any other segment.
 * - **Byte ranges**: segments with EXT-X-BYTERANGE request only their byte
 *   window and require a 206 response — a plain 200 means the server ignored
 *   the range and the window content would be wrong.
 * - **No DRM**: encrypted playlists (AES-128/SAMPLE-AES) are rejected before
 *   any network call. Only ordinary unencrypted streams are supported.
 * - **VOD only**: live playlists (no #EXT-X-ENDLIST) rotate their segment
 *   window, so downloading them can never complete — rejected up front.
 *
 * Cancellation is cooperative: caller coroutine cancellation stops new
 * attempts; an in-flight blocking HTTP read finishes (or fails) before the
 * worker observes cancellation.
 */
class HlsSegmentDownloader(
    private val client: OkHttpClient,
    private val concurrency: Int = DEFAULT_CONCURRENCY,
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
    private val retryBackoffMs: Long = DEFAULT_RETRY_BACKOFF_MS,
    /** Headers forwarded on every segment request (e.g. Referer, User-Agent). */
    private val requestHeaders: Map<String, String> = emptyMap(),
    /** Invoked after each segment completes: (completedCount, totalSegments). */
    private val onProgress: ((completed: Int, total: Int) -> Unit)? = null
) {

    init {
        require(concurrency in 1..MAX_CONCURRENCY) {
            "concurrency must be in 1..$MAX_CONCURRENCY, was $concurrency"
        }
        require(maxRetries >= 0) { "maxRetries must be >= 0, was $maxRetries" }
    }

    /**
     * Downloads [playlist]'s segments into [outputDir] (created if needed).
     * Suspending — call from Dispatchers.IO-capable scope.
     */
    suspend fun download(playlist: HlsMediaPlaylist, outputDir: File): HlsSegmentDownloadResult {
        playlist.encryptionMethod?.let {
            return HlsSegmentDownloadResult.failure(
                "Stream is encrypted ($it) — encrypted HLS downloads are not supported"
            )
        }
        if (!playlist.isVod) {
            return HlsSegmentDownloadResult.failure(
                "Stream is live (no #EXT-X-ENDLIST) — only VOD downloads are supported"
            )
        }
        if (playlist.segments.isEmpty()) {
            return HlsSegmentDownloadResult.failure("Playlist contains no segments")
        }
        return withContext(Dispatchers.IO) { downloadInternal(playlist, outputDir) }
    }

    private suspend fun downloadInternal(
        playlist: HlsMediaPlaylist,
        outputDir: File
    ): HlsSegmentDownloadResult = coroutineScope {
        outputDir.mkdirs()

        // Init segment first — media segments are unusable without it for fMP4.
        var initSegmentFile: File? = null
        if (playlist.initSegmentUrl != null) {
            val initFile = File(outputDir, INIT_SEGMENT_FILE)
            val ok = fetchWithRetries(
                playlist.initSegmentUrl,
                initFile,
                playlist.initSegmentByterangeStart,
                playlist.initSegmentByterangeLength
            )
            if (!ok) {
                return@coroutineScope HlsSegmentDownloadResult.failure(
                    "Failed to download init segment: ${playlist.initSegmentUrl}"
                )
            }
            initSegmentFile = initFile
        }

        val total = playlist.segments.size
        val completed = AtomicInteger(0)
        val failedUrls = mutableListOf<String>()
        val semaphore = Semaphore(concurrency)

        playlist.segments.mapIndexed { index, segment ->
            launch {
                semaphore.withPermit {
                    ensureActive()
                    val file = segmentFile(outputDir, index)
                    if (file.exists() && file.length() > 0) {
                        // Already complete from a previous run — resumption.
                    } else {
                        val ok = fetchWithRetries(
                            segment.url, file, segment.byterangeStart, segment.byterangeLength
                        )
                        if (!ok) {
                            synchronized(failedUrls) { failedUrls.add(segment.url) }
                            return@withPermit
                        }
                    }
                    val done = completed.incrementAndGet()
                    onProgress?.invoke(done, total)
                }
            }
        }.joinAll()

        val segmentFiles = (0 until total).map { segmentFile(outputDir, it) }
            .filter { it.exists() && it.length() > 0 }

        HlsSegmentDownloadResult(
            success = failedUrls.isEmpty(),
            totalSegments = total,
            completedSegments = completed.get(),
            segmentFiles = segmentFiles,
            initSegmentFile = initSegmentFile,
            failedSegmentUrls = failedUrls.toList(),
            reason = if (failedUrls.isEmpty()) null else
                "Failed to download ${failedUrls.size} of $total segments"
        )
    }

    /** Retry loop with exponential backoff; false after exhausting attempts. */
    private suspend fun fetchWithRetries(
        url: String,
        target: File,
        rangeStart: Long?,
        rangeLength: Long?
    ): Boolean {
        var attempt = 0
        while (true) {
            coroutineContext.ensureActive()
            try {
                fetchToFile(url, target, rangeStart, rangeLength)
                return true
            } catch (e: Exception) {
                // Partial artifacts must never survive as "complete".
                File(target.parentFile, target.name + PART_SUFFIX).delete()
                target.delete()
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (attempt >= maxRetries) return false
                // 500ms → 1s → 2s → 4s → capped 8s
                delay(retryBackoffMs shl attempt.coerceAtMost(4))
                attempt++
            }
        }
    }

    /**
     * Fetches [url] to [target] via a `.part` temp file + atomic rename.
     * Throws [IOException] on HTTP/network errors or an ignored byte range.
     */
    private fun fetchToFile(url: String, target: File, rangeStart: Long?, rangeLength: Long?) {
        val builder = Request.Builder().url(url).get()
        requestHeaders.forEach { (name, value) -> builder.header(name, value) }
        val start = rangeStart
        val length = rangeLength
        val rangeHeader = if (start != null && length != null && length > 0) {
            "bytes=$start-${start + length - 1}"
        } else {
            null
        }
        if (rangeHeader != null) builder.header("Range", rangeHeader)
        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} for $url")
            if (rangeHeader != null && response.code != 206) {
                throw IOException("Server ignored Range header for $url (got ${response.code})")
            }
            val part = File(target.parentFile, target.name + PART_SUFFIX)
            val body = response.body
            if (body == null) throw IOException("Empty response body for $url")
            body.byteStream().use { input ->
                part.outputStream().use { output -> input.copyTo(output) }
            }
            if (!part.renameTo(target)) {
                throw IOException("Could not finalize ${target.name}")
            }
        }
    }

    companion object {
        const val DEFAULT_CONCURRENCY = 4
        const val DEFAULT_MAX_RETRIES = 3
        const val DEFAULT_RETRY_BACKOFF_MS = 500L
        const val MAX_CONCURRENCY = 32

        /** Init segment (EXT-X-MAP) target name inside the job directory. */
        const val INIT_SEGMENT_FILE = "init.bin"
        const val PART_SUFFIX = ".part"

        fun segmentFile(outputDir: File, index: Int): File =
            File(outputDir, "seg_" + "%06d".format(index) + ".bin")
    }
}
