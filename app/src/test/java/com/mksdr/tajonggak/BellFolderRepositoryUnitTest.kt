package com.mksdr.tajonggak

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BellFolderRepositoryUnitTest {
    @Test
    fun folderContentsKeepBellOrderAndIncludeBellsWithoutMembership() = runBlocking {
        val school = BellFolder(id = 41L, name = "학교")
        val home = BellFolder(id = 42L, name = "집")
        val dao = FakeDao(
            listOf(BellFolderWithMembers(school, listOf(3L, 1L)), BellFolderWithMembers(home, emptyList()))
        )
        val contents = BellFolderRepository(dao).contents.first()
        val bells = (1L..3L).map { id ->
            BellItem(id, "종소리 $id", 8, id.toInt(), emptySet(), isEnabled = id != 2L)
        }

        assertEquals(listOf(school, home), contents.folders)
        assertEquals(listOf(bells[0], bells[2]), contents.bellsIn(school.id, bells))
        assertTrue(contents.bellsIn(home.id, bells).isEmpty())
        assertEquals(listOf(bells[1]), contents.bellsIn(null, bells))
    }

    @Test
    fun folderNamesAreTrimmedAndBlankOrReservedNamesAreRejected() = runBlocking {
        val dao = FakeDao(emptyList())
        val repository = BellFolderRepository(dao)

        assertFalse(repository.create("  \t"))
        assertFalse(repository.create(" 미분류 "))
        assertTrue(repository.create(" 학교 "))
        assertFalse(repository.rename(1L, "  "))
        assertFalse(repository.rename(1L, " 미분류 "))
        assertTrue(repository.rename(1L, " 시간표 "))
        assertEquals(listOf("학교", "시간표"), dao.writtenNames)
    }

    private class FakeDao(private val folders: List<BellFolderWithMembers>) : BellFolderDao {
        val writtenNames = mutableListOf<String>()

        override fun observeFolders() = flowOf(folders)

        override suspend fun insert(folder: BellFolder): Long {
            writtenNames.add(folder.name)
            return 1L
        }

        override suspend fun rename(folderId: Long, name: String): Int {
            writtenNames.add(name)
            return 1
        }

        override suspend fun delete(folderId: Long): Int = error("Unexpected delete")
        override suspend fun bellExists(bellId: Long): Boolean = error("Unexpected bell lookup")
        override suspend fun folderExists(folderId: Long): Boolean = error("Unexpected folder lookup")
        override suspend fun saveMembership(membership: BellFolderMembership) = error("Unexpected membership write")
        override suspend fun clearMembership(bellId: Long) = error("Unexpected membership deletion")
    }
}
