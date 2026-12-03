package com.example.browserbridge.hls

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Result of remuxing downloaded segments into a single MP4.
 */
data class HlsRemuxResult(
    val success: Boolean,
    val output: File?,
    val durationMs: Long,
    val videoTrack: Boolean,
    val audioTrack: Boolean,
    val reason: String?
) {
    companion object {
        fun failure(reason: String): HlsRemuxResult =
            HlsRemuxResult(false, null, 0, videoTrack = false, audioTrack = false, reason = reason)
    }
}

/**
 * Concatenates downloaded HLS segments and remuxes them into a playable MP4
 * using the platform [MediaExtractor]/[MediaMuxer] — samples are copied
 * bit-exact; no transcoding, ever.
 *
 * How it works:
 * 1. **Concatenation**: MPEG-TS segments are concatenated as-is (TS is a
 *    self-synchronizing stream — each segment repeats PAT/PMT). For fMP4, the
 *    EXT-X-MAP init segment is prepended to the concatenated fragments —
 *    init + fragments is a valid fragmented-MP4 byte stream.
 * 2. **Remux**: [MediaExtractor] reads the concatenated file; every sample
 *    from video/audio tracks is written to a [MediaMuxer] MP4 output with its
 *    original presentation timestamps. Subtitle/text tracks are skipped.
 * 3. **Verification**: the output is re-opened with [MediaExtractor] and must
 *    expose at least one A/V track with positive duration — a corrupt or
 *    empty output is reported as failure, not returned as a broken file.
 *
 * Discontinuities (EXT-X-DISCONTINUITY, e.g. ad inserts) can produce timestamp
 * jumps; MP4 tolerates them, though A/V sync around a jump reflects the
 * source manifest. Streams encrypted with AES-128/SAMPLE-AES are rejected
 * upstream by [HlsSegmentDownloader] — no DRM circumvention here either.
 *
 * Framework classes are not constructible in JVM unit tests, so the pure
 * concatenation step is [concatenate] (unit-tested) and this class is
 * exercised in the on-device integration pass.
 */
class HlsRemuxer {

    /**
     * Concatenate + remux [segmentFiles] (in playback order) into [outputMp4].
     *
     * @param initSegmentFile EXT-X-MAP init segment for fMP4, null for MPEG-TS
     * @param keepIntermediate when true the concatenated file is not deleted
     *   after remuxing (useful for debugging failed conversions)
     */
    fun remux(
        segmentFiles: List<File>,
        initSegmentFile: File?,
        outputMp4: File,
        keepIntermediate: Boolean = false
    ): HlsRemuxResult {
        if (segmentFiles.isEmpty()) {
            return HlsRemuxResult.failure("No segment files to remux")
        }
        val missing = segmentFiles.filter { !it.exists() || it.length() == 0L }
        if (missing.isNotEmpty()) {
            return HlsRemuxResult.failure(
                "Missing or empty segment files: ${missing.joinToString { it.name }}"
            )
        }

        val concatenated = File(outputMp4.parentFile, outputMp4.nameWithoutExtension + "_cat.bin")
        try {
            concatenate(segmentFiles, initSegmentFile, concatenated)
            return remuxFile(concatenated, outputMp4)
        } catch (e: Exception) {
            return HlsRemuxResult.failure("Remux failed: ${e.message}")
        } finally {
            if (!keepIntermediate) concatenated.delete()
        }
    }

    /**
     * Copies [segmentFiles] in order (with [initSegmentFile] first when
     * present) into [output]. Pure file I/O — unit-testable.
     */
    fun concatenate(segmentFiles: List<File>, initSegmentFile: File?, output: File) {
        RandomAccessFile(output, "rw").use { out ->
            out.setLength(0)
            val parts = if (initSegmentFile != null) listOf(initSegmentFile) + segmentFiles
            else segmentFiles
            for (part in parts) {
                part.inputStream().use { input ->
                    val buf = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        out.write(buf, 0, read)
                    }
                }
            }
        }
    }

    /** MediaExtractor → MediaMuxer sample copy over one readable file. */
    private fun remuxFile(input: File, outputMp4: File): HlsRemuxResult {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(input.absolutePath)

            val inputTrackIndexes = mutableListOf<Int>()
            val muxTrackIndexes = mutableListOf<Int>()
            var sawVideo = false
            var sawAudio = false

            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                when {
                    mime.startsWith("video/") || mime.startsWith("audio/") -> {
                        if (muxer == null) {
                            muxer = MediaMuxer(
                                outputMp4.absolutePath,
                                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                            )
                        }
                        inputTrackIndexes += i
                        muxTrackIndexes += muxer!!.addTrack(format)
                        if (mime.startsWith("video/")) sawVideo = true else sawAudio = true
                    }
                    // Subtitles/text/meta tracks: skipped — MP4 output is A/V only.
                }
            }
            if (inputTrackIndexes.isEmpty()) {
                return HlsRemuxResult.failure("No video or audio tracks found in segments")
            }

            for (t in inputTrackIndexes) extractor.selectTrack(t)
            muxer!!.start()

            val buffer = ByteArray(MAX_SAMPLE_SIZE)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val sampleSize = extractor.readSampleData(ByteBuffer.wrap(buffer), 0)
                if (sampleSize < 0) break
                val trackIdx = extractor.sampleTrackIndex
                if (trackIdx < 0) break
                val muxTrack = muxTrackIndexes[inputTrackIndexes.indexOf(trackIdx)]
                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = extractor.sampleTime
                info.flags =
                    if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                muxer!!.writeSampleData(
                    muxTrack, ByteBuffer.wrap(buffer, 0, sampleSize), info
                )
                extractor.advance()
            }
            muxer!!.stop()

            // Verify the output is a real, readable MP4 — not a zero-byte stub.
            val durationMs = verifyOutput(outputMp4)
                ?: return HlsRemuxResult.failure("Remuxed output failed verification")

            return HlsRemuxResult(
                success = true,
                output = outputMp4,
                durationMs = durationMs,
                videoTrack = sawVideo,
                audioTrack = sawAudio,
                reason = null
            )
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Re-opens [output] and confirms at least one A/V track with positive
     * duration. Returns duration in ms, or null when verification fails.
     */
    private fun verifyOutput(output: File): Long? {
        if (!output.exists() || output.length() == 0L) return null
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(output.absolutePath)
            var bestDurationUs = 0L
            var trackCount = 0
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue
                trackCount++
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    bestDurationUs =
                        maxOf(bestDurationUs, format.getLong(MediaFormat.KEY_DURATION))
                }
            }
            if (trackCount == 0 || bestDurationUs <= 0) null else bestDurationUs / 1000
        } catch (e: IOException) {
            null
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        /** MediaMuxer rejects samples > 2 MB as malformed; guard our buffer. */
        const val MAX_SAMPLE_SIZE = 2 * 1024 * 1024
    }
}
