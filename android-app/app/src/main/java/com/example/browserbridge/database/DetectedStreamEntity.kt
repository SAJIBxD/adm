package com.example.browserbridge.database

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * Room entity for persisting detected streams.
 */
@Entity(tableName = "detected_streams")
data class DetectedStreamEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "url") val url: String,
    @ColumnInfo(name = "page_url") val pageUrl: String,
    @ColumnInfo(name = "detected_at") val detectedAt: Long,
    @ColumnInfo(name = "status") val status: String,
    @ColumnInfo(name = "error") val error: String? = null,
    /** JSON-encoded list of HlsVariant objects. */
    @ColumnInfo(name = "variants_json") val variantsJson: String = "[]",
    /** JSON-encoded list of HlsAudioTrack objects. */
    @ColumnInfo(name = "audio_tracks_json") val audioTracksJson: String = "[]",
    /** JSON-encoded list of HlsSubtitleTrack objects. */
    @ColumnInfo(name = "subtitle_tracks_json") val subtitleTracksJson: String = "[]"
)

@Dao
interface DetectedStreamDao {
    @Query("SELECT * FROM detected_streams ORDER BY detected_at DESC")
    fun getAll(): Flow<List<DetectedStreamEntity>>

    @Query("SELECT * FROM detected_streams WHERE url = :url LIMIT 1")
    suspend fun getByUrl(url: String): DetectedStreamEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrReplace(entity: DetectedStreamEntity)

    @Update
    suspend fun update(entity: DetectedStreamEntity)

    @Delete
    suspend fun delete(entity: DetectedStreamEntity)

    @Query("DELETE FROM detected_streams WHERE detected_at < :cutoffMillis")
    suspend fun deleteOlderThan(cutoffMillis: Long)

    @Query("SELECT COUNT(*) FROM detected_streams")
    suspend fun count(): Int
}
