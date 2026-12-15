package com.mksdr.tajonggak

import android.os.Build
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap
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
    private var monotonicNow = 1_000L

    @Before
    fun setUp() {
        dao = FakeBellDao()
        alarms = FakeAlarmScheduler()
        repository = BellRepository(dao, alarms, monotonicNowMillis = { monotonicNow }) { now }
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
        repository.withQueuedDelivery(delivery) {
            repository.failDelivery(bell.id, initial.revision)
            assertEquals(initial, dao.find(bell.id))
            assertTrue(repository.consume(bell.id, initial.revision))
        }
    }

    @Test
    fun updateEnabledBellReschedulesAndInvalidatesPreviousRevision() = runBlocking {
        val bell = repository.add("아침", 8, 0, setOf(DayOfWeek.MONDAY))
        val initial = checkNotNull(dao.find(bell.id))
        val updatedDays = setOf(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY)

        val result = checkNotNull(repository.update(bell.id, "  점심  ", 12, 30, updatedDays))

        val expectedItem = BellItem(
            bell.id, "점심", 12, 30, updatedDays, isEnabled = true, failureReason = ScheduleFailureReason.NONE
        )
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

        val expectedItem = BellItem(
            bell.id, "저녁", 19, 45, emptySet(), isEnabled = false, failureReason = ScheduleFailureReason.NONE
        )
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
            failed.id,
            "수정됨",
            10,
            0,
            setOf(DayOfWeek.FRIDAY),
            isEnabled = false,
            failureReason = ScheduleFailureReason.PERMISSION_DENIED
        )
        assertEquals(BellUpdate(expectedItem, rescheduled = false), result)
        assertEquals(expectedItem, dao.find(failed.id)?.toItem())
        assertEquals(
            expectedItem.nextTrigger(now).toInstant().toEpochMilli(),
            dao.find(failed.id)?.pendingTriggerAtMillis
        )
        assertTrue(alarms.active.isEmpty())
    }

    @Test
    fun updateEnabledBellWhenPermissionRevokedInvalidatesOldAlarmAndRecoversAfterGrant() = runBlocking {
        val bell = repository.add("아침", 8, 0, setOf(DayOfWeek.MONDAY))
        val initial = checkNotNull(dao.find(bell.id))
        val updatedDays = setOf(DayOfWeek.WEDNESDAY)
        alarms.permission = false

        val result = checkNotNull(repository.update(bell.id, "수정 후", 9, 15, updatedDays))

        val failedItem = BellItem(
            bell.id,
            "수정 후",
            9,
            15,
            updatedDays,
            isEnabled = false,
            failureReason = ScheduleFailureReason.PERMISSION_DENIED
        )
        assertEquals(BellUpdate(failedItem, rescheduled = true), result)

        val failedRow = checkNotNull(dao.find(bell.id))
        assertFalse(failedRow.isEnabled)
        assertTrue(failedRow.scheduleFailed)
        assertEquals(ScheduleFailureReason.PERMISSION_DENIED, failedRow.failureReason)
        assertNull(failedRow.triggerAtMillis)
        assertEquals(
            failedItem.nextTrigger(now).toInstant().toEpochMilli(),
            failedRow.pendingTriggerAtMillis
        )
        assertTrue(failedRow.revision > initial.revision)
        assertTrue(alarms.active.isEmpty())
        assertFalse(repository.isCurrent(bell.id, initial.revision))
        assertFalse(repository.consume(bell.id, initial.revision))

        alarms.permission = true
        val recovered = checkNotNull(repository.setEnabled(bell.id, true))
        val expectedRecovered = failedItem.copy(isEnabled = true, failureReason = ScheduleFailureReason.NONE)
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
    fun recalculateForTimeChangePreservesQueuedDeliveryAndConsumeEnforces60SecondWindow() = runBlocking {
        // Timely queued bell stays protected from recalculateForTimeChange and plays within 60s.
        val timely = repository.add("정시 대기", 8, 0, emptySet())
        val timelyInitial = checkNotNull(dao.find(timely.id))
        now = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        repository.withQueuedDelivery(BellDelivery(timely.id, timelyInitial.revision)) {
            now = ZonedDateTime.parse("2026-12-14T08:00:59+09:00[Asia/Seoul]")
            repository.recalculateForTimeChange()
            assertEquals(timelyInitial, dao.find(timely.id))
            assertTrue(repository.consume(timely.id, timelyInitial.revision))
        }
        assertFalse(checkNotNull(dao.find(timely.id)).isEnabled)

        // When clock jumps past 60s while queued, recalculateForTimeChange still defers to service,
        // and consume() retires the occurrence without playing.
        now = ZonedDateTime.parse("2026-12-14T07:59:00+09:00[Asia/Seoul]")
        val expired = repository.add("만료 대기", 8, 0, emptySet())
        val expiredInitial = checkNotNull(dao.find(expired.id))
        now = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        repository.withQueuedDelivery(BellDelivery(expired.id, expiredInitial.revision)) {
            now = ZonedDateTime.parse("2026-12-14T09:00:00+09:00[Asia/Seoul]")
            repository.recalculateForTimeChange()
            assertEquals(expiredInitial, dao.find(expired.id))
            assertFalse(repository.consume(expired.id, expiredInitial.revision))
        }
        assertFalse(checkNotNull(dao.find(expired.id)).isEnabled)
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
        assertFalse(deferredRepeat.isEnabled)
        assertEquals(ScheduleFailureReason.PERMISSION_DENIED, deferredRepeat.failureReason)
        assertNull(deferredRepeat.triggerAtMillis)
        assertEquals(expectedUtcNine, deferredRepeat.pendingTriggerAtMillis)
        assertTrue(deferredRepeat.revision > repeatInitial.revision)
        assertTrue(alarms.active.isEmpty())

        // If permission is restored before opening the app, reconcile arms the updated UTC target.
        alarms.permission = true
        assertTrue(repository.reconcile().blockedIds.isEmpty())
        val recoveredRepeat = checkNotNull(dao.find(activeRepeat.id))
        assertTrue(recoveredRepeat.isEnabled)
        assertEquals(ScheduleFailureReason.NONE, recoveredRepeat.failureReason)
        assertNull(recoveredRepeat.pendingTriggerAtMillis)
        assertEquals(expectedUtcNine, recoveredRepeat.triggerAtMillis)
        assertEquals(mapOf((activeRepeat.id to recoveredRepeat.revision) to expectedUtcNine), alarms.active)

        // If permission is revoked when opening the app, reconcile reports it for UI recovery.
        alarms.permission = false
        val revoked = repository.reconcile()
        assertEquals(listOf(activeRepeat.id), revoked.blockedIds)
        assertEquals(listOf(activeRepeat.id), revoked.newlyBlockedIds)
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
        assertEquals(ScheduleFailureReason.SCHEDULER_ERROR, saved.failureReason)
        assertNull(saved.triggerAtMillis)
        assertNull(saved.pendingTriggerAtMillis)
        assertTrue(saved.revision > initial.revision)
        assertTrue(alarms.active.isEmpty())
        assertFalse(repository.isCurrent(bell.id, initial.revision))
    }

    @Test
    fun permissionRecoveryRestoresOnlyPermissionBlockedAndActiveBellsNotManualOrSchedulerErrors() = runBlocking {
        val activeRepeat = repository.add("활성 반복", 8, 0, setOf(DayOfWeek.MONDAY))
        val manualDisabled = repository.add("직접 끔", 8, 30, setOf(DayOfWeek.MONDAY))
        repository.setEnabled(manualDisabled.id, false)

        alarms.accept = false
        val schedulerError = repository.add("시스템 실패", 9, 0, setOf(DayOfWeek.MONDAY))
        assertEquals(ScheduleFailureReason.SCHEDULER_ERROR, schedulerError.failureReason)
        alarms.accept = true

        // Revoke exact alarm permission.
        alarms.permission = false
        val addedWhileRevoked = repository.add("권한 부족 추가", 9, 30, setOf(DayOfWeek.TUESDAY))
        val cancelledBlocked = repository.add("예약 취소 예정", 10, 0, setOf(DayOfWeek.WEDNESDAY))
        assertEquals(ScheduleFailureReason.PERMISSION_DENIED, addedWhileRevoked.failureReason)
        assertEquals(ScheduleFailureReason.PERMISSION_DENIED, cancelledBlocked.failureReason)

        // User explicitly cancels/disables one of the permission-blocked bells.
        val cancelled = checkNotNull(repository.setEnabled(cancelledBlocked.id, false))
        assertFalse(cancelled.isEnabled)
        assertEquals(ScheduleFailureReason.NONE, cancelled.failureReason)

        // First reconcile detects activeRepeat as newly blocked and reports both blocked bells.
        val firstReconcile = repository.reconcile()
        assertEquals(setOf(activeRepeat.id, addedWhileRevoked.id), firstReconcile.blockedIds.toSet())
        assertEquals(listOf(activeRepeat.id), firstReconcile.newlyBlockedIds)

        // Second reconcile while still revoked reports blockedIds without newlyBlockedIds.
        val secondReconcile = repository.reconcile()
        assertEquals(setOf(activeRepeat.id, addedWhileRevoked.id), secondReconcile.blockedIds.toSet())
        assertTrue(secondReconcile.newlyBlockedIds.isEmpty())

        // Restore exact alarm permission and recover.
        alarms.permission = true
        val recovered = repository.reconcile(rearmInDeliveryWindow = true)
        assertTrue(recovered.blockedIds.isEmpty())
        assertTrue(recovered.newlyBlockedIds.isEmpty())

        val recoveredActive = checkNotNull(dao.find(activeRepeat.id))
        val recoveredAdded = checkNotNull(dao.find(addedWhileRevoked.id))
        val stillManual = checkNotNull(dao.find(manualDisabled.id))
        val stillCancelled = checkNotNull(dao.find(cancelledBlocked.id))
        val stillSchedulerError = checkNotNull(dao.find(schedulerError.id))

        assertTrue(recoveredActive.isEnabled)
        assertEquals(ScheduleFailureReason.NONE, recoveredActive.failureReason)
        assertNull(recoveredActive.pendingTriggerAtMillis)

        assertTrue(recoveredAdded.isEnabled)
        assertEquals(ScheduleFailureReason.NONE, recoveredAdded.failureReason)
        assertNull(recoveredAdded.pendingTriggerAtMillis)

        // Manually disabled, explicitly cancelled, and non-permission failed bells must remain OFF.
        assertFalse(stillManual.isEnabled)
        assertEquals(ScheduleFailureReason.NONE, stillManual.failureReason)
        assertFalse(stillCancelled.isEnabled)
        assertEquals(ScheduleFailureReason.NONE, stillCancelled.failureReason)
        assertFalse(stillSchedulerError.isEnabled)
        assertEquals(ScheduleFailureReason.SCHEDULER_ERROR, stillSchedulerError.failureReason)

        assertEquals(
            setOf(activeRepeat.id to recoveredActive.revision, addedWhileRevoked.id to recoveredAdded.revision),
            alarms.active.keys
        )
    }

    @Test
    fun expiredOneTimeBellIsRetiredWithoutReschedulingForTomorrowOnPermissionRecovery() = runBlocking {
        // 2026-12-14 07:59 Monday
        val activeOnce = repository.add("만료될 활성 1회", 8, 0, emptySet())
        val activeRepeat = repository.add("만료 후 다음 주 반복", 8, 0, setOf(DayOfWeek.MONDAY))

        alarms.permission = false
        val addedOnceWhileRevoked = repository.add("만료될 대기 1회", 8, 0, emptySet())

        // Revoke detected at 07:59:30 before expiration.
        now = ZonedDateTime.parse("2026-12-14T07:59:30+09:00[Asia/Seoul]")
        val blockedBeforeExpiry = repository.reconcile()
        assertEquals(
            setOf(activeOnce.id, activeRepeat.id, addedOnceWhileRevoked.id),
            blockedBeforeExpiry.blockedIds.toSet()
        )

        // Time passes past the 60-second delivery window (08:01:00) before permission is restored.
        now = ZonedDateTime.parse("2026-12-14T08:01:00+09:00[Asia/Seoul]")
        val blockedAfterExpiry = repository.reconcile()
        assertEquals(listOf(activeRepeat.id), blockedAfterExpiry.blockedIds)

        val retiredActiveOnce = checkNotNull(dao.find(activeOnce.id))
        val retiredAddedOnce = checkNotNull(dao.find(addedOnceWhileRevoked.id))
        assertFalse(retiredActiveOnce.isEnabled)
        assertEquals(ScheduleFailureReason.NONE, retiredActiveOnce.failureReason)
        assertNull(retiredActiveOnce.pendingTriggerAtMillis)
        assertFalse(retiredAddedOnce.isEnabled)
        assertEquals(ScheduleFailureReason.NONE, retiredAddedOnce.failureReason)
        assertNull(retiredAddedOnce.pendingTriggerAtMillis)

        // When permission is finally restored, expired one-time bells stay OFF; repeating bell advances.
        alarms.permission = true
        assertTrue(repository.reconcile(rearmInDeliveryWindow = true).blockedIds.isEmpty())

        assertFalse(checkNotNull(dao.find(activeOnce.id)).isEnabled)
        assertFalse(checkNotNull(dao.find(addedOnceWhileRevoked.id)).isEnabled)
        val nextMonday = ZonedDateTime.parse("2026-12-21T08:00:00+09:00[Asia/Seoul]")
            .toInstant().toEpochMilli()
        val recoveredRepeat = checkNotNull(dao.find(activeRepeat.id))
        assertTrue(recoveredRepeat.isEnabled)
        assertEquals(nextMonday, recoveredRepeat.triggerAtMillis)
        assertEquals(mapOf((activeRepeat.id to recoveredRepeat.revision) to nextMonday), alarms.active)
    }

    @Test
    fun expiredActiveOneTimeBellRetiresEvenIfFirstReconcileRunsAfterExpiryWithoutPermission() = runBlocking {
        val activeOnce = repository.add("1회 종소리", 8, 0, emptySet())
        alarms.active.clear()
        alarms.permission = false

        // Jump straight past 08:00 + 60s delivery window before any reconcile runs.
        now = ZonedDateTime.parse("2026-12-14T08:05:00+09:00[Asia/Seoul]")
        val result = repository.reconcile()
        assertTrue(result.blockedIds.isEmpty())
        assertTrue(result.newlyBlockedIds.isEmpty())

        val retired = checkNotNull(dao.find(activeOnce.id))
        assertFalse(retired.isEnabled)
        assertEquals(ScheduleFailureReason.NONE, retired.failureReason)
        assertNull(retired.triggerAtMillis)
        assertNull(retired.pendingTriggerAtMillis)

        // Granting permission later must not resurrect the retired one-time bell.
        alarms.permission = true
        assertTrue(repository.reconcile(rearmInDeliveryWindow = true).blockedIds.isEmpty())
        assertFalse(checkNotNull(dao.find(activeOnce.id)).isEnabled)
        assertTrue(alarms.active.isEmpty())
    }

    @Test
    fun permissionRecoveryWithinDeliveryWindowRestoresOneTimeBellAndDoesNotResurrectAfterConsume() = runBlocking {
        val dueOnce = repository.add("정각 1회", 8, 0, emptySet())
        val futureOnce = repository.add("미래 1회", 8, 10, emptySet())
        val expectedDueTrigger = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
            .toInstant().toEpochMilli()
        val expectedFutureTrigger = ZonedDateTime.parse("2026-12-14T08:10:00+09:00[Asia/Seoul]")
            .toInstant().toEpochMilli()

        alarms.permission = false
        alarms.active.clear()
        repository.reconcile()

        // Permission restored 25 seconds past 08:00 (still inside the 60s delivery window).
        now = ZonedDateTime.parse("2026-12-14T08:00:25+09:00[Asia/Seoul]")
        alarms.permission = true
        assertTrue(repository.reconcile(rearmInDeliveryWindow = true).blockedIds.isEmpty())

        val recoveredDue = checkNotNull(dao.find(dueOnce.id))
        val recoveredFuture = checkNotNull(dao.find(futureOnce.id))
        assertTrue(recoveredDue.isEnabled)
        assertEquals(expectedDueTrigger, recoveredDue.triggerAtMillis)
        assertTrue(recoveredFuture.isEnabled)
        assertEquals(expectedFutureTrigger, recoveredFuture.triggerAtMillis)

        // The due bell plays and retires.
        assertTrue(repository.consume(dueOnce.id, recoveredDue.revision))
        assertFalse(checkNotNull(dao.find(dueOnce.id)).isEnabled)

        // Subsequent reconcile (e.g. onSettingsResult after broadcast recovery) must not re-enable it.
        assertTrue(repository.reconcile(rearmInDeliveryWindow = true).blockedIds.isEmpty())
        assertFalse(checkNotNull(dao.find(dueOnce.id)).isEnabled)
        assertEquals(
            mapOf((futureOnce.id to recoveredFuture.revision) to expectedFutureTrigger),
            alarms.active
        )
    }

    @Test
    fun backgroundRevocationFollowedByGrantInDeliveryWindowRearmsActiveBellOnly() = runBlocking {
        val activeOnce = repository.add("활성 1회", 8, 0, emptySet())
        val disabled = repository.add("꺼짐", 8, 0, emptySet())
        repository.setEnabled(disabled.id, false)
        val initialRev = checkNotNull(dao.find(activeOnce.id)).revision
        val expectedTrigger = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
            .toInstant().toEpochMilli()

        // System clears AlarmManager entries on revocation while app is closed (DB still enabled).
        alarms.active.clear()
        alarms.permission = false

        // Permission is granted back at 08:00:15 without opening the app in between.
        now = ZonedDateTime.parse("2026-12-14T08:00:15+09:00[Asia/Seoul]")
        alarms.permission = true
        assertTrue(repository.reconcile(rearmInDeliveryWindow = true).blockedIds.isEmpty())

        assertEquals(mapOf((activeOnce.id to initialRev) to expectedTrigger), alarms.active)
        assertFalse(checkNotNull(dao.find(disabled.id)).isEnabled)
    }

    @Test
    fun toctouPermissionDeniedDuringScheduleIsTrackedDistinctFromSchedulerError() = runBlocking {
        // Simulate canSchedule() returning true, then setAlarmClock() throwing SecurityException.
        alarms.forcedResult = ScheduleResult.PERMISSION_DENIED
        val blocked = repository.add("경합 실패", 8, 0, setOf(DayOfWeek.MONDAY))
        assertFalse(blocked.isEnabled)
        assertEquals(ScheduleFailureReason.PERMISSION_DENIED, blocked.failureReason)

        // Simulate non-permission scheduler failure while permission is granted.
        alarms.forcedResult = ScheduleResult.FAILED
        val sysFailed = repository.add("시스템 오류", 8, 30, setOf(DayOfWeek.MONDAY))
        assertFalse(sysFailed.isEnabled)
        assertEquals(ScheduleFailureReason.SCHEDULER_ERROR, sysFailed.failureReason)

        // When scheduling succeeds again, recovery restores ONLY the permission-denied bell.
        alarms.forcedResult = null
        assertTrue(repository.reconcile(rearmInDeliveryWindow = true).blockedIds.isEmpty())
        assertTrue(checkNotNull(dao.find(blocked.id)).isEnabled)
        assertFalse(checkNotNull(dao.find(sysFailed.id)).isEnabled)
        assertEquals(ScheduleFailureReason.SCHEDULER_ERROR, checkNotNull(dao.find(sysFailed.id)).failureReason)
    }

    @Test
    fun consumeAndFailDeliveryDistinguishPermissionDeniedFromSchedulerError() = runBlocking {
        val permBell = repository.add("권한 부족 반복", 8, 0, setOf(DayOfWeek.MONDAY))
        val errBell = repository.add("시스템 실패 반복", 8, 0, setOf(DayOfWeek.MONDAY))
        val permRev = checkNotNull(dao.find(permBell.id)).revision
        val errRev = checkNotNull(dao.find(errBell.id)).revision
        now = now.plusMinutes(1)

        alarms.permission = false
        assertTrue(repository.consume(permBell.id, permRev))
        assertEquals(ScheduleFailureReason.PERMISSION_DENIED, checkNotNull(dao.find(permBell.id)).failureReason)

        alarms.permission = true
        alarms.accept = false
        repository.failDelivery(errBell.id, errRev)
        assertEquals(ScheduleFailureReason.SCHEDULER_ERROR, checkNotNull(dao.find(errBell.id)).failureReason)

        // Permission recovery restores only the permission-denied repeating bell.
        alarms.accept = true
        assertTrue(repository.reconcile(rearmInDeliveryWindow = true).blockedIds.isEmpty())
        assertTrue(checkNotNull(dao.find(permBell.id)).isEnabled)
        assertFalse(checkNotNull(dao.find(errBell.id)).isEnabled)
    }

    @Test
    fun reconcileCanResumeAfterCancellationBetweenBellsWithoutDuplicateAlarms() = runBlocking {
        alarms.permission = false
        val first = repository.add("첫째", 8, 0, setOf(DayOfWeek.MONDAY))
        val second = repository.add("둘째", 9, 0, setOf(DayOfWeek.MONDAY))
        val manual = repository.add("직접 끔", 10, 0, setOf(DayOfWeek.MONDAY))
        repository.setEnabled(manual.id, false)

        alarms.permission = true
        val firstRecovered = CompletableDeferred<Unit>()
        val allowContinue = CompletableDeferred<Unit>()
        alarms.onSchedule = { id, _ ->
            if (id == first.id && !firstRecovered.isCompleted) {
                firstRecovered.complete(Unit)
                runBlocking { withTimeout(10_000) { allowContinue.await() } }
            }
        }

        val job = launch {
            repository.reconcile(rearmInDeliveryWindow = true)
        }
        try {
            withTimeout(10_000) { firstRecovered.await() }
            job.cancel(CancellationException("Job stopped by system"))
            allowContinue.complete(Unit)
            withTimeout(10_000) { job.join() }
        } finally {
            allowContinue.complete(Unit)
            alarms.onSchedule = null
        }

        val firstMid = checkNotNull(dao.find(first.id))
        assertTrue(firstMid.isEnabled)
        assertEquals(ScheduleFailureReason.PERMISSION_DENIED, checkNotNull(dao.find(second.id)).failureReason)
        assertEquals(ScheduleFailureReason.NONE, checkNotNull(dao.find(manual.id)).failureReason)

        // Resumed job finishes recovering remaining permission-blocked bells without touching manual.
        assertTrue(repository.reconcile(rearmInDeliveryWindow = true).blockedIds.isEmpty())

        val firstFinal = checkNotNull(dao.find(first.id))
        val secondFinal = checkNotNull(dao.find(second.id))
        val manualFinal = checkNotNull(dao.find(manual.id))
        assertEquals(firstMid.revision, firstFinal.revision)
        assertTrue(secondFinal.isEnabled)
        assertFalse(manualFinal.isEnabled)
        assertEquals(
            setOf(first.id to firstFinal.revision, second.id to secondFinal.revision),
            alarms.active.keys
        )
    }

    @Test
    fun bootWithoutPermissionMarksPermissionBlockedAndRecoversWhenPermissionReturns() = runBlocking {
        val validOnce = repository.add("유효 1회", 9, 0, emptySet())
        val expiredOnce = repository.add("만료 1회", 8, 0, emptySet())
        val manualDisabled = repository.add("직접 끔", 10, 0, emptySet())
        repository.setEnabled(manualDisabled.id, false)

        alarms.active.clear()
        alarms.permission = false
        now = ZonedDateTime.parse("2026-12-14T08:05:00+09:00[Asia/Seoul]")

        val bootBlocked = repository.reconcile(afterBoot = true)
        assertEquals(listOf(validOnce.id), bootBlocked.blockedIds)
        assertEquals(listOf(validOnce.id), bootBlocked.newlyBlockedIds)
        assertEquals(ScheduleFailureReason.PERMISSION_DENIED, checkNotNull(dao.find(validOnce.id)).failureReason)
        assertEquals(ScheduleFailureReason.NONE, checkNotNull(dao.find(expiredOnce.id)).failureReason)
        assertEquals(ScheduleFailureReason.NONE, checkNotNull(dao.find(manualDisabled.id)).failureReason)

        // Simulate OS upgrade to Android 13 (USE_EXACT_ALARM) or user granting permission before next boot/reconcile.
        alarms.permission = true
        assertTrue(repository.reconcile(afterBoot = true).blockedIds.isEmpty())
        assertTrue(checkNotNull(dao.find(validOnce.id)).isEnabled)
        assertFalse(checkNotNull(dao.find(expiredOnce.id)).isEnabled)
        assertFalse(checkNotNull(dao.find(manualDisabled.id)).isEnabled)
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

    @Test
    fun activeRowWithNullTriggerAtMillisIsSafelyRepairedOrHandledAcrossAllPaths() = runBlocking {
        val corruptForReconcile = dao.insert(
            BellEntity(
                name = "복구 대상",
                hour = 8,
                minute = 0,
                daysMask = setOf(DayOfWeek.MONDAY).toDaysMask(),
                isEnabled = true,
                triggerAtMillis = null,
                revision = 2L
            )
        )
        val corruptForFailDelivery = dao.insert(
            BellEntity(
                name = "인계 실패 대상",
                hour = 10,
                minute = 0,
                daysMask = 0,
                isEnabled = true,
                triggerAtMillis = null,
                revision = 4L
            )
        )

        // Delivery inspection and consume do not crash on null triggerAtMillis.
        assertEquals(DeliveryInspection.NotCurrent, repository.evaluateDelivery(corruptForReconcile, 2L))
        assertEquals(ConsumeOutcome.NOT_CURRENT, repository.consumeForPlayback(corruptForReconcile, 2L))

        // failDelivery retires one-time corrupt row without crashing.
        repository.failDelivery(corruptForFailDelivery, 4L)
        assertFalse(checkNotNull(dao.find(corruptForFailDelivery)).isEnabled)

        // reconcile repairs corruptForReconcile when permission is available.
        val expectedEight = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
            .toInstant().toEpochMilli()
        assertTrue(repository.reconcile().blockedIds.isEmpty())
        val repairedReconcile = checkNotNull(dao.find(corruptForReconcile))
        assertTrue(repairedReconcile.isEnabled)
        assertEquals(expectedEight, repairedReconcile.triggerAtMillis)
        assertEquals(expectedEight, alarms.active[corruptForReconcile to repairedReconcile.revision])

        // Insert corruptForRecalculate in isolation AFTER reconcile() and verify recalculateForTimeChange() repairs it.
        val corruptForRecalculate = dao.insert(
            BellEntity(
                name = "재계산 대상",
                hour = 9,
                minute = 0,
                daysMask = 0,
                isEnabled = true,
                triggerAtMillis = null,
                revision = 3L
            )
        )
        val expectedNine = ZonedDateTime.parse("2026-12-14T09:00:00+09:00[Asia/Seoul]")
            .toInstant().toEpochMilli()
        repository.recalculateForTimeChange()
        val repairedRecalc = checkNotNull(dao.find(corruptForRecalculate))
        assertTrue(repairedRecalc.isEnabled)
        assertTrue(repairedRecalc.revision > 3L)
        assertEquals(expectedNine, repairedRecalc.triggerAtMillis)
        assertEquals(expectedNine, alarms.active[corruptForRecalculate to repairedRecalc.revision])

        // Also test corrupt null-trigger rows during reconcile & recalculate WITHOUT permission in isolation.
        val noPermReconcile = dao.insert(
            BellEntity(
                name = "권한없음 복구",
                hour = 11,
                minute = 0,
                daysMask = setOf(DayOfWeek.MONDAY).toDaysMask(),
                isEnabled = true,
                triggerAtMillis = null,
                revision = 5L
            )
        )
        alarms.permission = false
        val blockedResult = repository.reconcile()
        assertTrue(noPermReconcile in blockedResult.blockedIds)
        assertEquals(
            ScheduleFailureReason.PERMISSION_DENIED,
            checkNotNull(dao.find(noPermReconcile)).failureReason
        )
        assertEquals(
            ZonedDateTime.parse("2026-12-14T11:00:00+09:00[Asia/Seoul]").toInstant().toEpochMilli(),
            checkNotNull(dao.find(noPermReconcile)).pendingTriggerAtMillis
        )

        val noPermRecalc = dao.insert(
            BellEntity(
                name = "권한없음 재계산",
                hour = 12,
                minute = 0,
                daysMask = setOf(DayOfWeek.MONDAY).toDaysMask(),
                isEnabled = true,
                triggerAtMillis = null,
                revision = 7L
            )
        )
        repository.recalculateForTimeChange()
        val recalcBlocked = checkNotNull(dao.find(noPermRecalc))
        assertFalse(recalcBlocked.isEnabled)
        assertEquals(ScheduleFailureReason.PERMISSION_DENIED, recalcBlocked.failureReason)
        assertEquals(
            ZonedDateTime.parse("2026-12-14T12:00:00+09:00[Asia/Seoul]").toInstant().toEpochMilli(),
            recalcBlocked.pendingTriggerAtMillis
        )
    }

    @Test
    fun deliveryWindowBoundary59999And60000InEvaluateAndConsume() = runBlocking {
        val bellA = repository.add("59999", 8, 0, emptySet())
        val revA = checkNotNull(dao.find(bellA.id)).revision
        val bellB = repository.add("60000", 8, 0, setOf(DayOfWeek.MONDAY))
        val revB = checkNotNull(dao.find(bellB.id)).revision
        val trigger = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val triggerMillis = trigger.toInstant().toEpochMilli()

        now = trigger.plusNanos(59_999_000_000L)
        assertEquals(DeliveryInspection.Playable(triggerMillis), repository.evaluateDelivery(bellA.id, revA))
        assertEquals(ConsumeOutcome.PLAYABLE, repository.consumeForPlayback(bellA.id, revA))
        assertFalse(checkNotNull(dao.find(bellA.id)).isEnabled)

        now = trigger.plusNanos(60_000_000_000L)
        assertEquals(DeliveryInspection.Expired(triggerMillis), repository.evaluateDelivery(bellB.id, revB))
        val advancedB = checkNotNull(dao.find(bellB.id))
        assertTrue(advancedB.isEnabled)
        assertTrue(advancedB.revision > revB)
        assertEquals(trigger.plusWeeks(1).toInstant().toEpochMilli(), advancedB.triggerAtMillis)
    }

    @Test
    fun handoffProtectionGuardsGapAgainstReconcileRecalculateDuplicatesAndExpiresByMonotonicTtl() = runBlocking {
        val bell = repository.add("인계 보호", 8, 0, setOf(DayOfWeek.MONDAY))
        val initial = checkNotNull(dao.find(bell.id))
        val delivery = BellDelivery(bell.id, initial.revision)
        now = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")

        // Launch competing reconcile, recalculateForTimeChange, duplicate beginHandoff, and failDelivery
        // concurrently against an in-progress beginHandoff() using a deterministic barrier.
        val enteredBeginHandoff = CompletableDeferred<Unit>()
        val releaseBeginHandoff = CompletableDeferred<Unit>()
        dao.onFind = { id ->
            if (id == bell.id && enteredBeginHandoff.complete(Unit)) {
                runBlocking { withTimeout(5_000) { releaseBeginHandoff.await() } }
            }
        }
        val acquired: HandoffStart.Acquired
        try {
            val handoffDeferred = async { repository.beginHandoff(delivery) }
            withTimeout(5_000) { enteredBeginHandoff.await() }

            alarms.permission = false
            now = ZonedDateTime.parse("2026-12-14T09:00:00+09:00[Asia/Seoul]")
            val competingDuplicate = async { repository.beginHandoff(delivery) }
            val competingReconcile = async { repository.reconcile() }
            val competingRecalc = async { repository.recalculateForTimeChange() }
            val competingFail = async { repository.failDelivery(bell.id, initial.revision) }

            releaseBeginHandoff.complete(Unit)
            acquired = withTimeout(5_000) { handoffDeferred.await() } as HandoffStart.Acquired
            assertEquals(HandoffStart.AlreadyInFlight, withTimeout(5_000) { competingDuplicate.await() })
            assertTrue(withTimeout(5_000) { competingReconcile.await() }.blockedIds.isEmpty())
            withTimeout(5_000) { competingRecalc.await() }
            withTimeout(5_000) { competingFail.await() }
        } finally {
            releaseBeginHandoff.complete(Unit)
            dao.onFind = null
        }
        assertEquals(initial, dao.find(bell.id))

        repository.markHandoffDispatched(acquired.token)
        // Duplicate handoff and concurrent reconcile/recalculate while dispatched must still be guarded.
        val dispatchedRace = listOf(
            async { assertEquals(HandoffStart.AlreadyInFlight, repository.beginHandoff(delivery)) },
            async { assertTrue(repository.reconcile().blockedIds.isEmpty()) },
            async { repository.recalculateForTimeChange() },
            async { repository.failDelivery(bell.id, initial.revision) }
        )
        withTimeout(5_000) { dispatchedRace.awaitAll() }
        assertEquals(initial, dao.find(bell.id))

        // Service adopts the handoff token seamlessly.
        val leaseId = repository.acquireServiceDelivery(delivery, acquired.token)
        // Monotonic time advancing past TTL does NOT expire a service-owned lease.
        monotonicNow += HANDOFF_TIMEOUT_MILLIS + 1_000L
        assertTrue(repository.hasProtectedDelivery(delivery))

        repository.releaseServiceDelivery(leaseId)
        assertFalse(repository.hasProtectedDelivery(delivery))
        assertEquals(0, repository.activeProtectedDeliveryCount())

        // If service never picks up a dispatched handoff, monotonic TTL prevents permanent leaks.
        alarms.permission = true
        now = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
        val leaked = repository.beginHandoff(delivery) as HandoffStart.Acquired
        repository.markHandoffDispatched(leaked.token)
        assertTrue(repository.hasProtectedDelivery(delivery))
        monotonicNow += HANDOFF_TIMEOUT_MILLIS
        assertFalse(repository.hasProtectedDelivery(delivery))
        assertEquals(0, repository.activeProtectedDeliveryCount())

        // cancelHandoff and failHandoff clean up immediately without leaving leaks.
        val cancelled = repository.beginHandoff(delivery) as HandoffStart.Acquired
        repository.cancelHandoff(cancelled.token)
        assertFalse(repository.hasProtectedDelivery(delivery))

        val failed = repository.beginHandoff(delivery) as HandoffStart.Acquired
        repository.failHandoff(failed.token, delivery)
        assertFalse(repository.hasProtectedDelivery(delivery))
        assertTrue(checkNotNull(dao.find(bell.id)).revision > initial.revision)
    }

    @Test
    fun acquireServiceDeliveryNeverRemovesDifferentDeliverysPendingHandoffOnTokenCollision() = runBlocking {
        val bellA = repository.add("재전달 A", 8, 0, setOf(DayOfWeek.MONDAY))
        val bellB = repository.add("신규 인계 B", 8, 0, setOf(DayOfWeek.MONDAY))
        val rowA = checkNotNull(dao.find(bellA.id))
        val rowB = checkNotNull(dao.find(bellB.id))
        val deliveryA = BellDelivery(bellA.id, rowA.revision)
        val deliveryB = BellDelivery(bellB.id, rowB.revision)
        now = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")

        // In the new process, delivery B receives token 1.
        val handoffB = repository.beginHandoff(deliveryB) as HandoffStart.Acquired
        repository.markHandoffDispatched(handoffB.token)

        // A redelivered intent for delivery A arrives carrying colliding token 1 from the old process.
        val leaseA = repository.acquireServiceDelivery(deliveryA, handoffToken = handoffB.token)
        try {
            // Delivery B's pending handoff protection MUST still be intact!
            assertTrue(repository.hasProtectedDelivery(deliveryB))
            alarms.permission = false
            assertTrue(repository.reconcile().blockedIds.isEmpty())
            assertEquals(rowB, dao.find(bellB.id))
        } finally {
            repository.releaseServiceDelivery(leaseA)
            repository.cancelHandoff(handoffB.token)
        }
        assertEquals(0, repository.activeProtectedDeliveryCount())
    }

    @Test
    fun bellSchedulerHandlesExceptionsSdkVersionsAndAlwaysCancelsPendingIntent() {
        var canScheduleFlag = true
        var throwOnCanSchedule = false
        var throwOnSet: RuntimeException? = null
        var throwOnCancelAlarm = false
        var handleCancelled = 0
        var alarmCancelled = 0

        val handle = object : AlarmOperationHandle {
            override fun cancel() {
                handleCancelled += 1
            }
        }
        val gateway = object : AlarmManagerGateway {
            override fun canScheduleExactAlarms(): Boolean {
                if (throwOnCanSchedule) throw IllegalStateException("IPC error")
                return canScheduleFlag
            }

            override fun createOperation(id: Long, revision: Long): AlarmOperationHandle = handle
            override fun findOperation(id: Long, revision: Long): AlarmOperationHandle = handle
            override fun setAlarmClock(triggerAtMillis: Long, operation: AlarmOperationHandle) {
                throwOnSet?.let { throw it }
            }

            override fun cancelAlarm(operation: AlarmOperationHandle) {
                alarmCancelled += 1
                if (throwOnCancelAlarm) throw RuntimeException("AlarmManager cancel failed")
            }
        }

        // SecurityException on Android 12+ maps to PERMISSION_DENIED and cancels operation.
        val schedulerS = BellScheduler(gateway, sdkInt = Build.VERSION_CODES.S) { _, _ -> }
        throwOnSet = SecurityException("Denied")
        assertEquals(ScheduleResult.PERMISSION_DENIED, schedulerS.schedule(1L, 1L, 1_000L))
        assertEquals(1, alarmCancelled)
        assertEquals(1, handleCancelled)

        // SecurityException on Android 11 (< S) maps to FAILED (no exact alarm permission model).
        val schedulerR = BellScheduler(gateway, sdkInt = Build.VERSION_CODES.R) { _, _ -> }
        assertEquals(ScheduleResult.FAILED, schedulerR.schedule(1L, 1L, 1_000L))

        // RuntimeException with permission still granted (or IPC failure checking it) maps to FAILED.
        throwOnSet = IllegalStateException("Too many alarms")
        canScheduleFlag = true
        assertEquals(ScheduleResult.FAILED, schedulerS.schedule(1L, 1L, 1_000L))
        throwOnCanSchedule = true
        assertEquals(ScheduleResult.FAILED, schedulerS.schedule(1L, 1L, 1_000L))
        throwOnCanSchedule = false

        // RuntimeException when permission was revoked mid-call maps to PERMISSION_DENIED.
        throwOnSet = RuntimeException("Revoked mid-call")
        val revokingGateway = object : AlarmManagerGateway by gateway {
            private var calls = 0
            override fun canScheduleExactAlarms(): Boolean = calls++ == 0
        }
        val revokingScheduler = BellScheduler(revokingGateway, sdkInt = Build.VERSION_CODES.S) { _, _ -> }
        assertEquals(ScheduleResult.PERMISSION_DENIED, revokingScheduler.schedule(1L, 1L, 1_000L))

        // cancel() still cancels PendingIntent even when AlarmManager.cancel() throws.
        val beforeHandleCancelled = handleCancelled
        throwOnCancelAlarm = true
        schedulerS.cancel(1L, 1L)
        assertEquals(beforeHandleCancelled + 1, handleCancelled)
    }

    @Test
    fun bootCompletedActionMatcherAcceptsOnlyBootCompleted() {
        assertTrue(isBootCompletedAction("android.intent.action.BOOT_COMPLETED"))
        assertFalse(isBootCompletedAction("android.intent.action.TIME_SET"))
        assertFalse(isBootCompletedAction(null))
    }

    @Test
    fun deliveryRecoveryDelayAndDeferredInWindowReconcileHandlePreTriggerAndInWindowBells() = runBlocking {
        val triggerMillis = 1_000_000L
        // Pre-trigger escalation waits past trigger + 60s (> 60s total).
        assertEquals(65_000L, deliveryRecoveryDelayMillis(triggerMillis, triggerMillis - 5_000L))
        // Mid-window escalation waits only the remaining portion of the 60s window.
        assertEquals(45_000L, deliveryRecoveryDelayMillis(triggerMillis, triggerMillis + 15_000L))
        // Already-expired occurrence schedules immediately.
        assertEquals(0L, deliveryRecoveryDelayMillis(triggerMillis, triggerMillis + 70_000L))
        // Unknown trigger falls back to 60s.
        assertEquals(DELIVERY_WINDOW_MILLIS, deliveryRecoveryDelayMillis(null, triggerMillis))

        // Reconcile with rearmInDeliveryWindow=false reports unprotected in-window bells in deferredInWindowIds.
        val bell = repository.add("창 내 미정리", 8, 0, emptySet())
        alarms.active.clear()
        now = ZonedDateTime.parse("2026-12-14T08:00:30+09:00[Asia/Seoul]")
        val firstPass = repository.reconcile(rearmInDeliveryWindow = false)
        assertEquals(listOf(bell.id), firstPass.deferredInWindowIds)
        assertTrue(alarms.active.isEmpty())
        assertTrue(checkNotNull(dao.find(bell.id)).isEnabled)

        // Once the 60s window expires, reconcile retires the bell and deferredInWindowIds is empty.
        now = ZonedDateTime.parse("2026-12-14T08:01:00+09:00[Asia/Seoul]")
        val secondPass = repository.reconcile(rearmInDeliveryWindow = false)
        assertTrue(secondPass.deferredInWindowIds.isEmpty())
        assertFalse(checkNotNull(dao.find(bell.id)).isEnabled)
    }

    private class FakeBellDao : BellDao {
        private var nextId = 1L
        private val rows = LinkedHashMap<Long, BellEntity>()
        private val stream = MutableStateFlow<List<BellEntity>>(emptyList())
        @Volatile var onFind: ((Long) -> Unit)? = null

        private fun publish() {
            stream.value = rows.values.sortedWith(compareBy({ it.hour }, { it.minute }, { it.id }))
        }

        override fun observeAll(): Flow<List<BellEntity>> = stream

        override suspend fun find(id: Long): BellEntity? {
            onFind?.invoke(id)
            return synchronized(rows) { rows[id] }
        }

        override suspend fun enabled(): List<BellEntity> =
            synchronized(rows) { rows.values.filter { it.isEnabled } }

        override suspend fun activeOrFailedWith(reason: ScheduleFailureReason): List<BellEntity> =
            synchronized(rows) { rows.values.filter { it.isEnabled || it.failureReason == reason } }

        override suspend fun findByAudioAssetId(audioAssetId: Long): List<BellEntity> =
            synchronized(rows) {
                rows.values
                    .filter { it.audioAssetId == audioAssetId }
                    .sortedWith(compareBy({ it.hour }, { it.minute }, { it.id }))
            }

        override suspend fun countByAudioAssetId(audioAssetId: Long): Int =
            synchronized(rows) { rows.values.count { it.audioAssetId == audioAssetId } }

        override suspend fun clearAudioAssetReference(audioAssetId: Long): Int = synchronized(rows) {
            var cleared = 0
            for ((id, bell) in rows.entries.toList()) {
                if (bell.audioAssetId == audioAssetId) {
                    rows[id] = bell.copy(audioAssetId = null)
                    cleared += 1
                }
            }
            if (cleared > 0) publish()
            cleared
        }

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
        val active: MutableMap<Pair<Long, Long>, Long> = ConcurrentHashMap()
        @Volatile var accept = true
        @Volatile var permission = true
        @Volatile var forcedResult: ScheduleResult? = null
        @Volatile var onSchedule: ((Long, Long) -> Unit)? = null

        override fun canSchedule() = permission

        override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult {
            forcedResult?.let { return it }
            if (!permission) return ScheduleResult.PERMISSION_DENIED
            if (!accept) return ScheduleResult.FAILED
            active[id to revision] = triggerAtMillis
            onSchedule?.invoke(id, revision)
            return ScheduleResult.SCHEDULED
        }

        override fun cancel(id: Long, revision: Long) {
            active.remove(id to revision)
        }
    }
}
