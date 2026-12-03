package com.example.browserbridge

import android.content.Context
import android.util.Log
import com.example.browserbridge.database.BridgeDatabase
import com.example.browserbridge.database.DownloadJobEntity
import com.example.browserbridge.hls.HlsAnalyzer
import com.example.browserbridge.hls.HlsDownloadCoordinator
import com.example.browserbridge.hls.HlsDownloadProgress
import com.example.browserbridge.hls.HlsRemuxResult
import com.example.browserbridge.hls.HlsSegmentDownloader
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.first
import org.json.JSONObject

/**
 * The surface of [DownloadManager] its collaborators depend on. HttpServer and
 * the UI program against this interface so the HTTP layer is unit-testable
 * with a fake controller (a real DownloadManager needs Room and a Context).
 */
interface DownloadJobController {
    companion object {
        /**
         * Cap on QUEUED+RUNNING jobs. The bridge returns 503 for new download
         * requests once this many jobs are active — it is a soft cap: the
         * count and the enqueue are not atomic, so concurrent requests may
         * exceed it by one. Its purpose is bounding runaway queueing, not
         * strict admission control.
         */
        const val MAX_ACTIVE_DOWNLOADS = 8
    }

    /** Emits the full job list after every DB write — consumed by the UI. */
    val jobs: Flow<List<DownloadJobEntity>>

    /** One-shot snapshot of all jobs, newest first. */
    suspend fun snapshot(): List<DownloadJobEntity>

    /**
     * Enqueues a download for [streamUrl]. Returns the persisted job row, or
     * null when an active (QUEUED/RUNNING) job already exists for the URL.
     */
    suspend fun enqueue(
        streamUrl: String,
        pageUrl: String,
        headers: Map<String, String>
    ): DownloadJobEntity?

    /** Number of jobs currently QUEUED or RUNNING. */
    suspend fun activeJobCount(): Int

    /** Cancels the worker for [jobId]; the row moves to CANCELLED. */
    fun cancel(jobId: String)
}

/**
 * App-level singleton managing HLS download jobs: Room-persisted job rows,
 * per-job worker coroutines, cancellation, and recovery of interrupted jobs.
 *
 * Every job row is written to `download_jobs` BEFORE its worker starts, so a
 * job that never starts still exists and is recoverable. On
 * [restorePendingJobs] (called from ServerService startup), rows still
 * QUEUED/RUNNING are re-enqueued; the segment downloader's skip-existing
 * semantics make the resume cheap — files already on disk count as progress.
 */
class DownloadManager private constructor(context: Context) : DownloadJobController {

    private val database = BridgeDatabase.getDatabase(context.applicationContext)
    private val dao = database.downloadJobDao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val jobSlots = Semaphore(MAX_CONCURRENT_JOBS)

    /** In-memory last-progress snapshot per job; the DB row is authoritative. */
    private val lastProgress = ConcurrentHashMap<String, HlsDownloadProgress>()

