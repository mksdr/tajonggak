package com.mksdr.tajonggak

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
internal interface BellFolderDao {
    @Transaction
    @Query("SELECT * FROM bell_folders ORDER BY name COLLATE NOCASE, id")
    fun observeFolders(): Flow<List<BellFolderWithMembers>>

    @Insert
    suspend fun insert(folder: BellFolder): Long

    @Query("UPDATE bell_folders SET name = :name WHERE id = :folderId")
    suspend fun rename(folderId: Long, name: String): Int

    @Query("DELETE FROM bell_folders WHERE id = :folderId")
    suspend fun delete(folderId: Long): Int

    @Query("SELECT EXISTS(SELECT 1 FROM bells WHERE id = :bellId)")
    suspend fun bellExists(bellId: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM bell_folders WHERE id = :folderId)")
    suspend fun folderExists(folderId: Long): Boolean

    @Upsert
    suspend fun saveMembership(membership: BellFolderMembership)

    @Query("DELETE FROM bell_folder_memberships WHERE bellId = :bellId")
    suspend fun clearMembership(bellId: Long)

    @Transaction
    suspend fun moveBell(bellId: Long, folderId: Long?): Boolean {
        if (!bellExists(bellId)) return false
        if (folderId == null) {
            clearMembership(bellId)
        } else {
            if (!folderExists(folderId)) return false
            saveMembership(BellFolderMembership(bellId, folderId))
        }
        return true
    }
}
