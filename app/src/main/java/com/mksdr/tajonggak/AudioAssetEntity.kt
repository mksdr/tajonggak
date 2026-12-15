package com.mksdr.tajonggak

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "audio_assets",
    indices = [
        Index(value = ["storageKey"], unique = true)
    ]
)
internal data class AudioAssetEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val storageKey: String,
    val mimeType: String? = null,
    val originalDurationMillis: Long,
    val startOffsetMillis: Long,
    val playbackDurationMillis: Long,
    val fileSizeBytes: Long,
    val createdAt: Long,
    val updatedAt: Long
) {
    fun toModel(): AudioAsset = AudioAsset(
        id = id,
        name = name,
        storageKey = storageKey,
        mimeType = mimeType,
        originalDurationMillis = originalDurationMillis,
        startOffsetMillis = startOffsetMillis,
        playbackDurationMillis = playbackDurationMillis,
        fileSizeBytes = fileSizeBytes,
        createdAt = createdAt,
        updatedAt = updatedAt
    )
}
