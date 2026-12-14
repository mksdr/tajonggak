package com.mksdr.tajonggak

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
internal interface BellDao {
    @Query("SELECT * FROM bells ORDER BY hour, minute, id")
    fun observeAll(): Flow<List<BellEntity>>

    @Query("SELECT * FROM bells WHERE id = :id")
    suspend fun find(id: Long): BellEntity?

    @Query("SELECT * FROM bells WHERE isEnabled = 1")
    suspend fun enabled(): List<BellEntity>

    @Query("SELECT * FROM bells WHERE isEnabled = 1 OR failureReason = :reason")
    suspend fun activeOrFailedWith(reason: ScheduleFailureReason): List<BellEntity>

    @Insert
    suspend fun insert(bell: BellEntity): Long

    @Update
    suspend fun update(bell: BellEntity)

    @Query("DELETE FROM bells WHERE id = :id")
    suspend fun delete(id: Long)
}
