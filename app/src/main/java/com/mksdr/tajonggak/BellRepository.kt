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
        if (edited.isEnabled) {
            BellUpdate(register(edited).toItem(), rescheduled = true)
        } else {
            dao.update(edited)
            BellUpdate(edited.toItem(), rescheduled = false)
        }
    }

    suspend fun setEnabled(id: Long, enabled: Boolean): BellItem? = change {
        val bell = dao.find(id) ?: return@change null
        if (enabled) register(bell).toItem() else disable(bell).toItem()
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

    suspend fun reconcile(afterBoot: Boolean = false): List<Long> = change {
        val currentTime = now().toInstant().toEpochMilli()
        dao.enabled().mapNotNull { bell ->
            // The service handles this occurrence and any attempt to schedule its successor.
            if (BellDelivery(bell.id, bell.revision) in queuedDeliveries) return@mapNotNull null

            val canSchedule = alarms.canSchedule()
            // Leave permission recovery to the UI so it can show which bells need access.
            if (afterBoot && !canSchedule) return@mapNotNull null

            val trigger = checkNotNull(bell.triggerAtMillis)
            val reconciled = when {
                !canSchedule -> disable(bell, failed = true)
                trigger > currentTime -> rearm(bell, trigger)
                currentTime - trigger >= DELIVERY_WINDOW_MILLIS -> advance(bell)
                // After boot, even an occurrence within the delivery window needs a new alarm.
                afterBoot -> rearm(bell, trigger)
                else -> bell
            }
            reconciled.id.takeIf { reconciled.scheduleFailed && !alarms.canSchedule() }
        }
    }

    // Recalculate active alarms from wall-clock rules when system time or time zone changes.
    // Acquire the mutation lock per bell so durable background jobs can stop and resume cleanly.
    suspend fun recalculateForTimeChange(zone: ZoneId? = null) {
        val bellIds = changes.withLock { withContext(Dispatchers.IO) { dao.enabled().map { it.id } } }
        for (id in bellIds) {
            currentCoroutineContext().ensureActive()
            change {
                val bell = dao.find(id)?.takeIf { it.isEnabled } ?: return@change
                recalculateBell(bell, zone)
            }
        }
    }

    private suspend fun recalculateBell(bell: BellEntity, zone: ZoneId?) {
        // The service handles this occurrence and any attempt to schedule its successor.
        if (BellDelivery(bell.id, bell.revision) in queuedDeliveries) return

        val currentNow = now().let { if (zone != null) it.withZoneSameInstant(zone) else it }
        val currentTime = currentNow.toInstant().toEpochMilli()
        val trigger = checkNotNull(bell.triggerAtMillis)
        val withinDeliveryWindow =
            trigger <= currentTime && currentTime - trigger < DELIVERY_WINDOW_MILLIS
        if (withinDeliveryWindow && bell.matchesLocalSchedule(trigger, currentNow.zone)) {
            return
        }

        // Retire one-time bells whose stored trigger instant has already elapsed; still-future
        // one-time bells (trigger > currentTime) are recalculated to the next local occurrence.
        if (bell.daysMask == 0 && trigger <= currentTime) {
            disable(bell)
            return
        }

        val recalculated = bell.toItem().nextTrigger(currentNow).toInstant().toEpochMilli()
        if (!alarms.canSchedule()) {
            // Leave permission recovery to the UI, but cancel stale alarms and update the target.
            if (recalculated != trigger) {
                dao.update(
                    bell.copy(
                        triggerAtMillis = recalculated,
                        revision = bell.revision + 1,
                        scheduleFailed = false
                    )
                )
            }
            alarms.cancel(bell.id, bell.revision)
            return
        }

        if (recalculated == trigger) {
            rearm(bell, trigger)
        } else {
            register(bell, currentNow)
        }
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
        if (alarms.schedule(bell.id, bell.revision, trigger)) bell else disable(bell, failed = true)

    private suspend fun advance(bell: BellEntity, after: ZonedDateTime = now()): BellEntity =
        if (bell.daysMask == 0) disable(bell) else register(bell, after)

    private suspend fun register(bell: BellEntity, after: ZonedDateTime = now()): BellEntity {
        val trigger = bell.toItem().nextTrigger(after).toInstant().toEpochMilli()
        val next = bell.copy(
            isEnabled = true, triggerAtMillis = trigger, revision = bell.revision + 1,
            scheduleFailed = false
        )
        // Commit the desired occurrence first so even a process restart rejects the old revision.
        // Reconciliation can re-arm this stored occurrence if registration is interrupted.
        dao.update(next)
        val registered = alarms.schedule(next.id, next.revision, trigger)
        if (bell.isEnabled) alarms.cancel(bell.id, bell.revision)
        if (!registered) return disable(next, failed = true)
        return next
    }

    private suspend fun disable(bell: BellEntity, failed: Boolean = false): BellEntity {
        val disabled = bell.copy(isEnabled = false, triggerAtMillis = null, scheduleFailed = failed)
        dao.update(disabled)
        if (bell.isEnabled) alarms.cancel(bell.id, bell.revision)
        return disabled
    }
}
