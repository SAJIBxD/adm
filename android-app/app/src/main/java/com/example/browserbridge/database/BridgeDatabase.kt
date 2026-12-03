package com.example.browserbridge.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [DetectedStreamEntity::class, DownloadJobEntity::class],
    version = 3,
    exportSchema = false
)
abstract class BridgeDatabase : RoomDatabase() {
    abstract fun detectedStreamDao(): DetectedStreamDao
    abstract fun downloadJobDao(): DownloadJobDao

    companion object {
        @Volatile
        private var INSTANCE: BridgeDatabase? = null

        /**
         * Adds a unique index on the `url` column to prevent duplicate rows
         * for the same stream URL. Conflict resolution is REPLACE so updates
         * to an existing row simply overwrite the old record.
         *
         * The v1 DB may contain duplicate URLs, so we migrate in four steps:
         * 1. Create the new table with the exact column names/types Room's v2
         *    entity expects (page_url, detected_at, *_json — NOT the Kotlin
         *    property names; a previous version of this migration invented
         *    names that never existed and crashed on real upgrades).
         * 2. Copy rows deduplicated by url — SQLite takes the bare columns
         *    from the row matching MAX(detected_at) in a GROUP BY query.
         * 3. Swap tables.
         * 4. Create the NAMED unique index (`index_detected_streams_url`).
         *    Room's schema validation matches indices by name — an inline
         *    UNIQUE constraint only produces a sqlite_autoindex_*, which
         *    fails validation on open.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Step 1: Recreate the table exactly as Room expects for v2.
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `detected_streams_new` (
                      `id` TEXT NOT NULL,
                      `url` TEXT NOT NULL,
                      `page_url` TEXT NOT NULL,
                      `detected_at` INTEGER NOT NULL,
                      `status` TEXT NOT NULL,
                      `error` TEXT,
                      `variants_json` TEXT NOT NULL,
                      `audio_tracks_json` TEXT NOT NULL,
                      `subtitle_tracks_json` TEXT NOT NULL,
                      PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )

                // Step 2: Copy deduplicated rows — latest detected_at per url.
                database.execSQL(
                    """
                    INSERT OR IGNORE INTO `detected_streams_new`
                    SELECT id, url, page_url, MAX(detected_at), status, error,
                           variants_json, audio_tracks_json, subtitle_tracks_json
                    FROM `detected_streams`
                    GROUP BY url
                    """.trimIndent()
                )

                // Step 3: Swap tables.
                database.execSQL("DROP TABLE `detected_streams`")
                database.execSQL("ALTER TABLE `detected_streams_new` RENAME TO `detected_streams`")

                // Step 4: Named unique index, matching @Index(unique = true).
                database.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_detected_streams_url` " +
                        "ON `detected_streams`(`url`)"
                )
            }
        }

        /**
         * Creates the `download_jobs` table for v3 (HLS download jobs).
         * Column names follow the same snake_case convention Room derives
         * from the @ColumnInfo annotations on DownloadJobEntity. The named
         * index on `stream_url` mirrors the @Index declaration — Room
         * validates indices by name (see MIGRATION_1_2 step 4).
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `download_jobs` (
                      `id` TEXT NOT NULL,
                      `stream_url` TEXT NOT NULL,
                      `page_url` TEXT NOT NULL,
                      `headers_json` TEXT NOT NULL,
                      `file_name` TEXT NOT NULL,
                      `output_path` TEXT,
                      `status` TEXT NOT NULL,
                      `phase` TEXT,
                      `error` TEXT,
                      `completed_segments` INTEGER NOT NULL,
                      `total_segments` INTEGER NOT NULL,
                      `created_at` INTEGER NOT NULL,
                      `updated_at` INTEGER NOT NULL,
                      PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_download_jobs_stream_url` " +
                        "ON `download_jobs`(`stream_url`)"
                )
            }
        }

        fun getDatabase(context: Context): BridgeDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    BridgeDatabase::class.java,
                    "bridge_database"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
