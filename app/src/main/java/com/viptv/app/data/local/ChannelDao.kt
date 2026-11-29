package com.viptv.app.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.viptv.app.data.model.Channel
import kotlinx.coroutines.flow.Flow

@Dao
interface ChannelDao {

    @Query("SELECT * FROM channels ORDER BY channelNumber ASC")
    fun getAllChannels(): Flow<List<Channel>>

    @Query("SELECT * FROM channels ORDER BY channelNumber ASC")
    suspend fun getAllChannelsSync(): List<Channel>

    @Query("SELECT * FROM channels WHERE `group` = :group ORDER BY channelNumber ASC")
    fun getChannelsByGroup(group: String): Flow<List<Channel>>

    @Query("SELECT * FROM channels WHERE isFavorite = 1 ORDER BY channelNumber ASC")
    fun getFavoriteChannels(): Flow<List<Channel>>

    @Query("SELECT * FROM channels WHERE channelNumber = :channelNumber LIMIT 1")
    suspend fun getChannelByNumber(channelNumber: Int): Channel?

    @Query("SELECT * FROM channels WHERE id = :id LIMIT 1")
    suspend fun getChannelById(id: Int): Channel?

    @Query("SELECT DISTINCT `group` FROM channels WHERE `group` != '' ORDER BY `group` ASC")
    fun getDistinctGroups(): Flow<List<String>>

    @Query("SELECT COUNT(*) FROM channels")
    suspend fun getChannelCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChannels(channels: List<Channel>)

    @Query("UPDATE channels SET isFavorite = :isFavorite WHERE id = :channelId")
    suspend fun updateFavorite(channelId: Int, isFavorite: Boolean)

    @Query("DELETE FROM channels")
    suspend fun deleteAll()

    @androidx.room.Transaction
    suspend fun replaceAll(channels: List<Channel>) {
        deleteAll()
        insertChannels(channels)
    }
}
