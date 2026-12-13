package com.mksdr.tajonggak

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import java.time.DayOfWeek
import java.time.ZonedDateTime
import kotlin.random.Random

internal fun BellItem.nextTrigger(now: ZonedDateTime): ZonedDateTime {
    // Include day 7 when today's only selected time has already passed.
    return (0L..7L).asSequence()
        .map { now.toLocalDate().plusDays(it) }
        .filter { selectedDays.isEmpty() || it.dayOfWeek in selectedDays }
        .map { it.atTime(hour, minute).atZone(now.zone) }
        .first { it.isAfter(now) }
}

class BellScheduler(private val context: Context) {
    private val alarms = context.getSystemService(AlarmManager::class.java)!!

    fun canSchedule(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()

    private fun intentFor(id: Long) = Intent(context, BellReceiver::class.java).apply {
        data = Uri.parse("bell://${context.packageName}/$id")
    }

    fun schedule(bell: BellItem): Boolean {
        if (!canSchedule()) return false
        val intent = intentFor(bell.id).apply {
            putExtra("process", processId)
            putExtra("name", bell.name)
            putExtra("hour", bell.hour)
            putExtra("minute", bell.minute)
            putExtra("days", bell.selectedDays.map { it.value }.toIntArray())
        }
        val operation = PendingIntent.getBroadcast(
            context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val next = bell.nextTrigger(ZonedDateTime.now())
        return try {
            alarms.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP, next.toInstant().toEpochMilli(), operation
            )
            true
        } catch (_: SecurityException) {
            // Access can change between the permission check and the system call.
            operation.cancel()
            false
        }
    }

    fun cancel(id: Long) {
        val operation = PendingIntent.getBroadcast(
            context, 0, intentFor(id), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        alarms.cancel(operation)
        operation.cancel()
    }

    companion object {
        private val processId = Random.nextLong()

        internal fun resolve(intent: Intent): BellItem? {
            val id = intent.data?.lastPathSegment?.toLongOrNull() ?: return null
            BellRepository.find(id)?.let { return it.takeIf(BellItem::isEnabled) }
            // Ignore a deleted item. Only recover from extras after process recreation.
            if (intent.getLongExtra("process", processId) == processId) return null
            return BellItem(
                id = id,
                name = intent.getStringExtra("name") ?: return null,
                hour = intent.getIntExtra("hour", 0),
                minute = intent.getIntExtra("minute", 0),
                selectedDays = intent.getIntArrayExtra("days")
                    ?.map { DayOfWeek.of(it) }?.toSet() ?: return null,
                isEnabled = true
            )
        }
    }
}
