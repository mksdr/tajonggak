package com.mksdr.tajonggak

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.DayOfWeek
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

        override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): Boolean {
            // Pause the IO worker until the next UI action has been submitted.
            attempted.complete(id)
            check(release.await(10, TimeUnit.SECONDS))
            return false
        }
    }

    private fun withViewModel(
        alarms: AlarmScheduler = denied,
        prepare: suspend (BellRepository) -> Unit = {},
        test: suspend BellViewModel.() -> Unit
    ) = runBlocking {
        try {
            withTimeout(15_000) {
                withContext(Dispatchers.Main) {
                    val repository = BellRepository(db.bells(), alarms)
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
            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long) = access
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
            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): Boolean {
                if (!access) return false
                active[id to revision] = triggerAtMillis
                return true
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
    fun editDisabledBellWhenPermissionRevokedDoesNotPromptOrEnable() {
        var access = true
        val active = mutableMapOf<Pair<Long, Long>, Long>()
        val alarms = object : AlarmScheduler {
            override fun canSchedule() = access
            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): Boolean {
                if (!access) return false
                active[id to revision] = triggerAtMillis
                return true
            }

            override fun cancel(id: Long, revision: Long) {
                active.remove(id to revision)
            }
        }
        var disabledId = 0L

        withViewModel(alarms, prepare = { repository ->
            disabledId = repository.add("아침", 8, 0, setOf(DayOfWeek.MONDAY)).id
            repository.setEnabled(disabledId, false)
        }) {
            finishActions()
            access = false

            update(disabledId, "오후", 15, 0, setOf(DayOfWeek.WEDNESDAY))
            finishActions()

            assertTrue(pendingIds.value.isEmpty())
            assertTrue(active.isEmpty())
            val editedDisabled = checkNotNull(db.bells().find(disabledId))
            assertEquals("오후", editedDisabled.name)
            assertEquals(15, editedDisabled.hour)
            assertEquals(0, editedDisabled.minute)
            assertEquals(setOf(DayOfWeek.WEDNESDAY).toDaysMask(), editedDisabled.daysMask)
            assertFalse(editedDisabled.isEnabled)
            assertFalse(editedDisabled.scheduleFailed)

            add("실패", 7, 0, emptySet())
            finishActions()
            val failedId = pendingIds.value.single()
            dismissAccess()

            update(failedId, "수정된 실패", 10, 30, setOf(DayOfWeek.FRIDAY))
            finishActions()

            assertTrue(pendingIds.value.isEmpty())
            val editedFailed = checkNotNull(db.bells().find(failedId))
            assertEquals("수정된 실패", editedFailed.name)
            assertEquals(10, editedFailed.hour)
            assertEquals(30, editedFailed.minute)
            assertEquals(setOf(DayOfWeek.FRIDAY).toDaysMask(), editedFailed.daysMask)
            assertFalse(editedFailed.isEnabled)
            assertTrue(editedFailed.scheduleFailed)

            access = true
            onSettingsResult()
            finishActions()

            assertFalse(checkNotNull(db.bells().find(disabledId)).isEnabled)
            assertFalse(checkNotNull(db.bells().find(failedId)).isEnabled)
            assertTrue(active.isEmpty())
        }
    }

    @Test
    fun deleteWhileEditingDeniedBellDoesNotLeavePermissionDialogOpen() {
        var access = true
        var pauseOnSchedule = false
        val alarms = object : AlarmScheduler {
            override fun canSchedule() = access
            override fun cancel(id: Long, revision: Long) = Unit

            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): Boolean {
                if (pauseOnSchedule) {
                    attempted.complete(id)
                    check(release.await(10, TimeUnit.SECONDS))
                }
                return access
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

            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): Boolean {
                if (pauseOnSchedule) {
                    attempted.complete(id)
                    check(release.await(10, TimeUnit.SECONDS))
                }
                return access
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
            override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): Boolean {
                if (!accept) return false
                active[id to revision] = triggerAtMillis
                return true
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
            assertNull(row.triggerAtMillis)
        }
    }
}
