package com.mksdr.tajonggak

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation

internal const val UNCLASSIFIED_BELLS_LABEL = "미분류"
internal const val DUPLICATE_BELL_FOLDER_NAME_MESSAGE = "이미 사용 중인 폴더 이름입니다."

@Entity(
    tableName = "bell_folders",
    indices = [Index(value = ["name"], unique = true)]
)
internal data class BellFolder(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String
)

@Entity(
    tableName = "bell_folder_memberships",
    foreignKeys = [
        ForeignKey(
            entity = BellEntity::class,
            parentColumns = ["id"],
            childColumns = ["bellId"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = BellFolder::class,
            parentColumns = ["id"],
            childColumns = ["folderId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["folderId"])]
)
internal data class BellFolderMembership(
    @PrimaryKey val bellId: Long,
    val folderId: Long
)

internal data class BellFolderWithMembers(
    @Embedded val folder: BellFolder,
    @Relation(
        parentColumn = "id",
        entityColumn = "folderId",
        entity = BellFolderMembership::class,
        projection = ["bellId"]
    )
    val bellIds: List<Long>
)

internal data class BellFolderContents(
    val folders: List<BellFolder>,
    val folderByBellId: Map<Long, Long>
) {
    fun bellsIn(folderId: Long?, bells: List<BellItem>): List<BellItem> =
        bells.filter { folderByBellId[it.id] == folderId }
}
