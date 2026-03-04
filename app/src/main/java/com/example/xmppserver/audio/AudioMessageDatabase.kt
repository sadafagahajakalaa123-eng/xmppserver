package com.example.xmppserver.audio

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [AudioMessageEntity::class],
    version = 2,
    exportSchema = false
)
abstract class AudioMessageDatabase : RoomDatabase() {
    abstract fun audioMessageDao(): AudioMessageDao

    companion object {
        @Volatile
        private var instance: AudioMessageDatabase? = null

        fun getInstance(context: Context): AudioMessageDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AudioMessageDatabase::class.java,
                    "audio_messages.db"
                )
                    .fallbackToDestructiveMigration()
                    .build().also { db ->
                    instance = db
                }
            }
        }
    }
}
