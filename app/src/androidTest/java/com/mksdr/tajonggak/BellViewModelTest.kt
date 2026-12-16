package com.mksdr.tajonggak

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.File
import java.time.DayOfWeek
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BellViewModelTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val db = Room.inMemoryDatabaseBuilder(app, BellDatabase::class.java).build()
    private val attempted = CompletableDeferred<Long>()
    private val release = CountDownLatch(1)
    private val denied = object : AlarmScheduler {
        override fun canSchedule() = false
        override fun cancel(id: Long, revision: Long) = Unit

        override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult {
            // Pause the IO worker until the next UI action has been submitted.
            attempted.complete(id)
            check(release.await(10, TimeUnit.SECONDS))
            return ScheduleResult.PERMISSION_DENIED
        }
    }

    private fun withViewModel(
        alarms: AlarmScheduler = denied,
        now: () -> ZonedDateTime = { ZonedDateTime.now() },
        prepare: suspend (BellRepository) -> Unit = {},
        folderRepository: BellFolderRepository? = null,
        test: suspend BellViewModel.() -> Unit
    ) = runBlocking {
        try {
            withTimeout(15_000) {
                withContext(Dispatchers.Main) {
                    val repository = BellRepository(db.bells(), alarms, now)
                    prepare(repository)
                    val model = BellViewModel(app, SavedStateHandle(), repository, folderRepository = folderRepository)
                    try {
                        model.test()
                    } finally {
                        release.countDown()
                        model.viewModelScope.cancel()
                    }
                }
            }
        } finally {
            db.close()
        }
    }

    private suspend fun BellViewModel.finishActions() {
        release.countDown()
        viewModelScope.coroutineContext.job.children.toList().joinAll()
    }

    @Test
    fun movingBellToMissingFolderShowsErrorUntilDismissed() =
        withViewModel(folderRepository = BellFolderRepository(db.bellFolders())) {
            val bellId = db.bells().insert(BellEntity(name = "아침", hour = 8, minute = 0, daysMask = 0))
            assertNull(folderErrorMessage.value)

            moveBellToFolder(bellId, Long.MAX_VALUE)
            finishActions()
            assertEquals("종소리를 이동할 수 없습니다.", folderErrorMessage.value)

            dismissFolderError()
            assertNull(folderErrorMessage.value)
        }

    @Test
    fun duplicateFolderConstraintShowsTheNameConflictMessage() =
        withViewModel(folderRepository = BellFolderRepository(db.bellFolders())) {
            createFolder("학교")
            createFolder(" 학교 ")
            finishActions()

            assertEquals(DUPLICATE_BELL_FOLDER_NAME_MESSAGE, folderErrorMessage.value)
            assertEquals("학교", folderContents.first().folders.single().name)
        }

    @Test
    fun deleteWhileAddingDoesNotLeavePermissionDialogOpen() = withViewModel {
        add("아침", 8, 0, emptySet())
        val id = attempted.await()
        delete(id)
        finishActions()
        assertNull(db.bells().find(id))
        assertTrue(pendingIds.value.isEmpty())
    }

    @Test
    fun disableWhileEnablingDoesNotLeavePermissionDialogOpen() = withViewModel {
        val id = db.bells().insert(BellEntity(name = "점심", hour = 12, minute = 0, daysMask = 0))
        setEnabled(id, true)
        assertEquals(id, attempted.await())
        setEnabled(id, false)
        finishActions()
        val row = checkNotNull(db.bells().find(id))
        assertFalse(row.isEnabled)
        assertFalse(row.scheduleFailed)
        assertTrue(pendingIds.value.isEmpty())
    }

    @Test
    fun changingAnotherBellPreservesPendingRequest() = withViewModel {
        val other = db.bells().insert(BellEntity(name = "저녁", hour = 18, minute = 0, daysMask = 0))
        add("아침", 8, 0, emptySet())
        val id = attempted.await()
        finishActions()
        assertEquals(listOf(id), pendingIds.value.toList())
        setEnabled(other, false)
        delete(other)
        finishActions()
        assertEquals(listOf(id), pendingIds.value.toList())
    }

    @Test
    fun startupPromptsForRevokedAccessAndRestoresOnlyAffectedBells() {
        var access = true
        val alarms = object : AlarmScheduler {
            override fun canSchedule() = access
            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult =
                if (access) ScheduleResult.SCHEDULED else ScheduleResult.PERMISSION_DENIED
            override fun cancel(id: Long, revision: Long) = Unit
        }
        val affected = mutableListOf<Long>()
        var intentionallyDisabled = 0L
        withViewModel(alarms, prepare = { repository ->
            affected += repository.add("아침", 8, 0, emptySet()).id
            affected += repository.add("점심", 12, 0, emptySet()).id
            intentionallyDisabled = repository.add("저녁", 18, 0, emptySet()).id
            repository.setEnabled(intentionallyDisabled, false)
            access = false
        }) {
            finishActions()
            assertEquals(affected.toSet(), pendingIds.value.toSet())
            for (id in affected) {
                val bell = checkNotNull(db.bells().find(id))
                assertFalse(bell.isEnabled)
                assertTrue(bell.scheduleFailed)
            }

            access = true
            onSettingsResult()
            finishActions()
            assertTrue(pendingIds.value.isEmpty())
            for (id in affected) {
                val bell = checkNotNull(db.bells().find(id))
                assertTrue(bell.isEnabled)
                assertFalse(bell.scheduleFailed)
            }
            assertFalse(checkNotNull(db.bells().find(intentionallyDisabled)).isEnabled)
        }
    }

    @Test
    fun editEnabledBellWhenPermissionRevokedPromptsAndRecoversUpdatedBell() {
        var access = true
        val active = mutableMapOf<Pair<Long, Long>, Long>()
        val alarms = object : AlarmScheduler {
            override fun canSchedule() = access
            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult {
                if (!access) return ScheduleResult.PERMISSION_DENIED
                active[id to revision] = triggerAtMillis
                return ScheduleResult.SCHEDULED
            }

            override fun cancel(id: Long, revision: Long) {
                active.remove(id to revision)
            }
        }
        var enabledId = 0L
        var oldRevision = 0L
        var disabledId = 0L
        val updatedDays = setOf(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY)

        withViewModel(alarms, prepare = { repository ->
            enabledId = repository.add("아침", 8, 0, setOf(DayOfWeek.MONDAY)).id
            oldRevision = checkNotNull(db.bells().find(enabledId)).revision
            disabledId = repository.add("저녁", 18, 0, emptySet()).id
            repository.setEnabled(disabledId, false)
        }) {
            finishActions()
            access = false

            update(enabledId, "오전 수업", 9, 30, updatedDays)
            finishActions()

            assertEquals(listOf(enabledId), pendingIds.value.toList())
            assertTrue(active.isEmpty())
            val failed = checkNotNull(db.bells().find(enabledId))
            assertEquals("오전 수업", failed.name)
            assertEquals(9, failed.hour)
            assertEquals(30, failed.minute)
            assertEquals(updatedDays.toDaysMask(), failed.daysMask)
            assertFalse(failed.isEnabled)
            assertTrue(failed.scheduleFailed)
            assertNull(failed.triggerAtMillis)
            assertTrue(failed.revision > oldRevision)

            access = true
            onSettingsResult()
            finishActions()

            assertTrue(pendingIds.value.isEmpty())
            val recovered = checkNotNull(db.bells().find(enabledId))
            assertEquals("오전 수업", recovered.name)
            assertEquals(9, recovered.hour)
            assertEquals(30, recovered.minute)
            assertEquals(updatedDays.toDaysMask(), recovered.daysMask)
            assertTrue(recovered.isEnabled)
            assertFalse(recovered.scheduleFailed)
            assertTrue(recovered.revision > failed.revision)
            assertEquals(mapOf((enabledId to recovered.revision) to recovered.triggerAtMillis), active)
            assertFalse(checkNotNull(db.bells().find(disabledId)).isEnabled)
        }
    }

    @Test
    fun editDisabledBellWhenPermissionRevokedDoesNotPromptAndRecoveryRespectsFailureReason() {
        var access = true
        var accept = true
        val active = mutableMapOf<Pair<Long, Long>, Long>()
        val alarms = object : AlarmScheduler {
            override fun canSchedule() = access
            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult {
                if (!access) return ScheduleResult.PERMISSION_DENIED
                if (!accept) return ScheduleResult.FAILED
                active[id to revision] = triggerAtMillis
                return ScheduleResult.SCHEDULED
            }

            override fun cancel(id: Long, revision: Long) {
                active.remove(id to revision)
            }
        }
        var disabledId = 0L
        var schedulerErrorId = 0L

        withViewModel(alarms, prepare = { repository ->
            disabledId = repository.add("아침", 8, 0, setOf(DayOfWeek.MONDAY)).id
            repository.setEnabled(disabledId, false)
            accept = false
            schedulerErrorId = repository.add("시스템 실패", 8, 30, setOf(DayOfWeek.MONDAY)).id
            accept = true
        }) {
            finishActions()
            access = false

            update(disabledId, "오후", 15, 0, setOf(DayOfWeek.WEDNESDAY))
            update(schedulerErrorId, "수정된 시스템 실패", 16, 0, setOf(DayOfWeek.THURSDAY))
            finishActions()

            assertTrue(pendingIds.value.isEmpty())
            assertTrue(active.isEmpty())
            val editedDisabled = checkNotNull(db.bells().find(disabledId))
            assertEquals("오후", editedDisabled.name)
            assertEquals(15, editedDisabled.hour)
            assertEquals(0, editedDisabled.minute)
            assertEquals(setOf(DayOfWeek.WEDNESDAY).toDaysMask(), editedDisabled.daysMask)
            assertFalse(editedDisabled.isEnabled)
            assertEquals(ScheduleFailureReason.NONE, editedDisabled.failureReason)

            add("권한 부족", 7, 0, emptySet())
            add("권한 부족 후 취소", 7, 30, emptySet())
            finishActions()
            val addedIds = pendingIds.value.toList()
            assertEquals(2, addedIds.size)
            val blockedId = addedIds[0]
            val cancelledId = addedIds[1]
            dismissAccess()

            // Explicitly cancel one permission-blocked bell; keep editing the other.
            setEnabled(cancelledId, false)
            update(blockedId, "수정된 권한 부족", 10, 30, setOf(DayOfWeek.FRIDAY))
            finishActions()

            assertTrue(pendingIds.value.isEmpty())
            val editedBlocked = checkNotNull(db.bells().find(blockedId))
            assertEquals("수정된 권한 부족", editedBlocked.name)
            assertEquals(10, editedBlocked.hour)
            assertEquals(30, editedBlocked.minute)
            assertEquals(setOf(DayOfWeek.FRIDAY).toDaysMask(), editedBlocked.daysMask)
            assertFalse(editedBlocked.isEnabled)
            assertEquals(ScheduleFailureReason.PERMISSION_DENIED, editedBlocked.failureReason)

            val cancelled = checkNotNull(db.bells().find(cancelledId))
            assertFalse(cancelled.isEnabled)
            assertEquals(ScheduleFailureReason.NONE, cancelled.failureReason)

            access = true
            onSettingsResult()
            finishActions()

            // Only the still permission-blocked bell recovers with its updated schedule.
            assertFalse(checkNotNull(db.bells().find(disabledId)).isEnabled)
            assertFalse(checkNotNull(db.bells().find(schedulerErrorId)).isEnabled)
            assertEquals(
                ScheduleFailureReason.SCHEDULER_ERROR,
                checkNotNull(db.bells().find(schedulerErrorId)).failureReason
            )
            assertFalse(checkNotNull(db.bells().find(cancelledId)).isEnabled)
            val recovered = checkNotNull(db.bells().find(blockedId))
            assertTrue(recovered.isEnabled)
            assertEquals(ScheduleFailureReason.NONE, recovered.failureReason)
            assertEquals(mapOf((blockedId to recovered.revision) to recovered.triggerAtMillis), active)
        }
    }

    @Test
    fun deleteWhileEditingDeniedBellDoesNotLeavePermissionDialogOpen() {
        var access = true
        var pauseOnSchedule = false
        val alarms = object : AlarmScheduler {
            override fun canSchedule() = access
            override fun cancel(id: Long, revision: Long) = Unit

            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult {
                if (pauseOnSchedule) {
                    attempted.complete(id)
                    check(release.await(10, TimeUnit.SECONDS))
                }
                return if (access) ScheduleResult.SCHEDULED else ScheduleResult.PERMISSION_DENIED
            }
        }
        var id = 0L

        withViewModel(alarms, prepare = { repository ->
            id = repository.add("아침", 8, 0, emptySet()).id
        }) {
            viewModelScope.coroutineContext.job.children.toList().joinAll()
            access = false
            pauseOnSchedule = true

            update(id, "수정", 9, 0, emptySet())
            assertEquals(id, attempted.await())
            delete(id)
            finishActions()

            assertNull(db.bells().find(id))
            assertTrue(pendingIds.value.isEmpty())
        }
    }

    @Test
    fun disableWhileEditingDeniedBellDoesNotLeavePermissionDialogOpen() {
        var access = true
        var pauseOnSchedule = false
        val alarms = object : AlarmScheduler {
            override fun canSchedule() = access
            override fun cancel(id: Long, revision: Long) = Unit

            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult {
                if (pauseOnSchedule) {
                    attempted.complete(id)
                    check(release.await(10, TimeUnit.SECONDS))
                }
                return if (access) ScheduleResult.SCHEDULED else ScheduleResult.PERMISSION_DENIED
            }
        }
        var id = 0L

        withViewModel(alarms, prepare = { repository ->
            id = repository.add("아침", 8, 0, emptySet()).id
        }) {
            viewModelScope.coroutineContext.job.children.toList().joinAll()
            access = false
            pauseOnSchedule = true

            update(id, "수정", 9, 0, emptySet())
            assertEquals(id, attempted.await())
            setEnabled(id, false)
            finishActions()

            val row = checkNotNull(db.bells().find(id))
            assertEquals("수정", row.name)
            assertEquals(9, row.hour)
            assertEquals(0, row.minute)
            assertFalse(row.isEnabled)
            assertFalse(row.scheduleFailed)
            assertTrue(pendingIds.value.isEmpty())
        }
    }

    @Test
    fun editEnabledBellWhenScheduleFailsWithPermissionGrantedDoesNotPrompt() {
        var accept = true
        val active = mutableMapOf<Pair<Long, Long>, Long>()
        val alarms = object : AlarmScheduler {
            override fun canSchedule() = true
            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult {
                if (!accept) return ScheduleResult.FAILED
                active[id to revision] = triggerAtMillis
                return ScheduleResult.SCHEDULED
            }

            override fun cancel(id: Long, revision: Long) {
                active.remove(id to revision)
            }
        }
        var id = 0L

        withViewModel(alarms, prepare = { repository ->
            id = repository.add("아침", 8, 0, emptySet()).id
        }) {
            finishActions()
            accept = false

            update(id, "수정 후", 9, 15, setOf(DayOfWeek.FRIDAY))
            finishActions()

            assertTrue(pendingIds.value.isEmpty())
            assertTrue(active.isEmpty())
            val row = checkNotNull(db.bells().find(id))
            assertEquals("수정 후", row.name)
            assertEquals(9, row.hour)
            assertEquals(15, row.minute)
            assertEquals(setOf(DayOfWeek.FRIDAY).toDaysMask(), row.daysMask)
            assertFalse(row.isEnabled)
            assertTrue(row.scheduleFailed)
            assertEquals(ScheduleFailureReason.SCHEDULER_ERROR, row.failureReason)
            assertNull(row.triggerAtMillis)
        }
    }

    @Test
    fun onResumeDetectsRevocationDoesNotReopenDismissedDialogAndRecoversOnGrant() {
        var access = true
        val active = mutableMapOf<Pair<Long, Long>, Long>()
        val alarms = object : AlarmScheduler {
            override fun canSchedule() = access
            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult {
                if (!access) return ScheduleResult.PERMISSION_DENIED
                active[id to revision] = triggerAtMillis
                return ScheduleResult.SCHEDULED
            }

            override fun cancel(id: Long, revision: Long) {
                active.remove(id to revision)
            }
        }
        var activeId = 0L
        var disabledId = 0L

        withViewModel(alarms, prepare = { repository ->
            activeId = repository.add("아침", 8, 0, setOf(DayOfWeek.MONDAY)).id
            disabledId = repository.add("직접 끔", 9, 0, setOf(DayOfWeek.MONDAY)).id
            repository.setEnabled(disabledId, false)
        }) {
            finishActions()
            assertTrue(pendingIds.value.isEmpty())

            // User revokes permission in background and returns to the app.
            access = false
            active.clear()
            onResume()
            finishActions()

            assertEquals(listOf(activeId), pendingIds.value.toList())
            assertEquals(
                ScheduleFailureReason.PERMISSION_DENIED,
                checkNotNull(db.bells().find(activeId)).failureReason
            )

            // User taps "나중에" and resumes again without granting: modal must not re-open.
            dismissAccess()
            onResume()
            finishActions()
            assertTrue(pendingIds.value.isEmpty())

            // User manually grants permission in Settings and returns to the app: activeId recovers.
            access = true
            onResume()
            finishActions()

            assertTrue(pendingIds.value.isEmpty())
            val recovered = checkNotNull(db.bells().find(activeId))
            assertTrue(recovered.isEnabled)
            assertEquals(ScheduleFailureReason.NONE, recovered.failureReason)
            assertEquals(mapOf((activeId to recovered.revision) to recovered.triggerAtMillis), active)
            assertFalse(checkNotNull(db.bells().find(disabledId)).isEnabled)
        }
    }

    @Test
    fun onSettingsResultAfterBackgroundBroadcastAndConsumeDoesNotReenableRetiredOneTimeBell() {
        var access = false
        var currentNow = ZonedDateTime.parse("2026-12-14T07:59:00+09:00[Asia/Seoul]")
        val active = mutableMapOf<Pair<Long, Long>, Long>()
        val alarms = object : AlarmScheduler {
            override fun canSchedule() = access
            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult {
                if (!access) return ScheduleResult.PERMISSION_DENIED
                active[id to revision] = triggerAtMillis
                return ScheduleResult.SCHEDULED
            }

            override fun cancel(id: Long, revision: Long) {
                active.remove(id to revision)
            }
        }
        var repo: BellRepository? = null

        withViewModel(alarms, now = { currentNow }, prepare = { repository ->
            repo = repository
        }) {
            finishActions()
            add("1회 종소리", 8, 0, emptySet())
            finishActions()
            val id = pendingIds.value.single()

            // While user is in Settings, permission is granted and background receiver recovers the bell,
            // then the one-time bell plays and retires before the user returns to MainActivity.
            access = true
            val r = checkNotNull(repo)
            assertTrue(r.reconcile(rearmInDeliveryWindow = true).blockedIds.isEmpty())
            val armed = checkNotNull(db.bells().find(id))
            assertTrue(armed.isEnabled)
            assertEquals(
                ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]").toInstant().toEpochMilli(),
                armed.triggerAtMillis
            )

            currentNow = currentNow.plusMinutes(1)
            active.remove(id to armed.revision)
            assertTrue(r.consume(id, armed.revision))
            val retired = checkNotNull(db.bells().find(id))
            assertFalse(retired.isEnabled)
            assertEquals(ScheduleFailureReason.NONE, retired.failureReason)
            assertNull(retired.triggerAtMillis)
            assertTrue(active.isEmpty())

            onSettingsResult()
            finishActions()

            assertTrue(pendingIds.value.isEmpty())
            val afterReturn = checkNotNull(db.bells().find(id))
            assertFalse(afterReturn.isEnabled)
            assertEquals(ScheduleFailureReason.NONE, afterReturn.failureReason)
            assertTrue(active.isEmpty())
        }
    }

    @Test
    fun onResumeRearmsActiveBellInDeliveryWindowAfterBackgroundRevocationAndGrant() {
        var access = true
        var currentNow = ZonedDateTime.parse("2026-12-14T07:59:00+09:00[Asia/Seoul]")
        val active = mutableMapOf<Pair<Long, Long>, Long>()
        val alarms = object : AlarmScheduler {
            override fun canSchedule() = access
            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult {
                if (!access) return ScheduleResult.PERMISSION_DENIED
                active[id to revision] = triggerAtMillis
                return ScheduleResult.SCHEDULED
            }

            override fun cancel(id: Long, revision: Long) {
                active.remove(id to revision)
            }
        }
        var activeId = 0L
        var activeRevision = 0L
        var disabledId = 0L
        var repo: BellRepository? = null
        val expectedTrigger = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
            .toInstant().toEpochMilli()

        withViewModel(alarms, now = { currentNow }, prepare = { repository ->
            repo = repository
            activeId = repository.add("정각 1회", 8, 0, emptySet()).id
            activeRevision = checkNotNull(db.bells().find(activeId)).revision
            disabledId = repository.add("직접 끔", 8, 0, emptySet()).id
            repository.setEnabled(disabledId, false)
        }) {
            finishActions()

            // Revoke permission in background (OS clears AlarmManager entries while DB stays enabled),
            // then restore permission inside the 60s delivery window and resume before JobService runs.
            access = false
            active.clear()
            currentNow = ZonedDateTime.parse("2026-12-14T08:00:15+09:00[Asia/Seoul]")
            access = true

            onResume()
            finishActions()

            assertTrue(pendingIds.value.isEmpty())
            assertEquals(mapOf((activeId to activeRevision) to expectedTrigger), active)
            assertFalse(checkNotNull(db.bells().find(disabledId)).isEnabled)

            // Once consumed, another onResume() must not resurrect the retired one-time bell.
            val r = checkNotNull(repo)
            active.remove(activeId to activeRevision)
            assertTrue(r.consume(activeId, activeRevision))
            onResume()
            finishActions()

            assertFalse(checkNotNull(db.bells().find(activeId)).isEnabled)
            assertTrue(active.isEmpty())
        }
    }

    private class ControllablePreviewAudioPlayer(
        private val onPlay: suspend (BellPlaybackSpec, () -> Unit) -> BellAudioPlayResult
    ) : BellAudioPlayer {
        val playedSpecs = CopyOnWriteArrayList<BellPlaybackSpec>()
        val cancelledCount = AtomicInteger(0)

        override suspend fun play(
            spec: BellPlaybackSpec,
            onReadyToStart: suspend () -> Boolean,
            canStartNow: () -> Boolean,
            onStarted: () -> Unit
        ): BellAudioPlayResult {
            playedSpecs += spec
            if (!onReadyToStart() || !canStartNow()) return BellAudioPlayResult.SKIPPED_BEFORE_START
            return try {
                onPlay(spec, onStarted)
            } catch (cancelled: CancellationException) {
                cancelledCount.incrementAndGet()
                throw cancelled
            }
        }
    }

    private fun withAudioViewModel(
        probeResult: () -> AudioProbeResult = { AudioProbeResult.Valid(12_000L, "audio/mpeg") },
        previewPlayer: BellAudioPlayer = ControllablePreviewAudioPlayer { _, onStarted ->
            onStarted()
            BellAudioPlayResult.PLAYED
        },
        coordinator: PlaybackCoordinator = PlaybackCoordinator(),
        uriOpener: AudioUriOpener? = null,
        resolveDisplayName: suspend (Uri) -> String = { uri -> queryAudioDisplayName(app, uri) },
        test: suspend BellViewModel.(AudioAssetRepository, AudioFileStore, PlaybackCoordinator) -> Unit
    ) = runBlocking {
        val storageRoot = File(app.cacheDir, "bell-vm-audio-test-${UUID.randomUUID()}").apply { mkdirs() }
        val alwaysAllowed = object : AlarmScheduler {
            override fun canSchedule() = true
            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long) = ScheduleResult.SCHEDULED
            override fun cancel(id: Long, revision: Long) = Unit
        }
        try {
            withTimeout(15_000) {
                withContext(Dispatchers.Main) {
                    val lock = Mutex()
                    val fileStore = AudioFileStore(File(storageRoot, AUDIO_ASSETS_DIRECTORY))
                    val audioRepo = AudioAssetRepository(
                        audioAssetDao = db.audioAssets(),
                        bellDao = db.bells(),
                        transactionRunner = RoomDatabaseTransactionRunner(db),
                        fileStore = fileStore,
                        metadataProbe = object : AudioMetadataProbe {
                            override suspend fun probe(file: File): AudioProbeResult = probeResult()
                        },
                        uriOpener = uriOpener,
                        bellMutationLock = lock
                    )
                    val bellRepo = BellRepository(
                        dao = db.bells(),
                        alarms = alwaysAllowed,
                        monotonicNowMillis = { System.nanoTime() / 1_000_000L },
                        changes = lock,
                        now = { ZonedDateTime.now() }
                    )
                    val model = BellViewModel(
                        application = app,
                        state = SavedStateHandle(),
                        repository = bellRepo,
                        audioAssetsRepository = audioRepo,
                        createPreviewPlayer = { scope -> AudioPreviewPlayer(previewPlayer, coordinator, scope) },
                        resolveDisplayName = resolveDisplayName
                    )
                    try {
                        model.finishActions()
                        model.test(audioRepo, fileStore, coordinator)
                    } finally {
                        model.stopPreview()
                        model.viewModelScope.cancel()
                    }
                }
            }
        } finally {
            db.close()
            storageRoot.deleteRecursively()
        }
    }

    @Test
    fun audioImportCommitCancelEditAndFailureCleanupWorkEndToEnd() {
        var currentProbe: AudioProbeResult = AudioProbeResult.Valid(durationMillis = 15_000L, mimeType = "audio/mpeg")
        withAudioViewModel(probeResult = { currentProbe }) { audioRepo, fileStore, _ ->
            // 1. Stage import then cancel: temp file must be cleaned up and DB must stay empty.
            importAudioSource("취소될 음원") { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) }
            finishActions()
            val cancelledSession = checkNotNull(audioUiState.value.editorSession)
            assertTrue(cancelledSession.isNewImport)
            assertEquals("취소될 음원", cancelledSession.initialName)
            assertEquals(15_000L, cancelledSession.originalDurationMillis)
            assertEquals(0L, cancelledSession.initialStartOffsetMillis)
            assertEquals(5_000L, cancelledSession.initialPlaybackDurationMillis)
            assertEquals(1, fileStore.listStoredFiles().size)
            assertTrue(audioRepo.getAll().isEmpty())

            cancelAudioEditor()
            finishActions()
            assertNull(audioUiState.value.editorSession)
            assertTrue(fileStore.listStoredFiles().isEmpty())
            assertTrue(audioRepo.getAll().isEmpty())

            // 2. Stage import for bell assignment then save with edited name & 0.1s clip.
            importAudioSource("예비령", assignToBellOnSave = true) { ByteArrayInputStream(byteArrayOf(5, 6, 7, 8)) }
            finishActions()
            assertNotNull(audioUiState.value.editorSession)

            saveAudioEditor(name = "1교시 예비령", startOffsetMillis = 1_200L, playbackDurationMillis = 8_500L)
            finishActions()
            assertNull(audioUiState.value.editorSession)

            val saved = audioRepo.getAll().single()
            assertEquals("1교시 예비령", saved.name)
            assertEquals(1_200L, saved.startOffsetMillis)
            assertEquals(8_500L, saved.playbackDurationMillis)
            assertTrue(audioRepo.resolveReadableFile(saved) is AudioFileAvailability.Readable)
            val selectionEvent = checkNotNull(audioUiState.value.pendingBellAudioSelection)
            assertEquals(saved.id, selectionEvent.assetId)
            consumePendingBellAudioSelection(selectionEvent.eventId)
            assertNull(audioUiState.value.pendingBellAudioSelection)

            // 3. Re-edit existing asset and verify updated name & clip persist.
            openAudioEditor(saved)
            finishActions()
            val editSession = checkNotNull(audioUiState.value.editorSession)
            assertFalse(editSession.isNewImport)
            assertEquals(saved.id, editSession.assetId)

            saveAudioEditor(name = "1교시 본령", startOffsetMillis = 2_000L, playbackDurationMillis = 5_000L)
            finishActions()
            assertNull(audioUiState.value.editorSession)
            val updated = checkNotNull(audioRepo.find(saved.id))
            assertEquals("1교시 본령", updated.name)
            assertEquals(2_000L, updated.startOffsetMillis)
            assertEquals(5_000L, updated.playbackDurationMillis)

            // 4. Failed import reports exact unsupported-format Korean error and leaves no extra temp files.
            currentProbe = AudioProbeResult.UnsupportedFormat
            importAudioSource("지원불가") { ByteArrayInputStream(byteArrayOf(9, 9, 9)) }
            finishActions()
            assertNull(audioUiState.value.editorSession)
            assertEquals(AudioAssetError.UnsupportedFormat.toKoreanMessage(), audioUiState.value.errorMessage)
            assertEquals(1, fileStore.listStoredFiles().size)
        }
    }

    @Test
    fun onAudioDocumentSelectedResolvesDisplayNameOffMainThreadAndCancelDuringSaveIsIgnored() {
        var resolvedOffMainThread = false
        val fakeUri = Uri.parse("content://com.mksdr.tajonggak.test/document/42")
        withAudioViewModel(
            uriOpener = AudioUriOpener { ByteArrayInputStream(byteArrayOf(10, 20, 30, 40)) },
            resolveDisplayName = { uri ->
                resolvedOffMainThread = Looper.myLooper() != Looper.getMainLooper()
                assertEquals(fakeUri, uri)
                "SAF 비동기 음원"
            }
        ) { audioRepo, _, _ ->
            assertTrue(beginAudioPickerRequest(assignToBellOnSave = true))
            onAudioDocumentSelected(fakeUri)
            // Loading state activates immediately while display-name resolution runs on IO.
            assertTrue(audioUiState.value.isImporting)
            finishActions()

            assertTrue("Expected display name resolution to run off the main thread", resolvedOffMainThread)
            val stagedSession = checkNotNull(audioUiState.value.editorSession)
            assertEquals("SAF 비동기 음원", stagedSession.initialName)
            val stagedImport = checkNotNull(stagedSession.stagedImport)

            // Start saving, then immediately invoke cancelAudioEditor() while save is in-flight.
            saveAudioEditor(name = "저장 중 보호 음원", startOffsetMillis = 0L, playbackDurationMillis = 5_000L)
            assertTrue(audioUiState.value.isSaving)
            cancelAudioEditor()

            // In-flight save must not be cleared or discarded by cancel.
            assertTrue(audioUiState.value.isSaving)
            assertNotNull(audioUiState.value.editorSession)
            assertFalse(stagedImport.session.closed)

            finishActions()

            assertFalse(audioUiState.value.isSaving)
            assertNull(audioUiState.value.editorSession)
            val saved = audioRepo.getAll().single()
            assertEquals("저장 중 보호 음원", saved.name)
            assertTrue(audioRepo.resolveReadableFile(saved) is AudioFileAvailability.Readable)
        }
    }

    @Test
    fun deletingReferencedAudioAssetRevertsBellsToSystemDefaultAndPreservesVolumes() = withAudioViewModel { audioRepo, fileStore, _ ->
        val firstAsset = (audioRepo.import("1교시 종") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
            as AudioAssetResult.Success).value
        val secondAsset = (audioRepo.import("점심 종") { ByteArrayInputStream(byteArrayOf(4, 5, 6)) }
            as AudioAssetResult.Success).value

        add("1교시", 8, 40, setOf(DayOfWeek.MONDAY), audioAssetId = firstAsset.id, volume = 75)
        add("2교시 무음", 9, 40, emptySet(), audioAssetId = firstAsset.id, volume = 0)
        add("점심", 12, 30, emptySet(), audioAssetId = secondAsset.id, volume = 60)
        finishActions()

        val savedBells = bells.first()
        val bell1 = savedBells.first { it.name == "1교시" }
        val bell2 = savedBells.first { it.name == "2교시 무음" }
        val lunchBell = savedBells.first { it.name == "점심" }
        assertEquals(firstAsset.id, bell1.audioAssetId)
        assertEquals(75, bell1.volume)
        assertEquals(firstAsset.id, bell2.audioAssetId)
        assertEquals(0, bell2.volume)

        deleteAudioAsset(firstAsset.id)
        finishActions()

        assertNull(audioRepo.find(firstAsset.id))
        assertEquals(1, fileStore.listStoredFiles().size)
        val deletedEvent = checkNotNull(audioUiState.value.deletedAudioAssetEvent)
        assertEquals(firstAsset.id, deletedEvent.assetId)
        consumeDeletedAudioAssetEvent(deletedEvent.eventId)
        assertNull(audioUiState.value.deletedAudioAssetEvent)

        val reloadedBell1 = checkNotNull(db.bells().find(bell1.id))
        val reloadedBell2 = checkNotNull(db.bells().find(bell2.id))
        val reloadedLunch = checkNotNull(db.bells().find(lunchBell.id))
        assertNull(reloadedBell1.audioAssetId)
        assertEquals(75, reloadedBell1.volume)
        assertTrue(reloadedBell1.isEnabled)
        assertNull(reloadedBell2.audioAssetId)
        assertEquals(0, reloadedBell2.volume)
        assertEquals(secondAsset.id, reloadedLunch.audioAssetId)
        assertEquals(60, reloadedLunch.volume)
    }

    @Test
    fun bellAudioAndVolumeIncludingZeroMutePersistAcrossUpdateAndRevertToSystemDefault() = withAudioViewModel { audioRepo, _, _ ->
        val asset = (audioRepo.import("커스텀 종") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
            as AudioAssetResult.Success).value

        add("자습 종", 19, 0, setOf(DayOfWeek.WEDNESDAY), audioAssetId = asset.id, volume = 0)
        finishActions()
        val bellId = bells.first().single().id

        val initial = checkNotNull(db.bells().find(bellId))
        assertEquals(asset.id, initial.audioAssetId)
        assertEquals(0, initial.volume)

        // Legacy 5-arg update keeps custom audio and 0% volume intact.
        update(bellId, "야간 자습", 19, 10, setOf(DayOfWeek.THURSDAY))
        finishActions()
        val afterLegacyUpdate = checkNotNull(db.bells().find(bellId))
        assertEquals("야간 자습", afterLegacyUpdate.name)
        assertEquals(asset.id, afterLegacyUpdate.audioAssetId)
        assertEquals(0, afterLegacyUpdate.volume)

        // Full 7-arg update changes volume and reverts back to system default (null).
        update(bellId, "야간 자습", 19, 10, setOf(DayOfWeek.THURSDAY), audioAssetId = null, volume = 45)
        finishActions()
        val afterFullUpdate = checkNotNull(db.bells().find(bellId))
        assertNull(afterFullUpdate.audioAssetId)
        assertEquals(45, afterFullUpdate.volume)
    }

    @Test
    fun previewStopsOnLeaveDetectsMissingFilesWithoutFallbackAndRespectsScheduledPriority() {
        val holdFirst = CompletableDeferred<Unit>()
        val firstStarted = CompletableDeferred<Unit>()
        val holdSecond = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        var playIndex = 0
        val player = ControllablePreviewAudioPlayer { _, onStarted ->
            val current = playIndex++
            onStarted()
            if (current == 0) {
                firstStarted.complete(Unit)
                holdFirst.await()
            } else {
                secondStarted.complete(Unit)
                holdSecond.await()
            }
            BellAudioPlayResult.PLAYED
        }

        withAudioViewModel(previewPlayer = player) { audioRepo, _, coordinator ->
            val assetA = (audioRepo.import("음원 A") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
                as AudioAssetResult.Success).value
            val assetB = (audioRepo.import("음원 B") { ByteArrayInputStream(byteArrayOf(4, 5, 6)) }
                as AudioAssetResult.Success).value

            // Start preview on A -> PLAYING.
            startPreviewAsset(assetA.id)
            withTimeout(5_000) { firstStarted.await() }
            val stateA = previewUiState.first { it.isActiveForAsset(assetA.id) }
            assertEquals(AudioPreviewState.PLAYING, stateA.state)

            // Start preview on B -> cancels A and switches to B (single active preview).
            startPreviewAsset(assetB.id)
            withTimeout(5_000) { secondStarted.await() }
            val stateB = previewUiState.first { it.isActiveForAsset(assetB.id) }
            assertEquals(AudioPreviewState.PLAYING, stateB.state)
            assertEquals(1, player.cancelledCount.get())

            // Leaving screen calls stopPreview() -> immediately returns to IDLE and cancels player.
            stopPreview()
            val idle = previewUiState.first { it.state == AudioPreviewState.IDLE && !it.isActive }
            assertNull(idle.target)
            assertEquals(2, player.cancelledCount.get())

            // Delete physical file for assetA -> Missing detected and preview fails without fallback.
            val readableA = audioRepo.resolveReadableFile(assetA) as AudioFileAvailability.Readable
            assertTrue(readableA.file.delete())
            refreshAudioFileAvailability()
            finishActions()
            assertTrue(assetA.id in missingAudioAssetIds.value)
            assertEquals(AudioFileAvailability.Missing, unavailableAudioAssets.value[assetA.id])

            val playedCountBeforeMissing = player.playedSpecs.size
            startPreviewAsset(assetA.id)
            finishActions()
            val missingPreview = previewUiState.first { it.errorMessage != null }
            assertEquals(
                AudioFileAvailability.Missing.toPreviewErrorMessage(),
                missingPreview.displayErrorMessage
            )
            assertEquals(playedCountBeforeMissing, player.playedSpecs.size)
            assertTrue(player.playedSpecs.all { it.customFallback == BellAudioFallback.NONE })

            // Truncate assetB to 0 bytes -> UnreadableOrCorrupted (distinct from Missing!).
            val readableB = audioRepo.resolveReadableFile(assetB) as AudioFileAvailability.Readable
            readableB.file.writeBytes(ByteArray(0))
            refreshAudioFileAvailability()
            finishActions()
            assertFalse(assetB.id in missingAudioAssetIds.value)
            assertEquals(AudioFileAvailability.UnreadableOrCorrupted, unavailableAudioAssets.value[assetB.id])

            startPreviewAsset(assetB.id)
            finishActions()
            val corruptedPreview = previewUiState.first {
                it.errorMessage == AudioFileAvailability.UnreadableOrCorrupted.toPreviewErrorMessage()
            }
            assertEquals(
                AudioFileAvailability.UnreadableOrCorrupted.toPreviewErrorMessage(),
                corruptedPreview.displayErrorMessage
            )
            assertFalse(assetB.id in missingAudioAssetIds.value)
            assertEquals(playedCountBeforeMissing, player.playedSpecs.size)

            // Restore readable bytes on assetB for scheduled-playback preemption check.
            readableB.file.writeBytes(byteArrayOf(4, 5, 6))
            refreshAudioFileAvailability()
            finishActions()
            assertNull(unavailableAudioAssets.value[assetB.id])

            // Scheduled playback blocks preview until finished.
            val scheduledEntered = CompletableDeferred<Unit>()
            val finishScheduled = CompletableDeferred<Unit>()
            val scheduledJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                coordinator.playScheduled {
                    scheduledEntered.complete(Unit)
                    finishScheduled.await()
                }
            }
            try {
                withTimeout(5_000) { scheduledEntered.await() }
                startPreviewAsset(assetB.id)
                val blocked = previewUiState.first {
                    it.state == AudioPreviewState.BLOCKED_BY_SCHEDULED_PLAYBACK
                }
                assertNotNull(blocked.displayErrorMessage)
                finishScheduled.complete(Unit)
                scheduledJob.join()
                previewUiState.first { it.state == AudioPreviewState.IDLE }
            } finally {
                finishScheduled.complete(Unit)
                scheduledJob.cancel()
            }
        }
    }
}
