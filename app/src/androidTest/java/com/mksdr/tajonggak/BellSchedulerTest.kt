package com.mksdr.tajonggak

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Intent
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BellSchedulerTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val alarmManager = context.getSystemService(AlarmManager::class.java)!!
    private val scheduler = BellScheduler(context)

    private fun findOperation(id: Long, revision: Long): PendingIntent? {
        val intent = Intent(context, BellReceiver::class.java).apply {
            data = "bell://${context.packageName}/$id/$revision".toUri()
        }
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun findShowIntent(): PendingIntent? {
        val intent = Intent(context, MainActivity::class.java)
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    @Test
    fun scheduleRegistersAlarmClockWithShowIntentAndCancelRemovesIt() {
        assumeTrue("Exact alarm permission is required", scheduler.canSchedule())
        val id = 900_001L
        val revision = 1L
        val before = alarmManager.nextAlarmClock
        val trigger = System.currentTimeMillis() + 60_000L
        assumeTrue(
            "An earlier system alarm clock prevents asserting nextAlarmClock",
            before == null || before.triggerTime > trigger
        )
        try {
            assertEquals(ScheduleResult.SCHEDULED, scheduler.schedule(id, revision, trigger))
            assertNotNull(findOperation(id, revision))

            val next = alarmManager.nextAlarmClock
            assertNotNull("Expected scheduled AlarmClockInfo", next)
            assertEquals(trigger, next!!.triggerTime)
            assertNotNull("Expected showIntent on AlarmClockInfo", next.showIntent)
            assertEquals(context.packageName, next.showIntent!!.creatorPackage)
            assertNotNull(findShowIntent())

            scheduler.cancel(id, revision)
            assertNull(findOperation(id, revision))
            assertEquals(before?.triggerTime, alarmManager.nextAlarmClock?.triggerTime)
        } finally {
            scheduler.cancel(id, revision)
        }
    }

    @Test
    fun cancelingOneAlarmKeepsOtherAlarmScheduled() {
        assumeTrue("Exact alarm permission is required", scheduler.canSchedule())
        val firstId = 900_002L
        val secondId = 900_003L
        val revision = 1L
        val before = alarmManager.nextAlarmClock
        val firstTrigger = System.currentTimeMillis() + 60_000L
        val secondTrigger = firstTrigger + 60_000L
        assumeTrue(
            "An earlier system alarm clock prevents asserting nextAlarmClock",
            before == null || before.triggerTime > secondTrigger
        )
        try {
            assertEquals(ScheduleResult.SCHEDULED, scheduler.schedule(firstId, revision, firstTrigger))
            assertEquals(ScheduleResult.SCHEDULED, scheduler.schedule(secondId, revision, secondTrigger))

            val initialNext = alarmManager.nextAlarmClock
            assertNotNull("Expected first scheduled AlarmClockInfo", initialNext)
            assertEquals(firstTrigger, initialNext!!.triggerTime)

            scheduler.cancel(firstId, revision)
            assertNull(findOperation(firstId, revision))
            assertNotNull(findOperation(secondId, revision))

            val remainingNext = alarmManager.nextAlarmClock
            assertNotNull("Expected remaining scheduled AlarmClockInfo", remainingNext)
            assertEquals(secondTrigger, remainingNext!!.triggerTime)
            assertNotNull("Expected showIntent on remaining AlarmClockInfo", remainingNext.showIntent)
            assertEquals(context.packageName, remainingNext.showIntent!!.creatorPackage)
            assertNotNull(findShowIntent())
        } finally {
            scheduler.cancel(firstId, revision)
            scheduler.cancel(secondId, revision)
        }
    }
}
