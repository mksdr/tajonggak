package com.mksdr.tajonggak

import java.io.File
import java.time.DayOfWeek
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BellPlaybackControllerTest {
    private lateinit var dao: InMemoryBellDao
    private lateinit var alarms: FakeBellAlarmScheduler
    private lateinit var repository: BellRepository
    private lateinit var assetDao: InMemoryAudioAssetDao
    private lateinit var audioAssets: AudioAssetRepository
    private val unavailablePlaybackFiles = CopyOnWriteArrayList<Pair<Long, AudioFileAvailability>>()
    private lateinit var scope: CoroutineScope
    private var now = ZonedDateTime.parse("2026-12-14T07:59:00+09:00[Asia/Seoul]")
    private var monotonicNow = 1_000L

    @get:Rule val tempFiles = TemporaryFolder()

    @Before
    fun setUp() {
        dao = InMemoryBellDao()
        alarms = FakeBellAlarmScheduler()
        assetDao = InMemoryAudioAssetDao()
        val mutationLock = Mutex()
        repository = BellRepository(
            dao = dao,
            alarms = alarms,
            monotonicNowMillis = { monotonicNow },
            changes = mutationLock,
            now = { now }
        )
        audioAssets = AudioAssetRepository(
            audioAssetDao = assetDao,
            bellDao = dao,
            transactionRunner = FakeTransactionRunner(assetDao, dao),
            fileStore = AudioFileStore(tempFiles.root),
            metadataProbe = FakeAudioMetadataProbe(),
            bellMutationLock = mutationLock,
            onPlaybackFileUnavailable = { assetId, availability ->
                unavailablePlaybackFiles += assetId to availability
            }
        )
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private class ScriptedAudioPlayer(
        private val onPlayCall: suspend (
            callIndex: Int,
            onReadyToStart: suspend () -> Boolean,
            canStartNow: () -> Boolean
        ) -> BellAudioPlayResult
    ) : BellAudioPlayer {
        private val counter = AtomicInteger(0)
        val activeInstances = AtomicInteger(0)
        val maxConcurrentInstances = AtomicInteger(0)
        val specs = CopyOnWriteArrayList<BellPlaybackSpec>()

        override suspend fun play(
            spec: BellPlaybackSpec,
            onReadyToStart: suspend () -> Boolean,
            canStartNow: () -> Boolean,
            onStarted: () -> Unit
        ): BellAudioPlayResult {
            specs += spec
            val active = activeInstances.incrementAndGet()
            maxConcurrentInstances.accumulateAndGet(active, ::maxOf)
            val index = counter.getAndIncrement()
            return try {
                onPlayCall(index, onReadyToStart, canStartNow)
            } finally {
                activeInstances.decrementAndGet()
            }
        }
    }

    private fun createController(
        audioPlayer: BellAudioPlayer,
        controllerScope: CoroutineScope = scope,
        idleIds: CopyOnWriteArrayList<Int> = CopyOnWriteArrayList(),
        idleSignal: CompletableDeferred<Int>? = null,
        retireDelivery: suspend (BellDelivery) -> Unit = { delivery ->
            repository.retireSilently(delivery.id, delivery.revision)
        },
        retirementMaxAttempts: Int = 3,
        retirementRetryDelayMillis: Long = 0L,
        onDurableRecoveryNeeded: (Long?) -> Unit = {},
        playbackCoordinator: PlaybackCoordinator = PlaybackCoordinator()
    ): BellPlaybackController = BellPlaybackController(
        repository = repository,
        audioAssets = audioAssets,
        audioPlayer = audioPlayer,
        playbackCoordinator = playbackCoordinator,
        scope = controllerScope,
        onIdle = { startId ->
            idleIds += startId
            idleSignal?.complete(startId)
        },
        onLogError = { _, _ -> },
        retireDelivery = retireDelivery,
        retirementMaxAttempts = retirementMaxAttempts,
        retirementRetryDelayMillis = retirementRetryDelayMillis,
        onDurableRecoveryNeeded = onDurableRecoveryNeeded
    )

    private suspend fun addBellAt(
        name: String,
        trigger: ZonedDateTime,
        days: Set<DayOfWeek> = emptySet(),
        id: Long = 0L,
        audioAssetId: Long? = null,
        volume: Int = DEFAULT_BELL_VOLUME
    ): BellEntity {
        val bellId = dao.seed(
            BellEntity(
                id = id,
                name = name,
                hour = trigger.hour,
                minute = trigger.minute,
                daysMask = days.toDaysMask(),
                isEnabled = true,
                triggerAtMillis = trigger.toInstant().toEpochMilli(),
                revision = 1L,
                audioAssetId = audioAssetId,
                volume = volume
            )
        )
        val saved = checkNotNull(dao.find(bellId))
        alarms.active[saved.id to saved.revision] = checkNotNull(saved.triggerAtMillis)
        return saved
    }

    private fun BellEntity.delivery() = BellDelivery(id, revision)

    private suspend fun addClip(key: String): Pair<Long, File> {
        val file = tempFiles.newFile(key).also { it.writeBytes(byteArrayOf(1, 2, 3)) }
        val id = assetDao.insert(
            AudioAssetEntity(
                name = key,
                storageKey = key,
                originalDurationMillis = 360_000L,
                startOffsetMillis = 10_000L,
                playbackDurationMillis = MAX_PLAYBACK_DURATION_MILLIS,
                fileSizeBytes = file.length(),
                createdAt = 0L,
                updatedAt = 0L
            )
        )
        return id to file
    }

    @Test
    fun sameTriggerReverseOrderKeepsActiveUninterruptedAndPlaysQueuedInAscendingBellIdOrder() = runBlocking {
        val trigger = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val bell1 = addBellAt("1번", trigger, id = 1L)
        val bell2 = addBellAt("2번", trigger, id = 2L)
        val bell3 = addBellAt("3번", trigger, id = 3L)
        val bell4 = addBellAt("4번", trigger, id = 4L)
        now = trigger

        val firstPlaying = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val playedIds = CopyOnWriteArrayList<Long>()
        val idleIds = CopyOnWriteArrayList<Int>()
        val allDone = CompletableDeferred<Int>()

        val audio = ScriptedAudioPlayer { index, onReadyToStart, _ ->
            assertTrue(onReadyToStart())
            // Identify which bell was just consumed (disabled one-time bell not yet recorded).
            val justConsumed = listOf(bell1, bell2, bell3, bell4).first { candidate ->
                val row = dao.find(candidate.id)
                row != null && !row.isEnabled && candidate.id !in playedIds
            }
            playedIds += justConsumed.id
            if (index == 0) {
                firstPlaying.complete(Unit)
                withTimeout(5_000) { releaseFirst.await() }
            }
            BellAudioPlayResult.PLAYED
        }

        val controller = createController(audio, idleIds = idleIds, idleSignal = allDone)

        // bell3 arrives first and starts playing immediately (no artificial wait).
        assertTrue(controller.onStartCommand(startId = 1, delivery = bell3.delivery()))
        withTimeout(5_000) { firstPlaying.await() }

        // Remaining same-trigger bells arrive in reverse bellId order while bell3 is playing.
        assertTrue(controller.onStartCommand(startId = 2, delivery = bell4.delivery()))
        assertTrue(controller.onStartCommand(startId = 3, delivery = bell2.delivery()))
        assertTrue(controller.onStartCommand(startId = 4, delivery = bell1.delivery()))

        // Wait until all 3 queued bells pass validation and sit in the queue sorted by bellId.
        withTimeout(5_000) {
            while (controller.snapshotQueuedIds() != listOf(1L, 2L, 4L)) {
                kotlinx.coroutines.yield()
            }
        }

        // bell3 was NOT interrupted by smaller bell1/bell2; release it to drain the queue.
        releaseFirst.complete(Unit)
        assertEquals(4, withTimeout(5_000) { allDone.await() })

        assertEquals(listOf(3L, 1L, 2L, 4L), playedIds.toList())
        assertEquals(listOf(4), idleIds.toList())
        assertEquals(1, audio.maxConcurrentInstances.get())
        assertEquals(0, controller.snapshotTrackedCount())
        assertEquals(0, repository.activeProtectedDeliveryCount())
    }

    @Test
    fun sameTriggerQueuedBellExpiringPast60SecondsIsRetiredWithoutPlaying() = runBlocking {
        val trigger = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val (assetId, file) = addClip("five-minute-expiry.audio")
        val playing = addBellAt("재생 중", trigger, id = 1L, audioAssetId = assetId, volume = 0)
        val queuedOnce = addBellAt("만료 1회", trigger, days = emptySet(), id = 2L)
        val queuedRepeat = addBellAt("만료 반복", trigger, days = setOf(DayOfWeek.MONDAY), id = 3L)
        now = trigger

        val firstPlaying = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val startedCount = AtomicInteger(0)
        val allDone = CompletableDeferred<Int>()

        val audio = ScriptedAudioPlayer { index, onReadyToStart, _ ->
            val allowed = onReadyToStart()
            if (!allowed) return@ScriptedAudioPlayer BellAudioPlayResult.SKIPPED_BEFORE_START
            startedCount.incrementAndGet()
            if (index == 0) {
                firstPlaying.complete(Unit)
                withTimeout(5_000) { releaseFirst.await() }
            }
            BellAudioPlayResult.PLAYED
        }

        val controller = createController(audio, idleSignal = allDone)
        controller.onStartCommand(1, playing.delivery())
        withTimeout(5_000) { firstPlaying.await() }
        assertEquals(
            BellPlaybackSpec(MAX_PLAYBACK_DURATION_MILLIS, BellAudioSource.CustomFile(file), 10_000L, 0),
            audio.specs.single()
        )

        controller.onStartCommand(2, queuedOnce.delivery())
        controller.onStartCommand(3, queuedRepeat.delivery())
        withTimeout(5_000) {
            while (controller.snapshotQueuedIds() != listOf(2L, 3L)) {
                kotlinx.coroutines.yield()
            }
        }

        // Advance clock to exactly 60,000ms past trigger while bells 2 & 3 are waiting.
        now = trigger.plusSeconds(60)
        releaseFirst.complete(Unit)
        assertEquals(3, withTimeout(5_000) { allDone.await() })

        assertEquals(1, startedCount.get())
        // One-time bell disabled cleanly; repeating bell advanced to next Monday.
        val onceRow = checkNotNull(dao.find(queuedOnce.id))
        assertFalse(onceRow.isEnabled)
        assertEquals(ScheduleFailureReason.NONE, onceRow.failureReason)
        assertNull(onceRow.triggerAtMillis)

        val repeatRow = checkNotNull(dao.find(queuedRepeat.id))
        assertTrue(repeatRow.isEnabled)
        assertTrue(repeatRow.revision > queuedRepeat.revision)
        assertEquals(trigger.plusWeeks(1).toInstant().toEpochMilli(), repeatRow.triggerAtMillis)
        assertEquals(0, repository.activeProtectedDeliveryCount())
    }

    @Test
    fun deliveryWindowBoundary59999PlaysFullDurationEvenPast60sWhile60000ExpiresSilently() = runBlocking {
        val trigger = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val playable = addBellAt("59999ms", trigger, id = 1L)
        val expired = addBellAt("60000ms", trigger, days = setOf(DayOfWeek.MONDAY), id = 2L)

        // 59,999ms: starts validly, clock crosses 60,000ms mid-playback, still completes playback!
        now = trigger.plusNanos(59_999_000_000L)
        val firstDone = CompletableDeferred<Int>()
        var playedFullDuration = false
        val audio1 = ScriptedAudioPlayer { _, onReadyToStart, _ ->
            assertTrue(onReadyToStart())
            now = trigger.plusSeconds(64) // Crosses 60s window during playback.
            playedFullDuration = true
            BellAudioPlayResult.PLAYED
        }
        val controller1 = createController(audio1, idleSignal = firstDone)
        controller1.onStartCommand(1, playable.delivery())
        assertEquals(1, withTimeout(5_000) { firstDone.await() })
        assertTrue(playedFullDuration)
        assertFalse(checkNotNull(dao.find(playable.id)).isEnabled)

        // 60,000ms: expired at ingress, does not play, advances repeating bell.
        now = trigger.plusNanos(60_000_000_000L)
        val secondDone = CompletableDeferred<Int>()
        val started = AtomicInteger(0)
        val audio2 = ScriptedAudioPlayer { _, onReadyToStart, _ ->
            if (onReadyToStart()) started.incrementAndGet()
            BellAudioPlayResult.PLAYED
        }
        val controller2 = createController(audio2, idleSignal = secondDone)
        controller2.onStartCommand(2, expired.delivery())
        assertEquals(2, withTimeout(5_000) { secondDone.await() })
        assertEquals(0, started.get())
        val nextRepeat = checkNotNull(dao.find(expired.id))
        assertTrue(nextRepeat.isEnabled)
        assertEquals(trigger.plusWeeks(1).toInstant().toEpochMilli(), nextRepeat.triggerAtMillis)
    }

    @Test
    fun expirationDuringAudioPreparationAbortsStartAndRetiresOccurrence() = runBlocking {
        val trigger = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val bell = addBellAt("준비 중 만료", trigger, id = 1L)
        now = trigger.plusNanos(59_900_000_000L) // Valid at evaluateDelivery (59.9s)

        val done = CompletableDeferred<Int>()
        val started = AtomicInteger(0)
        val audio = ScriptedAudioPlayer { _, onReadyToStart, _ ->
            // Simulate 200ms audio prepare latency pushing clock to 60.1s before start().
            now = trigger.plusNanos(60_100_000_000L)
            val allowed = onReadyToStart()
            assertFalse(allowed)
            if (allowed) {
                started.incrementAndGet()
                BellAudioPlayResult.PLAYED
            } else {
                BellAudioPlayResult.SKIPPED_BEFORE_START
            }
        }

        val controller = createController(audio, idleSignal = done)
        controller.onStartCommand(1, bell.delivery())
        assertEquals(1, withTimeout(5_000) { done.await() })

        assertEquals(0, started.get())
        val retired = checkNotNull(dao.find(bell.id))
        assertFalse(retired.isEnabled)
        assertNull(retired.triggerAtMillis)
    }

    @Test
    fun laterTriggerPreemptsActiveAfterCleanReleaseAndSilentlyRetiresEarlierQueueWithoutDelay() = runBlocking {
        val t0 = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val t1 = t0.plusSeconds(10)
        val (assetId, file) = addClip("five-minute-preemption.audio")
        val activeEarlier = addBellAt("이전 재생", t0, id = 1L, audioAssetId = assetId, volume = 50)
        val queuedEarlierOnce = addBellAt("이전 대기 1회", t0, days = emptySet(), id = 2L)
        val queuedEarlierRepeat = addBellAt("이전 대기 반복", t0, days = setOf(DayOfWeek.MONDAY), id = 3L)
        val later = addBellAt("후속 선점", t1, id = 4L)
        now = t0

        val events = CopyOnWriteArrayList<String>()
        val firstPlaying = CompletableDeferred<Unit>()
        val firstHold = CompletableDeferred<Unit>()
        val cleanupEntered = CompletableDeferred<Unit>()
        val allowEarlierCleanupFinish = CompletableDeferred<Unit>()
        val laterStarted = CompletableDeferred<Unit>()
        val allDone = CompletableDeferred<Int>()

        val audio = ScriptedAudioPlayer { index, onReadyToStart, _ ->
            if (index == 0) {
                assertTrue(onReadyToStart())
                events += "start:1"
                firstPlaying.complete(Unit)
                try {
                    firstHold.await()
                } finally {
                    events += "release:1"
                }
                BellAudioPlayResult.PLAYED
            } else {
                assertTrue(onReadyToStart())
                events += "start:4"
                laterStarted.complete(Unit)
                events += "release:4"
                BellAudioPlayResult.PLAYED
            }
        }

        // Delay queuedEarlierRepeat cleanup BEFORE entering repository.changes lock so we prove
        // non-blocking asynchronous cleanup without deadlocking on the repository mutation mutex.
        val controller = createController(
            audio,
            idleSignal = allDone,
            retireDelivery = { delivery ->
                if (delivery.id == queuedEarlierRepeat.id) {
                    cleanupEntered.complete(Unit)
                    withTimeout(5_000) { allowEarlierCleanupFinish.await() }
                }
                repository.retireSilently(delivery.id, delivery.revision)
            }
        )
        controller.onStartCommand(1, activeEarlier.delivery())
        withTimeout(5_000) { firstPlaying.await() }
        assertEquals(
            BellPlaybackSpec(MAX_PLAYBACK_DURATION_MILLIS, BellAudioSource.CustomFile(file), 10_000L, 50),
            audio.specs.single()
        )
        controller.onStartCommand(2, queuedEarlierOnce.delivery())
        controller.onStartCommand(3, queuedEarlierRepeat.delivery())
        withTimeout(5_000) {
            while (controller.snapshotQueuedIds() != listOf(2L, 3L)) {
                kotlinx.coroutines.yield()
            }
        }

        // Later scheduled alarm arrives at t1.
        now = t1
        controller.onStartCommand(4, later.delivery())

        // Both cleanupEntered and laterStarted complete while queuedEarlierRepeat's cleanup is held!
        withTimeout(5_000) { cleanupEntered.await() }
        withTimeout(5_000) { laterStarted.await() }
        // Service must NOT have gone idle yet because queuedEarlierRepeat cleanup is still pending!
        assertFalse(allDone.isCompleted)

        allowEarlierCleanupFinish.complete(Unit)
        assertEquals(4, withTimeout(5_000) { allDone.await() })

        // Preempted player finished releasing BEFORE later player started (never overlapped).
        assertEquals(listOf("start:1", "release:1", "start:4", "release:4"), events.toList())
        assertEquals(1, audio.maxConcurrentInstances.get())

        // Earlier queued items were silently retired without playing.
        assertFalse(checkNotNull(dao.find(queuedEarlierOnce.id)).isEnabled)
        val repeatRow = checkNotNull(dao.find(queuedEarlierRepeat.id))
        assertTrue(repeatRow.isEnabled)
        assertTrue(repeatRow.revision > queuedEarlierRepeat.revision)
        assertEquals(t0.plusWeeks(1).toInstant().toEpochMilli(), repeatRow.triggerAtMillis)
        assertFalse(checkNotNull(dao.find(later.id)).isEnabled)
        assertEquals(0, repository.activeProtectedDeliveryCount())
    }

    @Test
    fun preemptionDuringPreparationReleasesPlayerAndSilentlyRetiresUnconsumedPreemptedBell() = runBlocking {
        val t0 = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val t1 = t0.plusSeconds(10)
        val earlier = addBellAt("준비 중 이전", t0, days = setOf(DayOfWeek.MONDAY), id = 1L)
        val later = addBellAt("선점 후속", t1, id = 2L)
        now = t0

        val enteredPrepare = CompletableDeferred<Unit>()
        val holdPrepare = CompletableDeferred<Unit>()
        val events = CopyOnWriteArrayList<String>()
        val allDone = CompletableDeferred<Int>()

        val audio = ScriptedAudioPlayer { index, onReadyToStart, _ ->
            if (index == 0) {
                // Preempted BEFORE onReadyToStart (prepare stage).
                events += "prepare:1"
                enteredPrepare.complete(Unit)
                try {
                    holdPrepare.await()
                    onReadyToStart()
                    BellAudioPlayResult.PLAYED
                } finally {
                    events += "release:1"
                }
            } else {
                assertTrue(onReadyToStart())
                events += "start:2"
                BellAudioPlayResult.PLAYED
            }
        }

        val controller = createController(audio, idleSignal = allDone)
        controller.onStartCommand(1, earlier.delivery())
        withTimeout(5_000) { enteredPrepare.await() }

        now = t1
        controller.onStartCommand(2, later.delivery())
        assertEquals(2, withTimeout(5_000) { allDone.await() })

        assertEquals(listOf("prepare:1", "release:1", "start:2"), events.toList())
        // Earlier repeating bell was silently advanced even though it never reached consumeForPlayback!
        val earlierRow = checkNotNull(dao.find(earlier.id))
        assertTrue(earlierRow.isEnabled)
        assertTrue(earlierRow.revision > earlier.revision)
        assertEquals(t0.plusWeeks(1).toInstant().toEpochMilli(), earlierRow.triggerAtMillis)
        assertFalse(checkNotNull(dao.find(later.id)).isEnabled)
        assertEquals(0, repository.activeProtectedDeliveryCount())
    }

    @Test
    fun delayedEarlierTriggerDuringAndAfterLaterPlaybackIsSilentlyRetiredAndWatermarkResetsOnTimeChangeOrRestart() = runBlocking {
        val t0 = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val t1 = t0.plusSeconds(10)
        val later = addBellAt("후속", t1, id = 1L)
        val earlierWhilePlaying = addBellAt("지연1", t0, days = emptySet(), id = 2L)
        val earlierAfterFinished = addBellAt("지연2", t0, days = setOf(DayOfWeek.MONDAY), id = 3L)
        now = t1

        val laterPlaying = CompletableDeferred<Unit>()
        val releaseLater = CompletableDeferred<Unit>()
        val playedCount = AtomicInteger(0)
        val firstIdle = CompletableDeferred<Int>()

        val audio = ScriptedAudioPlayer { _, onReadyToStart, _ ->
            assertTrue(onReadyToStart())
            playedCount.incrementAndGet()
            laterPlaying.complete(Unit)
            withTimeout(5_000) { releaseLater.await() }
            BellAudioPlayResult.PLAYED
        }

        val controller1 = createController(audio, idleSignal = firstIdle)
        controller1.onStartCommand(1, later.delivery())
        withTimeout(5_000) { laterPlaying.await() }

        // Delayed earlier alarm arrives while later is playing -> does NOT interrupt, retires silently.
        controller1.onStartCommand(2, earlierWhilePlaying.delivery())
        withTimeout(5_000) {
            while (checkNotNull(dao.find(earlierWhilePlaying.id)).isEnabled) {
                kotlinx.coroutines.yield()
            }
        }
        assertFalse(firstIdle.isCompleted)
        releaseLater.complete(Unit)
        assertEquals(2, withTimeout(5_000) { firstIdle.await() })
        assertEquals(1, playedCount.get())

        // Delayed earlier alarm arrives AFTER later finished (same process, normal start) -> suppressed by watermark!
        val secondIdle = CompletableDeferred<Int>()
        val controller2 = createController(
            ScriptedAudioPlayer { _, onReadyToStart, _ ->
                if (onReadyToStart()) playedCount.incrementAndGet()
                BellAudioPlayResult.PLAYED
            },
            idleSignal = secondIdle
        )
        now = t1.plusSeconds(5)
        controller2.onStartCommand(1, earlierAfterFinished.delivery())
        assertEquals(1, withTimeout(5_000) { secondIdle.await() })
        assertEquals(1, playedCount.get())
        assertTrue(checkNotNull(dao.find(earlierAfterFinished.id)).revision > earlierAfterFinished.revision)

        // Service restart (START_FLAG_REDELIVERY) resets watermark so an eligible redelivered bell plays cleanly.
        val redeliveredEarlier = addBellAt("재전달", t0, id = 4L)
        val thirdIdle = CompletableDeferred<Int>()
        val controller3 = createController(
            ScriptedAudioPlayer { _, onReadyToStart, _ ->
                if (onReadyToStart()) playedCount.incrementAndGet()
                BellAudioPlayResult.PLAYED
            },
            idleSignal = thirdIdle
        )
        controller3.onStartCommand(1, redeliveredEarlier.delivery(), restarted = true)
        assertEquals(1, withTimeout(5_000) { thirdIdle.await() })
        assertEquals(2, playedCount.get())

        // Time change recalculation also resets watermark.
        repository.recordHandledTriggerAtMillis(t1.toInstant().toEpochMilli())
        assertEquals(t1.toInstant().toEpochMilli(), repository.latestHandledTriggerAtMillis())
        repository.recalculateForTimeChange()
        assertNull(repository.latestHandledTriggerAtMillis())
    }

    @Test
    fun invalidExpiredAndEarlyAlarmsNeverPreemptActivePlaybackOrDisturbQueue() = runBlocking {
        val t0 = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val tFuture = t0.plusMinutes(1)
        val tExpired = t0.minusMinutes(2)

        val active = addBellAt("재생 중", t0, id = 1L)
        val disabled = addBellAt("비활성", tFuture, id = 2L)
        repository.setEnabled(disabled.id, false)
        val wrongRev = addBellAt("리비전 불일치", tFuture, id = 3L)
        val early = addBellAt("조기 도착", tFuture, id = 4L)
        val expired = addBellAt("만료 도착", tExpired, id = 5L)
        alarms.active.remove(early.id to early.revision)
        now = t0

        val playing = CompletableDeferred<Unit>()
        val releaseActive = CompletableDeferred<Unit>()
        val idleIds = CopyOnWriteArrayList<Int>()
        val done = CompletableDeferred<Int>()
        var cancelledActive = false

        val audio = ScriptedAudioPlayer { _, onReadyToStart, _ ->
            assertTrue(onReadyToStart())
            playing.complete(Unit)
            try {
                withTimeout(5_000) { releaseActive.await() }
            } catch (cancelled: CancellationException) {
                cancelledActive = true
                throw cancelled
            }
            BellAudioPlayResult.PLAYED
        }

        val controller = createController(audio, idleIds = idleIds, idleSignal = done)
        controller.onStartCommand(1, active.delivery())
        withTimeout(5_000) { playing.await() }

        // Fire invalid, disabled, wrong-revision, deleted, early, and expired intents while active plays.
        controller.onStartCommand(2, null)
        controller.onStartCommand(3, disabled.delivery())
        controller.onStartCommand(4, BellDelivery(wrongRev.id, wrongRev.revision + 99))
        controller.onStartCommand(5, BellDelivery(999L, 1L))
        controller.onStartCommand(6, early.delivery())
        controller.onStartCommand(7, expired.delivery())

        // Wait until early bell is re-armed and expired bell is retired.
        withTimeout(5_000) {
            while ((early.id to early.revision) !in alarms.active ||
                checkNotNull(dao.find(expired.id)).isEnabled
            ) {
                kotlinx.coroutines.yield()
            }
        }

        // Active playback was NOT cancelled and service did NOT stop early!
        assertFalse(cancelledActive)
        assertTrue(idleIds.isEmpty())

        releaseActive.complete(Unit)
        assertEquals(7, withTimeout(5_000) { done.await() })
        assertEquals(listOf(7), idleIds.toList())
        assertEquals(tFuture.toInstant().toEpochMilli(), alarms.active[early.id to early.revision])
        assertFalse(checkNotNull(dao.find(expired.id)).isEnabled)
    }

    @Test
    fun duplicateDeliveryIsIgnoredWithoutSelfPreemptionOrDoublePlayback() = runBlocking {
        val trigger = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val bell = addBellAt("중복 테스트", trigger, id = 1L)
        now = trigger

        val playing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val playCount = AtomicInteger(0)
        val idleIds = CopyOnWriteArrayList<Int>()
        val done = CompletableDeferred<Int>()

        val audio = ScriptedAudioPlayer { _, onReadyToStart, _ ->
            assertTrue(onReadyToStart())
            playCount.incrementAndGet()
            playing.complete(Unit)
            withTimeout(5_000) { release.await() }
            BellAudioPlayResult.PLAYED
        }

        val controller = createController(audio, idleIds = idleIds, idleSignal = done)
        controller.onStartCommand(1, bell.delivery())
        // Duplicate while validating / playing must be ignored and must not stop service.
        controller.onStartCommand(2, bell.delivery())
        withTimeout(5_000) { playing.await() }
        controller.onStartCommand(3, bell.delivery())

        assertTrue(idleIds.isEmpty())
        release.complete(Unit)
        assertEquals(3, withTimeout(5_000) { done.await() })
        assertEquals(1, playCount.get())
        assertEquals(listOf(3), idleIds.toList())
        assertEquals(0, repository.activeProtectedDeliveryCount())
    }

    @Test
    fun queuedBellEditedDisabledOrDeletedBeforeItsTurnIsSkipped() = runBlocking {
        val trigger = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val first = addBellAt("첫째", trigger, id = 1L)
        val toEdit = addBellAt("수정 대상", trigger, id = 2L)
        val toDisable = addBellAt("비활성 대상", trigger, id = 3L)
        val toDelete = addBellAt("삭제 대상", trigger, id = 4L)
        now = trigger

        val playing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val started = AtomicInteger(0)
        val done = CompletableDeferred<Int>()

        val audio = ScriptedAudioPlayer { index, onReadyToStart, _ ->
            val allowed = onReadyToStart()
            if (!allowed) return@ScriptedAudioPlayer BellAudioPlayResult.SKIPPED_BEFORE_START
            started.incrementAndGet()
            if (index == 0) {
                playing.complete(Unit)
                withTimeout(5_000) { release.await() }
            }
            BellAudioPlayResult.PLAYED
        }

        val controller = createController(audio, idleSignal = done)
        controller.onStartCommand(1, first.delivery())
        withTimeout(5_000) { playing.await() }
        controller.onStartCommand(2, toEdit.delivery())
        controller.onStartCommand(3, toDisable.delivery())
        controller.onStartCommand(4, toDelete.delivery())
        withTimeout(5_000) {
            while (controller.snapshotQueuedIds() != listOf(2L, 3L, 4L)) {
                kotlinx.coroutines.yield()
            }
        }

        repository.update(toEdit.id, "수정됨", 9, 0, emptySet())
        repository.setEnabled(toDisable.id, false)
        repository.delete(toDelete.id)

        release.complete(Unit)
        assertEquals(4, withTimeout(5_000) { done.await() })

        assertEquals(1, started.get())
        assertTrue(checkNotNull(dao.find(toEdit.id)).isEnabled)
        assertFalse(checkNotNull(dao.find(toDisable.id)).isEnabled)
        assertNull(dao.find(toDelete.id))
    }

    @Test
    fun clockChangeForwardAndBackwardWhileQueuedOrPlayingBehavesSafely() = runBlocking {
        val t0 = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val first = addBellAt("재생 중", t0, id = 1L)
        val second = addBellAt("대기 중", t0, id = 2L)
        alarms.active.remove(second.id to second.revision)
        now = t0

        // Backward clock shift while second is queued: first finishes, second re-arms instead of playing!
        val playing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val started = AtomicInteger(0)
        val done = CompletableDeferred<Int>()
        val audio = ScriptedAudioPlayer { index, onReadyToStart, _ ->
            if (!onReadyToStart()) return@ScriptedAudioPlayer BellAudioPlayResult.SKIPPED_BEFORE_START
            started.incrementAndGet()
            if (index == 0) {
                playing.complete(Unit)
                withTimeout(5_000) { release.await() }
            }
            BellAudioPlayResult.PLAYED
        }

        val controller = createController(audio, idleSignal = done)
        controller.onStartCommand(1, first.delivery())
        withTimeout(5_000) { playing.await() }
        controller.onStartCommand(2, second.delivery())
        withTimeout(5_000) {
            while (controller.snapshotQueuedIds() != listOf(2L)) {
                kotlinx.coroutines.yield()
            }
        }

        // User sets clock back 5 minutes while first is playing.
        now = t0.minusMinutes(5)
        release.complete(Unit)
        assertEquals(2, withTimeout(5_000) { done.await() })

        assertEquals(1, started.get())
        val rearmedSecond = checkNotNull(dao.find(second.id))
        assertTrue(rearmedSecond.isEnabled)
        assertEquals(t0.toInstant().toEpochMilli(), rearmedSecond.triggerAtMillis)
        assertEquals(t0.toInstant().toEpochMilli(), alarms.active[second.id to second.revision])

        // Clock moves forward past 60s window while queued -> second expires silently.
        val third = addBellAt("전진 재생", t0, id = 3L)
        val fourth = addBellAt("전진 대기", t0, id = 4L)
        now = t0
        val playing3 = CompletableDeferred<Unit>()
        val release3 = CompletableDeferred<Unit>()
        val started3 = AtomicInteger(0)
        val done3 = CompletableDeferred<Int>()
        val audio3 = ScriptedAudioPlayer { index, onReadyToStart, _ ->
            if (!onReadyToStart()) return@ScriptedAudioPlayer BellAudioPlayResult.SKIPPED_BEFORE_START
            started3.incrementAndGet()
            if (index == 0) {
                playing3.complete(Unit)
                withTimeout(5_000) { release3.await() }
            }
            BellAudioPlayResult.PLAYED
        }
        val controller3 = createController(audio3, idleSignal = done3)
        controller3.onStartCommand(1, third.delivery())
        withTimeout(5_000) { playing3.await() }
        controller3.onStartCommand(2, fourth.delivery())
        withTimeout(5_000) {
            while (controller3.snapshotQueuedIds() != listOf(4L)) {
                kotlinx.coroutines.yield()
            }
        }
        now = t0.plusMinutes(5)
        release3.complete(Unit)
        assertEquals(2, withTimeout(5_000) { done3.await() })
        assertEquals(1, started3.get())
        assertFalse(checkNotNull(dao.find(fourth.id)).isEnabled)
    }

    @Test
    fun processDeathBeforeConsumeRecoversOnPromptRedeliveryWhileAfterConsumeRemainsAtMostOnce() = runBlocking {
        val t0 = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val preConsumeBell = addBellAt("소비 직전 종료", t0, id = 1L)
        val postConsumeBell = addBellAt("소비 직후 종료", t0, id = 2L)
        now = t0

        // Case 1: Service destroyed during prepare (BEFORE consume).
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val enteredPrepare = CompletableDeferred<Unit>()
        val released1 = CompletableDeferred<Unit>()
        val controller1 = createController(
            ScriptedAudioPlayer { _, _, _ ->
                enteredPrepare.complete(Unit)
                try {
                    CompletableDeferred<Unit>().await()
                } finally {
                    released1.complete(Unit)
                }
                BellAudioPlayResult.PLAYED
            },
            controllerScope = scope1
        )
        controller1.onStartCommand(1, preConsumeBell.delivery())
        withTimeout(5_000) { enteredPrepare.await() }

        controller1.destroy()
        scope1.cancel()
        withTimeout(5_000) { released1.await() }
        // All service delivery leases released synchronously on destroy!
        assertEquals(0, repository.activeProtectedDeliveryCount())
        assertTrue(checkNotNull(dao.find(preConsumeBell.id)).isEnabled)

        // Prompt START_REDELIVER_INTENT within 60s plays once.
        now = t0.plusSeconds(15)
        val redeliveredPlays = AtomicInteger(0)
        val done2 = CompletableDeferred<Int>()
        val controller2 = createController(
            ScriptedAudioPlayer { _, onReadyToStart, _ ->
                if (onReadyToStart()) redeliveredPlays.incrementAndGet()
                BellAudioPlayResult.PLAYED
            },
            idleSignal = done2
        )
        controller2.onStartCommand(1, preConsumeBell.delivery(), restarted = true)
        assertEquals(1, withTimeout(5_000) { done2.await() })
        assertEquals(1, redeliveredPlays.get())
        assertFalse(checkNotNull(dao.find(preConsumeBell.id)).isEnabled)

        // Case 2: Service destroyed right AFTER consume (before/during audio output).
        now = t0
        val scope3 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val consumedBeforeDeath = CompletableDeferred<Unit>()
        val released3 = CompletableDeferred<Unit>()
        val controller3 = createController(
            ScriptedAudioPlayer { _, onReadyToStart, _ ->
                assertTrue(onReadyToStart())
                consumedBeforeDeath.complete(Unit)
                try {
                    CompletableDeferred<Unit>().await()
                } finally {
                    released3.complete(Unit)
                }
                BellAudioPlayResult.PLAYED
            },
            controllerScope = scope3
        )
        controller3.onStartCommand(1, postConsumeBell.delivery())
        withTimeout(5_000) { consumedBeforeDeath.await() }

        controller3.destroy()
        scope3.cancel()
        withTimeout(5_000) { released3.await() }
        assertEquals(0, repository.activeProtectedDeliveryCount())
        assertFalse(checkNotNull(dao.find(postConsumeBell.id)).isEnabled)

        // Redelivery after consume MUST NOT replay (at-most-once).
        val replayCount = AtomicInteger(0)
        val done4 = CompletableDeferred<Int>()
        val controller4 = createController(
            ScriptedAudioPlayer { _, onReadyToStart, _ ->
                if (onReadyToStart()) replayCount.incrementAndGet()
                BellAudioPlayResult.PLAYED
            },
            idleSignal = done4
        )
        controller4.onStartCommand(1, postConsumeBell.delivery(), restarted = true)
        assertEquals(1, withTimeout(5_000) { done4.await() })
        assertEquals(0, replayCount.get())
    }

    @Test
    fun unavailableAudioRetiresOccurrenceAndStopsServiceWithoutCrashing() = runBlocking {
        val t0 = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val once = addBellAt("오디오 불가 1회", t0, days = emptySet(), id = 1L)
        val repeat = addBellAt("오디오 불가 반복", t0, days = setOf(DayOfWeek.MONDAY), id = 2L)
        now = t0

        val done = CompletableDeferred<Int>()
        val controller = createController(
            ScriptedAudioPlayer { _, _, _ -> BellAudioPlayResult.UNAVAILABLE },
            idleSignal = done
        )
        controller.onStartCommand(1, once.delivery())
        controller.onStartCommand(2, repeat.delivery())
        assertEquals(2, withTimeout(5_000) { done.await() })

        assertFalse(checkNotNull(dao.find(once.id)).isEnabled)
        val nextRepeat = checkNotNull(dao.find(repeat.id))
        assertTrue(nextRepeat.isEnabled)
        assertTrue(nextRepeat.revision > repeat.revision)
        assertEquals(t0.plusWeeks(1).toInstant().toEpochMilli(), nextRepeat.triggerAtMillis)
        assertEquals(0, repository.activeProtectedDeliveryCount())
    }

    @Test
    fun manyConcurrentDeliveriesSettleQueueLeasesAndDeduplicationStateCleanly() = runBlocking {
        val t0 = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val t1 = t0.plusSeconds(10)
        val earlyBells = (1L..12L).map { id -> addBellAt("동시 $id", t0, id = id) }
        val laterBells = (13L..16L).map { id -> addBellAt("후속 $id", t1, id = id) }
        now = t0

        val firstPlaying = CompletableDeferred<Unit>()
        val laterPlaying = CompletableDeferred<Unit>()
        val allowFirstFinish = CompletableDeferred<Unit>()
        val allowLaterFinish = CompletableDeferred<Unit>()
        val startedCount = AtomicInteger(0)
        val idleIds = CopyOnWriteArrayList<Int>()
        val allDone = CompletableDeferred<Int>()

        val audio = ScriptedAudioPlayer { index, onReadyToStart, _ ->
            if (!onReadyToStart()) return@ScriptedAudioPlayer BellAudioPlayResult.SKIPPED_BEFORE_START
            startedCount.incrementAndGet()
            when (index) {
                0 -> {
                    firstPlaying.complete(Unit)
                    allowFirstFinish.await()
                }
                1 -> {
                    laterPlaying.complete(Unit)
                    withTimeout(5_000) { allowLaterFinish.await() }
                }
            }
            BellAudioPlayResult.PLAYED
        }

        val controller = createController(audio, idleIds = idleIds, idleSignal = allDone)
        var startId = 1
        // Deliver early bells in reverse order plus duplicates and invalid intents.
        for (bell in earlyBells.reversed()) {
            controller.onStartCommand(startId++, bell.delivery())
        }
        withTimeout(5_000) { firstPlaying.await() }
        controller.onStartCommand(startId++, null)
        controller.onStartCommand(startId++, earlyBells.first().delivery())

        // Preempt with 4 later bells in reverse order + duplicate while the first later bell is held.
        now = t1
        for (bell in laterBells.reversed()) {
            controller.onStartCommand(startId++, bell.delivery())
        }
        withTimeout(5_000) { laterPlaying.await() }
        val finalStartId = startId
        controller.onStartCommand(finalStartId, laterBells.last().delivery())
        allowLaterFinish.complete(Unit)

        assertEquals(finalStartId, withTimeout(10_000) { allDone.await() })
        assertEquals(listOf(finalStartId), idleIds.toList())
        assertEquals(1, audio.maxConcurrentInstances.get())
        assertEquals(0, controller.snapshotTrackedCount())
        assertTrue(controller.snapshotQueuedIds().isEmpty())
        assertEquals(0, repository.activeProtectedDeliveryCount())

        // Every bell (1..16) was retired (disabled one-time bells).
        for (bell in earlyBells + laterBells) {
            assertFalse("Expected bell ${bell.id} to be retired", checkNotNull(dao.find(bell.id)).isEnabled)
        }
        // First early bell started + all 4 later bells played.
        assertEquals(5, startedCount.get())
    }

    @Test
    fun destroyWhilePlayingAndQueuedReleasesActivePlayerAndAllServiceLeasesImmediately() = runBlocking {
        val trigger = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val first = addBellAt("재생 중", trigger, id = 1L)
        val second = addBellAt("대기 1", trigger, id = 2L)
        val third = addBellAt("대기 2", trigger, id = 3L)
        now = trigger

        val destroyScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val started = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val idleIds = CopyOnWriteArrayList<Int>()
        val controller = createController(
            ScriptedAudioPlayer { _, onReadyToStart, _ ->
                assertTrue(onReadyToStart())
                started.complete(Unit)
                try {
                    CompletableDeferred<Unit>().await()
                } finally {
                    released.complete(Unit)
                }
                BellAudioPlayResult.PLAYED
            },
            controllerScope = destroyScope,
            idleIds = idleIds
        )

        controller.onStartCommand(1, first.delivery())
        withTimeout(5_000) { started.await() }
        controller.onStartCommand(2, second.delivery())
        controller.onStartCommand(3, third.delivery())
        withTimeout(5_000) {
            while (controller.snapshotQueuedIds() != listOf(2L, 3L)) {
                kotlinx.coroutines.yield()
            }
        }
        assertEquals(3, repository.activeProtectedDeliveryCount())

        controller.destroy()
        destroyScope.cancel()
        withTimeout(5_000) { released.await() }

        assertEquals(0, repository.activeProtectedDeliveryCount())
        assertEquals(0, controller.snapshotTrackedCount())
        assertTrue(idleIds.isEmpty())
        // Queued bells were not consumed before destroy, so reconcile is free to handle them later.
        assertTrue(checkNotNull(dao.find(second.id)).isEnabled)
        assertTrue(checkNotNull(dao.find(third.id)).isEnabled)
    }

    @Test
    fun silentRetirementRetriesTransientFailureAndEscalatesPersistentFailureBeforeReleasingLease() = runBlocking {
        val t0 = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val t1 = t0.plusSeconds(10)
        val later = addBellAt("후속", t1, id = 1L)
        val transientFailBell = addBellAt("일시 실패", t0, days = setOf(DayOfWeek.MONDAY), id = 2L)
        val persistentFailBell = addBellAt("지속 실패", t0, days = setOf(DayOfWeek.MONDAY), id = 3L)
        now = t1

        // Establish watermark at t1 so t0 deliveries go through silent retirement.
        val initDone = CompletableDeferred<Int>()
        val initController = createController(
            ScriptedAudioPlayer { _, onReadyToStart, _ ->
                assertTrue(onReadyToStart())
                BellAudioPlayResult.PLAYED
            },
            idleSignal = initDone
        )
        initController.onStartCommand(1, later.delivery())
        assertEquals(1, withTimeout(5_000) { initDone.await() })

        // Case 1: Transient DB error fails once, succeeds on retry while keeping delivery protected.
        val audioPlayCalls1 = AtomicInteger(0)
        val transientAttempts = AtomicInteger(0)
        val durableEscalations1 = AtomicInteger(0)
        val transientDone = CompletableDeferred<Int>()
        val controller1 = createController(
            ScriptedAudioPlayer { _, _, _ ->
                audioPlayCalls1.incrementAndGet()
                throw AssertionError("Should not play older bell")
            },
            idleSignal = transientDone,
            retireDelivery = { delivery ->
                assertTrue(repository.hasProtectedDelivery(delivery))
                if (transientAttempts.incrementAndGet() == 1) {
                    throw IllegalStateException("Transient SQLite busy")
                }
                repository.retireSilently(delivery.id, delivery.revision)
            },
            retirementMaxAttempts = 3,
            retirementRetryDelayMillis = 0L,
            onDurableRecoveryNeeded = { durableEscalations1.incrementAndGet() }
        )
        controller1.onStartCommand(1, transientFailBell.delivery())
        assertEquals(1, withTimeout(5_000) { transientDone.await() })
        assertEquals(0, audioPlayCalls1.get())
        assertEquals(2, transientAttempts.get())
        assertEquals(0, durableEscalations1.get())
        assertTrue(checkNotNull(dao.find(transientFailBell.id)).revision > transientFailBell.revision)
        assertEquals(0, repository.activeProtectedDeliveryCount())

        // Case 2: Persistent DB error exhausts retries and triggers durable recovery BEFORE releasing lease.
        val audioPlayCalls2 = AtomicInteger(0)
        val persistentAttempts = AtomicInteger(0)
        var protectedDuringEscalation = false
        var escalatedTrigger: Long? = null
        val durableEscalations2 = AtomicInteger(0)
        val persistentDone = CompletableDeferred<Int>()
        val controller2 = createController(
            ScriptedAudioPlayer { _, _, _ ->
                audioPlayCalls2.incrementAndGet()
                throw AssertionError("Should not play older bell")
            },
            idleSignal = persistentDone,
            retireDelivery = { delivery ->
                persistentAttempts.incrementAndGet()
                assertTrue(repository.hasProtectedDelivery(delivery))
                throw IllegalStateException("Persistent SQLite failure")
            },
            retirementMaxAttempts = 3,
            retirementRetryDelayMillis = 0L,
            onDurableRecoveryNeeded = { triggerAtMillis ->
                protectedDuringEscalation = repository.hasProtectedDelivery(persistentFailBell.delivery())
                escalatedTrigger = triggerAtMillis
                durableEscalations2.incrementAndGet()
            }
        )
        controller2.onStartCommand(1, persistentFailBell.delivery())
        assertEquals(1, withTimeout(5_000) { persistentDone.await() })
        assertEquals(0, audioPlayCalls2.get())
        assertEquals(3, persistentAttempts.get())
        assertEquals(1, durableEscalations2.get())
        assertEquals(t0.toInstant().toEpochMilli(), escalatedTrigger)
        assertTrue(protectedDuringEscalation)
        assertEquals(0, repository.activeProtectedDeliveryCount())
    }

    @Test
    fun windowCrossing60000DuringConsumeSkipsMediaPlayerStart() = runBlocking {
        val trigger = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val bell = addBellAt("커밋 중 만료", trigger, days = setOf(DayOfWeek.MONDAY), id = 1L)
        now = trigger.plusNanos(59_995_000_000L) // 59,995ms (still valid when consume starts)

        // Simulate slow AlarmManager.schedule() inside consumeForPlayback crossing 60,000ms.
        alarms.onSchedule = { id, _ ->
            if (id == bell.id) {
                now = trigger.plusNanos(60_005_000_000L)
            }
        }

        val fake = FakeBellMediaPlayer()
        val realAudioPlayer = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM"),
            resolveSource = { "uri://$it" },
            createPlayer = { fake },
            ioDispatcher = Dispatchers.Unconfined,
            awaitPlayback = { _, _ -> },
            onLogWarning = { _, _ -> }
        )

        val done = CompletableDeferred<Int>()
        val controller = createController(realAudioPlayer, idleSignal = done)
        controller.onStartCommand(1, bell.delivery())
        assertEquals(1, withTimeout(5_000) { done.await() })

        assertEquals(0, fake.startCount.get())
        assertEquals(1, fake.releaseCount.get())
        val advanced = checkNotNull(dao.find(bell.id))
        assertTrue(advanced.revision > bell.revision)
    }

    @Test
    fun queuedBellsUseUpdatedClipAndFallBackWithStoredVolumesForUnavailableAudio() = runBlocking {
        val trigger = now.plusMinutes(1)
        val first = addBellAt("먼저 재생", trigger)
        val (editedAsset, editedFile) = addClip("edited.audio")
        val (deletedAsset, deletedFile) = addClip("deleted.audio")
        val (missingAsset, missingFile) = addClip("missing.audio")
        val (emptyAsset, emptyFile) = addClip("empty.audio")
        val edited = addBellAt("구간 수정", trigger, audioAssetId = editedAsset, volume = 50)
        val deleted = addBellAt("음원 삭제", trigger, audioAssetId = deletedAsset, volume = 35)
        val missing = addBellAt("파일 유실", trigger, audioAssetId = missingAsset, volume = 0)
        val unreadable = addBellAt("빈 파일", trigger, audioAssetId = emptyAsset, volume = 65)
        val started = CompletableDeferred<Unit>()
        val unblock = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Int>()
        now = trigger

        val audio = ScriptedAudioPlayer { index, onReadyToStart, canStartNow ->
            assertTrue(onReadyToStart())
            assertTrue(canStartNow())
            if (index == 0) {
                started.complete(Unit)
                withTimeout(5_000) { unblock.await() }
            }
            BellAudioPlayResult.PLAYED
        }
        val controller = createController(audio, idleSignal = done)
        controller.onStartCommand(1, first.delivery())
        try {
            withTimeout(5_000) { started.await() }
            controller.onStartCommand(2, edited.delivery())
            controller.onStartCommand(3, deleted.delivery())
            controller.onStartCommand(4, missing.delivery())
            controller.onStartCommand(5, unreadable.delivery())
            withTimeout(5_000) {
                while (controller.snapshotQueuedIds() != listOf(edited.id, deleted.id, missing.id, unreadable.id)) yield()
            }

            assertTrue(audioAssets.updateClip(editedAsset, 2_400L, 20_000L) is AudioAssetResult.Success)
            assertTrue(audioAssets.delete(deletedAsset) is AudioAssetResult.Success)
            assertFalse(deletedFile.exists())
            assertTrue(missingFile.delete())
            emptyFile.writeBytes(byteArrayOf())
        } finally {
            unblock.complete(Unit)
        }

        assertEquals(5, withTimeout(5_000) { done.await() })
        assertEquals(
            listOf(
                BellPlaybackSpec(),
                BellPlaybackSpec(20_000L, BellAudioSource.CustomFile(editedFile), 2_400L, 50),
                BellPlaybackSpec(volumePercent = 35),
                BellPlaybackSpec(volumePercent = 0),
                BellPlaybackSpec(volumePercent = 65)
            ),
            audio.specs.toList()
        )
        assertEquals(
            listOf(missingAsset to AudioFileAvailability.Missing, emptyAsset to AudioFileAvailability.UnreadableOrCorrupted),
            unavailablePlaybackFiles.toList()
        )
        for (bell in listOf(first, edited, deleted, missing, unreadable)) {
            assertFalse(checkNotNull(dao.find(bell.id)).isEnabled)
        }
        assertEquals(0, repository.activeProtectedDeliveryCount())
    }

    @Test
    fun customSeekCrossingDeliveryWindowRetiresOccurrenceWithoutFallback() = runBlocking {
        val trigger = now.plusMinutes(1)
        val (assetId, _) = addClip("slow-seek.audio")
        val bell = addBellAt("탐색 중 만료", trigger, audioAssetId = assetId)
        val seeking = CompletableDeferred<Unit>()
        val fake = FakeBellMediaPlayer(onSeek = { _, _ -> seeking.complete(Unit) })
        val fallbackLookups = AtomicInteger(0)
        val audio = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = {
                fallbackLookups.incrementAndGet()
                it
            },
            createPlayer = { fake },
            onLogWarning = { _, _ -> }
        )
        val done = CompletableDeferred<Int>()
        val controller = createController(audio, idleSignal = done)
        now = trigger.plusNanos(59_999_000_000L)
        controller.onStartCommand(1, bell.delivery())

        try {
            withTimeout(5_000) { seeking.await() }
            assertEquals(0, fake.startCount.get())
            now = trigger.plusSeconds(60L)
            fake.triggerSeekComplete()
            assertEquals(1, withTimeout(5_000) { done.await() })
            assertEquals(0, fake.startCount.get())
            assertEquals(1, fake.releaseCount.get())
            assertEquals(0, fallbackLookups.get())
            assertFalse(checkNotNull(dao.find(bell.id)).isEnabled)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun scheduledPlaybackInterruptsPreviewThenLaterBellPreemptsCustomSeekWithoutFallback() = runBlocking {
        val trigger = now.plusMinutes(1)
        val (assetId, _) = addClip("preempt-seek.audio")
        val first = addBellAt("탐색 중 선점", trigger, audioAssetId = assetId)
        val laterTrigger = trigger.plusSeconds(10L)
        val later = addBellAt("후속 종소리", laterTrigger)
        val events = CopyOnWriteArrayList<String>()
        val seeking = CompletableDeferred<Unit>()
        val coordinator = PlaybackCoordinator()
        val custom = FakeBellMediaPlayer(
            onSeek = { _, _ -> seeking.complete(Unit) },
            onRelease = { events += "custom release" }
        )
        val alarm = FakeBellMediaPlayer(onStart = { events += "alarm start" })
        val players = listOf(custom, alarm).iterator()
        val audio = MediaPlayerBellAudioPlayer(
            sourceKeys = listOf("ALARM", "RINGTONE"),
            resolveSource = {
                events += "resolve $it"
                it
            },
            createPlayer = { players.next() },
            awaitPlayback = { _, _ -> },
            onLogWarning = { _, _ -> }
        )
        val previews = AudioPreviewPlayer(
            audioPlayer = MediaPlayerBellAudioPlayer(
                sourceKeys = emptyList<String>(),
                resolveSource = { throw AssertionError("Preview must never resolve system audio") },
                createPlayer = { FakeBellMediaPlayer(onRelease = { events += "preview release" }) },
                awaitPlayback = { _, earlyEnd -> earlyEnd.await() },
                onLogWarning = { _, _ -> }
            ),
            coordinator = coordinator,
            scope = scope
        )
        val done = CompletableDeferred<Int>()
        val controller = createController(audio, idleSignal = done, playbackCoordinator = coordinator)
        now = trigger

        try {
            previews.play(File("preview.audio"))
            withTimeout(5_000) { previews.state.first { it == AudioPreviewState.PLAYING } }
            assertEquals(first, dao.find(first.id))
            assertEquals(0, repository.activeProtectedDeliveryCount())
            controller.onStartCommand(1, first.delivery())
            withTimeout(5_000) { seeking.await() }
            assertEquals(listOf("preview release"), events.toList())
            assertTrue(checkNotNull(dao.find(first.id)).isEnabled)

            now = laterTrigger
            controller.onStartCommand(2, later.delivery())
            assertEquals(2, withTimeout(5_000) { done.await() })
            custom.triggerSeekComplete()
            assertEquals(listOf("preview release", "custom release", "resolve ALARM", "alarm start"), events.toList())
            assertEquals(0, custom.startCount.get())
            assertEquals(1, custom.releaseCount.get())
            assertFalse(checkNotNull(dao.find(first.id)).isEnabled)
            assertFalse(checkNotNull(dao.find(later.id)).isEnabled)
            assertEquals(0, repository.activeProtectedDeliveryCount())
        } finally {
            previews.stop()
            controller.destroy()
        }
    }
}
