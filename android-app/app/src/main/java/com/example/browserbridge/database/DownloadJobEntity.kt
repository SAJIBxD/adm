package com.example.browserbridge.database

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * Room entity for a single HLS download job.
 *
 * Rows are written by [com.example.browserbridge.DownloadManager] and survive
 * process death: on restart, every row still in a non-terminal status
 * (QUEUED/RUNNING) is re-enqueued and the download resumes — completed
 * segments are skipped because the segment downloader treats existing files
 * in the job directory as persisted progress.
 *
 * [headersJson] stores the allowlisted request headers (User-Agent, Referer,
 * …) captured with the download request so a resumed run fetches manifests and
 * segments with the same headers as the original one.
 */
@Entity(
    tableName = "download_jobs",
    indices = [Index(value = ["stream_url"])]
)
data class DownloadJobEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "stream_url") val streamUrl: String,
    @ColumnInfo(name = "page_url") val pageUrl: String,
    /** JSON object of allowlisted request headers forwarded to the CDN. */
    @ColumnInfo(name = "headers_json") val headersJson: String = "{}",
    /** Output MP4 file name (without extension), unique per job. */
    @ColumnInfo(name = "file_name") val fileName: String,
    /** Absolute path of the finished MP4 once status is COMPLETED. */
    @ColumnInfo(name = "output_path") val outputPath: String? = null,
    /** One of QUEUED, RUNNING, COMPLETED, FAILED, CANCELLED. */
    @ColumnInfo(name = "status") val status: String,
    /** Pipeline detail while RUNNING: ANALYZING, DOWNLOADING or REMUXING. */
    @ColumnInfo(name = "phase") val phase: String? = null,
    @ColumnInfo(name = "error") val error: String? = null,
    @ColumnInfo(name = "completed_segments") val completedSegments: Int = 0,
    @ColumnInfo(name = "total_segments") val totalSegments: Int = 0,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long
)

@Dao
interface DownloadJobDao {
    @Query("SELECT * FROM download_jobs ORDER BY created_at DESC")
    fun getAll(): Flow<List<DownloadJobEntity>>

    @Query("SELECT * FROM download_jobs WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): DownloadJobEntity?

    /** Jobs awaiting execution or interrupted by process death. */
    @Query("SELECT * FROM download_jobs WHERE status IN ('QUEUED', 'RUNNING') ORDER BY created_at ASC")
    suspend fun getPending(): List<DownloadJobEntity>

    /** Active (non-terminal) job for a stream URL, used to dedupe re-requests. */
    @Query(
        "SELECT * FROM download_jobs WHERE stream_url = :url " +
            "AND status IN ('QUEUED', 'RUNNING') LIMIT 1"
    )
    suspend fun getActiveByUrl(url: String): DownloadJobEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrReplace(entity: DownloadJobEntity)

    /**
     * Atomic progress update. The WHERE clause guarantees a late progress
     * write can never overwrite a terminal status (COMPLETED/FAILED/CANCELLED).
     */
    @Query(
        "UPDATE download_jobs SET phase = :phase, completed_segments = :completedSegments, " +
            "total_segments = :totalSegments, updated_at = :updatedAt " +
            "WHERE id = :id AND status IN ('QUEUED', 'RUNNING')"
    )
    suspend fun updateProgress(
        id: String,
        phase: String?,
        completedSegments: Int,
        totalSegments: Int,
        updatedAt: Long
    )

    /** Terminal rows (COMPLETED/FAILED/CANCELLED) older than the cutoff. */
    @Query(
        "DELETE FROM download_jobs WHERE status IN ('COMPLETED', 'FAILED', 'CANCELLED') " +
            "AND updated_at < :cutoffMillis"
    )
    suspend fun deleteOldTerminal(cutoffMillis: Long)

    @Query("SELECT COUNT(*) FROM download_jobs WHERE status IN ('QUEUED', 'RUNNING')")
    suspend fun countActive(): Int
}