    /** Output root: app-private external files dir, no storage permission needed. */
    private val downloadDir: File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "downloads").apply { mkdirs() }

    /** Emits the full job list after every DB write — consumed by the UI. */
    override val jobs: Flow<List<DownloadJobEntity>> = dao.getAll()

    /**
     * Enqueues a new download for [streamUrl]. Returns the persisted job row,
     * or null when an active (QUEUED/RUNNING) job already exists for the same
     * URL — callers surface that as "download already in progress".
     */
    override suspend fun enqueue(
        streamUrl: String,
        pageUrl: String,
        headers: Map<String, String>
    ): DownloadJobEntity? {
        if (dao.getActiveByUrl(streamUrl) != null) return null

        val now = System.currentTimeMillis()
        val job = DownloadJobEntity(
            id = UUID.randomUUID().toString(),
            streamUrl = streamUrl,
            pageUrl = pageUrl,
            headersJson = JSONObject(headers as Map<*, *>).toString(),
            fileName = fileNameFor(streamUrl),
            status = STATUS_QUEUED,
            createdAt = now,
            updatedAt = now
        )
        // Persist first: if the process dies before the worker begins, the
        // QUEUED row exists and restorePendingJobs picks it up.
        dao.insertOrReplace(job)
        startWorker(job)
        return job
    }

    /**
     * Re-enqueues every non-terminal job row. Called from ServerService start:
     * rows left QUEUED/RUNNING by process death resume where they left off.
     */
    suspend fun restorePendingJobs() {
        // Housekeeping: drop terminal rows older than the retention window so
        // the job list does not grow without bound. Runs before re-enqueueing.
        runCatching { dao.deleteOldTerminal(now() - TERMINAL_ROW_RETENTION_MS) }
            .onFailure { Log.w(TAG, "Terminal-row cleanup failed", it) }
        for (job in dao.getPending()) {
            if (activeJobs.containsKey(job.id)) continue
            Log.i(TAG, "Restoring download job ${job.id} (${job.streamUrl})")
            startWorker(job)
        }
    }

    override suspend fun snapshot(): List<DownloadJobEntity> = jobs.first()

    override suspend fun activeJobCount(): Int = dao.countActive()

    /** Cancels the worker for [jobId]; the row moves to CANCELLED. */
    override fun cancel(jobId: String) {
        activeJobs.remove(jobId)?.cancel()
    }

    private fun startWorker(job: DownloadJobEntity) {
        // putIfAbsent: restore + user enqueue can race. The candidate worker
        // is launched before the map check (argument evaluation), so on a
        // lost race it is cancelled before it does any work.
        val candidate = scope.launch { runJob(job) }
        if (activeJobs.putIfAbsent(job.id, candidate) != null) {
            candidate.cancel()
        }
    }

    private suspend fun runJob(job: DownloadJobEntity) {
        // This coroutine's own Job: used for identity-safe map cleanup so a
        // cancelled loser in startWorker never evicts the winner's entry.
        val worker = coroutineContext[Job]!!
        try {
            jobSlots.withPermit {
                dao.insertOrReplace(
                    job.copy(status = STATUS_RUNNING, phase = null, error = null, updatedAt = now())
                )
                val coordinator = HlsDownloadCoordinator(
                    client = HlsAnalyzer.sharedClient,
                    requestHeaders = parseHeaders(job.headersJson),
                    onProgress = { progress -> persistProgress(job.id, progress) }
                )
                val result = coordinator.download(job.streamUrl, downloadDir, job.fileName)
                if (result.success) {
                    val snapshot = lastProgress[job.id]
                    dao.insertOrReplace(
                        job.copy(
                            status = STATUS_COMPLETED,
                            phase = null,
                            outputPath = result.output?.absolutePath,
                            completedSegments = snapshot?.completedSegments ?: 0,
                            totalSegments = snapshot?.totalSegments ?: 0,
                            updatedAt = now()
                        )
                    )
                } else {
                    val snapshot = lastProgress[job.id]
                    dao.insertOrReplace(
                        job.copy(
                            status = STATUS_FAILED,
                            phase = null,
                            error = result.reason,
                            completedSegments = snapshot?.completedSegments ?: 0,
                            totalSegments = snapshot?.totalSegments ?: 0,
                            updatedAt = now()
                        )
                    )
                }
            }
        } catch (e: CancellationException) {
            // The context is already cancelled — suspend calls here would
            // rethrow immediately unless wrapped in withContext(NonCancellable).
            withContext(NonCancellable) {
                dao.insertOrReplace(
                    job.copy(status = STATUS_CANCELLED, phase = null, updatedAt = now())
                )
            }
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Download job ${job.id} crashed", e)
            val snapshot = lastProgress[job.id]
            dao.insertOrReplace(
                job.copy(
                    status = STATUS_FAILED,
                    phase = null,
                    error = e.message,
                    completedSegments = snapshot?.completedSegments ?: 0,
                    totalSegments = snapshot?.totalSegments ?: 0,
                    updatedAt = now()
                )
            )
        } finally {
            lastProgress.remove(job.id)
            // Remove the map entry only if it still points at THIS worker —
            // a cancelled loser in startWorker must not evict the winner.
            activeJobs.remove(job.id, worker)
        }
    }

    private fun persistProgress(jobId: String, progress: HlsDownloadProgress) {
        lastProgress[jobId] = progress
        // Atomic UPDATE guarded by WHERE status IN (QUEUED, RUNNING): a late
        // progress callback can never clobber a terminal row state.
        scope.launch {
            try {
                dao.updateProgress(
                    id = jobId,
                    phase = progress.status.name,
                    completedSegments = progress.completedSegments,
                    totalSegments = progress.totalSegments,
                    updatedAt = now()
                )
            } catch (e: Exception) {
                Log.w(TAG, "Progress write failed for job $jobId", e)
            }
        }
    }

    private fun parseHeaders(json: String): Map<String, String> = try {
        val obj = JSONObject(json)
        buildMap {
            for (key in obj.keys()) put(key, obj.getString(key))
        }
    } catch (_: Exception) {
        emptyMap()
    }

    private fun now() = System.currentTimeMillis()

    companion object {
        private const val TAG = "DownloadManager"
        const val STATUS_QUEUED = "QUEUED"
        const val STATUS_RUNNING = "RUNNING"
        const val STATUS_COMPLETED = "COMPLETED"
        const val STATUS_FAILED = "FAILED"
        const val STATUS_CANCELLED = "CANCELLED"
        const val MAX_CONCURRENT_JOBS = 2
        /** Terminal rows older than this are purged on startup. */
        const val TERMINAL_ROW_RETENTION_MS = 24 * 60 * 60 * 1000L

        /** Stable, filesystem-safe file name for a stream URL. */
        fun fileNameFor(streamUrl: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(streamUrl.toByteArray())
                .joinToString("") { "%02x".format(it) }
            return "hls_" + digest.substring(0, 16)
        }

        @Volatile
        private var INSTANCE: DownloadManager? = null

        fun getInstance(context: Context): DownloadManager =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: DownloadManager(context.applicationContext).also { INSTANCE = it }
            }
    }
}
