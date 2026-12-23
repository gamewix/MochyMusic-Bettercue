package com.mochyy.mochymusic.bettercue

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ListeningSignalDao {
    @Insert
    suspend fun insert(signal: ListeningSignalEntity): Long

    @Query("SELECT * FROM listening_signals WHERE timestamp >= :sinceMs ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecentSignals(sinceMs: Long, limit: Int = 2000): List<ListeningSignalEntity>

    @Query("SELECT DISTINCT songId FROM listening_signals")
    suspend fun getAllHeardSongIds(): List<String>

    @Query("SELECT COUNT(*) FROM listening_signals")
    fun observeTotalCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM listening_signals WHERE isEarlySkip = 1")
    fun observeEarlySkipCount(): Flow<Int>

    @Query("SELECT COUNT(DISTINCT songId) FROM listening_signals")
    fun observeUniqueSongCount(): Flow<Int>

    @Query("SELECT MAX(timestamp) FROM listening_signals")
    fun observeLastTimestamp(): Flow<Long?>

    @Query("DELETE FROM listening_signals WHERE timestamp < :olderThanMs")
    suspend fun pruneOlderThan(olderThanMs: Long): Int

    @Query("DELETE FROM listening_signals")
    suspend fun clearAll()
}
