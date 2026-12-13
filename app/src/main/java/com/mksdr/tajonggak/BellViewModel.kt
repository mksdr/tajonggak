package com.mksdr.tajonggak

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import java.time.DayOfWeek
import kotlin.random.Random
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class BellViewModel(application: Application) : AndroidViewModel(application) {
    private val scheduler = BellScheduler(application)
    val bells = BellRepository.bells

    private val _needsAccess = MutableStateFlow(false)
    val needsAccess = _needsAccess.asStateFlow()
    private var pendingId: Long? = null

    fun add(name: String, hour: Int, minute: Int, days: Set<DayOfWeek>) {
        val bell = BellItem(Random.nextLong(), name.trim(), hour, minute, days.toSet(), false)
        BellRepository.save(bell)
        setEnabled(bell.id, true)
    }

    fun delete(id: Long) {
        scheduler.cancel(id)
        BellRepository.delete(id)
        if (pendingId == id) dismissAccess()
    }

    fun setEnabled(id: Long, enabled: Boolean) {
        val bell = BellRepository.find(id) ?: return
        if (!enabled) {
            scheduler.cancel(id)
            if (pendingId == id) dismissAccess()
        } else if (!scheduler.schedule(bell)) {
            BellRepository.save(bell.copy(isEnabled = false))
            pendingId = id
            _needsAccess.value = true
            return
        }
        BellRepository.save(bell.copy(isEnabled = enabled))
    }

    fun dismissAccess() {
        _needsAccess.value = false
        pendingId = null
    }

    fun onSettingsResult() {
        val id = pendingId ?: return
        dismissAccess()
        if (scheduler.canSchedule()) setEnabled(id, true)
    }
}
