package com.mksdr.tajonggak

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
}
