package com.mksdr.tajonggak

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Intent
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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

    @Test
    fun scheduleRegistersAlarmClockWithShowIntentAndCancelRemovesIt() {
        assumeTrue("Exact alarm permission is required", scheduler.canSchedule())
        val id = 900_001L
        val revision = 1L
        val trigger = System.currentTimeMillis() + 60_000L
        try {
            assertTrue(scheduler.schedule(id, revision, trigger))
            assertNotNull(findOperation(id, revision))

            val next = alarmManager.nextAlarmClock
            assertNotNull(next)
            if (next != null && next.triggerTime == trigger) {
                assertNotNull(next.showIntent)
                assertEquals(context.packageName, next.showIntent?.creatorPackage)
            }

            scheduler.cancel(id, revision)
            assertNull(findOperation(id, revision))
            assertNotEquals(trigger, alarmManager.nextAlarmClock?.triggerTime)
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
        val firstTrigger = System.currentTimeMillis() + 60_000L
        val secondTrigger = firstTrigger + 60_000L
        try {
            assertTrue(scheduler.schedule(firstId, revision, firstTrigger))
            assertTrue(scheduler.schedule(secondId, revision, secondTrigger))

            scheduler.cancel(firstId, revision)
            assertNull(findOperation(firstId, revision))
            assertNotNull(findOperation(secondId, revision))

            val next = alarmManager.nextAlarmClock
            if (next != null && next.triggerTime == secondTrigger) {
                assertNotNull(next.showIntent)
                assertEquals(context.packageName, next.showIntent?.creatorPackage)
            }
        } finally {
            scheduler.cancel(firstId, revision)
            scheduler.cancel(secondId, revision)
        }
    }
}
