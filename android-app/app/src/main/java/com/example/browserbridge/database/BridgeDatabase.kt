package com.example.browserbridge.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [DetectedStreamEntity::class],
    version = 2,
    exportSchema = false
)
abstract class BridgeDatabase : RoomDatabase() {
    abstract fun detectedStreamDao(): DetectedStreamDao

    companion object {
        @Volatile
        private var INSTANCE: BridgeDatabase? = null

        /**
         * Adds a unique index on the `url` column to prevent duplicate rows
         * for the same stream URL. Conflict resolution is REPLACE so updates
         * to an existing row simply overwrite the old record.
         *
         * Because the v1 DB may contain duplicate URLs, we migrate in three steps:
         * 1. Create a new table with the unique constraint.
         * 2. INSERT OR IGNORE deduplicated rows from the old table.
         * 3. Drop the old table and rename the new one.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Step 1: Create the new table schema with the unique index.
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `detected_streams_new` (
                      `id` TEXT NOT NULL,
                      `url` TEXT NOT NULL UNIQUE,
                      `pageUrl` TEXT NOT NULL DEFAULT '',
                      `detectedAt` INTEGER NOT NULL DEFAULT 0,
                      `status` TEXT NOT NULL DEFAULT 'pending',
                      `error` TEXT,
                      `variants` BLOB,
                      `audio_tracks` BLOB,
                      `subtitle_tracks` BLOB,
                      PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )

                // Step 2: Insert distinct rows by url; keep the latest detectedAt per url.
                database.execSQL(
                    """
                    INSERT OR IGNORE INTO `detected_streams_new`
                    SELECT id, url, pageUrl, MAX(detectedAt) AS detectedAt, status, error,
                           variants, audio_tracks, subtitle_tracks
                    FROM `detected_streams`
                    GROUP BY url
                    """.trimIndent()
                )

                // Step 3: Swap tables.
                database.execSQL("DROP TABLE `detected_streams`")
                database.execSQL("ALTER TABLE `detected_streams_new` RENAME TO `detected_streams`")
            }
        }

        fun getDatabase(context: Context): BridgeDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    BridgeDatabase::class.java,
                    "bridge_database"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
