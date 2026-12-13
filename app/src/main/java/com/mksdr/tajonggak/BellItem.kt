package com.mksdr.tajonggak

import java.time.DayOfWeek
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class BellItem(
    val id: Long,
    val name: String,
    val hour: Int,
    val minute: Int,
    val selectedDays: Set<DayOfWeek>,
    val isEnabled: Boolean
)

object BellRepository {
    private val _bells = MutableStateFlow<List<BellItem>>(emptyList())
    val bells: StateFlow<List<BellItem>> = _bells.asStateFlow()

    fun find(id: Long): BellItem? = bells.value.firstOrNull { it.id == id }

    fun save(bell: BellItem) {
        _bells.update { current ->
            (current.filterNot { it.id == bell.id } + bell)
                .sortedWith(compareBy(BellItem::hour, BellItem::minute, BellItem::id))
        }
    }

    fun delete(id: Long) {
        _bells.update { current -> current.filterNot { it.id == id } }
    }
}
