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
}
