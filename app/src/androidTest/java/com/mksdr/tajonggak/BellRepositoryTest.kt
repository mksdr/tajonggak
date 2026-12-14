package com.mksdr.tajonggak

import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import androidx.core.net.toUri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BellRepositoryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = "test-${UUID.randomUUID()}.db"
    private val alarms = TestAlarms()
    private var now = ZonedDateTime.parse("2026-12-14T07:59:00+09:00[Asia/Seoul]")
    private lateinit var db: BellDatabase
    private lateinit var repository: BellRepository

    @Before
    fun open() {
        db = Room.databaseBuilder(context, BellDatabase::class.java, file).build()
        repository = BellRepository(db.bells(), alarms) { now }
    }

    private fun reopen() {
        db.close()
        open()
    }

    @After
    fun close() {
        db.close()
        context.deleteDatabase(file)
    }

    @Test
    fun flowReflectsSortedInsertsEditsAndDeletion() = runBlocking {
        val stream = repository.bells.produceIn(this)
        try {
            withTimeout(10_000) {
                assertTrue(stream.receive().isEmpty())
                val late = repository.add(" 오후 ", 15, 30, emptySet())
                val early = repository.add("아침", 8, 0, emptySet())
                // An insert can be observed before its scheduled occurrence is stored.
                var rows = stream.receive()
                while (rows.size < 2 || rows.any { !it.isEnabled }) rows = stream.receive()
                assertEquals(listOf(early, late), rows)
                repository.update(late.id, "새벽", 5, 10, setOf(DayOfWeek.SUNDAY))
                val edited = late.copy(
                    name = "새벽", hour = 5, minute = 10, selectedDays = setOf(DayOfWeek.SUNDAY)
                )
                assertEquals(listOf(edited, early), stream.receive())
                repository.delete(early.id)
                assertEquals(listOf(edited), stream.receive())
            }
        } finally {
            stream.cancel()
        }
    }

    @Test
    fun fileReopenPreservesAllFieldsAndDisabledState() = runBlocking {
        val days = setOf(DayOfWeek.WEDNESDAY, DayOfWeek.SUNDAY)
        val id = repository.add("종소리", 6, 0, emptySet()).id
        repository.update(id, "점심", 12, 45, days)
        repository.setEnabled(id, false)
        reopen()
        assertEquals(BellItem(id, "점심", 12, 45, days, false), repository.bells.first().single())
        repository.setEnabled(id, true)
        reopen()
        assertEquals(BellItem(id, "점심", 12, 45, days, true), repository.bells.first().single())
        repository.delete(id)
        reopen()
        assertTrue(repository.bells.first().isEmpty())
    }

    @Test
    fun disabledDeletedAndSupersededDeliveriesAreIgnored() = runBlocking {
        val id = repository.add("반복", 8, 0, setOf(DayOfWeek.MONDAY)).id
        val first = alarms.active.keys.single().second
        repository.setEnabled(id, false)
        reopen()
        assertFalse(repository.consume(id, first))
        repository.setEnabled(id, true)
        val second = alarms.active.keys.single().second
        assertFalse(repository.consume(id, first))
        repository.update(id, "수정", 9, 0, emptySet())
        assertFalse(repository.consume(id, second))
        val latest = alarms.active.keys.single().second
        repository.delete(id)
        reopen()
        assertFalse(repository.consume(id, latest))
        assertNull(db.bells().find(id))
        assertTrue(alarms.active.isEmpty())
    }

    @Test
    fun rejectedStartRetriesTheSameOneTimeDeliveryWithoutConsumingIt() = runBlocking {
        val id = repository.add("한 번", 8, 0, emptySet()).id
        val initial = checkNotNull(db.bells().find(id))
        val incoming = Intent().setData("bell://${context.packageName}/$id/${initial.revision}".toUri())
        val requests = mutableListOf<Intent>()
        val serviceContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? {
                requests += service
                if (requests.size == 1) throw IllegalStateException("Temporarily unavailable")
                return service.component
            }
        }
        now = now.plusMinutes(1)
        val receivedAtMillis = now.toInstant().toEpochMilli()
        BellReceiver().handOff(serviceContext, incoming, repository, receivedAtMillis)
        assertEquals(2, requests.size)
        requests.forEach {
            assertEquals(BellPlaybackService::class.java.name, it.component?.className)
            assertEquals(incoming.data, it.data)
            assertEquals(receivedAtMillis, it.getLongExtra(BELL_RECEIVED_AT_MILLIS, 0L))
        }
        reopen()
        assertEquals(initial, db.bells().find(id))
        val delivery = checkNotNull(requests.last().deliveryFor(context.packageName))
        assertTrue(repository.consume(delivery.id, delivery.revision))
        assertFalse(repository.consume(delivery.id, delivery.revision))
    }

    @Test
    fun queuedRepeatDoesNotAdvanceBeforeServiceAcceptanceAndCanBeCancelled() = runBlocking {
        val id = repository.add("월요일", 8, 0, setOf(DayOfWeek.MONDAY)).id
        val initial = checkNotNull(db.bells().find(id))
        val incoming = Intent().setData("bell://${context.packageName}/$id/${initial.revision}".toUri())
        val requests = mutableListOf<Intent>()
        val serviceContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? {
                requests += service
                return service.component
            }
        }
        now = now.plusMinutes(1)
        val receivedAtMillis = now.toInstant().toEpochMilli()
        val receiver = BellReceiver()
        receiver.handOff(serviceContext, incoming, repository, receivedAtMillis)
        assertEquals(initial, db.bells().find(id))
        val delivery = checkNotNull(requests.single().deliveryFor(context.packageName))
        repository.withQueuedDelivery(delivery) {
            repository.setEnabled(id, false)
            assertFalse(repository.consume(delivery.id, delivery.revision, receivedAtMillis))
        }
        receiver.handOff(serviceContext, incoming, repository, receivedAtMillis)
        assertEquals(1, requests.size)
        assertTrue(alarms.active.isEmpty())
    }

    @Test
    fun timelyDeliveryRemainsPlayableAfterWaitingPastTheDeliveryWindow() = runBlocking {
        val id = repository.add("대기 중", 8, 0, emptySet()).id
        val revision = alarms.active.keys.single().second
        val delivery = BellDelivery(id, revision)
        now = now.plusMinutes(1)
        val receivedAtMillis = now.toInstant().toEpochMilli()

        repository.withQueuedDelivery(delivery) {
            now = now.plusSeconds(61)
            repository.reconcile()
            assertTrue(repository.isCurrent(id, revision))
            assertTrue(repository.consume(id, revision, receivedAtMillis))
            assertFalse(repository.consume(id, revision, receivedAtMillis))
        }
        assertTrue(alarms.active.isEmpty())
    }

    @Test
    fun permissionReconciliationPreservesQueuedDeliveryWhenNextScheduleFails() = runBlocking {
        val queued = repository.add("재생 대기 중", 8, 0, setOf(DayOfWeek.MONDAY))
        val future = repository.add("다음 알람", 8, 15, emptySet())
        val revision = alarms.active.keys.single { it.first == queued.id }.second
        now = now.plusMinutes(1)
        val receivedAtMillis = now.toInstant().toEpochMilli()

        repository.withQueuedDelivery(BellDelivery(queued.id, revision)) {
            alarms.permission = false
            assertEquals(listOf(future.id), repository.reconcile())
            assertTrue(repository.consume(queued.id, revision, receivedAtMillis))
            assertFalse(repository.consume(queued.id, revision, receivedAtMillis))
        }

        assertEquals(
            queued.copy(isEnabled = false, scheduleFailed = true),
            db.bells().find(queued.id)?.toItem()
        )
        assertTrue(alarms.active.isEmpty())
    }

    @Test
    fun oneTimeDeliveryAfterReopenIsConsumedOnlyOnce() = runBlocking {
        val id = repository.add("한 번", 8, 0, emptySet()).id
        val revision = alarms.active.keys.single().second
        reopen()
        now = now.plusMinutes(1)
        val results = List(2) { async { repository.consume(id, revision) } }.awaitAll()
        assertEquals(1, results.count { it })
        assertTrue(alarms.active.isEmpty())
        reopen()
        assertFalse(repository.bells.first().single().isEnabled)
    }

    @Test
    fun redeliveredOneTimeBellExpiresAtOneMinuteWithoutPlaying() = runBlocking {
        val id = repository.add("한 번", 8, 0, emptySet()).id
        val revision = alarms.active.keys.single().second
        now = now.plusMinutes(1)
        assertTrue(repository.isCurrent(id, revision))
        // Simulate process death after the service was asked to play but before it consumed.
        reopen()
        now = now.plusMinutes(1)
        assertFalse(repository.consume(id, revision))
        assertFalse(checkNotNull(db.bells().find(id)).isEnabled)
        assertTrue(alarms.active.isEmpty())
    }

    @Test
    fun staleRepeatAfterRestartSchedulesNextOccurrenceWithoutPlaying() = runBlocking {
        val id = repository.add("매주", 8, 0, setOf(DayOfWeek.MONDAY)).id
        val revision = alarms.active.keys.single().second
        val trigger = now.plusMinutes(1)
        reopen()
        now = trigger.plusHours(2)
        assertFalse(repository.consume(id, revision))
        val next = checkNotNull(db.bells().find(id))
        assertTrue(next.isEnabled)
        assertTrue(next.revision > revision)
        assertEquals(trigger.plusWeeks(1).toInstant().toEpochMilli(), next.triggerAtMillis)
        assertEquals(mapOf((id to next.revision) to next.triggerAtMillis), alarms.active)
        assertFalse(repository.consume(id, revision))
    }

    @Test
    fun earlyDeliveryRearmsSameOccurrenceAndPromptRedeliveryPlaysOnce() = runBlocking {
        val id = repository.add("정각", 8, 0, emptySet()).id
        val original = checkNotNull(db.bells().find(id))
        val revision = original.revision
        val trigger = now.plusMinutes(1)
        now = trigger.minusNanos(1_000_000)
        // AlarmManager has removed the one-shot alarm by the time the service receives it.
        alarms.active.remove(id to revision)
        assertFalse(repository.consume(id, revision))
        assertEquals(mapOf((id to revision) to trigger.toInstant().toEpochMilli()), alarms.active)
        assertEquals(original, db.bells().find(id))
        reopen()
        now = trigger.plusSeconds(60).minusNanos(1_000_000)
        assertTrue(repository.consume(id, revision))
        assertFalse(repository.consume(id, revision))
        assertTrue(alarms.active.isEmpty())
    }

    @Test
    fun earlyRepeatRestoresSavedTriggerEvenIfTheClockMovedBack() = runBlocking {
        val id = repository.add("매일", 8, 0, DayOfWeek.values().toSet()).id
        val revision = alarms.active.keys.single().second
        val trigger = now.plusMinutes(1)
        alarms.active.remove(id to revision)
        now = now.minusDays(1)
        assertFalse(repository.consume(id, revision))
        assertEquals(mapOf((id to revision) to trigger.toInstant().toEpochMilli()), alarms.active)
        now = trigger
        assertTrue(repository.consume(id, revision))
        assertEquals(trigger.plusDays(1).toInstant().toEpochMilli(), alarms.active.values.single())
    }

    @Test
    fun failedEarlyRearmPreservesSettingsAndRecordsFailure() = runBlocking {
        val bell = repository.add("아침", 8, 0, setOf(DayOfWeek.MONDAY))
        val revision = alarms.active.keys.single().second
        alarms.active.remove(bell.id to revision)
        alarms.accept = false
        assertFalse(repository.consume(bell.id, revision))
        reopen()
        assertEquals(bell.copy(isEnabled = false, scheduleFailed = true), repository.bells.first().single())
        assertNull(db.bells().find(bell.id)?.triggerAtMillis)
        assertTrue(alarms.active.isEmpty())
    }

    @Test
    fun repeatAfterReopenSchedulesNextWeekAndRejectsDuplicate() = runBlocking {
        val id = repository.add("월요일", 8, 0, setOf(DayOfWeek.MONDAY)).id
        val revision = alarms.active.keys.single().second
        reopen()
        now = now.plusMinutes(1)
        assertTrue(repository.consume(id, revision))
        assertFalse(repository.consume(id, revision))
        val row = checkNotNull(db.bells().find(id))
        assertTrue(row.isEnabled)
        assertEquals(now.plusWeeks(1).toInstant().toEpochMilli(), row.triggerAtMillis)
        assertEquals(mapOf((id to row.revision) to row.triggerAtMillis), alarms.active)
    }

    @Test
    fun initialAndRepeatFailurePreserveSettingsAndStayOffUntilExplicitRetry() = runBlocking {
        val days = setOf(DayOfWeek.MONDAY)
        alarms.accept = false
        val failed = repository.add("월요일", 8, 0, days)
        assertEquals(BellItem(failed.id, "월요일", 8, 0, days, false, true), failed)
        reopen()
        alarms.accept = true
        repository.reconcile()
        assertEquals(failed, repository.bells.first().single())
        assertTrue(alarms.active.isEmpty())
        val retry = checkNotNull(repository.setEnabled(failed.id, true))
        assertFalse(retry.scheduleFailed)
        alarms.accept = false
        now = now.plusMinutes(1)
        assertTrue(repository.consume(failed.id, alarms.active.keys.single().second))
        reopen()
        assertEquals(failed, repository.bells.first().single())
        assertTrue(alarms.active.isEmpty())
    }

    @Test
    fun interruptedEditRejectsTheOldAlarmAndRecoversTheStoredOccurrence() = runBlocking {
        val id = repository.add("수정 전", 8, 0, emptySet()).id
        val oldRevision = alarms.active.keys.single().second
        alarms.interruptRegistration = true
        try {
            repository.update(id, "수정 후", 9, 15, emptySet())
            error("Expected registration to be interrupted")
        } catch (_: InterruptedRegistration) {
            // The new schedule was accepted, but the old PendingIntent is still active.
        }
        assertEquals(2, alarms.active.size)
        reopen()
        now = now.plusMinutes(1)
        val saved = checkNotNull(db.bells().find(id))
        assertEquals("수정 후", saved.name)
        assertFalse(repository.isCurrent(id, oldRevision))
        assertFalse(repository.consume(id, oldRevision))
        val next = id to saved.revision
        assertEquals(saved.triggerAtMillis, alarms.active.remove(next))
        repository.reconcile()
        assertEquals(saved.triggerAtMillis, alarms.active[next])
    }

    @Test
    fun failedEditKeepsNewSettingsAndInvalidatesPreviousAlarm() = runBlocking {
        val id = repository.add("수정 전", 8, 0, emptySet()).id
        val revision = alarms.active.keys.single().second
        alarms.accept = false
        val result = checkNotNull(repository.update(id, "수정 후", 9, 15, setOf(DayOfWeek.FRIDAY)))
        assertTrue(result.rescheduled)
        assertEquals(BellItem(id, "수정 후", 9, 15, setOf(DayOfWeek.FRIDAY), false, true), result.bell)
        reopen()
        assertFalse(repository.consume(id, revision))
        assertTrue(alarms.active.isEmpty())
        assertEquals(
            BellItem(id, "수정 후", 9, 15, setOf(DayOfWeek.FRIDAY), false, true),
            repository.bells.first().single()
        )
    }

    @Test
    fun editingDisabledBellPreservesDisabledStateAfterReopen() = runBlocking {
        val id = repository.add("수정 전", 8, 0, setOf(DayOfWeek.MONDAY)).id
        repository.setEnabled(id, false)
        alarms.permission = false

        val result = checkNotNull(repository.update(id, " 수정 후 ", 14, 20, setOf(DayOfWeek.WEDNESDAY)))

        val expected = BellItem(id, "수정 후", 14, 20, setOf(DayOfWeek.WEDNESDAY), false, false)
        assertEquals(BellUpdate(expected, rescheduled = false), result)
        assertTrue(alarms.active.isEmpty())
        reopen()
        assertEquals(expected, repository.bells.first().single())
        assertNull(db.bells().find(id)?.triggerAtMillis)
    }

    @Test
    fun reopeningAtTriggerTimeDoesNotInvalidatePendingDelivery() = runBlocking {
        val id = repository.add("정각", 8, 0, emptySet()).id
        val revision = alarms.active.keys.single().second
        reopen()
        now = now.plusMinutes(1).plusSeconds(1)
        repository.reconcile()
        assertTrue(repository.consume(id, revision))
        assertFalse(repository.consume(id, revision))
    }

    @Test
    fun reconciliationRepairsMissingSchedulesAndExpiresPastOneTimeBell() = runBlocking {
        val once = repository.add("한 번", 8, 0, emptySet())
        val weekly = repository.add("매주", 8, 0, setOf(DayOfWeek.MONDAY))
        val expected = alarms.active.toMap()
        alarms.active.clear()
        reopen()
        repository.reconcile()
        assertEquals(expected, alarms.active)
        now = now.plusMinutes(5)
        repository.reconcile()
        assertFalse(checkNotNull(db.bells().find(once.id)).isEnabled)
        assertEquals(weekly.id, alarms.active.keys.single().first)
        assertEquals(now.plusWeeks(1).withMinute(0).toInstant().toEpochMilli(), alarms.active.values.single())
        alarms.permission = false
        repository.reconcile()
        assertTrue(alarms.active.isEmpty())
        assertTrue(checkNotNull(db.bells().find(weekly.id)).scheduleFailed)
    }

    @Test
    fun bootRestoresFutureAndRecentlyDueAlarmsAfterSystemSchedulesAreCleared() = runBlocking {
        val due = repository.add("정각", 8, 0, emptySet())
        val future = repository.add("매주", 8, 15, setOf(DayOfWeek.MONDAY))
        val disabled = repository.add("꺼짐", 8, 30, emptySet())
        repository.setEnabled(disabled.id, false)
        val expected = alarms.active.toMap()
        alarms.active.clear()
        reopen()
        now = now.plusMinutes(1).plusSeconds(1)

        repository.reconcile(afterBoot = true)
        repository.reconcile(afterBoot = true)

        assertEquals(expected, alarms.active)
        val dueRevision = expected.keys.single { it.first == due.id }.second
        assertTrue(repository.consume(due.id, dueRevision))
        assertFalse(repository.consume(due.id, dueRevision))
        assertEquals(future.id, alarms.active.keys.single().first)
    }

    @Test
    fun bootWithoutExactAlarmAccessLeavesPermissionRecoveryToTheScreen() = runBlocking {
        val bell = repository.add("아침", 8, 0, emptySet())
        alarms.active.clear()
        alarms.permission = false
        reopen()

        repository.reconcile(afterBoot = true)

        assertTrue(alarms.active.isEmpty())
        assertEquals(bell, repository.bells.first().single())
        assertEquals(listOf(bell.id), repository.reconcile())
    }

    @Test
    fun failedServiceStartTwiceAdvancesRepeatingBellWithoutInfiniteRetry() = runBlocking {
        val id = repository.add("월요일", 8, 0, setOf(DayOfWeek.MONDAY)).id
        val initial = checkNotNull(db.bells().find(id))
        val incoming = Intent().setData("bell://${context.packageName}/$id/${initial.revision}".toUri())
        val requests = mutableListOf<Intent>()
        val serviceContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? {
                requests += service
                throw IllegalStateException("Background FGS start denied")
            }
        }
        alarms.active.remove(id to initial.revision)
        now = now.plusMinutes(1)
        val receivedAtMillis = now.toInstant().toEpochMilli()

        var failed = false
        try {
            BellReceiver().handOff(serviceContext, incoming, repository, receivedAtMillis)
        } catch (_: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals(2, requests.size)

        reopen()
        val next = checkNotNull(db.bells().find(id))
        assertTrue(next.isEnabled)
        assertFalse(next.scheduleFailed)
        assertTrue(next.revision > initial.revision)
        assertEquals(now.plusWeeks(1).toInstant().toEpochMilli(), next.triggerAtMillis)
        assertEquals(mapOf((id to next.revision) to next.triggerAtMillis), alarms.active)
        assertFalse(repository.isCurrent(id, initial.revision))
        assertFalse(repository.consume(id, initial.revision))

        BellReceiver().handOff(serviceContext, incoming, repository, receivedAtMillis)
        assertEquals(2, requests.size)
    }

    @Test
    fun failedServiceStartTwiceWhenNextScheduleFailsRecordsFailureState() = runBlocking {
        val id = repository.add("월요일", 8, 0, setOf(DayOfWeek.MONDAY)).id
        val initial = checkNotNull(db.bells().find(id))
        val incoming = Intent().setData("bell://${context.packageName}/$id/${initial.revision}".toUri())
        val requests = mutableListOf<Intent>()
        val serviceContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? {
                requests += service
                throw IllegalStateException("Background FGS start denied")
            }
        }
        alarms.active.remove(id to initial.revision)
        alarms.accept = false
        now = now.plusMinutes(1)
        val receivedAtMillis = now.toInstant().toEpochMilli()

        var failed = false
        try {
            BellReceiver().handOff(serviceContext, incoming, repository, receivedAtMillis)
        } catch (_: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals(2, requests.size)

        reopen()
        val saved = checkNotNull(db.bells().find(id))
        assertFalse(saved.isEnabled)
        assertTrue(saved.scheduleFailed)
        assertNull(saved.triggerAtMillis)
        assertTrue(saved.revision > initial.revision)
        assertTrue(alarms.active.isEmpty())
        assertFalse(repository.isCurrent(id, initial.revision))
        assertFalse(repository.consume(id, initial.revision))
    }

    @Test
    fun failedServiceStartTwiceRetiresOneTimeBellWithoutRearming() = runBlocking {
        val id = repository.add("한 번", 8, 0, emptySet()).id
        val initial = checkNotNull(db.bells().find(id))
        val incoming = Intent().setData("bell://${context.packageName}/$id/${initial.revision}".toUri())
        val requests = mutableListOf<Intent>()
        val serviceContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? {
                requests += service
                throw IllegalStateException("Background FGS start denied")
            }
        }
        alarms.active.remove(id to initial.revision)
        now = now.plusMinutes(1)
        val receivedAtMillis = now.toInstant().toEpochMilli()

        var failed = false
        try {
            BellReceiver().handOff(serviceContext, incoming, repository, receivedAtMillis)
        } catch (_: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals(2, requests.size)

        reopen()
        val retired = checkNotNull(db.bells().find(id))
        assertFalse(retired.isEnabled)
        assertFalse(retired.scheduleFailed)
        assertNull(retired.triggerAtMillis)
        assertTrue(alarms.active.isEmpty())
        assertFalse(repository.isCurrent(id, initial.revision))
        assertFalse(repository.consume(id, initial.revision))

        BellReceiver().handOff(serviceContext, incoming, repository, receivedAtMillis)
        assertEquals(2, requests.size)
    }

    @Test
    fun earlyFailedServiceStartTwiceAdvancesPastFailedOccurrence() = runBlocking {
        val id = repository.add("매일", 8, 0, DayOfWeek.values().toSet()).id
        val initial = checkNotNull(db.bells().find(id))
        val trigger = now.plusMinutes(1)
        val incoming = Intent().setData("bell://${context.packageName}/$id/${initial.revision}".toUri())
        val requests = mutableListOf<Intent>()
        val serviceContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? {
                requests += service
                throw IllegalStateException("Background FGS start denied")
            }
        }
        alarms.active.remove(id to initial.revision)
        now = trigger.minusSeconds(1)
        val receivedAtMillis = now.toInstant().toEpochMilli()

        var failed = false
        try {
            BellReceiver().handOff(serviceContext, incoming, repository, receivedAtMillis)
        } catch (_: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals(2, requests.size)

        reopen()
        val next = checkNotNull(db.bells().find(id))
        assertTrue(next.isEnabled)
        assertFalse(next.scheduleFailed)
        assertTrue(next.revision > initial.revision)
        assertEquals(trigger.plusDays(1).toInstant().toEpochMilli(), next.triggerAtMillis)
        assertEquals(mapOf((id to next.revision) to next.triggerAtMillis), alarms.active)
    }

    @Test
    fun failedServiceStartDoesNotOverwriteConcurrentEdit() = runBlocking {
        val id = repository.add("수정 전", 8, 0, setOf(DayOfWeek.MONDAY)).id
        val initial = checkNotNull(db.bells().find(id))
        val incoming = Intent().setData("bell://${context.packageName}/$id/${initial.revision}".toUri())
        val requests = mutableListOf<Intent>()
        val serviceContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? {
                requests += service
                if (requests.size == 2) {
                    // Simulate a user edit racing between isCurrent() and failDelivery().
                    runBlocking {
                        repository.update(id, "수정 후", 9, 30, setOf(DayOfWeek.TUESDAY))
                    }
                }
                throw IllegalStateException("Background FGS start denied")
            }
        }
        now = now.plusMinutes(1)
        val receivedAtMillis = now.toInstant().toEpochMilli()

        var failed = false
        try {
            BellReceiver().handOff(serviceContext, incoming, repository, receivedAtMillis)
        } catch (_: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals(2, requests.size)

        reopen()
        val edited = checkNotNull(db.bells().find(id))
        assertEquals("수정 후", edited.name)
        assertEquals(9, edited.hour)
        assertEquals(30, edited.minute)
        assertTrue(edited.isEnabled)
        assertEquals(mapOf((id to edited.revision) to edited.triggerAtMillis), alarms.active)
    }

    @Test
    fun securityExceptionDuringStartRetiresDeliveryWithoutRetry() = runBlocking {
        val id = repository.add("월요일", 8, 0, setOf(DayOfWeek.MONDAY)).id
        val initial = checkNotNull(db.bells().find(id))
        val incoming = Intent().setData("bell://${context.packageName}/$id/${initial.revision}".toUri())
        val requests = mutableListOf<Intent>()
        val serviceContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? {
                requests += service
                throw SecurityException("Service start not permitted")
            }
        }
        alarms.active.remove(id to initial.revision)
        now = now.plusMinutes(1)
        val receivedAtMillis = now.toInstant().toEpochMilli()

        var failed = false
        try {
            BellReceiver().handOff(serviceContext, incoming, repository, receivedAtMillis)
        } catch (_: SecurityException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals(1, requests.size)

        reopen()
        val next = checkNotNull(db.bells().find(id))
        assertTrue(next.isEnabled)
        assertFalse(next.scheduleFailed)
        assertTrue(next.revision > initial.revision)
        assertEquals(now.plusWeeks(1).toInstant().toEpochMilli(), next.triggerAtMillis)
        assertEquals(mapOf((id to next.revision) to next.triggerAtMillis), alarms.active)
    }

    @Test
    fun failedDuplicateDeliveryDoesNotRetireAlreadyQueuedPlayback() = runBlocking {
        val id = repository.add("재생 대기 중", 8, 0, setOf(DayOfWeek.MONDAY)).id
        val initial = checkNotNull(db.bells().find(id))
        val delivery = BellDelivery(id, initial.revision)
        val incoming = Intent().setData("bell://${context.packageName}/$id/${initial.revision}".toUri())
        val serviceContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? {
                throw IllegalStateException("Background FGS start denied")
            }
        }
        alarms.active.remove(id to initial.revision)
        now = now.plusMinutes(1)
        val receivedAtMillis = now.toInstant().toEpochMilli()

        repository.withQueuedDelivery(delivery) {
            var failed = false
            try {
                BellReceiver().handOff(serviceContext, incoming, repository, receivedAtMillis)
            } catch (_: IllegalStateException) {
                failed = true
            }
            assertTrue(failed)
            assertEquals(initial, db.bells().find(id))
            assertTrue(repository.consume(id, initial.revision, receivedAtMillis))
            assertFalse(repository.consume(id, initial.revision, receivedAtMillis))
        }
    }

    @Test
    fun timeChangeReceiverDispatchesDurableJobAndRecalculatesWithoutDuplicates() = runBlocking {
        val receiver = BellTimeChangeReceiver()
        val jobService = BellTimeChangeJobService()
        val dispatchedZones = mutableListOf<String?>()
        val enqueue: (android.content.Context, String?) -> Boolean = { _, zoneId ->
            dispatchedZones += zoneId
            true
        }
        val oncePassed = repository.add("지나갈 1회", 8, 0, emptySet())
        val weekly = repository.add("매주 월요일", 8, 0, setOf(DayOfWeek.MONDAY))
        val dailySeven = repository.add("매일 7시", 7, 0, DayOfWeek.values().toSet())

        val onceInitial = checkNotNull(db.bells().find(oncePassed.id))
        val weeklyInitial = checkNotNull(db.bells().find(weekly.id))
        val dailyInitial = checkNotNull(db.bells().find(dailySeven.id))

        // Unrelated action is ignored and does not enqueue a job.
        now = ZonedDateTime.parse("2026-12-14T06:30:00+09:00[Asia/Seoul]")
        assertFalse(receiver.dispatch(context, Intent(Intent.ACTION_BOOT_COMPLETED), enqueue))
        assertTrue(dispatchedZones.isEmpty())

        // Manual backward time change dispatches a job and pulls daily 07:00 earlier to today 07:00.
        assertTrue(receiver.dispatch(context, Intent(Intent.ACTION_TIME_CHANGED), enqueue))
        assertEquals(listOf<String?>(null), dispatchedZones)
        jobService.execute(repository, dispatchedZones.removeLast()?.let(::parseZoneId))
        reopen()

        val todaySeven = ZonedDateTime.parse("2026-12-14T07:00:00+09:00[Asia/Seoul]")
            .toInstant().toEpochMilli()
        val dailyAfterBack = checkNotNull(db.bells().find(dailySeven.id))
        assertEquals(todaySeven, dailyAfterBack.triggerAtMillis)
        assertTrue(dailyAfterBack.revision > dailyInitial.revision)

        // Timezone change via ACTION_TIMEZONE_CHANGED extra recalculates active bells to UTC.
        val tzIntent = Intent(Intent.ACTION_TIMEZONE_CHANGED).putExtra(EXTRA_TIMEZONE, "UTC")
        assertTrue(receiver.dispatch(context, tzIntent, enqueue))
        assertEquals(listOf<String?>("UTC"), dispatchedZones)
        jobService.execute(repository, dispatchedZones.removeLast()?.let(::parseZoneId))

        // Duplicate timezone + time broadcasts must not create duplicate alarms or churn revisions.
        now = now.withZoneSameInstant(ZoneId.of("UTC"))
        assertTrue(receiver.dispatch(context, tzIntent, enqueue))
        jobService.execute(repository, dispatchedZones.removeLast()?.let(::parseZoneId))
        assertTrue(receiver.dispatch(context, Intent(Intent.ACTION_TIME_CHANGED), enqueue))
        jobService.execute(repository, dispatchedZones.removeLast()?.let(::parseZoneId))
        reopen()

        val utcSeven = ZonedDateTime.parse("2026-12-14T07:00:00Z[UTC]").toInstant().toEpochMilli()
        val utcEight = ZonedDateTime.parse("2026-12-14T08:00:00Z[UTC]").toInstant().toEpochMilli()
        val onceInUtc = checkNotNull(db.bells().find(oncePassed.id))
        val weeklyInUtc = checkNotNull(db.bells().find(weekly.id))
        val dailyInUtc = checkNotNull(db.bells().find(dailySeven.id))

        assertEquals(utcEight, onceInUtc.triggerAtMillis)
        assertEquals(utcEight, weeklyInUtc.triggerAtMillis)
        assertEquals(utcSeven, dailyInUtc.triggerAtMillis)
        assertEquals(onceInitial.revision + 1, onceInUtc.revision)
        assertEquals(weeklyInitial.revision + 1, weeklyInUtc.revision)
        assertEquals(dailyAfterBack.revision + 1, dailyInUtc.revision)
        assertEquals(
            mapOf(
                (oncePassed.id to onceInUtc.revision) to utcEight,
                (weekly.id to weeklyInUtc.revision) to utcEight,
                (dailySeven.id to dailyInUtc.revision) to utcSeven
            ),
            alarms.active
        )

        // Manual forward time change past 08:00 UTC retires the one-time bell and advances repeating ones.
        now = ZonedDateTime.parse("2026-12-14T08:05:00Z[UTC]")
        assertTrue(receiver.dispatch(context, Intent(Intent.ACTION_TIME_CHANGED), enqueue))
        jobService.execute(repository, dispatchedZones.removeLast()?.let(::parseZoneId))
        reopen()

        val retiredOnce = checkNotNull(db.bells().find(oncePassed.id))
        val nextWeekly = checkNotNull(db.bells().find(weekly.id))
        val nextDaily = checkNotNull(db.bells().find(dailySeven.id))
        val nextMondayEightUtc = ZonedDateTime.parse("2026-12-21T08:00:00Z[UTC]").toInstant().toEpochMilli()
        val tomorrowSevenUtc = ZonedDateTime.parse("2026-12-15T07:00:00Z[UTC]").toInstant().toEpochMilli()

        assertFalse(retiredOnce.isEnabled)
        assertFalse(retiredOnce.scheduleFailed)
        assertNull(retiredOnce.triggerAtMillis)
        assertEquals(nextMondayEightUtc, nextWeekly.triggerAtMillis)
        assertEquals(tomorrowSevenUtc, nextDaily.triggerAtMillis)
        assertEquals(
            mapOf(
                (weekly.id to nextWeekly.revision) to nextMondayEightUtc,
                (dailySeven.id to nextDaily.revision) to tomorrowSevenUtc
            ),
            alarms.active
        )
    }

    @Test
    fun timeChangeJobServiceHandlesDstTransitionAndPersistsRecalculatedTrigger() = runBlocking {
        val receiver = BellTimeChangeReceiver()
        val jobService = BellTimeChangeJobService()
        var queuedZone: String? = null
        now = ZonedDateTime.parse("2026-03-07T22:00:00-05:00[America/Jamaica]")
        val morning = repository.add("아침", 8, 0, DayOfWeek.values().toSet())

        val dstZoneIntent = Intent(Intent.ACTION_TIMEZONE_CHANGED)
            .putExtra(EXTRA_TIMEZONE, "America/New_York")
        assertTrue(receiver.dispatch(context, dstZoneIntent) { _, zoneId ->
            queuedZone = zoneId
            true
        })
        assertEquals("America/New_York", queuedZone)
        jobService.execute(repository, queuedZone?.let(::parseZoneId))
        reopen()

        val edtMorning = ZonedDateTime.parse("2026-03-08T08:00:00-04:00[America/New_York]")
            .toInstant().toEpochMilli()
        val saved = checkNotNull(db.bells().find(morning.id))
        assertTrue(saved.isEnabled)
        assertEquals(edtMorning, saved.triggerAtMillis)
        assertEquals(mapOf((morning.id to saved.revision) to edtMorning), alarms.active)
    }

    @Test
    fun timeChangeJobServiceEnqueuesPersistedJobAndCoalescesDuplicates() {
        val scheduler = context.getSystemService(JobScheduler::class.java)!!
        try {
            scheduler.cancel(TIME_CHANGE_JOB_ID)

            val expeditedInfo = BellTimeChangeJobService.buildJobInfo(context, "UTC", expedited = true)
            assertEquals(TIME_CHANGE_JOB_ID, expeditedInfo.id)
            assertTrue(expeditedInfo.isPersisted)
            assertEquals("UTC", expeditedInfo.extras.getString(EXTRA_TIMEZONE))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                assertTrue(expeditedInfo.isExpedited)
            }

            val fallbackInfo = BellTimeChangeJobService.buildJobInfo(context, null, expedited = false)
            assertEquals(TIME_CHANGE_JOB_ID, fallbackInfo.id)
            assertTrue(fallbackInfo.isPersisted)
            assertNull(fallbackInfo.extras.getString(EXTRA_TIMEZONE))
            assertEquals(0L, fallbackInfo.maxExecutionDelayMillis)

            assertTrue(BellTimeChangeJobService.enqueue(context, "UTC"))
            assertTrue(BellTimeChangeJobService.enqueue(context, "America/New_York"))
            assertTrue(BellTimeChangeJobService.enqueue(context, null))
            val scheduled = scheduler.allPendingJobs.filter { it.id == TIME_CHANGE_JOB_ID }
            assertTrue(scheduled.size <= 1)
        } finally {
            scheduler.cancel(TIME_CHANGE_JOB_ID)
        }
    }

    @Test
    fun manifestRegistersTimeChangeReceiverAndJobService() {
        val pm = context.packageManager
        val receiverComponent = ComponentName(context, BellTimeChangeReceiver::class.java)
        val receiverInfo = pm.getReceiverInfo(receiverComponent, 0)
        assertFalse(receiverInfo.exported)

        for (action in listOf(Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) {
            val matches = pm.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0)
            assertTrue(
                "Expected BellTimeChangeReceiver for $action",
                matches.any { it.activityInfo.name == BellTimeChangeReceiver::class.java.name }
            )
        }

        val serviceComponent = ComponentName(context, BellTimeChangeJobService::class.java)
        val serviceInfo = pm.getServiceInfo(serviceComponent, 0)
        assertFalse(serviceInfo.exported)
        assertEquals(JobService.PERMISSION_BIND, serviceInfo.permission)
    }

    private class InterruptedRegistration : RuntimeException()

    private class TestAlarms : AlarmScheduler {
        val active = mutableMapOf<Pair<Long, Long>, Long>()
        var accept = true
        var permission = true
        var interruptRegistration = false

        override fun canSchedule() = permission

        override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): Boolean {
            if (!accept || !permission) return false
            active[id to revision] = triggerAtMillis
            if (interruptRegistration) {
                interruptRegistration = false
                throw InterruptedRegistration()
            }
            return true
        }

        override fun cancel(id: Long, revision: Long) {
            active.remove(id to revision)
        }
    }
}
