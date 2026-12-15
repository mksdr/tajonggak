package com.mksdr.tajonggak

import java.time.DayOfWeek

enum class ScheduleFailureReason(internal val storageCode: Int) {
    NONE(0),
    PERMISSION_DENIED(1),
    SCHEDULER_ERROR(2);

    companion object {
        internal fun fromStorageCode(code: Int): ScheduleFailureReason =
            entries.firstOrNull { it.storageCode == code } ?: SCHEDULER_ERROR
    }
}

data class BellItem(
    val id: Long,
    val name: String,
    val hour: Int,
    val minute: Int,
    val selectedDays: Set<DayOfWeek>,
    val isEnabled: Boolean,
    val failureReason: ScheduleFailureReason = ScheduleFailureReason.NONE,
    val audioAssetId: Long? = null,
    val volume: Int = DEFAULT_BELL_VOLUME
) {
    val scheduleFailed: Boolean
        get() = failureReason != ScheduleFailureReason.NONE

    val needsExactAlarmPermission: Boolean
        get() = failureReason == ScheduleFailureReason.PERMISSION_DENIED
}
