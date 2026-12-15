package com.mksdr.tajonggak

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class BellPlaybackController(
    private val repository: BellRepository,
    private val audioAssets: AudioAssetRepository,
    private val audioPlayer: BellAudioPlayer,
    private val playbackCoordinator: PlaybackCoordinator,
    private val scope: CoroutineScope,
    private val playbackDurationMillis: Long = DEFAULT_PLAYBACK_DURATION_MILLIS,
    private val onIdle: (latestStartId: Int) -> Unit,
    private val onLogError: (String, Throwable) -> Unit = { message, error ->
        Log.e("BellPlaybackService", message, error)
    },
    private val retireDelivery: suspend (BellDelivery) -> Unit = { delivery ->
        repository.retireSilently(delivery.id, delivery.revision)
    },
    private val retirementMaxAttempts: Int = 3,
    private val retirementRetryDelayMillis: Long = 250L,
    private val onDurableRecoveryNeeded: (triggerAtMillis: Long?) -> Unit = {}
) {
    private class PreemptedCancellationException :
        CancellationException("Preempted by a later scheduled bell")

    private data class QueuedBell(
        val delivery: BellDelivery,
        val triggerAtMillis: Long
    )

    private class ActivePlayback(
        val delivery: BellDelivery,
        val triggerAtMillis: Long,
        var job: Job? = null,
        @Volatile var preempted: Boolean = false,
        @Volatile var handledInDb: Boolean = false
    )

    private val stateLock = Any()
    private var destroyed = false
    private var hasAcceptedRestartedIngress = false
    private var latestStartId: Int? = null
    private var lastNotifiedIdleStartId: Int? = null
    private var pendingValidations = 0
    private var pendingCleanups = 0
    private var queueTriggerAtMillis: Long? = null
    private val pendingQueue = mutableListOf<QueuedBell>()
    private val trackedDeliveries = mutableSetOf<BellDelivery>()
    private val activeLeaseIds = mutableMapOf<BellDelivery, Long>()
    private var activePlayback: ActivePlayback? = null
    private var runnerJob: Job? = null

    /**
     * Handles an incoming service start command synchronously on the caller thread.
     *
     * Returns `true` if work is active or queued (service should remain `START_REDELIVER_INTENT`),
     * or `false` if this command had no valid delivery and the service is already idle.
     */
    fun onStartCommand(
        startId: Int,
        delivery: BellDelivery?,
        handoffToken: Long? = null,
        restarted: Boolean = false
    ): Boolean {
        val shouldResetWatermark = synchronized(stateLock) {
            if (destroyed) return false
            if (restarted && !hasAcceptedRestartedIngress) {
                hasAcceptedRestartedIngress = true
                true
            } else {
                false
            }
        }
        if (shouldResetWatermark) {
            repository.resetPlaybackWatermark()
        }

        if (delivery == null) {
            var stopId: Int? = null
            val hasWork: Boolean
            synchronized(stateLock) {
                if (destroyed) return false
                latestStartId = startId
                stopId = consumeStopIdIfIdleLocked()
                hasWork = !isCompletelyIdleLocked()
            }
            stopId?.let(onIdle)
            return hasWork
        }

        // Ignore carried handoff tokens on redelivered intents from a previous process/lifecycle.
        val effectiveToken = if (restarted) null else handoffToken
        val leaseId = repository.acquireServiceDelivery(delivery, effectiveToken)
        var duplicateOrDestroyed = false
        var stopId: Int? = null
        synchronized(stateLock) {
            if (destroyed) {
                duplicateOrDestroyed = true
            } else {
                latestStartId = startId
                if (delivery in trackedDeliveries) {
                    duplicateOrDestroyed = true
                    stopId = consumeStopIdIfIdleLocked()
                } else {
                    trackedDeliveries.add(delivery)
                    activeLeaseIds[delivery] = leaseId
                    pendingValidations += 1
                }
            }
        }
        if (duplicateOrDestroyed) {
            repository.releaseServiceDelivery(leaseId)
            stopId?.let(onIdle)
            return !destroyed
        }

        launchValidation(delivery)
        return true
    }

    fun destroy() {
        val leasesToRelease: List<Long>
        val activeJob: Job?
        val loopJob: Job?
        synchronized(stateLock) {
            if (destroyed) return
            destroyed = true
            leasesToRelease = activeLeaseIds.values.toList()
            activeLeaseIds.clear()
            trackedDeliveries.clear()
            pendingQueue.clear()
            queueTriggerAtMillis = null
            activeJob = activePlayback?.job
            activePlayback = null
            loopJob = runnerJob
            runnerJob = null
        }
        activeJob?.cancel()
        loopJob?.cancel()
        repository.releaseServiceDeliveries(leasesToRelease)
    }

    internal fun snapshotTrackedCount(): Int = synchronized(stateLock) { trackedDeliveries.size }

    internal fun snapshotQueuedIds(): List<Long> = synchronized(stateLock) {
        pendingQueue.map { it.delivery.id }
    }

    private fun isCompletelyIdleLocked(): Boolean =
        !destroyed &&
            pendingValidations == 0 &&
            pendingCleanups == 0 &&
            activePlayback == null &&
            runnerJob == null &&
            pendingQueue.isEmpty()

    private fun consumeStopIdIfIdleLocked(): Int? {
        if (!isCompletelyIdleLocked()) return null
        val id = latestStartId ?: return null
        if (id == lastNotifiedIdleStartId) return null
        lastNotifiedIdleStartId = id
        return id
    }

    private fun launchValidation(delivery: BellDelivery) {
        scope.launch {
            var transferredOwnership = false
            var silentConsumeSelf = false
            var selfTriggerAtMillis: Long? = null
            val drainedForSilentConsume = mutableListOf<QueuedBell>()
            var watermarkToRecord: Long? = null
            try {
                val inspection = evaluateWithRetry(delivery)
                if (inspection is DeliveryInspection.Playable) {
                    val trigger = inspection.triggerAtMillis
                    selfTriggerAtMillis = trigger
                    val currentTime = repository.currentTimeMillis()
                    val watermark = repository.latestHandledTriggerAtMillis()

                    synchronized(stateLock) {
                        if (!destroyed) {
                            val active = activePlayback
                            val activeTrigger = active?.triggerAtMillis?.takeIf { it <= currentTime }
                            val queuedTrigger = queueTriggerAtMillis?.takeIf { it <= currentTime }
                            val activeClockMovedBack =
                                active != null && active.triggerAtMillis > currentTime
                            val queueClockMovedBack =
                                queueTriggerAtMillis != null && queueTriggerAtMillis!! > currentTime

                            val referenceTrigger =
                                listOfNotNull(activeTrigger, queuedTrigger, watermark).maxOrNull()

                            when {
                                referenceTrigger != null && trigger < referenceTrigger -> {
                                    // Delayed earlier occurrence: do not interrupt current playback.
                                    silentConsumeSelf = true
                                    pendingCleanups += 1
                                    transferredOwnership = true
                                }
                                activeClockMovedBack || queueClockMovedBack ||
                                    (referenceTrigger != null && trigger > referenceTrigger) -> {
                                    // Later scheduled occurrence (or post-backward-clock-jump): preempt!
                                    watermarkToRecord = trigger
                                    if (active != null &&
                                        (activeClockMovedBack || active.triggerAtMillis < trigger)
                                    ) {
                                        active.preempted = true
                                        active.job?.cancel(PreemptedCancellationException())
                                    }
                                    val currentQueueTrigger = queueTriggerAtMillis
                                    if (pendingQueue.isNotEmpty() &&
                                        (queueClockMovedBack ||
                                            (currentQueueTrigger != null && currentQueueTrigger < trigger))
                                    ) {
                                        drainedForSilentConsume += pendingQueue
                                        pendingQueue.clear()
                                        pendingCleanups += drainedForSilentConsume.size
                                    }
                                    pendingQueue.add(QueuedBell(delivery, trigger))
                                    pendingQueue.sortBy { it.delivery.id }
                                    queueTriggerAtMillis = trigger
                                    transferredOwnership = true
                                    ensureRunnerLocked()
                                }
                                else -> {
                                    // Same triggerAtMillis (or first occurrence): queue by bellId ascending.
                                    watermarkToRecord = trigger
                                    pendingQueue.add(QueuedBell(delivery, trigger))
                                    pendingQueue.sortBy { it.delivery.id }
                                    queueTriggerAtMillis = trigger
                                    transferredOwnership = true
                                    ensureRunnerLocked()
                                }
                            }
                        }
                    }

                    watermarkToRecord?.let(repository::recordHandledTriggerAtMillis)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onLogError("종소리를 검증하지 못했습니다.", error)
            } finally {
                var stopId: Int? = null
                var leaseToRelease: Long? = null
                synchronized(stateLock) {
                    pendingValidations -= 1
                    if (!transferredOwnership) {
                        trackedDeliveries.remove(delivery)
                        leaseToRelease = activeLeaseIds.remove(delivery)
                    }
                    stopId = consumeStopIdIfIdleLocked()
                }
                leaseToRelease?.let(repository::releaseServiceDelivery)
                if (silentConsumeSelf) {
                    launchSilentConsumeTask(delivery, selfTriggerAtMillis)
                }
                for (drained in drainedForSilentConsume) {
                    launchSilentConsumeTask(drained.delivery, drained.triggerAtMillis)
                }
                stopId?.let(onIdle)
            }
        }
    }

    private fun ensureRunnerLocked() {
        if (destroyed || runnerJob != null || pendingQueue.isEmpty()) return
        runnerJob = scope.launch {
            runPlaybackLoop()
        }
    }

    private suspend fun runPlaybackLoop() {
        try {
            while (true) {
                val active: ActivePlayback
                val playbackJob: Job
                synchronized(stateLock) {
                    if (destroyed || pendingQueue.isEmpty()) {
                        runnerJob = null
                        return
                    }
                    val next = pendingQueue.removeAt(0)
                    if (pendingQueue.isEmpty()) {
                        queueTriggerAtMillis = null
                    }
                    active = ActivePlayback(next.delivery, next.triggerAtMillis)
                    playbackJob = scope.launch(start = CoroutineStart.LAZY) {
                        runSinglePlayback(active)
                    }
                    active.job = playbackJob
                    activePlayback = active
                }

                // Wait until playback and audio resource release complete before starting the next bell.
                playbackJob.join()

                var toSilentConsume: QueuedBell? = null
                var leaseToRelease: Long? = null
                synchronized(stateLock) {
                    if (activePlayback === active) {
                        activePlayback = null
                    }
                    if (!destroyed && active.preempted && !active.handledInDb) {
                        toSilentConsume = QueuedBell(active.delivery, active.triggerAtMillis)
                        pendingCleanups += 1
                    } else {
                        trackedDeliveries.remove(active.delivery)
                        leaseToRelease = activeLeaseIds.remove(active.delivery)
                    }
                }
                leaseToRelease?.let(repository::releaseServiceDelivery)
                toSilentConsume?.let { launchSilentConsumeTask(it.delivery, it.triggerAtMillis) }
            }
        } finally {
            var stopId: Int? = null
            synchronized(stateLock) {
                runnerJob = null
                if (!destroyed && pendingQueue.isNotEmpty()) {
                    ensureRunnerLocked()
                } else {
                    stopId = consumeStopIdIfIdleLocked()
                }
            }
            stopId?.let(onIdle)
        }
    }

    private suspend fun runSinglePlayback(active: ActivePlayback) {
        val result = try {
            val bell = repository.findForPlayback(active.delivery) ?: return
            val spec = playbackSpec(bell)
            playbackCoordinator.playScheduled {
                audioPlayer.play(
                    spec = spec,
                    onReadyToStart = {
                        val outcome = repository.consumeForPlayback(
                            id = active.delivery.id,
                            revision = active.delivery.revision
                        )
                        active.handledInDb = true
                        outcome == ConsumeOutcome.PLAYABLE && !active.preempted
                    },
                    canStartNow = {
                        !active.preempted &&
                            repository.isWithinPlaybackWindow(active.triggerAtMillis)
                    }
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onLogError("종소리를 재생하지 못했습니다.", error)
            BellAudioPlayResult.UNAVAILABLE
        }

        if (result == BellAudioPlayResult.UNAVAILABLE && !active.handledInDb && !active.preempted) {
            if (retireWithRetry(active.delivery, active.triggerAtMillis)) {
                active.handledInDb = true
            }
        }
    }

    private suspend fun playbackSpec(bell: BellEntity): BellPlaybackSpec {
        val fallback = BellPlaybackSpec(durationMillis = playbackDurationMillis, volumePercent = bell.volume)
        val assetId = bell.audioAssetId ?: return fallback
        val clip = try {
            audioAssets.playbackClip(assetId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onLogError("사용자 지정 음원을 조회하지 못했습니다.", error)
            null
        } ?: return fallback
        return fallback.copy(
            source = BellAudioSource.CustomFile(clip.file),
            startOffsetMillis = clip.startOffsetMillis,
            durationMillis = clip.durationMillis
        )
    }

    private suspend fun evaluateWithRetry(delivery: BellDelivery): DeliveryInspection? {
        val attempts = retirementMaxAttempts.coerceAtLeast(1)
        repeat(attempts) { attempt ->
            try {
                return repository.evaluateDelivery(delivery.id, delivery.revision)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onLogError("종소리를 검증하지 못했습니다.", error)
                if (attempt + 1 < attempts && retirementRetryDelayMillis > 0L) {
                    delay(retirementRetryDelayMillis)
                }
            }
        }
        escalateDurableRecovery(triggerAtMillis = null)
        return null
    }

    private suspend fun retireWithRetry(
        delivery: BellDelivery,
        triggerAtMillis: Long?
    ): Boolean {
        val attempts = retirementMaxAttempts.coerceAtLeast(1)
        repeat(attempts) { attempt ->
            try {
                retireDelivery(delivery)
                return true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onLogError("종소리 회차를 정리하지 못했습니다.", error)
                if (attempt + 1 < attempts && retirementRetryDelayMillis > 0L) {
                    delay(retirementRetryDelayMillis)
                }
            }
        }
        escalateDurableRecovery(triggerAtMillis)
        return false
    }

    private fun escalateDurableRecovery(triggerAtMillis: Long?) {
        try {
            onDurableRecoveryNeeded(triggerAtMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onLogError("영속 회차 복구 작업을 등록하지 못했습니다.", error)
        }
    }

    private fun launchSilentConsumeTask(
        delivery: BellDelivery,
        triggerAtMillis: Long?
    ) {
        val shouldLaunch = synchronized(stateLock) {
            if (destroyed) {
                pendingCleanups -= 1
                trackedDeliveries.remove(delivery)
                false
            } else {
                true
            }
        }
        if (!shouldLaunch) return

        scope.launch {
            try {
                retireWithRetry(delivery, triggerAtMillis)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                var stopId: Int? = null
                var leaseToRelease: Long? = null
                synchronized(stateLock) {
                    pendingCleanups -= 1
                    trackedDeliveries.remove(delivery)
                    leaseToRelease = activeLeaseIds.remove(delivery)
                    stopId = consumeStopIdIfIdleLocked()
                }
                leaseToRelease?.let(repository::releaseServiceDelivery)
                stopId?.let(onIdle)
            }
        }
    }
}
