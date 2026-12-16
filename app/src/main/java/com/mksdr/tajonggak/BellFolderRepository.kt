package com.mksdr.tajonggak

import kotlinx.coroutines.flow.map

internal class BellFolderRepository(private val dao: BellFolderDao) {
    val contents = dao.observeFolders().map { foldersWithMembers ->
        BellFolderContents(
            folders = foldersWithMembers.map { it.folder },
            folderByBellId = buildMap {
                for ((folder, bellIds) in foldersWithMembers) {
                    for (bellId in bellIds) put(bellId, folder.id)
                }
            }
        )
    }

    suspend fun create(name: String): Boolean {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty() || trimmedName == UNCLASSIFIED_BELLS_LABEL) return false
        dao.insert(BellFolder(name = trimmedName))
        return true
    }

    suspend fun rename(folderId: Long, name: String): Boolean {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty() || trimmedName == UNCLASSIFIED_BELLS_LABEL) return false
        return dao.rename(folderId, trimmedName) > 0
    }

    suspend fun delete(folderId: Long): Boolean = dao.delete(folderId) > 0

    suspend fun moveBell(bellId: Long, folderId: Long?): Boolean = dao.moveBell(bellId, folderId)
}
