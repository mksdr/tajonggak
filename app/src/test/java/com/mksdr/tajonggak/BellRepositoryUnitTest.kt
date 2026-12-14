package com.mksdr.tajonggak

import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

    @Test
    fun reconcileKeepsStoredFutureTriggerWhileRecalculateRecomputesForTimeAndZoneChange() = runBlocking {
        val bell = repository.add("아침", 8, 0, setOf(DayOfWeek.MONDAY))
        val initial = checkNotNull(dao.find(bell.id))
        val originalTrigger = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
            .toInstant().toEpochMilli()
        assertEquals(originalTrigger, initial.triggerAtMillis)

        // Same UTC instant, switched from Asia/Seoul (+09:00) to UTC (+00:00).
        now = now.withZoneSameInstant(ZoneId.of("UTC"))
        alarms.active.clear()

        repository.reconcile()

        val afterReconcile = checkNotNull(dao.find(bell.id))
        assertEquals(initial.revision, afterReconcile.revision)
        assertEquals(originalTrigger, afterReconcile.triggerAtMillis)
        assertEquals(mapOf((bell.id to initial.revision) to originalTrigger), alarms.active)

        repository.recalculateForTimeChange()

        val afterRecalculate = checkNotNull(dao.find(bell.id))
        val expectedUtcTrigger = ZonedDateTime.parse("2026-12-14T08:00:00Z[UTC]")
            .toInstant().toEpochMilli()
        assertTrue(afterRecalculate.isEnabled)
        assertFalse(afterRecalculate.scheduleFailed)
        assertEquals(initial.revision + 1, afterRecalculate.revision)
        assertEquals(expectedUtcTrigger, afterRecalculate.triggerAtMillis)
        assertEquals(mapOf((bell.id to afterRecalculate.revision) to expectedUtcTrigger), alarms.active)
        assertFalse(repository.isCurrent(bell.id, initial.revision))
        assertFalse(repository.consume(bell.id, initial.revision))
    }

    @Test
    fun recalculateForManualTimeChangeHandlesBackwardForwardAndDisabledBells() = runBlocking {
        // Added at 2026-12-14T07:59+09:00 (Monday): 07:00 schedules tomorrow, 08:00 schedules today.
        val onceSeven = repository.add("일곱 시 한 번", 7, 0, emptySet())
        val dailySeven = repository.add("일곱 시 매일", 7, 0, DayOfWeek.values().toSet())
        val weeklyEight = repository.add("여덟 시 월요일", 8, 0, setOf(DayOfWeek.MONDAY))
        val disabled = repository.add("꺼진 종", 7, 30, DayOfWeek.values().toSet())
        repository.setEnabled(disabled.id, false)

        val onceInitial = checkNotNull(dao.find(onceSeven.id))
        val dailyInitial = checkNotNull(dao.find(dailySeven.id))
        val weeklyInitial = checkNotNull(dao.find(weeklyEight.id))
        val disabledInitial = checkNotNull(dao.find(disabled.id))

        // Move device clock backward to 06:30 on the same day.
        now = ZonedDateTime.parse("2026-12-14T06:30:00+09:00[Asia/Seoul]")
        repository.recalculateForTimeChange()

        val todaySeven = ZonedDateTime.parse("2026-12-14T07:00:00+09:00[Asia/Seoul]")
            .toInstant().toEpochMilli()
        val todayEight = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
            .toInstant().toEpochMilli()

        val onceAfterBack = checkNotNull(dao.find(onceSeven.id))
        val dailyAfterBack = checkNotNull(dao.find(dailySeven.id))
        val weeklyAfterBack = checkNotNull(dao.find(weeklyEight.id))

        assertEquals(todaySeven, onceAfterBack.triggerAtMillis)
        assertEquals(onceInitial.revision + 1, onceAfterBack.revision)
        assertEquals(todaySeven, dailyAfterBack.triggerAtMillis)
        assertEquals(dailyInitial.revision + 1, dailyAfterBack.revision)
        // 08:00 still resolves to today 08:00 so it re-arms without bumping revision.
        assertEquals(todayEight, weeklyAfterBack.triggerAtMillis)
        assertEquals(weeklyInitial.revision, weeklyAfterBack.revision)
        assertEquals(disabledInitial, dao.find(disabled.id))
        assertEquals(
            mapOf(
                (onceSeven.id to onceAfterBack.revision) to todaySeven,
                (dailySeven.id to dailyAfterBack.revision) to todaySeven,
                (weeklyEight.id to weeklyAfterBack.revision) to todayEight
            ),
            alarms.active
        )
        assertFalse(repository.isCurrent(onceSeven.id, onceInitial.revision))
        assertFalse(repository.isCurrent(dailySeven.id, dailyInitial.revision))

        // Move device clock forward to 09:00 on the same day.
        now = ZonedDateTime.parse("2026-12-14T09:00:00+09:00[Asia/Seoul]")
        repository.recalculateForTimeChange()

        val tomorrowSeven = ZonedDateTime.parse("2026-12-15T07:00:00+09:00[Asia/Seoul]")
            .toInstant().toEpochMilli()
        val nextMondayEight = ZonedDateTime.parse("2026-12-21T08:00:00+09:00[Asia/Seoul]")
            .toInstant().toEpochMilli()

        val onceAfterForward = checkNotNull(dao.find(onceSeven.id))
        val dailyAfterForward = checkNotNull(dao.find(dailySeven.id))
        val weeklyAfterForward = checkNotNull(dao.find(weeklyEight.id))

        assertFalse(onceAfterForward.isEnabled)
        assertFalse(onceAfterForward.scheduleFailed)
        assertNull(onceAfterForward.triggerAtMillis)
        assertEquals(tomorrowSeven, dailyAfterForward.triggerAtMillis)
        assertEquals(nextMondayEight, weeklyAfterForward.triggerAtMillis)
        assertEquals(
            mapOf(
                (dailySeven.id to dailyAfterForward.revision) to tomorrowSeven,
                (weeklyEight.id to weeklyAfterForward.revision) to nextMondayEight
            ),
            alarms.active
        )
    }

    @Test
    fun recalculateForTimeChangeDisablesAlreadyPassedOneTimeBellWithoutRescheduling() = runBlocking {
        val exactBoundary = repository.add("정각 만료", 8, 0, emptySet())
        val futureOneTime = repository.add("오전 열 시", 10, 0, emptySet())

        val expiredInitial = checkNotNull(dao.find(exactBoundary.id))
        val futureInitial = checkNotNull(dao.find(futureOneTime.id))

        // Exactly 60 seconds after 08:00 (delivery window elapsed).
        now = ZonedDateTime.parse("2026-12-14T08:01:00+09:00[Asia/Seoul]")
        repository.recalculateForTimeChange()

        val retired = checkNotNull(dao.find(exactBoundary.id))
        assertFalse(retired.isEnabled)
        assertFalse(retired.scheduleFailed)
        assertNull(retired.triggerAtMillis)
        assertFalse(repository.isCurrent(exactBoundary.id, expiredInitial.revision))
        assertFalse(repository.consume(exactBoundary.id, expiredInitial.revision))

        val futureSaved = checkNotNull(dao.find(futureOneTime.id))
        assertTrue(futureSaved.isEnabled)
        assertEquals(futureInitial.revision, futureSaved.revision)
        assertEquals(futureInitial.triggerAtMillis, futureSaved.triggerAtMillis)
        assertEquals(
            mapOf((futureOneTime.id to futureSaved.revision) to futureSaved.triggerAtMillis),
            alarms.active
        )

        // Jump forward to the next day before 10:00: the previous day's 10:00 one-time bell must still retire.
        now = ZonedDateTime.parse("2026-12-15T09:00:00+09:00[Asia/Seoul]")
        repository.recalculateForTimeChange()

        val retiredFuture = checkNotNull(dao.find(futureOneTime.id))
        assertFalse(retiredFuture.isEnabled)
        assertFalse(retiredFuture.scheduleFailed)
        assertNull(retiredFuture.triggerAtMillis)
        assertTrue(alarms.active.isEmpty())
    }

    @Test
    fun recalculateForTimeChangeKeepsTimelyDeliveryInSameZoneButRetiresPastOneTimeAcrossTimezoneChange() = runBlocking {
        val sameZone = repository.add("정시", 8, 0, emptySet())
        val initialRev = checkNotNull(dao.find(sameZone.id)).revision

        // Small NTP forward adjustment (+30s) in the same timezone stays inside the 60s delivery window.
        now = ZonedDateTime.parse("2026-12-14T08:00:30+09:00[Asia/Seoul]")
        repository.recalculateForTimeChange()

        assertTrue(repository.isCurrent(sameZone.id, initialRev))
        assertTrue(repository.consume(sameZone.id, initialRev))
        assertFalse(repository.consume(sameZone.id, initialRev))

        // Reset to 07:59 KST and schedule both a one-time and repeating 08:00 bell.
        now = ZonedDateTime.parse("2026-12-14T07:59:00+09:00[Asia/Seoul]")
        val once = repository.add("1회", 8, 0, emptySet())
        val repeat = repository.add("반복", 8, 0, setOf(DayOfWeek.MONDAY))
        val onceRev = checkNotNull(dao.find(once.id)).revision
        val repeatRev = checkNotNull(dao.find(repeat.id)).revision

        // 30s past 08:00 KST (= 2026-12-13T23:00:30Z), timezone changes to UTC (23:00:30 local != 08:00).
        now = ZonedDateTime.parse("2026-12-13T23:00:30Z[UTC]")
        repository.recalculateForTimeChange()

        val retiredOnce = checkNotNull(dao.find(once.id))
        assertFalse(retiredOnce.isEnabled)
        assertFalse(retiredOnce.scheduleFailed)
        assertNull(retiredOnce.triggerAtMillis)
        assertFalse(repository.isCurrent(once.id, onceRev))

        val movedRepeat = checkNotNull(dao.find(repeat.id))
        val expectedUtcTrigger = ZonedDateTime.parse("2026-12-14T08:00:00Z[UTC]")
            .toInstant().toEpochMilli()
        assertTrue(movedRepeat.isEnabled)
        assertTrue(movedRepeat.revision > repeatRev)
        assertEquals(expectedUtcTrigger, movedRepeat.triggerAtMillis)
        assertEquals(mapOf((repeat.id to movedRepeat.revision) to expectedUtcTrigger), alarms.active)
    }

    @Test
    fun recalculateForTimezoneChangeHandlesWestwardAndEastwardShifts() = runBlocking {
        // Westward: Asia/Seoul (+09:00) -> UTC (+00:00) at 2026-12-13T22:50:00Z.
        now = ZonedDateTime.parse("2026-12-14T07:50:00+09:00[Asia/Seoul]")
        val once = repository.add("1회", 8, 0, emptySet())
        val monday = repository.add("월요일", 8, 0, setOf(DayOfWeek.MONDAY))
        val onceInitialRev = checkNotNull(dao.find(once.id)).revision
        val mondayInitialRev = checkNotNull(dao.find(monday.id)).revision

        now = now.withZoneSameInstant(ZoneId.of("UTC"))
        repository.recalculateForTimeChange()

        val expectedUtc = ZonedDateTime.parse("2026-12-14T08:00:00Z[UTC]").toInstant().toEpochMilli()
        val onceInUtc = checkNotNull(dao.find(once.id))
        val mondayInUtc = checkNotNull(dao.find(monday.id))
        assertEquals(expectedUtc, onceInUtc.triggerAtMillis)
        assertEquals(expectedUtc, mondayInUtc.triggerAtMillis)
        assertTrue(onceInUtc.revision > onceInitialRev)
        assertTrue(mondayInUtc.revision > mondayInitialRev)
        assertEquals(
            mapOf(
                (once.id to onceInUtc.revision) to expectedUtc,
                (monday.id to mondayInUtc.revision) to expectedUtc
            ),
            alarms.active
        )

        // Eastward: UTC (+00:00) -> Asia/Seoul (+09:00) at 2026-12-14T07:00:00Z (= 16:00 KST).
        // The stored one-time trigger (08:00Z) is still 1 hour in the future (> 07:00Z), so it
        // has not elapsed and recalculates to the next local 08:00 in Asia/Seoul (tomorrow).
        now = ZonedDateTime.parse("2026-12-14T07:00:00Z[UTC]").withZoneSameInstant(ZoneId.of("Asia/Seoul"))
        repository.recalculateForTimeChange()

        val expectedTomorrowKst = ZonedDateTime.parse("2026-12-15T08:00:00+09:00[Asia/Seoul]")
            .toInstant().toEpochMilli()
        val expectedNextMondayKst = ZonedDateTime.parse("2026-12-21T08:00:00+09:00[Asia/Seoul]")
            .toInstant().toEpochMilli()
        val onceInKst = checkNotNull(dao.find(once.id))
        val mondayInKst = checkNotNull(dao.find(monday.id))
        assertTrue(onceInKst.isEnabled)
        assertEquals(expectedTomorrowKst, onceInKst.triggerAtMillis)
        assertEquals(expectedNextMondayKst, mondayInKst.triggerAtMillis)
        assertEquals(
            mapOf(
                (once.id to onceInKst.revision) to expectedTomorrowKst,
                (monday.id to mondayInKst.revision) to expectedNextMondayKst
            ),
            alarms.active
        )
    }

    @Test
    fun recalculateForTimeChangeHandlesDstSpringForwardZoneAndClockChanges() = runBlocking {
        // Start in a fixed UTC-5 zone (no DST) the evening before US DST spring-forward.
        now = ZonedDateTime.parse("2026-03-07T22:00:00-05:00[America/Jamaica]")
        val morning = repository.add("아침", 8, 0, DayOfWeek.values().toSet())
        val gapBell = repository.add("새벽", 2, 30, DayOfWeek.values().toSet())

        val jamaicaMorning = ZonedDateTime.parse("2026-03-08T08:00:00-05:00[America/Jamaica]")
            .toInstant().toEpochMilli()
        assertEquals(jamaicaMorning, checkNotNull(dao.find(morning.id)).triggerAtMillis)

        // Switch to America/New_York: same current offset (-05:00), but 08:00 tomorrow is EDT (-04:00).
        now = now.withZoneSameInstant(ZoneId.of("America/New_York"))
        repository.recalculateForTimeChange()

        val edtMorning = ZonedDateTime.parse("2026-03-08T08:00:00-04:00[America/New_York]")
            .toInstant().toEpochMilli()
        val adjustedGap = ZonedDateTime.parse("2026-03-08T03:30:00-04:00[America/New_York]")
            .toInstant().toEpochMilli()
        val morningAfterDst = checkNotNull(dao.find(morning.id))
        val gapAfterDst = checkNotNull(dao.find(gapBell.id))
        assertEquals(edtMorning, morningAfterDst.triggerAtMillis)
        assertEquals(adjustedGap, gapAfterDst.triggerAtMillis)
        assertEquals(jamaicaMorning - 3_600_000L, edtMorning)

        // Manual clock shift backward across spring-forward from EDT to EST morning.
        now = ZonedDateTime.parse("2026-03-07T07:00:00-05:00[America/New_York]")
        repository.recalculateForTimeChange()

        val estMorning = ZonedDateTime.parse("2026-03-07T08:00:00-05:00[America/New_York]")
            .toInstant().toEpochMilli()
        val morningBackInEst = checkNotNull(dao.find(morning.id))
        assertEquals(estMorning, morningBackInEst.triggerAtMillis)
        assertEquals(edtMorning - 23L * 3_600_000L, estMorning)
        assertEquals(
            mapOf(
                (morning.id to morningBackInEst.revision) to estMorning,
                (gapBell.id to gapAfterDst.revision) to adjustedGap
            ),
            alarms.active
        )
    }

    @Test
    fun recalculateForTimeChangeHandlesDstFallBackOverlapWithoutDuplicateRing() = runBlocking {
        // Evening before US DST fall-back (2026-11-01 02:00 EDT -> 01:00 EST).
        now = ZonedDateTime.parse("2026-10-31T22:00:00-04:00[America/Santo_Domingo]")
        val morning = repository.add("아침", 8, 0, DayOfWeek.values().toSet())
        val santoDomingoMorning = ZonedDateTime.parse("2026-11-01T08:00:00-04:00[America/Santo_Domingo]")
            .toInstant().toEpochMilli()
        assertEquals(santoDomingoMorning, checkNotNull(dao.find(morning.id)).triggerAtMillis)

        // Switch to America/New_York: same current offset (-04:00), but tomorrow 08:00 is EST (-05:00).
        now = now.withZoneSameInstant(ZoneId.of("America/New_York"))
        repository.recalculateForTimeChange()

        val estMorning = ZonedDateTime.parse("2026-11-01T08:00:00-05:00[America/New_York]")
            .toInstant().toEpochMilli()
        assertEquals(estMorning, checkNotNull(dao.find(morning.id)).triggerAtMillis)
        assertEquals(santoDomingoMorning + 3_600_000L, estMorning)

        // Schedule overlap-hour bells (01:30) before DST fall-back.
        now = ZonedDateTime.parse("2026-11-01T00:30:00-04:00[America/New_York]")
        val dailyOverlap = repository.add("심야 매일", 1, 30, DayOfWeek.values().toSet())
        val onceOverlap = repository.add("심야 1회", 1, 30, emptySet())
        val dailyInitial = checkNotNull(dao.find(dailyOverlap.id))

        // Daily bell plays at the first 01:30 (-04:00) and advances to 2026-11-02T01:30-05:00.
        now = ZonedDateTime.parse("2026-11-01T01:30:00-04:00[America/New_York]")
        assertTrue(repository.consume(dailyOverlap.id, dailyInitial.revision))
        val dailyAfterConsume = checkNotNull(dao.find(dailyOverlap.id))
        val expectedNextDay = ZonedDateTime.parse("2026-11-02T01:30:00-05:00[America/New_York]")
            .toInstant().toEpochMilli()
        assertEquals(expectedNextDay, dailyAfterConsume.triggerAtMillis)

        // Clock is now in the repeated 01:xx hour (-05:00, after 01:30-04:00 has elapsed).
        now = ZonedDateTime.parse("2026-11-01T01:15:00-05:00[America/New_York]")
        repository.recalculateForTimeChange()

        val dailyAfterOverlap = checkNotNull(dao.find(dailyOverlap.id))
        val onceAfterOverlap = checkNotNull(dao.find(onceOverlap.id))
        // Daily 01:30 does not re-schedule a second ring on Nov 1.
        assertEquals(expectedNextDay, dailyAfterOverlap.triggerAtMillis)
        assertEquals(dailyAfterConsume.revision, dailyAfterOverlap.revision)
        // One-time 01:30 whose first occurrence already passed is disabled instead of rescheduled.
        assertFalse(onceAfterOverlap.isEnabled)
        assertFalse(onceAfterOverlap.scheduleFailed)
        assertNull(onceAfterOverlap.triggerAtMillis)
    }

    @Test
    fun recalculateForTimeChangeAvoidsDuplicateSchedulesAcrossRepeatedAndConcurrentCalls() = runBlocking {
        val bell = repository.add("아침", 8, 0, setOf(DayOfWeek.MONDAY))
        val initial = checkNotNull(dao.find(bell.id))
        now = now.withZoneSameInstant(ZoneId.of("UTC"))

        // Simulate back-to-back / concurrent TIMEZONE_CHANGED and TIME_SET broadcasts.
        List(4) { async { repository.recalculateForTimeChange() } }.awaitAll()
        repository.recalculateForTimeChange()

        val saved = checkNotNull(dao.find(bell.id))
        val expectedUtc = ZonedDateTime.parse("2026-12-14T08:00:00Z[UTC]").toInstant().toEpochMilli()
        assertEquals(initial.revision + 1, saved.revision)
        assertEquals(expectedUtc, saved.triggerAtMillis)
        assertEquals(mapOf((bell.id to saved.revision) to expectedUtc), alarms.active)
        assertEquals(1, alarms.active.size)
        assertFalse(repository.isCurrent(bell.id, initial.revision))
    }

    @Test
    fun recalculateForTimeChangePreservesQueuedDelivery() = runBlocking {
        val bell = repository.add("대기 중", 8, 0, emptySet())
        val initial = checkNotNull(dao.find(bell.id))
        val delivery = BellDelivery(bell.id, initial.revision)
        now = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val receivedAtMillis = now.toInstant().toEpochMilli()

        repository.withQueuedDelivery(delivery) {
            now = ZonedDateTime.parse("2026-12-14T09:00:00+09:00[Asia/Seoul]")
            repository.recalculateForTimeChange()
            assertEquals(initial, dao.find(bell.id))
            assertTrue(repository.consume(bell.id, initial.revision, receivedAtMillis))
        }
        assertTrue(alarms.active.isEmpty())
    }

    @Test
    fun recalculateForTimeChangeWithoutPermissionDefersRecoveryAndUpdatesTarget() = runBlocking {
        val expiredOnce = repository.add("만료", 8, 0, emptySet())
        val activeRepeat = repository.add("매주", 9, 0, setOf(DayOfWeek.MONDAY))
        val repeatInitial = checkNotNull(dao.find(activeRepeat.id))
        alarms.permission = false

        // Advance past 08:00 KST and switch to UTC so 09:00 needs a new UTC trigger.
        now = ZonedDateTime.parse("2026-12-13T23:05:00Z[UTC]")
        repository.recalculateForTimeChange()

        val retiredOnce = checkNotNull(dao.find(expiredOnce.id))
        assertFalse(retiredOnce.isEnabled)
        assertFalse(retiredOnce.scheduleFailed)
        assertNull(retiredOnce.triggerAtMillis)

        val deferredRepeat = checkNotNull(dao.find(activeRepeat.id))
        val expectedUtcNine = ZonedDateTime.parse("2026-12-14T09:00:00Z[UTC]").toInstant().toEpochMilli()
        assertTrue(deferredRepeat.isEnabled)
        assertFalse(deferredRepeat.scheduleFailed)
        assertEquals(expectedUtcNine, deferredRepeat.triggerAtMillis)
        assertTrue(deferredRepeat.revision > repeatInitial.revision)
        assertTrue(alarms.active.isEmpty())

        // If permission is restored before opening the app, reconcile arms the updated UTC target.
        alarms.permission = true
        assertTrue(repository.reconcile().isEmpty())
        assertEquals(mapOf((activeRepeat.id to deferredRepeat.revision) to expectedUtcNine), alarms.active)

        // If permission is revoked when opening the app, reconcile reports it for UI recovery.
        alarms.permission = false
        assertEquals(listOf(activeRepeat.id), repository.reconcile())
    }

    @Test
    fun recalculateForTimeChangeRecordsFailureWhenSchedulerRejectsWithPermission() = runBlocking {
        val bell = repository.add("매주", 8, 0, setOf(DayOfWeek.MONDAY))
        val initial = checkNotNull(dao.find(bell.id))
        alarms.accept = false
        now = now.withZoneSameInstant(ZoneId.of("UTC"))

        repository.recalculateForTimeChange()

        val saved = checkNotNull(dao.find(bell.id))
        assertFalse(saved.isEnabled)
        assertTrue(saved.scheduleFailed)
        assertNull(saved.triggerAtMillis)
        assertTrue(saved.revision > initial.revision)
        assertTrue(alarms.active.isEmpty())
        assertFalse(repository.isCurrent(bell.id, initial.revision))
    }

    @Test
    fun recalculateForTimeChangeCanResumeAfterCancellationBetweenBells() = runBlocking {
        val first = repository.add("첫째", 8, 0, setOf(DayOfWeek.MONDAY))
        val second = repository.add("둘째", 9, 0, setOf(DayOfWeek.MONDAY))
        val third = repository.add("셋째", 10, 0, setOf(DayOfWeek.MONDAY))
        val firstInitialRev = checkNotNull(dao.find(first.id)).revision
        val secondInitial = checkNotNull(dao.find(second.id))
        val thirdInitial = checkNotNull(dao.find(third.id))

        now = now.withZoneSameInstant(ZoneId.of("UTC"))
        val firstRescheduled = CompletableDeferred<Unit>()
        val allowContinue = CompletableDeferred<Unit>()
        alarms.onSchedule = { id, _ ->
            if (id == first.id && !firstRescheduled.isCompleted) {
                firstRescheduled.complete(Unit)
                runBlocking { withTimeout(10_000) { allowContinue.await() } }
            }
        }

        val job = launch {
            repository.recalculateForTimeChange()
        }
        try {
            withTimeout(10_000) { firstRescheduled.await() }
            // Simulate JobService.onStopJob cancelling after the first bell enters its atomic change.
            job.cancel(CancellationException("Job stopped by system"))
            allowContinue.complete(Unit)
            withTimeout(10_000) { job.join() }
        } finally {
            allowContinue.complete(Unit)
            alarms.onSchedule = null
        }

        val utcEight = ZonedDateTime.parse("2026-12-14T08:00:00Z[UTC]").toInstant().toEpochMilli()
        val utcNine = ZonedDateTime.parse("2026-12-14T09:00:00Z[UTC]").toInstant().toEpochMilli()
        val utcTen = ZonedDateTime.parse("2026-12-14T10:00:00Z[UTC]").toInstant().toEpochMilli()

        val firstMid = checkNotNull(dao.find(first.id))
        assertEquals(utcEight, firstMid.triggerAtMillis)
        assertEquals(firstInitialRev + 1, firstMid.revision)
        // Remaining bells were not touched after cancellation.
        assertEquals(secondInitial, dao.find(second.id))
        assertEquals(thirdInitial, dao.find(third.id))

        // Simulate JobScheduler rescheduling the job: already-updated bells do not duplicate.
        repository.recalculateForTimeChange()

        val firstFinal = checkNotNull(dao.find(first.id))
        val secondFinal = checkNotNull(dao.find(second.id))
        val thirdFinal = checkNotNull(dao.find(third.id))
        assertEquals(firstMid.revision, firstFinal.revision)
        assertEquals(utcEight, firstFinal.triggerAtMillis)
        assertEquals(utcNine, secondFinal.triggerAtMillis)
        assertEquals(utcTen, thirdFinal.triggerAtMillis)
        assertEquals(
            mapOf(
                (first.id to firstFinal.revision) to utcEight,
                (second.id to secondFinal.revision) to utcNine,
                (third.id to thirdFinal.revision) to utcTen
            ),
            alarms.active
        )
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
        var onSchedule: ((Long, Long) -> Unit)? = null

        override fun canSchedule() = permission

        override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): Boolean {
            if (!accept || !permission) return false
            active[id to revision] = triggerAtMillis
            onSchedule?.invoke(id, revision)
            return true
        }

        override fun cancel(id: Long, revision: Long) {
            active.remove(id to revision)
        }
    }
}
