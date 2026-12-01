package com.viptv.app.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.viptv.app.data.model.EPGProgram
import kotlinx.coroutines.flow.Flow

@Dao
interface EPGDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPrograms(programs: List<EPGProgram>)

    @Query("""
        SELECT * FROM epg_programs 
        WHERE (channelNumber = :channelNumber OR (channelTvgId != '' AND channelTvgId = :tvgId))
          AND startTime <= :currentTime AND endTime > :currentTime 
        ORDER BY startTime DESC LIMIT 1
    """)
    suspend fun getCurrentProgram(channelNumber: Int, tvgId: String, currentTime: Long): EPGProgram?

    @Query("""
        SELECT * FROM epg_programs 
        WHERE (channelNumber = :channelNumber OR (channelTvgId != '' AND channelTvgId = :tvgId))
          AND startTime <= :currentTime AND endTime > :currentTime 
        ORDER BY startTime DESC LIMIT 1
    """)
    fun getCurrentProgramFlow(channelNumber: Int, tvgId: String, currentTime: Long): Flow<EPGProgram?>

    @Query("""
        SELECT * FROM epg_programs 
        WHERE (channelNumber = :channelNumber OR (channelTvgId != '' AND channelTvgId = :tvgId))
          AND startTime >= :currentTime 
        ORDER BY startTime ASC LIMIT 1
    """)
    suspend fun getNextProgram(channelNumber: Int, tvgId: String, currentTime: Long): EPGProgram?

    @Query("""
        SELECT * FROM epg_programs 
        WHERE (channelNumber = :channelNumber OR (channelTvgId != '' AND channelTvgId = :tvgId))
          AND startTime >= :currentTime 
        ORDER BY startTime ASC LIMIT 1
    """)
    fun getNextProgramFlow(channelNumber: Int, tvgId: String, currentTime: Long): Flow<EPGProgram?>

    @Query("DELETE FROM epg_programs WHERE channelNumber IN (:channelNumbers)")
    suspend fun deleteProgramsForChannelNumbers(channelNumbers: List<Int>)

    @Query("DELETE FROM epg_programs WHERE endTime < :cutoffTime")
    suspend fun deleteOldPrograms(cutoffTime: Long)

    @Query("DELETE FROM epg_programs")
    suspend fun clearAll()

    @Query("SELECT COUNT(*) FROM epg_programs")
    suspend fun getProgramCount(): Int

    @Query("SELECT COUNT(*) FROM epg_programs WHERE endTime > :currentTime")
    suspend fun getActiveProgramCount(currentTime: Long): Int
}
