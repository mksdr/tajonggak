package com.mksdr.tajonggak

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import java.time.DayOfWeek

// ISO weekday numbers are stable across locales. Zero means a one-time alarm.
internal fun Set<DayOfWeek>.toDaysMask(): Int =
    fold(0) { mask, day -> mask or (1 shl (day.value - 1)) }

internal fun Int.toDays(): Set<DayOfWeek> =
    DayOfWeek.values().filterTo(mutableSetOf()) { this and (1 shl (it.value - 1)) != 0 }

@Entity(
    tableName = "bells",
    foreignKeys = [
        ForeignKey(
            entity = AudioAssetEntity::class,
            parentColumns = ["id"],
            childColumns = ["audioAssetId"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index(value = ["audioAssetId"])
    ]
)
internal data class BellEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val hour: Int,
    val minute: Int,
    val daysMask: Int,
    val isEnabled: Boolean = false,
    val triggerAtMillis: Long? = null,
    val revision: Long = 0,
    val failureReason: ScheduleFailureReason = ScheduleFailureReason.NONE,
    val pendingTriggerAtMillis: Long? = null,
    val audioAssetId: Long? = null,
    val volume: Int = DEFAULT_BELL_VOLUME
) {
    val scheduleFailed: Boolean
        get() = failureReason != ScheduleFailureReason.NONE

    fun toItem() = BellItem(
        id = id,
        name = name,
        hour = hour,
        minute = minute,
        selectedDays = daysMask.toDays(),
        isEnabled = isEnabled,
        failureReason = failureReason,
        audioAssetId = audioAssetId,
        volume = volume
    )
}
