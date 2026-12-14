package com.mksdr.tajonggak

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val DELIVERY_WINDOW_MILLIS = 60_000L

internal data class BellUpdate(val bell: BellItem, val rescheduled: Boolean)

internal data class ReconcileResult(
    val blockedIds: List<Long>,
    val newlyBlockedIds: List<Long>
)

internal class BellRepository(
    private val dao: BellDao,
    private val alarms: AlarmScheduler,
    private val now: () -> ZonedDateTime = { ZonedDateTime.now() }
) {
    val bells: Flow<List<BellItem>> = dao.observeAll()
        .map { rows -> rows.map { it.toItem() } }
        .distinctUntilChanged()
    private val changes = Mutex()
    private val queuedDeliveries = mutableListOf<BellDelivery>()

    // The UI and receiver share this lock. Once started, finish both sides even if the UI closes.
    private suspend fun <T> change(block: suspend () -> T): T =
        changes.withLock { withContext(Dispatchers.IO + NonCancellable) { block() } }

    fun canSchedule() = alarms.canSchedule()

    suspend fun add(name: String, hour: Int, minute: Int, days: Set<DayOfWeek>): BellItem = change {
        val bell = BellEntity(
            name = name.trim(), hour = hour, minute = minute, daysMask = days.toDaysMask()
        )
        val id = dao.insert(bell)
        register(bell.copy(id = id)).toItem()
    }

    suspend fun update(
        id: Long,
        name: String,
        hour: Int,
        minute: Int,
        days: Set<DayOfWeek>
    ): BellUpdate? = change {
        val current = dao.find(id) ?: return@change null
        val edited = current.copy(
            name = name.trim(), hour = hour, minute = minute, daysMask = days.toDaysMask()
        )
        when {
            edited.isEnabled -> BellUpdate(register(edited).toItem(), rescheduled = true)
            edited.failureReason == ScheduleFailureReason.PERMISSION_DENIED -> {
                val pendingTrigger = edited.toItem().nextTrigger(now()).toInstant().toEpochMilli()
                val updated = edited.copy(pendingTriggerAtMillis = pendingTrigger)
                dao.update(updated)
                BellUpdate(updated.toItem(), rescheduled = false)
            }
            else -> {
                dao.update(edited)
                BellUpdate(edited.toItem(), rescheduled = false)
            }
        }
    }

    suspend fun setEnabled(id: Long, enabled: Boolean): BellItem? = change {
        val bell = dao.find(id) ?: return@change null
        if (enabled) register(bell).toItem()
        else disable(bell, ScheduleFailureReason.NONE).toItem()
    }

    suspend fun delete(id: Long) = change {
        val bell = dao.find(id) ?: return@change
        dao.delete(id)
        alarms.cancel(id, bell.revision)
    }

    private suspend fun current(id: Long, revision: Long): BellEntity? =
        dao.find(id)?.takeIf { it.isEnabled && it.revision == revision }

    // Wait for a registration in progress before deciding whether to start the service.
    suspend fun isCurrent(id: Long, revision: Long): Boolean = changes.withLock {
        current(id, revision) != null
    }

    // Keep screen reconciliation from retiring a delivery that is waiting for playback.
    suspend fun withQueuedDelivery(delivery: BellDelivery, play: suspend () -> Unit) {
        changes.withLock { queuedDeliveries.add(delivery) }
        try {
            play()
        } finally {
            withContext(NonCancellable) {
                changes.withLock { queuedDeliveries.remove(delivery) }
            }
        }
    }

    // Recheck inside the mutation lock. A queued delivery may have been edited or cancelled.
    suspend fun consume(id: Long, revision: Long, receivedAtMillis: Long? = null): Boolean = change {
        val bell = current(id, revision) ?: return@change false
        val trigger = bell.triggerAtMillis ?: return@change false
        val currentTime = now().toInstant().toEpochMilli()
        val receivedAt = receivedAtMillis ?: currentTime
        if (receivedAt < trigger || currentTime < trigger) {
            // An early broadcast or a backward clock change needs the same occurrence re-armed.
            rearm(bell, trigger)
            return@change false
        }

        // A missed occurrence still needs to be retired, even when it is too late to play.
        advance(bell)
        receivedAt - trigger < DELIVERY_WINDOW_MILLIS
    }

    // Retire a delivery that could not start playback without re-arming the failed occurrence.
    suspend fun failDelivery(id: Long, revision: Long): Unit = change {
        // Another broadcast may already be queued in the playback service for this occurrence.
        if (BellDelivery(id, revision) in queuedDeliveries) return@change
        val bell = current(id, revision) ?: return@change
        val trigger = bell.triggerAtMillis ?: return@change
        val currentNow = now()
        val triggerTime = Instant.ofEpochMilli(trigger).atZone(currentNow.zone)
        val after = if (currentNow.isAfter(triggerTime)) currentNow else triggerTime
        advance(bell, after)
    }

    // Synchronize active and permission-blocked bells with live exact alarm permission state.
    // Manually disabled bells (NONE) and non-permission failures (SCHEDULER_ERROR) are never enabled.
    suspend fun reconcile(
        afterBoot: Boolean = false,
        rearmInDeliveryWindow: Boolean = afterBoot
    ): ReconcileResult {
        val bellIds = changes.withLock {
            withContext(Dispatchers.IO) {
                dao.activeOrFailedWith(ScheduleFailureReason.PERMISSION_DENIED).map { it.id }
            }
        }
        val blockedIds = mutableListOf<Long>()
        val newlyBlockedIds = mutableListOf<Long>()
        for (id in bellIds) {
            currentCoroutineContext().ensureActive()
            change {
                val bell = dao.find(id) ?: return@change
                when {
                    bell.isEnabled -> reconcileActiveBell(
                        bell = bell,
                        rearmInDeliveryWindow = rearmInDeliveryWindow,
                        blockedIds = blockedIds,
                        newlyBlockedIds = newlyBlockedIds
                    )
                    bell.failureReason == ScheduleFailureReason.PERMISSION_DENIED ->
                        reconcilePermissionBlockedBell(bell = bell, blockedIds = blockedIds)
                }
            }
        }
        return ReconcileResult(blockedIds = blockedIds, newlyBlockedIds = newlyBlockedIds)
    }

    private suspend fun reconcileActiveBell(
        bell: BellEntity,
        rearmInDeliveryWindow: Boolean,
        blockedIds: MutableList<Long>,
        newlyBlockedIds: MutableList<Long>
    ) {
        // The service handles this occurrence and any attempt to schedule its successor.
        if (BellDelivery(bell.id, bell.revision) in queuedDeliveries) return

        val currentNow = now()
        val currentTime = currentNow.toInstant().toEpochMilli()
        val trigger = checkNotNull(bell.triggerAtMillis)
        val expired = currentTime - trigger >= DELIVERY_WINDOW_MILLIS

        // Retire expired one-time bells first so permission recovery never schedules them for tomorrow.
        if (expired && bell.daysMask == 0) {
            disable(bell, ScheduleFailureReason.NONE)
            return
        }

        if (!alarms.canSchedule()) {
            val pendingTrigger = if (expired) {
                bell.toItem().nextTrigger(currentNow).toInstant().toEpochMilli()
            } else {
                trigger
            }
            blockForPermission(bell, pendingTriggerAtMillis = pendingTrigger)
            blockedIds += bell.id
            newlyBlockedIds += bell.id
            return
        }

        val reconciled = when {
            trigger > currentTime -> rearm(bell, trigger)
            expired -> register(bell, currentNow)
            // After boot or permission restoration, even an in-window occurrence needs a new alarm.
            rearmInDeliveryWindow -> rearm(bell, trigger)
            else -> bell
        }
        if (reconciled.failureReason == ScheduleFailureReason.PERMISSION_DENIED) {
            blockedIds += reconciled.id
            newlyBlockedIds += reconciled.id
        }
    }

    private suspend fun reconcilePermissionBlockedBell(
        bell: BellEntity,
        blockedIds: MutableList<Long>
    ) {
        val currentNow = now()
        val currentTime = currentNow.toInstant().toEpochMilli()
        val pendingTrigger = bell.pendingTriggerAtMillis
        val expired = pendingTrigger != null && currentTime - pendingTrigger >= DELIVERY_WINDOW_MILLIS

        // Retire one-time bells whose intended occurrence already elapsed while permission was missing.
        if (expired && bell.daysMask == 0) {
            disable(bell, ScheduleFailureReason.NONE)
            return
        }

        if (!alarms.canSchedule()) {
            if (expired) {
                val nextTrigger = bell.toItem().nextTrigger(currentNow).toInstant().toEpochMilli()
                dao.update(bell.copy(pendingTriggerAtMillis = nextTrigger))
            }
            blockedIds += bell.id
            return
        }

        val recovered = if (
            pendingTrigger != null &&
            !expired &&
            (bell.daysMask == 0 || bell.matchesLocalSchedule(pendingTrigger, currentNow.zone))
        ) {
            registerAt(bell, pendingTrigger)
        } else {
            register(bell, currentNow)
        }
        if (recovered.failureReason == ScheduleFailureReason.PERMISSION_DENIED) {
            blockedIds += recovered.id
        }
    }

    // Recalculate active and permission-blocked alarms from wall-clock rules on time or zone change.
    // Acquire the mutation lock per bell so durable background jobs can stop and resume cleanly.
    suspend fun recalculateForTimeChange() {
        val bellIds = changes.withLock {
            withContext(Dispatchers.IO) {
                dao.activeOrFailedWith(ScheduleFailureReason.PERMISSION_DENIED).map { it.id }
            }
        }
        for (id in bellIds) {
            currentCoroutineContext().ensureActive()
            change {
                val bell = dao.find(id) ?: return@change
                when {
                    bell.isEnabled -> recalculateActiveBell(bell)
                    bell.failureReason == ScheduleFailureReason.PERMISSION_DENIED ->
                        recalculatePermissionBlockedBell(bell)
                }
            }
        }
    }

    private suspend fun recalculateActiveBell(bell: BellEntity) {
        // The service handles this occurrence and any attempt to schedule its successor.
        if (BellDelivery(bell.id, bell.revision) in queuedDeliveries) return

        val currentNow = now()
        val currentTime = currentNow.toInstant().toEpochMilli()
        val trigger = checkNotNull(bell.triggerAtMillis)
        val withinDeliveryWindow =
            trigger <= currentTime && currentTime - trigger < DELIVERY_WINDOW_MILLIS
        if (withinDeliveryWindow && bell.matchesLocalSchedule(trigger, currentNow.zone)) {
            if (!alarms.canSchedule()) {
                blockForPermission(bell, pendingTriggerAtMillis = trigger)
            }
            return
        }

        // Retire one-time bells whose stored trigger instant has already elapsed; still-future
        // one-time bells (trigger > currentTime) are recalculated to the next local occurrence.
        if (bell.daysMask == 0 && trigger <= currentTime) {
            disable(bell, ScheduleFailureReason.NONE)
            return
        }

        val recalculated = bell.toItem().nextTrigger(currentNow).toInstant().toEpochMilli()
        if (!alarms.canSchedule()) {
            blockForPermission(bell, pendingTriggerAtMillis = recalculated)
            return
        }

        if (recalculated == trigger) {
            rearm(bell, trigger)
        } else {
            register(bell, currentNow)
        }
    }

    private suspend fun recalculatePermissionBlockedBell(bell: BellEntity) {
        val currentNow = now()
        val currentTime = currentNow.toInstant().toEpochMilli()
        val pendingTrigger = bell.pendingTriggerAtMillis
        val withinDeliveryWindow = pendingTrigger != null &&
            pendingTrigger <= currentTime &&
            currentTime - pendingTrigger < DELIVERY_WINDOW_MILLIS
        if (withinDeliveryWindow && bell.matchesLocalSchedule(pendingTrigger, currentNow.zone)) {
            if (alarms.canSchedule()) {
                registerAt(bell, pendingTrigger)
            }
            return
        }

        if (bell.daysMask == 0 && pendingTrigger != null && pendingTrigger <= currentTime) {
            disable(bell, ScheduleFailureReason.NONE)
            return
        }

        val recalculated = bell.toItem().nextTrigger(currentNow).toInstant().toEpochMilli()
        if (!alarms.canSchedule()) {
            if (recalculated != pendingTrigger) {
                dao.update(bell.copy(pendingTriggerAtMillis = recalculated))
            }
            return
        }

        registerAt(bell, recalculated)
    }

    private fun BellEntity.matchesLocalSchedule(triggerAtMillis: Long, zone: ZoneId): Boolean {
        val triggerTime = Instant.ofEpochMilli(triggerAtMillis).atZone(zone)
        val selectedDays = daysMask.toDays()
        if (selectedDays.isNotEmpty() && triggerTime.dayOfWeek !in selectedDays) return false
        return triggerTime.toLocalDate().atTime(hour, minute).atZone(zone)
            .toInstant().toEpochMilli() == triggerAtMillis
    }

    // Reuse the stored occurrence so that a second request replaces the same PendingIntent.
    private suspend fun rearm(bell: BellEntity, trigger: Long): BellEntity =
        when (alarms.schedule(bell.id, bell.revision, trigger)) {
            ScheduleResult.SCHEDULED -> bell
            ScheduleResult.PERMISSION_DENIED ->
                blockForPermission(bell, pendingTriggerAtMillis = trigger)
            ScheduleResult.FAILED -> disable(bell, ScheduleFailureReason.SCHEDULER_ERROR)
        }

    private suspend fun advance(bell: BellEntity, after: ZonedDateTime = now()): BellEntity =
        if (bell.daysMask == 0) disable(bell, ScheduleFailureReason.NONE)
        else register(bell, after)

    private suspend fun register(bell: BellEntity, after: ZonedDateTime = now()): BellEntity {
        val trigger = bell.toItem().nextTrigger(after).toInstant().toEpochMilli()
        return registerAt(bell, trigger)
    }

    private suspend fun registerAt(bell: BellEntity, trigger: Long): BellEntity {
        val next = bell.copy(
            isEnabled = true,
            triggerAtMillis = trigger,
            revision = bell.revision + 1,
            failureReason = ScheduleFailureReason.NONE,
            pendingTriggerAtMillis = null
        )
        // Commit the desired occurrence first so even a process restart rejects the old revision.
        // Reconciliation can re-arm this stored occurrence if registration is interrupted.
        dao.update(next)
        val result = alarms.schedule(next.id, next.revision, trigger)
        if (bell.isEnabled) alarms.cancel(bell.id, bell.revision)
        return when (result) {
            ScheduleResult.SCHEDULED -> next
            ScheduleResult.PERMISSION_DENIED -> {
                val blocked = next.copy(
                    isEnabled = false,
                    triggerAtMillis = null,
                    failureReason = ScheduleFailureReason.PERMISSION_DENIED,
                    pendingTriggerAtMillis = trigger
                )
                dao.update(blocked)
                blocked
            }
            ScheduleResult.FAILED -> disable(next, ScheduleFailureReason.SCHEDULER_ERROR)
        }
    }

    private suspend fun blockForPermission(
        bell: BellEntity,
        pendingTriggerAtMillis: Long
    ): BellEntity {
        val blocked = bell.copy(
            isEnabled = false,
            triggerAtMillis = null,
            revision = if (bell.isEnabled) bell.revision + 1 else bell.revision,
            failureReason = ScheduleFailureReason.PERMISSION_DENIED,
            pendingTriggerAtMillis = pendingTriggerAtMillis
        )
        dao.update(blocked)
        if (bell.isEnabled) alarms.cancel(bell.id, bell.revision)
        return blocked
    }

    private suspend fun disable(
        bell: BellEntity,
        failureReason: ScheduleFailureReason = ScheduleFailureReason.NONE
    ): BellEntity {
        val disabled = bell.copy(
            isEnabled = false,
            triggerAtMillis = null,
            failureReason = failureReason,
            pendingTriggerAtMillis = null
        )
        dao.update(disabled)
        if (bell.isEnabled) alarms.cancel(bell.id, bell.revision)
        return disabled
    }
}
