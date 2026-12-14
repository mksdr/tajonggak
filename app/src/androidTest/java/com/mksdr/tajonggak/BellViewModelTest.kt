package com.mksdr.tajonggak

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.DayOfWeek
import java.time.ZonedDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        test: suspend BellViewModel.() -> Unit
    ) = runBlocking {
        try {
            withTimeout(15_000) {
                withContext(Dispatchers.Main) {
                    val repository = BellRepository(db.bells(), alarms, now)
                    prepare(repository)
                    val model = BellViewModel(app, SavedStateHandle(), repository)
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
}
