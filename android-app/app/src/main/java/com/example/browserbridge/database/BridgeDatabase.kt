package com.example.browserbridge.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(entities = [DetectedStreamEntity::class], version = 1, exportSchema = false)
abstract class BridgeDatabase : RoomDatabase() {
    abstract fun detectedStreamDao(): DetectedStreamDao

    companion object {
        @Volatile
        private var INSTANCE: BridgeDatabase? = null

        fun getDatabase(context: Context): BridgeDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    BridgeDatabase::class.java,
                    "bridge_database"
                ).build()
                INSTANCE = instance
                instance
            }
        }
    }
}
