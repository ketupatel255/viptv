package com.viptv.app.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.viptv.app.data.model.Channel
import kotlinx.coroutines.flow.Flow

@Dao
interface ChannelDao {

    @Query("""
        SELECT c.* FROM channels c 
        INNER JOIN providers p ON c.providerId = p.id 
        WHERE p.isEnabled = 1 
        ORDER BY c.channelNumber ASC
    """)
    fun getAllChannels(): Flow<List<Channel>>

    @Query("""
        SELECT c.* FROM channels c 
        INNER JOIN providers p ON c.providerId = p.id 
        WHERE p.isEnabled = 1 
        ORDER BY c.channelNumber ASC
    """)
    suspend fun getAllChannelsSync(): List<Channel>

    @Query("""
        SELECT c.* FROM channels c 
        INNER JOIN providers p ON c.providerId = p.id 
        WHERE p.isEnabled = 1 AND c.`group` = :group 
        ORDER BY c.channelNumber ASC
    """)
    fun getChannelsByGroup(group: String): Flow<List<Channel>>

    @Query("""
        SELECT c.* FROM channels c 
        INNER JOIN providers p ON c.providerId = p.id 
        WHERE p.isEnabled = 1 AND c.isFavorite = 1 
        ORDER BY c.channelNumber ASC
    """)
    fun getFavoriteChannels(): Flow<List<Channel>>

    @Query("""
        SELECT c.* FROM channels c 
        INNER JOIN providers p ON c.providerId = p.id 
        WHERE p.isEnabled = 1 AND c.channelNumber = :channelNumber 
        LIMIT 1
    """)
    suspend fun getChannelByNumber(channelNumber: Int): Channel?

    @Query("SELECT * FROM channels WHERE id = :id LIMIT 1")
    suspend fun getChannelById(id: Int): Channel?

    @Query("""
        SELECT DISTINCT c.`group` FROM channels c 
        INNER JOIN providers p ON c.providerId = p.id 
        WHERE p.isEnabled = 1 AND c.`group` != '' 
        ORDER BY c.`group` ASC
    """)
    fun getDistinctGroups(): Flow<List<String>>

    @Query("""
        SELECT COUNT(c.id) FROM channels c 
        INNER JOIN providers p ON c.providerId = p.id 
        WHERE p.isEnabled = 1
    """)
    suspend fun getChannelCount(): Int

    @Query("SELECT COUNT(*) FROM channels WHERE providerId = :providerId")
    suspend fun getChannelCountForProvider(providerId: Long): Int

    @Query("SELECT MAX(channelNumber) FROM channels")
    suspend fun getMaxChannelNumber(): Int?

    @Query("SELECT * FROM channels WHERE providerId = :providerId")
    suspend fun getChannelsForProvider(providerId: Long): List<Channel>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChannels(channels: List<Channel>)

    @Query("UPDATE channels SET isFavorite = :isFavorite WHERE id = :channelId")
    suspend fun updateFavorite(channelId: Int, isFavorite: Boolean)

    @Query("DELETE FROM channels WHERE providerId = :providerId")
    suspend fun deleteChannelsByProvider(providerId: Long)

    @Query("DELETE FROM channels")
    suspend fun deleteAll()

    @Transaction
    suspend fun replaceProviderChannels(providerId: Long, channels: List<Channel>) {
        deleteChannelsByProvider(providerId)
        channels.chunked(250).forEach { batch ->
            insertChannels(batch)
        }
    }

    @Transaction
    suspend fun replaceAll(channels: List<Channel>) {
        deleteAll()
        insertChannels(channels)
    }
}
