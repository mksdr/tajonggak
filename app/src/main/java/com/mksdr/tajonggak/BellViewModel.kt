package com.mksdr.tajonggak

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import java.time.DayOfWeek
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class BellViewModel internal constructor(
    application: Application,
    private val state: SavedStateHandle,
    private val repository: BellRepository
) : AndroidViewModel(application) {
    constructor(application: Application, state: SavedStateHandle) :
        this(application, state, (application as BellApplication).repository)

    private val mutations = Mutex()
    val bells = repository.bells
    val pendingId = state.getStateFlow<Long?>("pendingId", null)

    init {
        viewModelScope.launch { repository.reconcile() }
    }

    // Keep each permission result in the same order as the user actions that produced it.
    private fun mutate(action: suspend () -> Unit) {
        viewModelScope.launch { mutations.withLock { action() } }
    }

    fun add(name: String, hour: Int, minute: Int, days: Set<DayOfWeek>) = mutate {
        val bell = repository.add(name, hour, minute, days)
        updateAccess(bell.id, bell)
    }

    fun delete(id: Long) = mutate {
        repository.delete(id)
        updateAccess(id, null)
    }

    fun setEnabled(id: Long, enabled: Boolean) = mutate {
        updateAccess(id, repository.setEnabled(id, enabled))
    }

    private fun updateAccess(id: Long, bell: BellItem?) {
        if (bell?.scheduleFailed == true && !repository.canSchedule()) {
            state["pendingId"] = id
        } else if (pendingId.value == id) {
            dismissAccess()
        }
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
