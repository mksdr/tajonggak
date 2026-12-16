package com.mksdr.tajonggak

import android.app.AlarmManager
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import androidx.core.net.toUri
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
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
        db = Room.databaseBuilder(context, BellDatabase::class.java, file)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
            .build()
        repository = BellRepository(db.bells(), alarms) { now }
    }

    private fun reopen() {
        db.close()
        open()
    }

    @Test
    fun folderChangesPreserveTheOriginalAlarmAndPlaybackDelivery() = runBlocking {
        val bell = repository.add("아침", 8, 0, emptySet(), volume = 63)
        val original = checkNotNull(db.bells().find(bell.id))
        val originalAlarms = alarms.active.toMap()
        alarms.onSchedule = { _, _ -> error("Folder changes must not schedule an alarm") }
        alarms.onCancel = { _, _ -> error("Folder changes must not cancel an alarm") }
        var folders = BellFolderRepository(db.bellFolders())

        assertTrue(folders.create("학교"))
        assertTrue(folders.create("집"))
        val folderIds = folders.contents.first().folders.associate { it.name to it.id }
        val firstFolder = folderIds.getValue("학교")
        val secondFolder = folderIds.getValue("집")
        assertTrue(folders.moveBell(bell.id, firstFolder))
        assertTrue(folders.rename(firstFolder, "등교"))
        assertTrue(folders.moveBell(bell.id, secondFolder))
        assertTrue(folders.moveBell(bell.id, null))
        assertTrue(folders.moveBell(bell.id, secondFolder))
        assertFalse(folders.moveBell(bell.id, Long.MAX_VALUE))

        reopen()
        folders = BellFolderRepository(db.bellFolders())
        assertEquals(mapOf(bell.id to secondFolder), folders.contents.first().folderByBellId)
        assertTrue(folders.delete(secondFolder))
        assertEquals(emptyMap<Long, Long>(), folders.contents.first().folderByBellId)
        assertEquals(original, db.bells().find(bell.id))
        assertEquals(originalAlarms, alarms.active)

        alarms.onSchedule = null
        alarms.onCancel = null
        now = now.plusMinutes(1)
        assertEquals(original, repository.findForPlayback(BellDelivery(bell.id, original.revision)))
        assertEquals(ConsumeOutcome.PLAYABLE, repository.consumeForPlayback(bell.id, original.revision))

        assertTrue(folders.moveBell(bell.id, firstFolder))
        repository.delete(bell.id)
        assertTrue(folders.contents.first().folderByBellId.isEmpty())
        assertEquals(firstFolder, folders.contents.first().folders.single().id)
    }

    @Test
    fun duplicateFolderNamesAreRejectedAtTheDatabaseEvenWithConcurrentCreates() = runBlocking {
        val folders = BellFolderRepository(db.bellFolders())
        val results = listOf("학교", " 학교 ").map { name ->
            async { runCatching { folders.create(name) } }
        }.awaitAll()
        assertEquals(1, results.count { it.getOrNull() == true })
        assertEquals(1, results.count { it.exceptionOrNull() is SQLiteConstraintException })
        val school = folders.contents.first().folders.single()

        assertTrue(folders.create("집"))
        assertTrue(folders.rename(school.id, " 학교 "))
        val failedRename = runCatching { folders.rename(school.id, " 집 ") }
        assertEquals(SQLiteConstraintException::class.java, failedRename.exceptionOrNull()?.javaClass)
        assertEquals(setOf("학교", "집"), folders.contents.first().folders.map { it.name }.toSet())
    }

    @Test
    fun folderObservationIncludesMoreThanOneRoomBindBatchAndLargeMemberships() = runBlocking {
        val folderDao = db.bellFolders()
        val (firstFolderId, lastFolderId, lastBellId) = db.withTransaction {
            val folderIds = (1..1001).map { i ->
                folderDao.insert(BellFolder(name = "폴더 ${i.toString().padStart(4, '0')}"))
            }
            val firstFolder = folderIds.first()
            val lastFolder = folderIds.last()
            for (i in 1..1001) {
                val bellId = db.bells().insert(BellEntity(name = "종소리 $i", hour = 8, minute = 0, daysMask = 0))
                folderDao.saveMembership(BellFolderMembership(bellId, firstFolder))
            }
            val lastBell = db.bells().insert(BellEntity(name = "마지막", hour = 8, minute = 0, daysMask = 0))
            folderDao.saveMembership(BellFolderMembership(lastBell, lastFolder))
            Triple(firstFolder, lastFolder, lastBell)
        }

        val contents = BellFolderRepository(folderDao).contents.first()
        assertEquals(1001, contents.folders.size)
        assertEquals(1001, contents.folderByBellId.values.count { it == firstFolderId })
        assertEquals(1002, contents.folderByBellId.size)
        assertEquals(lastFolderId, contents.folderByBellId[lastBellId])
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
            assertFalse(repository.consume(delivery.id, delivery.revision))
        }
        receiver.handOff(serviceContext, incoming, repository, receivedAtMillis)
        assertEquals(1, requests.size)
        assertTrue(alarms.active.isEmpty())
    }

    @Test
    fun queuedDeliveryWaitingPastTheDeliveryWindowExpiresWithoutPlaying() = runBlocking {
        val onceId = repository.add("만료 대기 1회", 8, 0, emptySet()).id
        val repeatId = repository.add("만료 대기 반복", 8, 0, setOf(DayOfWeek.MONDAY)).id
        val onceRev = alarms.active.keys.single { it.first == onceId }.second
        val repeatRev = alarms.active.keys.single { it.first == repeatId }.second
        val trigger = now.plusMinutes(1)
        now = trigger

        repository.withQueuedDelivery(BellDelivery(onceId, onceRev)) {
            repository.withQueuedDelivery(BellDelivery(repeatId, repeatRev)) {
                now = trigger.plusSeconds(61)
                // Reconcile still leaves retirement to the service while deliveries are queued.
                repository.reconcile()
                assertTrue(repository.isCurrent(onceId, onceRev))
                assertTrue(repository.isCurrent(repeatId, repeatRev))

                // Actual playback start past 60s retires without playing.
                assertFalse(repository.consume(onceId, onceRev))
                assertFalse(repository.consume(onceId, onceRev))
                assertFalse(repository.consume(repeatId, repeatRev))
                assertFalse(repository.consume(repeatId, repeatRev))
            }
        }
        assertFalse(checkNotNull(db.bells().find(onceId)).isEnabled)
        val nextRepeat = checkNotNull(db.bells().find(repeatId))
        assertTrue(nextRepeat.isEnabled)
        assertTrue(nextRepeat.revision > repeatRev)
        assertEquals(trigger.plusWeeks(1).toInstant().toEpochMilli(), nextRepeat.triggerAtMillis)
        assertEquals(mapOf((repeatId to nextRepeat.revision) to nextRepeat.triggerAtMillis), alarms.active)
    }

    @Test
    fun permissionReconciliationPreservesQueuedDeliveryWhenNextScheduleFails() = runBlocking {
        val queued = repository.add("재생 대기 중", 8, 0, setOf(DayOfWeek.MONDAY))
        val future = repository.add("다음 알람", 8, 15, emptySet())
        val revision = alarms.active.keys.single { it.first == queued.id }.second
        now = now.plusMinutes(1)

        repository.withQueuedDelivery(BellDelivery(queued.id, revision)) {
            alarms.permission = false
            assertEquals(listOf(future.id), repository.reconcile().blockedIds)
            assertTrue(repository.consume(queued.id, revision))
            assertFalse(repository.consume(queued.id, revision))
        }

        assertEquals(
            queued.copy(isEnabled = false, failureReason = ScheduleFailureReason.PERMISSION_DENIED),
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
        assertEquals(
            bell.copy(isEnabled = false, failureReason = ScheduleFailureReason.SCHEDULER_ERROR),
            repository.bells.first().single()
        )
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
        assertEquals(
            BellItem(failed.id, "월요일", 8, 0, days, false, ScheduleFailureReason.SCHEDULER_ERROR),
            failed
        )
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
        assertEquals(
            BellItem(id, "수정 후", 9, 15, setOf(DayOfWeek.FRIDAY), false, ScheduleFailureReason.SCHEDULER_ERROR),
            result.bell
        )
        reopen()
        assertFalse(repository.consume(id, revision))
        assertTrue(alarms.active.isEmpty())
        assertEquals(
            BellItem(id, "수정 후", 9, 15, setOf(DayOfWeek.FRIDAY), false, ScheduleFailureReason.SCHEDULER_ERROR),
            repository.bells.first().single()
        )
    }

    @Test
    fun editingDisabledBellPreservesDisabledStateAfterReopen() = runBlocking {
        val id = repository.add("수정 전", 8, 0, setOf(DayOfWeek.MONDAY)).id
        repository.setEnabled(id, false)
        alarms.permission = false

        val result = checkNotNull(repository.update(id, " 수정 후 ", 14, 20, setOf(DayOfWeek.WEDNESDAY)))

        val expected = BellItem(
            id, "수정 후", 14, 20, setOf(DayOfWeek.WEDNESDAY), false, ScheduleFailureReason.NONE
        )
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
        val blocked = checkNotNull(db.bells().find(weekly.id))
        assertTrue(blocked.scheduleFailed)
        assertEquals(ScheduleFailureReason.PERMISSION_DENIED, blocked.failureReason)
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
    fun bootWithoutExactAlarmAccessRecordsPermissionBlockedAndRecoversWhenGranted() = runBlocking {
        val bell = repository.add("아침", 8, 0, emptySet())
        val disabled = repository.add("직접 끔", 8, 30, emptySet())
        repository.setEnabled(disabled.id, false)
        alarms.active.clear()
        alarms.permission = false
        reopen()

        repository.reconcile(afterBoot = true)

        assertTrue(alarms.active.isEmpty())
        assertEquals(
            bell.copy(isEnabled = false, failureReason = ScheduleFailureReason.PERMISSION_DENIED),
            db.bells().find(bell.id)?.toItem()
        )
        assertEquals(
            disabled.copy(isEnabled = false, failureReason = ScheduleFailureReason.NONE),
            db.bells().find(disabled.id)?.toItem()
        )
        assertEquals(listOf(bell.id), repository.reconcile().blockedIds)

        alarms.permission = true
        assertTrue(repository.reconcile(rearmInDeliveryWindow = true).blockedIds.isEmpty())
        assertTrue(checkNotNull(db.bells().find(bell.id)).isEnabled)
        assertFalse(checkNotNull(db.bells().find(disabled.id)).isEnabled)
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

        repository.withQueuedDelivery(delivery) {
            // Duplicate broadcast while already queued is ignored without starting a duplicate FGS.
            BellReceiver().handOff(serviceContext, incoming, repository, receivedAtMillis, retryDelayMillis = 0L)
            assertTrue(requests.isEmpty())
            // Direct failDelivery also ignores an already-queued occurrence.
            repository.failDelivery(id, initial.revision)
            assertEquals(initial, db.bells().find(id))
            assertTrue(repository.consume(id, initial.revision))
            assertFalse(repository.consume(id, initial.revision))
        }
    }

    @Test
    fun receiverHandoffProtectsDeliveryGapAndHandlesRuntimeExceptionAndCancellation() = runBlocking {
        val protectedId = repository.add("인계 보호", 8, 0, setOf(DayOfWeek.MONDAY)).id
        val initial = checkNotNull(db.bells().find(protectedId))
        val delivery = BellDelivery(protectedId, initial.revision)
        val incoming = Intent().setData("bell://${context.packageName}/$protectedId/${initial.revision}".toUri())
        val requests = mutableListOf<Intent>()
        val serviceContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? {
                requests += service
                return service.component
            }
        }
        now = now.plusMinutes(1)
        val receivedAtMillis = now.toInstant().toEpochMilli()

        BellReceiver().handOff(serviceContext, incoming, repository, receivedAtMillis, retryDelayMillis = 0L)
        assertEquals(1, requests.size)
        val token = checkNotNull(requests.single().handoffTokenOrNull())

        // Duplicate broadcast before service onStartCommand must not launch another FGS.
        BellReceiver().handOff(serviceContext, incoming, repository, receivedAtMillis, retryDelayMillis = 0L)
        assertEquals(1, requests.size)

        // Concurrent reconcile / permission revocation / recalculateForTimeChange during the handoff gap
        // must not retire or block the protected occurrence.
        alarms.permission = false
        assertTrue(repository.reconcile().blockedIds.isEmpty())
        repository.recalculateForTimeChange()
        assertEquals(initial, db.bells().find(protectedId))

        // Service adopts the token seamlessly and consumes.
        val leaseId = repository.acquireServiceDelivery(delivery, token)
        try {
            assertTrue(repository.consume(protectedId, initial.revision))
        } finally {
            repository.releaseServiceDelivery(leaseId)
        }
        assertEquals(0, repository.activeProtectedDeliveryCount())

        // Unexpected RuntimeException (other than IllegalStateException/SecurityException) retires delivery once.
        alarms.permission = true
        val unexpectedId = repository.add("기타 런타임 예외", 9, 0, setOf(DayOfWeek.MONDAY)).id
        val unexpectedInitial = checkNotNull(db.bells().find(unexpectedId))
        val unexpectedIntent = Intent()
            .setData("bell://${context.packageName}/$unexpectedId/${unexpectedInitial.revision}".toUri())
        val unexpectedRequests = mutableListOf<Intent>()
        val brokenContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? {
                unexpectedRequests += service
                throw UnsupportedOperationException("Unexpected service start error")
            }
        }
        var caughtUnexpected = false
        try {
            BellReceiver().handOff(brokenContext, unexpectedIntent, repository, receivedAtMillis, retryDelayMillis = 0L)
        } catch (_: UnsupportedOperationException) {
            caughtUnexpected = true
        }
        assertTrue(caughtUnexpected)
        assertEquals(1, unexpectedRequests.size)
        assertEquals(0, repository.activeProtectedDeliveryCount())
        val advancedUnexpected = checkNotNull(db.bells().find(unexpectedId))
        assertTrue(advancedUnexpected.revision > unexpectedInitial.revision)

        // Cancellation during retry delay releases handoff protection without retiring the occurrence.
        val cancelId = repository.add("인계 취소", 10, 0, setOf(DayOfWeek.MONDAY)).id
        val cancelInitial = checkNotNull(db.bells().find(cancelId))
        val cancelIntent = Intent()
            .setData("bell://${context.packageName}/$cancelId/${cancelInitial.revision}".toUri())
        val firstAttemptFailed = CompletableDeferred<Unit>()
        val transientFailContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? {
                firstAttemptFailed.complete(Unit)
                throw IllegalStateException("Transient FGS error")
            }
        }
        val handOffJob = async {
            BellReceiver().handOff(
                transientFailContext,
                cancelIntent,
                repository,
                receivedAtMillis,
                retryDelayMillis = 10_000L
            )
        }
        withTimeout(5_000) { firstAttemptFailed.await() }
        assertTrue(repository.hasProtectedDelivery(BellDelivery(cancelId, cancelInitial.revision)))
        handOffJob.cancel()
        withTimeout(5_000) { handOffJob.join() }

        assertEquals(0, repository.activeProtectedDeliveryCount())
        assertEquals(cancelInitial, db.bells().find(cancelId))
    }

    @Test
    fun timeChangeReceiverDispatchesAndServiceRecalculatesWithoutDuplicates() = runBlocking {
        val receiver = BellTimeChangeReceiver()
        val jobService = BellTimeChangeJobService()
        var dispatchCount = 0
        val enqueue: (android.content.Context) -> Boolean = {
            dispatchCount += 1
            true
        }
        val finishCalls = CopyOnWriteArrayList<Boolean>()
        suspend fun runDispatchedJob() {
            assertTrue(jobService.startRecalculation(repository) { finishCalls += it })
            withTimeout(10_000) { jobService.awaitWork() }
        }
        try {
            val oncePassed = repository.add("지나갈 1회", 8, 0, emptySet())
            val weekly = repository.add("매주 월요일", 8, 0, setOf(DayOfWeek.MONDAY))
            val dailySeven = repository.add("매일 7시", 7, 0, DayOfWeek.values().toSet())

            val onceInitial = checkNotNull(db.bells().find(oncePassed.id))
            val weeklyInitial = checkNotNull(db.bells().find(weekly.id))
            val dailyInitial = checkNotNull(db.bells().find(dailySeven.id))

            // Unrelated action is ignored and does not enqueue a job.
            now = ZonedDateTime.parse("2026-12-14T06:30:00+09:00[Asia/Seoul]")
            assertFalse(receiver.dispatch(context, Intent(Intent.ACTION_BOOT_COMPLETED), enqueue))
            assertEquals(0, dispatchCount)

            // Manual backward time change dispatches a job and pulls daily 07:00 earlier to today 07:00.
            assertTrue(receiver.dispatch(context, Intent(Intent.ACTION_TIME_CHANGED), enqueue))
            assertEquals(1, dispatchCount)
            runDispatchedJob()
            reopen()

            val todaySeven = ZonedDateTime.parse("2026-12-14T07:00:00+09:00[Asia/Seoul]")
                .toInstant().toEpochMilli()
            val dailyAfterBack = checkNotNull(db.bells().find(dailySeven.id))
            assertEquals(todaySeven, dailyAfterBack.triggerAtMillis)
            assertTrue(dailyAfterBack.revision > dailyInitial.revision)

            // Timezone change uses the live refreshed zone (UTC) instead of a persisted extra.
            now = now.withZoneSameInstant(ZoneId.of("UTC"))
            val tzIntent = Intent(Intent.ACTION_TIMEZONE_CHANGED)
            assertTrue(receiver.dispatch(context, tzIntent, enqueue))
            runDispatchedJob()

            // Duplicate timezone + time broadcasts must not create duplicate alarms or churn revisions.
            assertTrue(receiver.dispatch(context, tzIntent, enqueue))
            runDispatchedJob()
            assertTrue(receiver.dispatch(context, Intent(Intent.ACTION_TIME_CHANGED), enqueue))
            runDispatchedJob()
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
            runDispatchedJob()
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
            assertEquals(listOf(false, false, false, false, false), finishCalls.toList())
        } finally {
            jobService.onDestroy()
        }
    }

    @Test
    fun timeChangeJobServiceLifecycleHandlesStopResumeAndFailureRetry() = runBlocking {
        val jobService = BellTimeChangeJobService()
        val finishCalls = CopyOnWriteArrayList<Boolean>()
        val releaseFirst = CompletableDeferred<Unit>()
        try {
            val first = repository.add("첫째", 8, 0, setOf(DayOfWeek.MONDAY))
            val second = repository.add("둘째", 9, 0, setOf(DayOfWeek.MONDAY))
            val secondInitial = checkNotNull(db.bells().find(second.id))

            now = now.withZoneSameInstant(ZoneId.of("UTC"))
            val enteredFirst = CompletableDeferred<Unit>()
            alarms.onSchedule = { id, _ ->
                if (id == first.id && !enteredFirst.isCompleted) {
                    enteredFirst.complete(Unit)
                    runBlocking { withTimeout(10_000) { releaseFirst.await() } }
                }
            }

            // Simulate JobService stop mid-run: finish is not invoked and stop requests reschedule.
            assertTrue(jobService.startRecalculation(repository) { finishCalls += it })
            withTimeout(10_000) { enteredFirst.await() }
            assertTrue(jobService.stopRecalculation())
            releaseFirst.complete(Unit)
            withTimeout(10_000) { jobService.awaitWork() }
            alarms.onSchedule = null

            assertTrue(finishCalls.isEmpty())
            val utcEight = ZonedDateTime.parse("2026-12-14T08:00:00Z[UTC]").toInstant().toEpochMilli()
            val utcNine = ZonedDateTime.parse("2026-12-14T09:00:00Z[UTC]").toInstant().toEpochMilli()
            val firstAfterStop = checkNotNull(db.bells().find(first.id))
            assertEquals(utcEight, firstAfterStop.triggerAtMillis)
            assertEquals(secondInitial, db.bells().find(second.id))

            // Simulate an unexpected error during a run: finish requests reschedule (true).
            alarms.interruptRegistration = true
            assertTrue(jobService.startRecalculation(repository) { finishCalls += it })
            withTimeout(10_000) { jobService.awaitWork() }
            assertEquals(listOf(true), finishCalls.toList())

            // Rescheduled retry completes all bells and finishes with wantsReschedule = false.
            assertTrue(jobService.startRecalculation(repository) { finishCalls += it })
            withTimeout(10_000) { jobService.awaitWork() }
            reopen()

            assertEquals(listOf(true, false), finishCalls.toList())
            val firstFinal = checkNotNull(db.bells().find(first.id))
            val secondFinal = checkNotNull(db.bells().find(second.id))
            assertEquals(firstAfterStop.revision, firstFinal.revision)
            assertEquals(utcEight, firstFinal.triggerAtMillis)
            assertEquals(utcNine, secondFinal.triggerAtMillis)
        } finally {
            releaseFirst.complete(Unit)
            alarms.onSchedule = null
            jobService.onDestroy()
        }
    }

    @Test
    fun timeChangeJobServiceHandlesDstTransitionAndPersistsRecalculatedTrigger() = runBlocking {
        val receiver = BellTimeChangeReceiver()
        val jobService = BellTimeChangeJobService()
        val finishCalls = CopyOnWriteArrayList<Boolean>()
        var dispatched = false
        try {
            now = ZonedDateTime.parse("2026-03-07T22:00:00-05:00[America/Jamaica]")
            val morning = repository.add("아침", 8, 0, DayOfWeek.values().toSet())

            now = now.withZoneSameInstant(ZoneId.of("America/New_York"))
            assertTrue(receiver.dispatch(context, Intent(Intent.ACTION_TIMEZONE_CHANGED)) {
                dispatched = true
                true
            })
            assertTrue(dispatched)
            assertTrue(jobService.startRecalculation(repository) { finishCalls += it })
            withTimeout(10_000) { jobService.awaitWork() }
            reopen()

            val edtMorning = ZonedDateTime.parse("2026-03-08T08:00:00-04:00[America/New_York]")
                .toInstant().toEpochMilli()
            val saved = checkNotNull(db.bells().find(morning.id))
            assertTrue(saved.isEnabled)
            assertEquals(edtMorning, saved.triggerAtMillis)
            assertEquals(mapOf((morning.id to saved.revision) to edtMorning), alarms.active)
            assertEquals(listOf(false), finishCalls.toList())
        } finally {
            jobService.onDestroy()
        }
    }

    @Test
    fun timeChangeJobServiceCoalescesByJobIdFallsBackFromExpeditedAndSchedulesWithSystem() {
        val expectedService = ComponentName(context, BellTimeChangeJobService::class.java)
        val pendingById = mutableMapOf<Int, JobInfo>()
        var attempts = 0

        // Duplicate enqueues replace the single entry keyed by TIME_CHANGE_JOB_ID without persisting zone extras.
        repeat(3) {
            assertTrue(BellTimeChangeJobService.enqueue(context) { info ->
                attempts += 1
                pendingById[info.id] = info
                JobScheduler.RESULT_SUCCESS
            })
        }
        assertEquals(3, attempts)
        assertEquals(setOf(TIME_CHANGE_JOB_ID), pendingById.keys)
        val coalesced = pendingById.getValue(TIME_CHANGE_JOB_ID)
        assertEquals(expectedService, coalesced.service)
        assertTrue(coalesced.isPersisted)
        assertTrue(coalesced.extras.isEmpty)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            assertTrue(coalesced.isExpedited)
        } else {
            assertEquals(0L, coalesced.maxExecutionDelayMillis)
        }

        // If expedited scheduling is rejected, enqueue falls back to a persisted immediate-deadline job.
        val fallbackPending = mutableMapOf<Int, JobInfo>()
        assertTrue(BellTimeChangeJobService.enqueue(context) { info ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && info.isExpedited) {
                JobScheduler.RESULT_FAILURE
            } else {
                fallbackPending[info.id] = info
                JobScheduler.RESULT_SUCCESS
            }
        })
        assertEquals(setOf(TIME_CHANGE_JOB_ID), fallbackPending.keys)
        val fallback = fallbackPending.getValue(TIME_CHANGE_JOB_ID)
        assertTrue(fallback.isPersisted)
        assertTrue(fallback.extras.isEmpty)
        assertEquals(0L, fallback.maxExecutionDelayMillis)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            assertFalse(fallback.isExpedited)
        }

        // Verify the real system JobScheduler accepts the built JobInfo.
        val scheduler = context.getSystemService(JobScheduler::class.java)!!
        try {
            scheduler.cancel(TIME_CHANGE_JOB_ID)
            assertTrue(BellTimeChangeJobService.enqueue(context))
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

    @Test
    fun migration1To2PreservesActiveDisabledAndMapsLegacyFailureSafely() = runBlocking {
        val migrationFile = "migration-test-${UUID.randomUUID()}.db"
        val dbFile = context.getDatabasePath(migrationFile)
        val futureTrigger = now.plusHours(1).toInstant().toEpochMilli()
        try {
            dbFile.parentFile?.mkdirs()
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sqlite ->
                sqlite.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `bells` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `hour` INTEGER NOT NULL,
                        `minute` INTEGER NOT NULL,
                        `daysMask` INTEGER NOT NULL,
                        `isEnabled` INTEGER NOT NULL,
                        `triggerAtMillis` INTEGER,
                        `revision` INTEGER NOT NULL,
                        `scheduleFailed` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                sqlite.execSQL(
                    "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)"
                )
                sqlite.execSQL(
                    "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '2a175936e8f640b5082240d130de8264')"
                )
                sqlite.execSQL(
                    "INSERT INTO bells VALUES (1, '활성', 9, 0, 1, 1, $futureTrigger, 3, 0)"
                )
                sqlite.execSQL(
                    "INSERT INTO bells VALUES (2, '직접 끔', 10, 0, 1, 0, NULL, 2, 0)"
                )
                sqlite.execSQL(
                    "INSERT INTO bells VALUES (3, '기존 실패', 11, 0, 1, 0, NULL, 4, 1)"
                )
                sqlite.version = 1
            }

            val migratedDb = Room.databaseBuilder(context, BellDatabase::class.java, migrationFile)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .build()
            try {
                val migratedAlarms = TestAlarms()
                val migratedRepo = BellRepository(migratedDb.bells(), migratedAlarms) { now }

                val active = checkNotNull(migratedDb.bells().find(1))
                val disabled = checkNotNull(migratedDb.bells().find(2))
                val legacyFailed = checkNotNull(migratedDb.bells().find(3))

                assertTrue(active.isEnabled)
                assertEquals(ScheduleFailureReason.NONE, active.failureReason)
                assertEquals(futureTrigger, active.triggerAtMillis)
                assertNull(active.pendingTriggerAtMillis)
                assertNull(active.audioAssetId)
                assertEquals(DEFAULT_BELL_VOLUME, active.volume)

                assertFalse(disabled.isEnabled)
                assertEquals(ScheduleFailureReason.NONE, disabled.failureReason)
                assertNull(disabled.pendingTriggerAtMillis)
                assertNull(disabled.audioAssetId)
                assertEquals(DEFAULT_BELL_VOLUME, disabled.volume)

                assertFalse(legacyFailed.isEnabled)
                assertEquals(ScheduleFailureReason.SCHEDULER_ERROR, legacyFailed.failureReason)
                assertNull(legacyFailed.pendingTriggerAtMillis)
                assertNull(legacyFailed.audioAssetId)
                assertEquals(DEFAULT_BELL_VOLUME, legacyFailed.volume)

                // Permission recovery after migration must arm only the active bell, never disabled or legacy failure.
                assertTrue(migratedRepo.reconcile(rearmInDeliveryWindow = true).blockedIds.isEmpty())
                assertTrue(checkNotNull(migratedDb.bells().find(1)).isEnabled)
                assertFalse(checkNotNull(migratedDb.bells().find(2)).isEnabled)
                assertFalse(checkNotNull(migratedDb.bells().find(3)).isEnabled)
                assertEquals(mapOf((1L to 3L) to futureTrigger), migratedAlarms.active)
            } finally {
                migratedDb.close()
            }
        } finally {
            context.deleteDatabase(migrationFile)
        }
    }

    @Test
    fun migration2To3PreservesAllBellStatesAndAddsAudioAssetSchema() = runBlocking {
        val migrationFile = "migration-v2-v3-test-${UUID.randomUUID()}.db"
        val dbFile = context.getDatabasePath(migrationFile)
        val futureTrigger = now.plusHours(1).toInstant().toEpochMilli()
        val pendingTrigger = now.plusHours(2).toInstant().toEpochMilli()
        try {
            dbFile.parentFile?.mkdirs()
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sqlite ->
                sqlite.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `bells` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `hour` INTEGER NOT NULL,
                        `minute` INTEGER NOT NULL,
                        `daysMask` INTEGER NOT NULL,
                        `isEnabled` INTEGER NOT NULL,
                        `triggerAtMillis` INTEGER,
                        `revision` INTEGER NOT NULL,
                        `failureReason` INTEGER NOT NULL,
                        `pendingTriggerAtMillis` INTEGER
                    )
                    """.trimIndent()
                )
                sqlite.execSQL(
                    "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)"
                )
                sqlite.execSQL(
                    "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'aeb4364feeabc4d4930086495ac8f6f5')"
                )
                sqlite.execSQL(
                    "INSERT INTO bells VALUES (1, '활성 종', 9, 0, 1, 1, $futureTrigger, 5, 0, NULL)"
                )
                sqlite.execSQL(
                    "INSERT INTO bells VALUES (2, '직접 끈 종', 10, 15, 2, 0, NULL, 2, 0, NULL)"
                )
                sqlite.execSQL(
                    "INSERT INTO bells VALUES (3, '권한 대기 종', 11, 30, 4, 0, NULL, 4, ${ScheduleFailureReason.PERMISSION_DENIED.storageCode}, $pendingTrigger)"
                )
                sqlite.execSQL(
                    "INSERT INTO bells VALUES (4, '시스템 실패 종', 12, 45, 0, 0, NULL, 7, ${ScheduleFailureReason.SCHEDULER_ERROR.storageCode}, NULL)"
                )
                sqlite.version = 2
            }

            val migratedDb = Room.databaseBuilder(context, BellDatabase::class.java, migrationFile)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .build()
            try {
                val migratedAlarms = TestAlarms()
                val migratedRepo = BellRepository(migratedDb.bells(), migratedAlarms) { now }

                val active = checkNotNull(migratedDb.bells().find(1))
                val disabled = checkNotNull(migratedDb.bells().find(2))
                val permissionBlocked = checkNotNull(migratedDb.bells().find(3))
                val schedulerFailed = checkNotNull(migratedDb.bells().find(4))

                assertEquals("활성 종", active.name)
                assertEquals(9, active.hour)
                assertEquals(0, active.minute)
                assertEquals(1, active.daysMask)
                assertTrue(active.isEnabled)
                assertEquals(futureTrigger, active.triggerAtMillis)
                assertEquals(5L, active.revision)
                assertEquals(ScheduleFailureReason.NONE, active.failureReason)
                assertNull(active.pendingTriggerAtMillis)
                assertNull(active.audioAssetId)
                assertEquals(DEFAULT_BELL_VOLUME, active.volume)

                assertEquals("직접 끈 종", disabled.name)
                assertFalse(disabled.isEnabled)
                assertNull(disabled.triggerAtMillis)
                assertEquals(2L, disabled.revision)
                assertEquals(ScheduleFailureReason.NONE, disabled.failureReason)
                assertNull(disabled.pendingTriggerAtMillis)
                assertNull(disabled.audioAssetId)
                assertEquals(DEFAULT_BELL_VOLUME, disabled.volume)

                assertEquals("권한 대기 종", permissionBlocked.name)
                assertFalse(permissionBlocked.isEnabled)
                assertNull(permissionBlocked.triggerAtMillis)
                assertEquals(4L, permissionBlocked.revision)
                assertEquals(ScheduleFailureReason.PERMISSION_DENIED, permissionBlocked.failureReason)
                assertEquals(pendingTrigger, permissionBlocked.pendingTriggerAtMillis)
                assertNull(permissionBlocked.audioAssetId)
                assertEquals(DEFAULT_BELL_VOLUME, permissionBlocked.volume)

                assertEquals("시스템 실패 종", schedulerFailed.name)
                assertFalse(schedulerFailed.isEnabled)
                assertNull(schedulerFailed.triggerAtMillis)
                assertEquals(7L, schedulerFailed.revision)
                assertEquals(ScheduleFailureReason.SCHEDULER_ERROR, schedulerFailed.failureReason)
                assertNull(schedulerFailed.pendingTriggerAtMillis)
                assertNull(schedulerFailed.audioAssetId)
                assertEquals(DEFAULT_BELL_VOLUME, schedulerFailed.volume)

                // Verify new audio_assets table and ForeignKey SET_NULL behavior on migrated database.
                val assetId = migratedDb.audioAssets().insert(
                    AudioAssetEntity(
                        name = "마이그레이션 음원",
                        storageKey = "asset_migrated_test.audio",
                        mimeType = "audio/wav",
                        originalDurationMillis = 10_000L,
                        startOffsetMillis = 0L,
                        playbackDurationMillis = 5_000L,
                        fileSizeBytes = 1024L,
                        createdAt = 1_000L,
                        updatedAt = 1_000L
                    )
                )
                migratedDb.bells().update(active.copy(audioAssetId = assetId, volume = 70))
                assertEquals(assetId, checkNotNull(migratedDb.bells().find(1)).audioAssetId)
                assertEquals(70, checkNotNull(migratedDb.bells().find(1)).volume)

                migratedDb.audioAssets().deleteById(assetId)
                assertNull(checkNotNull(migratedDb.bells().find(1)).audioAssetId)
                assertEquals(70, checkNotNull(migratedDb.bells().find(1)).volume)

                // Reconciliation after migration arms active and recovers permission-blocked only.
                assertTrue(migratedRepo.reconcile(rearmInDeliveryWindow = true).blockedIds.isEmpty())
                assertTrue(checkNotNull(migratedDb.bells().find(1)).isEnabled)
                assertFalse(checkNotNull(migratedDb.bells().find(2)).isEnabled)
                assertTrue(checkNotNull(migratedDb.bells().find(3)).isEnabled)
                assertFalse(checkNotNull(migratedDb.bells().find(4)).isEnabled)
                assertEquals(
                    ScheduleFailureReason.SCHEDULER_ERROR,
                    checkNotNull(migratedDb.bells().find(4)).failureReason
                )
            } finally {
                migratedDb.close()
            }
        } finally {
            context.deleteDatabase(migrationFile)
        }
    }

    @Test
    fun exactAlarmPermissionReceiverAndJobServiceRecoverOnlyPermissionBlockedBells() = runBlocking {
        val receiver = BellExactAlarmPermissionReceiver()
        val jobService = BellExactAlarmPermissionJobService()
        val finishCalls = CopyOnWriteArrayList<Boolean>()
        var dispatchCount = 0
        val enqueue: (android.content.Context) -> Boolean = {
            dispatchCount += 1
            true
        }
        val permissionAction = AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        try {
            // Ignored below Android 12 and for unrelated actions; dispatched on Android 12+.
            assertFalse(receiver.dispatch(context, Intent(permissionAction), Build.VERSION_CODES.R, enqueue))
            assertFalse(receiver.dispatch(context, Intent(Intent.ACTION_BOOT_COMPLETED), Build.VERSION_CODES.S, enqueue))
            assertEquals(0, dispatchCount)
            assertTrue(receiver.dispatch(context, Intent(permissionAction), Build.VERSION_CODES.S, enqueue))
            assertTrue(receiver.dispatch(context, Intent(permissionAction), Build.VERSION_CODES.TIRAMISU, enqueue))
            assertEquals(2, dispatchCount)

            val activeRepeat = repository.add("활성 반복", 8, 0, setOf(DayOfWeek.MONDAY))
            val manualDisabled = repository.add("직접 끔", 8, 30, setOf(DayOfWeek.MONDAY))
            repository.setEnabled(manualDisabled.id, false)
            alarms.accept = false
            val schedulerError = repository.add("시스템 실패", 9, 0, setOf(DayOfWeek.MONDAY))
            alarms.accept = true

            // Revoke permission in Settings; add one more bell while revoked and expire a one-time bell.
            val expiredOnce = repository.add("지날 1회", 8, 0, emptySet())
            alarms.active.clear()
            alarms.permission = false
            val addedWhileRevoked = repository.add("권한 부족", 9, 30, setOf(DayOfWeek.TUESDAY))
            repository.reconcile()

            // Permission is later granted past 08:01 so expiredOnce must retire instead of rescheduling.
            now = ZonedDateTime.parse("2026-12-14T08:02:00+09:00[Asia/Seoul]")
            alarms.permission = true
            assertTrue(jobService.startRecovery(repository) { finishCalls += it })
            withTimeout(10_000) { jobService.awaitWork() }
            reopen()

            assertEquals(listOf(false), finishCalls.toList())
            assertTrue(checkNotNull(db.bells().find(activeRepeat.id)).isEnabled)
            assertTrue(checkNotNull(db.bells().find(addedWhileRevoked.id)).isEnabled)
            assertFalse(checkNotNull(db.bells().find(expiredOnce.id)).isEnabled)
            assertEquals(ScheduleFailureReason.NONE, checkNotNull(db.bells().find(expiredOnce.id)).failureReason)
            assertFalse(checkNotNull(db.bells().find(manualDisabled.id)).isEnabled)
            assertFalse(checkNotNull(db.bells().find(schedulerError.id)).isEnabled)
            assertEquals(
                ScheduleFailureReason.SCHEDULER_ERROR,
                checkNotNull(db.bells().find(schedulerError.id)).failureReason
            )
            assertEquals(
                setOf(
                    activeRepeat.id to checkNotNull(db.bells().find(activeRepeat.id)).revision,
                    addedWhileRevoked.id to checkNotNull(db.bells().find(addedWhileRevoked.id)).revision
                ),
                alarms.active.keys
            )
        } finally {
            jobService.onDestroy()
        }
    }

    @Test
    fun exactAlarmPermissionJobServiceCoalescesFallsBackAndManifestRegistersComponents() {
        val expectedService = ComponentName(context, BellExactAlarmPermissionJobService::class.java)
        val pendingById = mutableMapOf<Int, JobInfo>()
        repeat(3) {
            assertTrue(BellExactAlarmPermissionJobService.enqueue(context) { info ->
                pendingById[info.id] = info
                JobScheduler.RESULT_SUCCESS
            })
        }
        assertEquals(setOf(EXACT_ALARM_PERMISSION_JOB_ID), pendingById.keys)
        val coalesced = pendingById.getValue(EXACT_ALARM_PERMISSION_JOB_ID)
        assertEquals(expectedService, coalesced.service)
        assertTrue(coalesced.isPersisted)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            assertTrue(coalesced.isExpedited)
        } else {
            assertEquals(0L, coalesced.maxExecutionDelayMillis)
        }

        val fallbackPending = mutableMapOf<Int, JobInfo>()
        assertTrue(BellExactAlarmPermissionJobService.enqueue(context) { info ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && info.isExpedited) {
                JobScheduler.RESULT_FAILURE
            } else {
                fallbackPending[info.id] = info
                JobScheduler.RESULT_SUCCESS
            }
        })
        val fallback = fallbackPending.getValue(EXACT_ALARM_PERMISSION_JOB_ID)
        assertTrue(fallback.isPersisted)
        assertEquals(0L, fallback.maxExecutionDelayMillis)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            assertFalse(fallback.isExpedited)
        }

        val scheduler = context.getSystemService(JobScheduler::class.java)!!
        try {
            scheduler.cancel(EXACT_ALARM_PERMISSION_JOB_ID)
            assertTrue(BellExactAlarmPermissionJobService.enqueue(context))
        } finally {
            scheduler.cancel(EXACT_ALARM_PERMISSION_JOB_ID)
        }

        val pm = context.packageManager
        val receiverComponent = ComponentName(context, BellExactAlarmPermissionReceiver::class.java)
        val receiverInfo = pm.getReceiverInfo(receiverComponent, 0)
        assertFalse(receiverInfo.exported)
        val matches = pm.queryBroadcastReceivers(
            Intent(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)
                .setPackage(context.packageName),
            0
        )
        assertTrue(
            matches.any { it.activityInfo.name == BellExactAlarmPermissionReceiver::class.java.name }
        )

        val serviceInfo = pm.getServiceInfo(expectedService, 0)
        assertFalse(serviceInfo.exported)
        assertEquals(JobService.PERMISSION_BIND, serviceInfo.permission)
    }

    @Test
    fun bootReceiverAndBootJobServiceRestoreSchedulesCoalesceAndRegisterInManifest() = runBlocking {
        val receiver = BellBootReceiver()
        val jobService = BellBootJobService()
        val finishCalls = CopyOnWriteArrayList<Boolean>()
        var dispatchCount = 0
        val enqueue: (android.content.Context) -> Boolean = {
            dispatchCount += 1
            true
        }
        try {
            assertFalse(receiver.dispatch(context, Intent(Intent.ACTION_TIME_CHANGED), enqueue))
            assertEquals(0, dispatchCount)
            assertTrue(receiver.dispatch(context, Intent(Intent.ACTION_BOOT_COMPLETED), enqueue))
            assertEquals(1, dispatchCount)

            val future = repository.add("재부팅 미래", 8, 30, setOf(DayOfWeek.MONDAY))
            val due = repository.add("재부팅 정각", 8, 0, emptySet())
            val expiredOnce = repository.add("재부팅 만료", 7, 50, emptySet())
            val manualOff = repository.add("직접 끔", 9, 0, emptySet())
            repository.setEnabled(manualOff.id, false)

            // Adjust expiredOnce trigger to the past (already expired at 08:00:10).
            val pastTrigger = ZonedDateTime.parse("2026-12-14T07:50:00+09:00[Asia/Seoul]")
                .toInstant().toEpochMilli()
            db.bells().update(checkNotNull(db.bells().find(expiredOnce.id)).copy(triggerAtMillis = pastTrigger))
            alarms.active.clear()
            reopen()
            now = ZonedDateTime.parse("2026-12-14T08:00:10+09:00[Asia/Seoul]")

            assertTrue(jobService.startRecovery(repository) { finishCalls += it })
            withTimeout(10_000) { jobService.awaitWork() }
            reopen()

            assertEquals(listOf(false), finishCalls.toList())
            val futureSaved = checkNotNull(db.bells().find(future.id))
            val dueSaved = checkNotNull(db.bells().find(due.id))
            assertTrue(futureSaved.isEnabled)
            assertTrue(dueSaved.isEnabled)
            assertFalse(checkNotNull(db.bells().find(expiredOnce.id)).isEnabled)
            assertFalse(checkNotNull(db.bells().find(manualOff.id)).isEnabled)
            assertEquals(
                setOf(future.id to futureSaved.revision, due.id to dueSaved.revision),
                alarms.active.keys
            )

            // JobInfo coalescing by BOOT_RECONCILE_JOB_ID, expedited fallback, and real JobScheduler acceptance.
            val expectedService = ComponentName(context, BellBootJobService::class.java)
            val pendingById = mutableMapOf<Int, JobInfo>()
            repeat(3) {
                assertTrue(BellBootJobService.enqueue(context) { info ->
                    pendingById[info.id] = info
                    JobScheduler.RESULT_SUCCESS
                })
            }
            assertEquals(setOf(BOOT_RECONCILE_JOB_ID), pendingById.keys)
            val coalesced = pendingById.getValue(BOOT_RECONCILE_JOB_ID)
            assertEquals(expectedService, coalesced.service)
            assertTrue(coalesced.isPersisted)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                assertTrue(coalesced.isExpedited)
            } else {
                assertEquals(0L, coalesced.maxExecutionDelayMillis)
            }

            val fallbackPending = mutableMapOf<Int, JobInfo>()
            assertTrue(BellBootJobService.enqueue(context) { info ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && info.isExpedited) {
                    JobScheduler.RESULT_FAILURE
                } else {
                    fallbackPending[info.id] = info
                    JobScheduler.RESULT_SUCCESS
                }
            })
            val fallback = fallbackPending.getValue(BOOT_RECONCILE_JOB_ID)
            assertTrue(fallback.isPersisted)
            assertEquals(0L, fallback.maxExecutionDelayMillis)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                assertFalse(fallback.isExpedited)
            }

            val scheduler = context.getSystemService(JobScheduler::class.java)!!
            try {
                scheduler.cancel(BOOT_RECONCILE_JOB_ID)
                assertTrue(BellBootJobService.enqueue(context))
            } finally {
                scheduler.cancel(BOOT_RECONCILE_JOB_ID)
            }

            val pm = context.packageManager
            val receiverComponent = ComponentName(context, BellBootReceiver::class.java)
            val receiverInfo = pm.getReceiverInfo(receiverComponent, 0)
            assertFalse(receiverInfo.exported)
            val matches = pm.queryBroadcastReceivers(
                Intent(Intent.ACTION_BOOT_COMPLETED).setPackage(context.packageName),
                0
            )
            assertTrue(matches.any { it.activityInfo.name == BellBootReceiver::class.java.name })

            val bootServiceInfo = pm.getServiceInfo(expectedService, 0)
            assertFalse(bootServiceInfo.exported)
            assertEquals(JobService.PERMISSION_BIND, bootServiceInfo.permission)
        } finally {
            jobService.onDestroy()
        }
    }

    @Test
    fun deliveryRecoveryJobServiceSchedulesPastWindowRetiresStrandedAndRegistersInManifest() = runBlocking {
        val jobService = BellDeliveryRecoveryJobService()
        val finishCalls = CopyOnWriteArrayList<Boolean>()
        try {
            val strandedOnce = repository.add("미정리 1회", 8, 0, emptySet())
            val strandedRepeat = repository.add("미정리 반복", 8, 0, setOf(DayOfWeek.MONDAY))
            val inWindowOnce = repository.add("창 내 1회", 8, 1, emptySet())
            val strandedOnceRev = checkNotNull(db.bells().find(strandedOnce.id)).revision
            val strandedRepeatRev = checkNotNull(db.bells().find(strandedRepeat.id)).revision
            val inWindowRev = checkNotNull(db.bells().find(inWindowOnce.id)).revision

            // AlarmManager already fired all three and removed their one-shot alarms.
            alarms.active.clear()
            // Run recovery at 08:01:05: 08:00 bells are >= 60s elapsed; 08:01 bell is still within 60s.
            now = ZonedDateTime.parse("2026-12-14T08:01:05+09:00[Asia/Seoul]")

            assertTrue(jobService.startRecovery(repository) { finishCalls += it })
            withTimeout(10_000) { jobService.awaitWork() }
            reopen()

            // First pass retires the elapsed 08:00 bells, does NOT re-arm inWindowOnce,
            // and requests reschedule (true) because inWindowOnce is still inside its 60s window!
            assertEquals(listOf(true), finishCalls.toList())
            assertFalse(checkNotNull(db.bells().find(strandedOnce.id)).isEnabled)
            val nextRepeat = checkNotNull(db.bells().find(strandedRepeat.id))
            assertTrue(nextRepeat.isEnabled)
            assertTrue(nextRepeat.revision > strandedRepeatRev)
            assertTrue(checkNotNull(db.bells().find(inWindowOnce.id)).isEnabled)
            assertFalse((inWindowOnce.id to inWindowRev) in alarms.active)
            assertFalse((strandedOnce.id to strandedOnceRev) in alarms.active)
            assertEquals(setOf(strandedRepeat.id to nextRepeat.revision), alarms.active.keys)

            // Rescheduled pass after 08:01's 60s window elapses retires inWindowOnce and finishes with false.
            now = ZonedDateTime.parse("2026-12-14T08:02:05+09:00[Asia/Seoul]")
            assertTrue(jobService.startRecovery(repository) { finishCalls += it })
            withTimeout(10_000) { jobService.awaitWork() }
            reopen()

            assertEquals(listOf(true, false), finishCalls.toList())
            assertFalse(checkNotNull(db.bells().find(inWindowOnce.id)).isEnabled)

            val expectedService = ComponentName(context, BellDeliveryRecoveryJobService::class.java)
            val scheduled = mutableMapOf<Int, JobInfo>()
            val baseTrigger = 1_000_000L
            // Pre-trigger escalation delays until trigger + 60s (> 60s from enqueue time).
            assertTrue(
                BellDeliveryRecoveryJobService.enqueue(
                    context = context,
                    triggerAtMillis = baseTrigger,
                    currentTimeMillis = baseTrigger - 5_000L
                ) { info ->
                    scheduled[info.id] = info
                    JobScheduler.RESULT_SUCCESS
                }
            )
            val preTriggerJob = scheduled.getValue(DELIVERY_RECOVERY_JOB_ID)
            assertEquals(expectedService, preTriggerJob.service)
            assertTrue(preTriggerJob.isPersisted)
            assertEquals(65_000L, preTriggerJob.minLatencyMillis)
            assertEquals(65_000L + DELIVERY_RECOVERY_DEADLINE_SLACK_MILLIS, preTriggerJob.maxExecutionDelayMillis)

            // Unknown trigger falls back to 60s minimum latency.
            assertTrue(BellDeliveryRecoveryJobService.enqueue(context) { info ->
                scheduled[info.id] = info
                JobScheduler.RESULT_SUCCESS
            })
            val defaultJob = scheduled.getValue(DELIVERY_RECOVERY_JOB_ID)
            assertEquals(DELIVERY_WINDOW_MILLIS, defaultJob.minLatencyMillis)
            assertEquals(
                DELIVERY_WINDOW_MILLIS + DELIVERY_RECOVERY_DEADLINE_SLACK_MILLIS,
                defaultJob.maxExecutionDelayMillis
            )

            val scheduler = context.getSystemService(JobScheduler::class.java)!!
            try {
                scheduler.cancel(DELIVERY_RECOVERY_JOB_ID)
                assertTrue(BellDeliveryRecoveryJobService.enqueue(context))
            } finally {
                scheduler.cancel(DELIVERY_RECOVERY_JOB_ID)
            }

            val serviceInfo = context.packageManager.getServiceInfo(expectedService, 0)
            assertFalse(serviceInfo.exported)
            assertEquals(JobService.PERMISSION_BIND, serviceInfo.permission)
        } finally {
            jobService.onDestroy()
        }
    }

    private class InterruptedRegistration : RuntimeException()

    private class TestAlarms : AlarmScheduler {
        val active: MutableMap<Pair<Long, Long>, Long> = ConcurrentHashMap()
        @Volatile var accept = true
        @Volatile var permission = true
        @Volatile var interruptRegistration = false
        @Volatile var onSchedule: ((Long, Long) -> Unit)? = null
        @Volatile var onCancel: ((Long, Long) -> Unit)? = null

        override fun canSchedule() = permission

        override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult {
            if (!permission) return ScheduleResult.PERMISSION_DENIED
            if (!accept) return ScheduleResult.FAILED
            active[id to revision] = triggerAtMillis
            onSchedule?.invoke(id, revision)
            if (interruptRegistration) {
                interruptRegistration = false
                throw InterruptedRegistration()
            }
            return ScheduleResult.SCHEDULED
        }

        override fun cancel(id: Long, revision: Long) {
            onCancel?.invoke(id, revision)
            active.remove(id to revision)
        }
    }
}
