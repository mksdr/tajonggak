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

internal const val DELIVERY_WINDOW_MILLIS = 60_000L
internal const val HANDOFF_TIMEOUT_MILLIS = 15_000L

internal data class BellUpdate(val bell: BellItem, val rescheduled: Boolean)

internal data class ReconcileResult(
    val blockedIds: List<Long>,
    val newlyBlockedIds: List<Long>,
    val deferredInWindowIds: List<Long> = emptyList()
)

internal sealed interface DeliveryInspection {
    data object NotCurrent : DeliveryInspection
    data class Early(val triggerAtMillis: Long) : DeliveryInspection
    data class Expired(val triggerAtMillis: Long) : DeliveryInspection
    data class Playable(val triggerAtMillis: Long) : DeliveryInspection
}

internal enum class ConsumeOutcome {
    PLAYABLE,
    NOT_CURRENT,
    EARLY_REARMED,
    EXPIRED_RETIRED
}

internal sealed interface HandoffStart {
    data object NotCurrent : HandoffStart
    data object AlreadyInFlight : HandoffStart
    data class Acquired(val token: Long) : HandoffStart
}

internal class BellRepository(
    private val dao: BellDao,
    private val alarms: AlarmScheduler,
    private val monotonicNowMillis: () -> Long,
    private val changes: Mutex = Mutex(),
    private val now: () -> ZonedDateTime
) {
    constructor(
        dao: BellDao,
        alarms: AlarmScheduler,
        now: () -> ZonedDateTime = { ZonedDateTime.now() }
    ) : this(
        dao = dao,
        alarms = alarms,
        monotonicNowMillis = { System.nanoTime() / 1_000_000L },
        changes = Mutex(),
        now = now
    )
    private enum class HandoffState {
        STARTING,
        DISPATCHED
    }

    private data class PendingHandoff(
        val token: Long,
        val delivery: BellDelivery,
        var state: HandoffState,
        var dispatchedAtMonotonicMillis: Long = 0L
    )

    val bells: Flow<List<BellItem>> = dao.observeAll()
        .map { rows -> rows.map { it.toItem() } }
        .distinctUntilChanged()

    // In-memory only (cleared on process restart). Guards active Receiver->Service handoffs,
    // service-owned delivery leases, and the latest handled trigger watermark.
    private val deliveryLock = Any()
    private var nextLeaseId = 1L
    private val pendingHandoffs = LinkedHashMap<Long, PendingHandoff>()
    private val serviceLeases = LinkedHashMap<Long, BellDelivery>()
    private var latestHandledTriggerAtMillis: Long? = null

    // The UI and receiver share this lock. Once started, finish both sides even if the UI closes.
    private suspend fun <T> change(block: suspend () -> T): T =
        changes.withLock { withContext(Dispatchers.IO + NonCancellable) { block() } }

    fun canSchedule() = alarms.canSchedule()

    internal fun currentTimeMillis(): Long = now().toInstant().toEpochMilli()

    internal fun isWithinPlaybackWindow(triggerAtMillis: Long): Boolean {
        val currentTime = currentTimeMillis()
        return currentTime >= triggerAtMillis && currentTime - triggerAtMillis < DELIVERY_WINDOW_MILLIS
    }

    internal fun latestHandledTriggerAtMillis(): Long? = synchronized(deliveryLock) {
        val watermark = latestHandledTriggerAtMillis ?: return null
        if (currentTimeMillis() < watermark) {
            latestHandledTriggerAtMillis = null
            null
        } else {
            watermark
        }
    }

    internal fun recordHandledTriggerAtMillis(triggerAtMillis: Long) = synchronized(deliveryLock) {
        val currentTime = currentTimeMillis()
        val currentWatermark = latestHandledTriggerAtMillis
        if (currentWatermark == null ||
            currentTime < currentWatermark ||
            triggerAtMillis > currentWatermark
        ) {
            latestHandledTriggerAtMillis = triggerAtMillis
        }
    }

    internal fun resetPlaybackWatermark() = synchronized(deliveryLock) {
        latestHandledTriggerAtMillis = null
    }

    private fun pruneExpiredHandoffsLocked(monotonicNow: Long) {
        pendingHandoffs.entries.removeAll { (_, handoff) ->
            handoff.state == HandoffState.DISPATCHED &&
                monotonicNow - handoff.dispatchedAtMonotonicMillis >= HANDOFF_TIMEOUT_MILLIS
        }
    }

    private fun isDeliveryProtectedLocked(delivery: BellDelivery, monotonicNow: Long): Boolean {
        pruneExpiredHandoffsLocked(monotonicNow)
        return serviceLeases.values.any { it == delivery } ||
            pendingHandoffs.values.any { it.delivery == delivery }
    }

    private fun isDeliveryProtected(delivery: BellDelivery): Boolean = synchronized(deliveryLock) {
        isDeliveryProtectedLocked(delivery, monotonicNowMillis())
    }

    private fun clearDispatchedHandoffs(delivery: BellDelivery) = synchronized(deliveryLock) {
        pendingHandoffs.entries.removeAll { (_, handoff) ->
            handoff.delivery == delivery && handoff.state == HandoffState.DISPATCHED
        }
    }

    internal fun hasProtectedDelivery(delivery: BellDelivery): Boolean = isDeliveryProtected(delivery)

    internal fun activeProtectedDeliveryCount(): Int = synchronized(deliveryLock) {
        pruneExpiredHandoffsLocked(monotonicNowMillis())
        serviceLeases.size + pendingHandoffs.size
    }

    suspend fun add(
        name: String,
        hour: Int,
        minute: Int,
        days: Set<DayOfWeek>,
        audioAssetId: Long? = null,
        volume: Int = DEFAULT_BELL_VOLUME
    ): BellItem {
        requireValidBellVolume(volume)
        return change {
            val bell = BellEntity(
                name = name.trim(),
                hour = hour,
                minute = minute,
                daysMask = days.toDaysMask(),
                audioAssetId = audioAssetId,
                volume = volume
            )
            val id = dao.insert(bell)
            register(bell.copy(id = id)).toItem()
        }
    }

    suspend fun update(
        id: Long,
        name: String,
        hour: Int,
        minute: Int,
        days: Set<DayOfWeek>
    ): BellUpdate? = change {
        val current = dao.find(id) ?: return@change null
        updateLocked(
            current = current,
            name = name,
            hour = hour,
            minute = minute,
            days = days,
            audioAssetId = current.audioAssetId,
            volume = current.volume
        )
    }

    suspend fun update(
        id: Long,
        name: String,
        hour: Int,
        minute: Int,
        days: Set<DayOfWeek>,
        audioAssetId: Long?
    ): BellUpdate? = change {
        val current = dao.find(id) ?: return@change null
        updateLocked(
            current = current,
            name = name,
            hour = hour,
            minute = minute,
            days = days,
            audioAssetId = audioAssetId,
            volume = current.volume
        )
    }

    suspend fun update(
        id: Long,
        name: String,
        hour: Int,
        minute: Int,
        days: Set<DayOfWeek>,
        audioAssetId: Long?,
        volume: Int
    ): BellUpdate? {
        requireValidBellVolume(volume)
        return change {
            val current = dao.find(id) ?: return@change null
            updateLocked(
                current = current,
                name = name,
                hour = hour,
                minute = minute,
                days = days,
                audioAssetId = audioAssetId,
                volume = volume
            )
        }
    }

    private suspend fun updateLocked(
        current: BellEntity,
        name: String,
        hour: Int,
        minute: Int,
        days: Set<DayOfWeek>,
        audioAssetId: Long?,
        volume: Int
    ): BellUpdate {
        val edited = current.copy(
            name = name.trim(),
            hour = hour,
            minute = minute,
            daysMask = days.toDaysMask(),
            audioAssetId = audioAssetId,
            volume = volume
        )
        return when {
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
        clearDispatchedHandoffs(BellDelivery(id, bell.revision))
        alarms.cancel(id, bell.revision)
    }

    private suspend fun current(id: Long, revision: Long): BellEntity? =
        dao.find(id)?.takeIf { it.isEnabled && it.revision == revision }

    internal suspend fun findForPlayback(delivery: BellDelivery): BellEntity? = changes.withLock {
        withContext(Dispatchers.IO) { current(delivery.id, delivery.revision) }
    }

    // Wait for a registration in progress before deciding whether to start the service.
    suspend fun isCurrent(id: Long, revision: Long): Boolean = changes.withLock {
        withContext(Dispatchers.IO) { current(id, revision) != null }
    }

    // Protect an incoming broadcast from reconcile/recalculate/duplicate handoffs before service start.
    suspend fun beginHandoff(delivery: BellDelivery): HandoffStart = changes.withLock {
        withContext(Dispatchers.IO) {
            if (current(delivery.id, delivery.revision) == null) {
                return@withContext HandoffStart.NotCurrent
            }
            synchronized(deliveryLock) {
                val nowMono = monotonicNowMillis()
                if (isDeliveryProtectedLocked(delivery, nowMono)) {
                    return@synchronized HandoffStart.AlreadyInFlight
                }
                val token = nextLeaseId++
                pendingHandoffs[token] = PendingHandoff(
                    token = token,
                    delivery = delivery,
                    state = HandoffState.STARTING
                )
                HandoffStart.Acquired(token)
            }
        }
    }

    fun markHandoffDispatched(token: Long) = synchronized(deliveryLock) {
        val handoff = pendingHandoffs[token] ?: return
        handoff.state = HandoffState.DISPATCHED
        handoff.dispatchedAtMonotonicMillis = monotonicNowMillis()
    }

    fun cancelHandoff(token: Long) {
        synchronized(deliveryLock) {
            pendingHandoffs.remove(token)
        }
    }

    suspend fun failHandoff(token: Long, delivery: BellDelivery): Unit = change {
        val stillProtected = synchronized(deliveryLock) {
            pendingHandoffs.remove(token)
            isDeliveryProtectedLocked(delivery, monotonicNowMillis())
        }
        if (stillProtected) return@change
        retireFailedDeliveryLocked(delivery.id, delivery.revision)
    }

    // Called synchronously by BellPlaybackService.onStartCommand() to adopt handoff protection immediately.
    fun acquireServiceDelivery(delivery: BellDelivery, handoffToken: Long? = null): Long =
        synchronized(deliveryLock) {
            pruneExpiredHandoffsLocked(monotonicNowMillis())
            val matchingHandoff = handoffToken?.let { pendingHandoffs[it] }
            if (matchingHandoff != null && matchingHandoff.delivery == delivery) {
                pendingHandoffs.remove(handoffToken)
            } else {
                pendingHandoffs.entries.removeAll { (_, handoff) ->
                    handoff.delivery == delivery && handoff.state == HandoffState.DISPATCHED
                }
            }
            val leaseId = nextLeaseId++
            serviceLeases[leaseId] = delivery
            leaseId
        }

    fun releaseServiceDelivery(leaseId: Long) {
        synchronized(deliveryLock) {
            serviceLeases.remove(leaseId)
        }
    }

    fun releaseServiceDeliveries(leaseIds: Collection<Long>) {
        synchronized(deliveryLock) {
            leaseIds.forEach { serviceLeases.remove(it) }
        }
    }

    // Keep screen reconciliation from retiring a delivery that is waiting for playback.
    suspend fun withQueuedDelivery(delivery: BellDelivery, play: suspend () -> Unit) {
        val leaseId = changes.withLock { acquireServiceDelivery(delivery) }
        try {
            play()
        } finally {
            releaseServiceDelivery(leaseId)
        }
    }

    // Validate an incoming delivery against Room using the live clock without consuming playable ones.
    // Early arrivals are re-armed and already-expired arrivals are retired without affecting active playback.
    suspend fun evaluateDelivery(id: Long, revision: Long): DeliveryInspection = change {
        val bell = current(id, revision) ?: return@change DeliveryInspection.NotCurrent
        val trigger = bell.triggerAtMillis ?: return@change DeliveryInspection.NotCurrent
        val currentNow = now()
        val currentTime = currentNow.toInstant().toEpochMilli()
        when {
            currentTime < trigger -> {
                rearm(bell, trigger)
                DeliveryInspection.Early(trigger)
            }
            currentTime - trigger >= DELIVERY_WINDOW_MILLIS -> {
                advance(bell, currentNow)
                DeliveryInspection.Expired(trigger)
            }
            else -> DeliveryInspection.Playable(trigger)
        }
    }

    // Recheck inside the mutation lock right before audible playback starts.
    // Expiration is always evaluated against the live playback start time (60s window).
    suspend fun consumeForPlayback(id: Long, revision: Long): ConsumeOutcome = change {
        val bell = current(id, revision) ?: return@change ConsumeOutcome.NOT_CURRENT
        val trigger = bell.triggerAtMillis ?: return@change ConsumeOutcome.NOT_CURRENT
        val currentNow = now()
        val currentTime = currentNow.toInstant().toEpochMilli()
        if (currentTime < trigger) {
            // An early broadcast or a backward clock change needs the same occurrence re-armed.
            rearm(bell, trigger)
            return@change ConsumeOutcome.EARLY_REARMED
        }

        // A missed occurrence still needs to be retired, even when it is too late to play.
        advance(bell, currentNow)
        if (currentTime - trigger >= DELIVERY_WINDOW_MILLIS) {
            return@change ConsumeOutcome.EXPIRED_RETIRED
        }
        recordHandledTriggerAtMillis(trigger)
        ConsumeOutcome.PLAYABLE
    }

    suspend fun consume(id: Long, revision: Long): Boolean =
        consumeForPlayback(id, revision) == ConsumeOutcome.PLAYABLE

    // Retire an occurrence without audio (preempted earlier queue item, older late arrival, or no audio).
    suspend fun retireSilently(id: Long, revision: Long): Unit = change {
        val bell = current(id, revision) ?: return@change
        val currentNow = now()
        val currentTime = currentNow.toInstant().toEpochMilli()
        val trigger = bell.triggerAtMillis
        if (trigger != null && currentTime < trigger) {
            // Clock moved backward before retirement; re-arm instead of dropping the occurrence.
            rearm(bell, trigger)
            return@change
        }
        advance(bell, currentNow)
    }

    // Retire a delivery that could not start playback without re-arming the failed occurrence.
    suspend fun failDelivery(id: Long, revision: Long): Unit = change {
        // Another broadcast may already be in handoff or queued in the playback service for this occurrence.
        if (isDeliveryProtected(BellDelivery(id, revision))) return@change
        retireFailedDeliveryLocked(id, revision)
    }

    private suspend fun retireFailedDeliveryLocked(id: Long, revision: Long) {
        val bell = current(id, revision) ?: return
        val currentNow = now()
        val trigger = bell.triggerAtMillis
        val after = if (trigger != null) {
            val triggerTime = Instant.ofEpochMilli(trigger).atZone(currentNow.zone)
            if (currentNow.isAfter(triggerTime)) currentNow else triggerTime
        } else {
            currentNow
        }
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
        val deferredInWindowIds = mutableListOf<Long>()
        for (id in bellIds) {
            currentCoroutineContext().ensureActive()
            change {
                val bell = dao.find(id) ?: return@change
                when {
                    bell.isEnabled -> reconcileActiveBell(
                        bell = bell,
                        rearmInDeliveryWindow = rearmInDeliveryWindow,
                        blockedIds = blockedIds,
                        newlyBlockedIds = newlyBlockedIds,
                        deferredInWindowIds = deferredInWindowIds
                    )
                    bell.failureReason == ScheduleFailureReason.PERMISSION_DENIED ->
                        reconcilePermissionBlockedBell(bell = bell, blockedIds = blockedIds)
                }
            }
        }
        return ReconcileResult(
            blockedIds = blockedIds,
            newlyBlockedIds = newlyBlockedIds,
            deferredInWindowIds = deferredInWindowIds
        )
    }

    private suspend fun reconcileActiveBell(
        bell: BellEntity,
        rearmInDeliveryWindow: Boolean,
        blockedIds: MutableList<Long>,
        newlyBlockedIds: MutableList<Long>,
        deferredInWindowIds: MutableList<Long>
    ) {
        // The receiver/service handles this occurrence and any attempt to schedule its successor.
        if (isDeliveryProtected(BellDelivery(bell.id, bell.revision))) return

        val currentNow = now()
        val currentTime = currentNow.toInstant().toEpochMilli()
        val trigger = bell.triggerAtMillis
        if (trigger == null) {
            // Repair an inconsistent active row that lost its trigger timestamp.
            if (!alarms.canSchedule()) {
                val pendingTrigger = bell.toItem().nextTrigger(currentNow).toInstant().toEpochMilli()
                blockForPermission(bell, pendingTriggerAtMillis = pendingTrigger)
                blockedIds += bell.id
                newlyBlockedIds += bell.id
                return
            }
            val repaired = register(bell, currentNow)
            if (repaired.failureReason == ScheduleFailureReason.PERMISSION_DENIED) {
                blockedIds += repaired.id
                newlyBlockedIds += repaired.id
            }
            return
        }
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
            else -> {
                deferredInWindowIds += bell.id
                bell
            }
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
        resetPlaybackWatermark()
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
        // The receiver/service handles this occurrence and any attempt to schedule its successor.
        if (isDeliveryProtected(BellDelivery(bell.id, bell.revision))) return

        val currentNow = now()
        val currentTime = currentNow.toInstant().toEpochMilli()
        val trigger = bell.triggerAtMillis
        if (trigger == null) {
            val recalculated = bell.toItem().nextTrigger(currentNow).toInstant().toEpochMilli()
            if (!alarms.canSchedule()) {
                blockForPermission(bell, pendingTriggerAtMillis = recalculated)
            } else {
                register(bell, currentNow)
            }
            return
        }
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
        clearDispatchedHandoffs(BellDelivery(bell.id, bell.revision))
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
        clearDispatchedHandoffs(BellDelivery(bell.id, bell.revision))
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
        clearDispatchedHandoffs(BellDelivery(bell.id, bell.revision))
        if (bell.isEnabled) alarms.cancel(bell.id, bell.revision)
        return disabled
    }
}
