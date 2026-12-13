package com.mksdr.tajonggak

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import java.time.DayOfWeek
import kotlinx.coroutines.launch

class BellViewModel(application: Application, private val state: SavedStateHandle) :
    AndroidViewModel(application) {
    private val repository = (application as BellApplication).repository
    val bells = repository.bells
    val pendingId = state.getStateFlow<Long?>("pendingId", null)

    init {
        viewModelScope.launch { repository.reconcile() }
    }

    fun add(name: String, hour: Int, minute: Int, days: Set<DayOfWeek>) {
        viewModelScope.launch {
            checkAccess(repository.add(name, hour, minute, days))
        }
    }

    fun delete(id: Long) {
        if (pendingId.value == id) dismissAccess()
        viewModelScope.launch { repository.delete(id) }
    }

    fun setEnabled(id: Long, enabled: Boolean) {
        if (!enabled && pendingId.value == id) dismissAccess()
        viewModelScope.launch {
            repository.setEnabled(id, enabled)?.let(::checkAccess)
        }
    }

    private fun checkAccess(bell: BellItem) {
        if (bell.scheduleFailed && !repository.canSchedule()) state["pendingId"] = bell.id
    }

    fun dismissAccess() {
        state["pendingId"] = null
    }

    fun onSettingsResult() {
        val id = pendingId.value ?: return
        dismissAccess()
        if (repository.canSchedule()) setEnabled(id, true)
    }
}
