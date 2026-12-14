package com.mksdr.tajonggak

import java.time.DayOfWeek
import java.time.ZonedDateTime
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BellRepositoryUnitTest {
    private lateinit var dao: FakeBellDao
    private lateinit var alarms: FakeAlarmScheduler
    private lateinit var repository: BellRepository
    private var now = ZonedDateTime.parse("2026-12-14T07:59:00+09:00[Asia/Seoul]")

    @Before
    fun setUp() {
        dao = FakeBellDao()
        alarms = FakeAlarmScheduler()
        repository = BellRepository(dao, alarms) { now }
    }

    @Test
    fun failDeliveryAdvancesRepeatingBellToNextOccurrenceAndInvalidatesOldRevision() = runBlocking {
        val bell = repository.add("월요일", 8, 0, setOf(DayOfWeek.MONDAY))
        val initial = checkNotNull(dao.find(bell.id))
        alarms.active.remove(bell.id to initial.revision)
        now = now.plusMinutes(1)

        repository.failDelivery(bell.id, initial.revision)

        val next = checkNotNull(dao.find(bell.id))
        assertTrue(next.isEnabled)
        assertFalse(next.scheduleFailed)
        assertTrue(next.revision > initial.revision)
        assertEquals(now.plusWeeks(1).toInstant().toEpochMilli(), next.triggerAtMillis)
        assertEquals(mapOf((bell.id to next.revision) to next.triggerAtMillis), alarms.active)
        assertFalse(repository.isCurrent(bell.id, initial.revision))
        assertFalse(repository.consume(bell.id, initial.revision))
    }

    @Test
    fun failDeliveryRecordsScheduleFailedWhenNextRepeatingScheduleIsRejected() = runBlocking {
        val bell = repository.add("월요일", 8, 0, setOf(DayOfWeek.MONDAY))
        val initial = checkNotNull(dao.find(bell.id))
        alarms.active.remove(bell.id to initial.revision)
        alarms.accept = false
        now = now.plusMinutes(1)

        repository.failDelivery(bell.id, initial.revision)

        val saved = checkNotNull(dao.find(bell.id))
        assertFalse(saved.isEnabled)
        assertTrue(saved.scheduleFailed)
        assertNull(saved.triggerAtMillis)
        assertTrue(saved.revision > initial.revision)
        assertTrue(alarms.active.isEmpty())
        assertFalse(repository.isCurrent(bell.id, initial.revision))
        assertFalse(repository.consume(bell.id, initial.revision))
    }

    @Test
    fun failDeliveryDisablesOneTimeBellWithoutRearming() = runBlocking {
        val bell = repository.add("한 번", 8, 0, emptySet())
        val initial = checkNotNull(dao.find(bell.id))
        alarms.active.remove(bell.id to initial.revision)
        now = now.plusMinutes(1)

        repository.failDelivery(bell.id, initial.revision)

        val retired = checkNotNull(dao.find(bell.id))
        assertFalse(retired.isEnabled)
        assertFalse(retired.scheduleFailed)
        assertNull(retired.triggerAtMillis)
        assertTrue(alarms.active.isEmpty())
        assertFalse(repository.isCurrent(bell.id, initial.revision))
        assertFalse(repository.consume(bell.id, initial.revision))
    }

    @Test
    fun failDeliveryBeforeTriggerAdvancesPastFailedOccurrenceInsteadOfRearming() = runBlocking {
        val bell = repository.add("매일", 8, 0, DayOfWeek.values().toSet())
        val initial = checkNotNull(dao.find(bell.id))
        val trigger = now.plusMinutes(1)
        alarms.active.remove(bell.id to initial.revision)
        now = trigger.minusSeconds(1)

        repository.failDelivery(bell.id, initial.revision)

        val next = checkNotNull(dao.find(bell.id))
        assertTrue(next.isEnabled)
        assertFalse(next.scheduleFailed)
        assertTrue(next.revision > initial.revision)
        assertEquals(trigger.plusDays(1).toInstant().toEpochMilli(), next.triggerAtMillis)
        assertEquals(mapOf((bell.id to next.revision) to next.triggerAtMillis), alarms.active)
    }

    @Test
    fun failDeliveryIgnoresSupersededDisabledOrDeletedBell() = runBlocking {
        val edited = repository.add("수정 전", 8, 0, setOf(DayOfWeek.MONDAY))
        val editedOldRev = checkNotNull(dao.find(edited.id)).revision
        repository.update(edited.id, "수정 후", 9, 15, setOf(DayOfWeek.TUESDAY))
        val editedSnapshot = checkNotNull(dao.find(edited.id))

        val disabled = repository.add("꺼짐", 8, 30, setOf(DayOfWeek.MONDAY))
        val disabledOldRev = checkNotNull(dao.find(disabled.id)).revision
        repository.setEnabled(disabled.id, false)
        val disabledSnapshot = checkNotNull(dao.find(disabled.id))

        val deleted = repository.add("삭제", 9, 0, setOf(DayOfWeek.MONDAY))
        val deletedOldRev = checkNotNull(dao.find(deleted.id)).revision
        repository.delete(deleted.id)

        val activeBefore = alarms.active.toMap()
        now = now.plusMinutes(1)

        repository.failDelivery(edited.id, editedOldRev)
        repository.failDelivery(disabled.id, disabledOldRev)
        repository.failDelivery(deleted.id, deletedOldRev)

        assertEquals(editedSnapshot, dao.find(edited.id))
        assertEquals(disabledSnapshot, dao.find(disabled.id))
        assertNull(dao.find(deleted.id))
        assertEquals(activeBefore, alarms.active)
    }

    @Test
    fun failDeliveryCalledTwiceIsIdempotent() = runBlocking {
        val bell = repository.add("월요일", 8, 0, setOf(DayOfWeek.MONDAY))
        val initial = checkNotNull(dao.find(bell.id))
        alarms.active.remove(bell.id to initial.revision)
        now = now.plusMinutes(1)

        repository.failDelivery(bell.id, initial.revision)
        val afterFirst = checkNotNull(dao.find(bell.id))
        val activeAfterFirst = alarms.active.toMap()

        repository.failDelivery(bell.id, initial.revision)

        assertEquals(afterFirst, dao.find(bell.id))
        assertEquals(activeAfterFirst, alarms.active)
    }

    @Test
    fun consumeAfterDeliveryWindowAdvancesRepeatingBellWithoutPlaying() = runBlocking {
        val bell = repository.add("월요일", 8, 0, setOf(DayOfWeek.MONDAY))
        val initial = checkNotNull(dao.find(bell.id))
        val trigger = now.plusMinutes(1)
        now = trigger.plusSeconds(60)

        assertFalse(repository.consume(bell.id, initial.revision))

        val next = checkNotNull(dao.find(bell.id))
        assertTrue(next.isEnabled)
        assertTrue(next.revision > initial.revision)
        assertEquals(trigger.plusWeeks(1).toInstant().toEpochMilli(), next.triggerAtMillis)
        assertEquals(mapOf((bell.id to next.revision) to next.triggerAtMillis), alarms.active)
    }

    @Test
    fun earlyConsumeRearmsSameOccurrenceWithoutAdvancing() = runBlocking {
        val bell = repository.add("정각", 8, 0, emptySet())
        val initial = checkNotNull(dao.find(bell.id))
        val trigger = now.plusMinutes(1)
        alarms.active.remove(bell.id to initial.revision)
        now = trigger.minusNanos(1_000_000)

        assertFalse(repository.consume(bell.id, initial.revision))
        assertEquals(initial, dao.find(bell.id))
        assertEquals(mapOf((bell.id to initial.revision) to trigger.toInstant().toEpochMilli()), alarms.active)
    }

    @Test
    fun failDeliveryIgnoresAlreadyQueuedDelivery() = runBlocking {
        val bell = repository.add("재생 대기 중", 8, 0, setOf(DayOfWeek.MONDAY))
        val initial = checkNotNull(dao.find(bell.id))
        val delivery = BellDelivery(bell.id, initial.revision)
        alarms.active.remove(bell.id to initial.revision)
        now = now.plusMinutes(1)
        val receivedAtMillis = now.toInstant().toEpochMilli()

        repository.withQueuedDelivery(delivery) {
            repository.failDelivery(bell.id, initial.revision)
            assertEquals(initial, dao.find(bell.id))
            assertTrue(repository.consume(bell.id, initial.revision, receivedAtMillis))
        }
    }

    @Test
    fun updateEnabledBellReschedulesAndInvalidatesPreviousRevision() = runBlocking {
        val bell = repository.add("아침", 8, 0, setOf(DayOfWeek.MONDAY))
        val initial = checkNotNull(dao.find(bell.id))
        val updatedDays = setOf(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY)

        val result = checkNotNull(repository.update(bell.id, "  점심  ", 12, 30, updatedDays))

        val expectedItem = BellItem(bell.id, "점심", 12, 30, updatedDays, isEnabled = true, scheduleFailed = false)
        assertEquals(BellUpdate(expectedItem, rescheduled = true), result)

        val saved = checkNotNull(dao.find(bell.id))
        assertEquals("점심", saved.name)
        assertEquals(12, saved.hour)
        assertEquals(30, saved.minute)
        assertEquals(updatedDays.toDaysMask(), saved.daysMask)
        assertTrue(saved.isEnabled)
        assertFalse(saved.scheduleFailed)
        assertTrue(saved.revision > initial.revision)
        val expectedTrigger = expectedItem.nextTrigger(now).toInstant().toEpochMilli()
        assertEquals(expectedTrigger, saved.triggerAtMillis)
        assertEquals(mapOf((bell.id to saved.revision) to expectedTrigger), alarms.active)
        assertFalse(repository.isCurrent(bell.id, initial.revision))
        assertFalse(repository.consume(bell.id, initial.revision))
    }

    @Test
    fun updateDisabledBellPreservesDisabledStateWithoutScheduling() = runBlocking {
        val bell = repository.add("아침", 8, 0, setOf(DayOfWeek.MONDAY))
        repository.setEnabled(bell.id, false)
        val beforeEdit = checkNotNull(dao.find(bell.id))
        alarms.permission = false

        val result = checkNotNull(repository.update(bell.id, " 저녁 ", 19, 45, emptySet()))

        val expectedItem = BellItem(bell.id, "저녁", 19, 45, emptySet(), isEnabled = false, scheduleFailed = false)
        assertEquals(BellUpdate(expectedItem, rescheduled = false), result)

        val saved = checkNotNull(dao.find(bell.id))
        assertEquals("저녁", saved.name)
        assertEquals(19, saved.hour)
        assertEquals(45, saved.minute)
        assertEquals(0, saved.daysMask)
        assertFalse(saved.isEnabled)
        assertFalse(saved.scheduleFailed)
        assertNull(saved.triggerAtMillis)
        assertEquals(beforeEdit.revision, saved.revision)
        assertTrue(alarms.active.isEmpty())
    }

    @Test
    fun updateDisabledFailedBellPreservesDisabledStateWithoutRescheduling() = runBlocking {
        alarms.permission = false
        val failed = repository.add("아침", 8, 0, setOf(DayOfWeek.MONDAY))
        assertFalse(failed.isEnabled)
        assertTrue(failed.scheduleFailed)

        val result = checkNotNull(repository.update(failed.id, "수정됨", 10, 0, setOf(DayOfWeek.FRIDAY)))

        val expectedItem = BellItem(
            failed.id, "수정됨", 10, 0, setOf(DayOfWeek.FRIDAY), isEnabled = false, scheduleFailed = true
        )
        assertEquals(BellUpdate(expectedItem, rescheduled = false), result)
        assertEquals(expectedItem, dao.find(failed.id)?.toItem())
        assertTrue(alarms.active.isEmpty())
    }

    @Test
    fun updateEnabledBellWhenPermissionRevokedInvalidatesOldAlarmAndRecoversAfterGrant() = runBlocking {
        val bell = repository.add("아침", 8, 0, setOf(DayOfWeek.MONDAY))
        val initial = checkNotNull(dao.find(bell.id))
        val updatedDays = setOf(DayOfWeek.WEDNESDAY)
        alarms.permission = false

        val result = checkNotNull(repository.update(bell.id, "수정 후", 9, 15, updatedDays))

        val failedItem = BellItem(bell.id, "수정 후", 9, 15, updatedDays, isEnabled = false, scheduleFailed = true)
        assertEquals(BellUpdate(failedItem, rescheduled = true), result)

        val failedRow = checkNotNull(dao.find(bell.id))
        assertFalse(failedRow.isEnabled)
        assertTrue(failedRow.scheduleFailed)
        assertNull(failedRow.triggerAtMillis)
        assertTrue(failedRow.revision > initial.revision)
        assertTrue(alarms.active.isEmpty())
        assertFalse(repository.isCurrent(bell.id, initial.revision))
        assertFalse(repository.consume(bell.id, initial.revision))

        alarms.permission = true
        val recovered = checkNotNull(repository.setEnabled(bell.id, true))
        val expectedRecovered = failedItem.copy(isEnabled = true, scheduleFailed = false)
        assertEquals(expectedRecovered, recovered)

        val recoveredRow = checkNotNull(dao.find(bell.id))
        val expectedTrigger = expectedRecovered.nextTrigger(now).toInstant().toEpochMilli()
        assertTrue(recoveredRow.revision > failedRow.revision)
        assertEquals(expectedTrigger, recoveredRow.triggerAtMillis)
        assertEquals(mapOf((bell.id to recoveredRow.revision) to expectedTrigger), alarms.active)
        assertFalse(repository.isCurrent(bell.id, initial.revision))
        assertFalse(repository.isCurrent(bell.id, failedRow.revision))
    }

    @Test
    fun updateMissingBellReturnsNull() = runBlocking {
        assertNull(repository.update(999L, "없는 종", 8, 0, emptySet()))
        assertTrue(alarms.active.isEmpty())
    }

    private class FakeBellDao : BellDao {
        private var nextId = 1L
        private val rows = LinkedHashMap<Long, BellEntity>()
        private val stream = MutableStateFlow<List<BellEntity>>(emptyList())

        private fun publish() {
            stream.value = rows.values.sortedWith(compareBy({ it.hour }, { it.minute }, { it.id }))
        }

        override fun observeAll(): Flow<List<BellEntity>> = stream

        override suspend fun find(id: Long): BellEntity? = synchronized(rows) { rows[id] }

        override suspend fun enabled(): List<BellEntity> =
            synchronized(rows) { rows.values.filter { it.isEnabled } }

        override suspend fun insert(bell: BellEntity): Long = synchronized(rows) {
            val id = if (bell.id == 0L) nextId++ else bell.id
            rows[id] = bell.copy(id = id)
            publish()
            id
        }

        override suspend fun update(bell: BellEntity) = synchronized(rows) {
            rows[bell.id] = bell
            publish()
        }

        override suspend fun delete(id: Long) = synchronized(rows) {
            rows.remove(id)
            publish()
        }
    }

    private class FakeAlarmScheduler : AlarmScheduler {
        val active = mutableMapOf<Pair<Long, Long>, Long>()
        var accept = true
        var permission = true

        override fun canSchedule() = permission

        override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): Boolean {
            if (!accept || !permission) return false
            active[id to revision] = triggerAtMillis
            return true
        }

        override fun cancel(id: Long, revision: Long) {
            active.remove(id to revision)
        }
    }
}
