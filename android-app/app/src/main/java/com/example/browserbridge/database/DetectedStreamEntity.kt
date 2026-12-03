package com.example.browserbridge.database

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * Room entity for persisting detected streams.
 *
 * The [url] column has a unique constraint ([@Index(unique = true)]).
 * Because the DAO uses [OnConflictStrategy.REPLACE], detecting the same
 * URL again overwrites the previous row rather than inserting a duplicate.
 */
@Entity(
    tableName = "detected_streams",
    indices = [Index(value = ["url"], unique = true)]
)
data class DetectedStreamEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "url") val url: String,
    @ColumnInfo(name = "page_url") val pageUrl: String,
    @ColumnInfo(name = "detected_at") val detectedAt: Long,
    @ColumnInfo(name = "status") val status: String,
    @ColumnInfo(name = "error") val error: String? = null,
    @ColumnInfo(name = "variants_json") val variantsJson: String = "",
    @ColumnInfo(name = "audio_tracks_json") val audioTracksJson: String = "",
    @ColumnInfo(name = "subtitle_tracks_json") val subtitleTracksJson: String = ""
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
