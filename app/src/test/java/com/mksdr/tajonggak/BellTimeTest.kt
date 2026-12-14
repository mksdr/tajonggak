package com.mksdr.tajonggak

import java.time.DayOfWeek
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class BellTimeTest {
    private val monday = ZonedDateTime.parse("2026-12-14T08:00:00+09:00[Asia/Seoul]")
    private val bell = BellItem(1, "아침", 8, 0, emptySet(), true)

    @Test
    fun maskUsesIsoWeekdaysAndRoundTripsAll128Combinations() {
        assertEquals(0, emptySet<DayOfWeek>().toDaysMask())
        assertEquals(1, setOf(DayOfWeek.MONDAY).toDaysMask())
        assertEquals(64, setOf(DayOfWeek.SUNDAY).toDaysMask())
        for (mask in 0..127) assertEquals(mask, mask.toDays().toDaysMask())
    }

    @Test
    fun oneTimeTriggerIsAlwaysInTheFuture() {
        assertEquals(monday, bell.nextTrigger(monday.minusSeconds(1)))
        assertEquals(monday.plusDays(1), bell.nextTrigger(monday))
        assertEquals(monday.plusDays(1), bell.nextTrigger(monday.plusMinutes(1)))
    }

    @Test
    fun weeklyTriggerCanBeExactlySevenDaysAway() {
        val weekly = bell.copy(selectedDays = setOf(DayOfWeek.MONDAY))
        assertEquals(monday.plusWeeks(1), weekly.nextTrigger(monday))
    }

    @Test
    fun nextRepeatUsesEarliestSelectedDayAcrossWeekBoundary() {
        val repeat = bell.copy(selectedDays = setOf(DayOfWeek.FRIDAY, DayOfWeek.MONDAY))
        assertEquals(monday.plusDays(4), repeat.nextTrigger(monday.plusHours(1)))
        assertEquals(monday.plusWeeks(1), repeat.nextTrigger(monday.plusDays(5)))
    }

    @Test
    fun dstSpringForwardUsesNewOffsetAndAdjustsGapTime() {
        val beforeDst = ZonedDateTime.parse("2026-03-07T09:00:00-05:00[America/New_York]")
        val morning = BellItem(2, "아침", 8, 0, DayOfWeek.values().toSet(), true)
        assertEquals(
            ZonedDateTime.parse("2026-03-08T08:00:00-04:00[America/New_York]"),
            morning.nextTrigger(beforeDst)
        )

        val beforeGap = ZonedDateTime.parse("2026-03-08T01:30:00-05:00[America/New_York]")
        val gapBell = BellItem(3, "새벽", 2, 30, emptySet(), true)
        assertEquals(
            ZonedDateTime.parse("2026-03-08T03:30:00-04:00[America/New_York]"),
            gapBell.nextTrigger(beforeGap)
        )
    }

    @Test
    fun dstFallBackUsesEarlierOffsetOnceWithoutRepeatingSameDay() {
        val beforeFallback = ZonedDateTime.parse("2026-10-31T09:00:00-04:00[America/New_York]")
        val morning = BellItem(4, "아침", 8, 0, DayOfWeek.values().toSet(), true)
        assertEquals(
            ZonedDateTime.parse("2026-11-01T08:00:00-05:00[America/New_York]"),
            morning.nextTrigger(beforeFallback)
        )

        val overlapBell = BellItem(5, "심야", 1, 30, DayOfWeek.values().toSet(), true)
        val beforeOverlap = ZonedDateTime.parse("2026-11-01T00:30:00-04:00[America/New_York]")
        val firstOccurrence = ZonedDateTime.parse("2026-11-01T01:30:00-04:00[America/New_York]")
        val repeatedHour = ZonedDateTime.parse("2026-11-01T01:15:00-05:00[America/New_York]")
        val nextDay = ZonedDateTime.parse("2026-11-02T01:30:00-05:00[America/New_York]")

        assertEquals(firstOccurrence, overlapBell.nextTrigger(beforeOverlap))
        assertEquals(nextDay, overlapBell.nextTrigger(firstOccurrence))
        assertEquals(nextDay, overlapBell.nextTrigger(repeatedHour))
    }
}
