package com.mksdr.tajonggak

import java.time.DayOfWeek

data class BellItem(
    val id: Long,
    val name: String,
    val hour: Int,
    val minute: Int,
    val selectedDays: Set<DayOfWeek>,
    val isEnabled: Boolean,
    val scheduleFailed: Boolean = false
)
