package com.viptv.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.viptv.app.data.model.Channel
import com.viptv.app.data.model.EPGProgram
import com.viptv.app.data.model.Provider

@Database(entities = [Channel::class, EPGProgram::class, Provider::class], version = 4, exportSchema = false)
abstract class VIPTVDatabase : RoomDatabase() {

    abstract fun channelDao(): ChannelDao
    abstract fun epgDao(): EPGDao
    abstract fun providerDao(): ProviderDao

    companion object {
        @Volatile
        private var INSTANCE: VIPTVDatabase? = null

        fun getDatabase(context: Context): VIPTVDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    VIPTVDatabase::class.java,
                    "viptv_database.db"
                ).fallbackToDestructiveMigration()
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
