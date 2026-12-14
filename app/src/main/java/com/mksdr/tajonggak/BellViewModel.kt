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
    val pendingIds = state.getStateFlow("pendingIds", longArrayOf())

    init {
        mutate {
            val result = repository.reconcile(rearmInDeliveryWindow = repository.canSchedule())
            if (result.blockedIds.isNotEmpty()) {
                state["pendingIds"] =
                    (pendingIds.value.toList() + result.blockedIds).distinct().toLongArray()
            }
        }
    }

    // Keep each permission result in the same order as the user actions that produced it.
    private fun mutate(action: suspend () -> Unit) {
        viewModelScope.launch { mutations.withLock { action() } }
    }

    fun add(name: String, hour: Int, minute: Int, days: Set<DayOfWeek>) = mutate {
        val bell = repository.add(name, hour, minute, days)
        updateAccess(bell.id, bell)
    }

    fun update(id: Long, name: String, hour: Int, minute: Int, days: Set<DayOfWeek>) = mutate {
        val result = repository.update(id, name, hour, minute, days)
        when {
            result == null -> updateAccess(id, null)
            result.rescheduled -> updateAccess(id, result.bell)
        }
    }

    fun delete(id: Long) = mutate {
        repository.delete(id)
        updateAccess(id, null)
    }

    fun setEnabled(id: Long, enabled: Boolean) = mutate {
        updateAccess(id, repository.setEnabled(id, enabled))
    }

    private fun updateAccess(id: Long, bell: BellItem?) {
        val ids = pendingIds.value
        if (bell?.needsExactAlarmPermission == true) {
            if (id !in ids) state["pendingIds"] = ids + id
        } else if (id in ids) {
            state["pendingIds"] = ids.filterNot { it == id }.toLongArray()
        }
    }

    fun dismissAccess() {
        state["pendingIds"] = longArrayOf()
    }

    fun onSettingsResult() = mutate {
        dismissAccess()
        repository.reconcile(rearmInDeliveryWindow = repository.canSchedule())
    }

    fun onResume() = mutate {
        val result = repository.reconcile(rearmInDeliveryWindow = repository.canSchedule())
        if (result.blockedIds.isEmpty()) {
            dismissAccess()
        } else {
            val stillBlocked = result.blockedIds.toSet()
            val retained = pendingIds.value.filter { it in stillBlocked }
            state["pendingIds"] = (retained + result.newlyBlockedIds).distinct().toLongArray()
        }
    }
}
