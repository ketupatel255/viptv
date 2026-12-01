package com.viptv.app.data.local

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.viptv.app.data.model.Provider
import kotlinx.coroutines.flow.Flow

@Dao
interface ProviderDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertProvider(provider: Provider): Long

    @Update
    suspend fun updateProvider(provider: Provider)

    @Delete
    suspend fun deleteProvider(provider: Provider)

    @Query("DELETE FROM providers WHERE id = :id AND isMain = 0")
    suspend fun deleteProviderById(id: Long)

    @Query("SELECT * FROM providers ORDER BY isMain DESC, id ASC")
    fun getAllProvidersFlow(): Flow<List<Provider>>

    @Query("SELECT * FROM providers ORDER BY isMain DESC, id ASC")
    suspend fun getAllProvidersSync(): List<Provider>

    @Query("SELECT * FROM providers WHERE isEnabled = 1 ORDER BY isMain DESC, id ASC")
    suspend fun getEnabledProvidersSync(): List<Provider>

    @Query("SELECT * FROM providers WHERE id = :id LIMIT 1")
    suspend fun getProviderById(id: Long): Provider?

    @Query("SELECT * FROM providers WHERE isMain = 1 LIMIT 1")
    suspend fun getMainProvider(): Provider?

    @Query("UPDATE providers SET isEnabled = :isEnabled WHERE id = :id")
    suspend fun setProviderEnabled(id: Long, isEnabled: Boolean)

    @Query("UPDATE providers SET channelCount = :count, lastSyncTime = :time WHERE id = :id")
    suspend fun updateProviderStats(id: Long, count: Int, time: Long)

    @Query("UPDATE providers SET epgUrl = :epgUrl WHERE id = :id")
    suspend fun updateProviderEpgUrl(id: Long, epgUrl: String?)

    @Query("SELECT COUNT(*) FROM providers")
    suspend fun getProviderCount(): Int
}
