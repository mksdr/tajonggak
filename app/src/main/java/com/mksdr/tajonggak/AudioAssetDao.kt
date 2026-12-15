package com.mksdr.tajonggak

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
internal interface AudioAssetDao {
    @Query("SELECT * FROM audio_assets ORDER BY createdAt DESC, id DESC")
    fun observeAll(): Flow<List<AudioAssetEntity>>

    @Query("SELECT * FROM audio_assets ORDER BY createdAt DESC, id DESC")
    suspend fun getAll(): List<AudioAssetEntity>

    @Query("SELECT * FROM audio_assets WHERE id = :id")
    suspend fun find(id: Long): AudioAssetEntity?

    @Query("SELECT * FROM audio_assets WHERE storageKey = :storageKey")
    suspend fun findByStorageKey(storageKey: String): AudioAssetEntity?

    @Query("SELECT storageKey FROM audio_assets")
    suspend fun allStorageKeys(): List<String>

    @Insert
    suspend fun insert(asset: AudioAssetEntity): Long

    @Update
    suspend fun update(asset: AudioAssetEntity): Int

    @Query("DELETE FROM audio_assets WHERE id = :id")
    suspend fun deleteById(id: Long): Int
}
