package com.mksdr.tajonggak

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.net.toUri
import java.time.ZonedDateTime

internal fun BellItem.nextTrigger(now: ZonedDateTime): ZonedDateTime {
    // Include day 7 when today's only selected time has already passed.
    return (0L..7L).asSequence()
        .map { now.toLocalDate().plusDays(it) }
        .filter { selectedDays.isEmpty() || it.dayOfWeek in selectedDays }
        .map { it.atTime(hour, minute).atZone(now.zone) }
        .first { it.isAfter(now) }
}

internal enum class ScheduleResult {
    SCHEDULED,
    PERMISSION_DENIED,
    FAILED
}

internal interface AlarmScheduler {
    fun canSchedule(): Boolean
    fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult
    fun cancel(id: Long, revision: Long)
}

internal class BellScheduler(
    private val context: Context,
    private val sdkInt: Int = Build.VERSION.SDK_INT
) : AlarmScheduler {
    private val alarms = context.getSystemService(AlarmManager::class.java)!!

    // canScheduleExactAlarms() only invokes the lambda when sdkInt >= Build.VERSION_CODES.S.
    @SuppressLint("NewApi")
    override fun canSchedule(): Boolean =
        canScheduleExactAlarms(sdkInt) { alarms.canScheduleExactAlarms() }

    // A distinct identity prevents an already dispatched intent from adopting a new revision.
    private fun operation(id: Long, revision: Long, flags: Int): PendingIntent? {
        val intent = Intent(context, BellReceiver::class.java).apply {
            data = "bell://${context.packageName}/$id/$revision".toUri()
        }
        return PendingIntent.getBroadcast(context, 0, intent, flags or PendingIntent.FLAG_IMMUTABLE)
    }

    // Shared activity intent for system alarm UI; never cancelled with an individual bell.
    private fun showIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult {
        if (!canSchedule()) return ScheduleResult.PERMISSION_DENIED
        return try {
            val alarm = checkNotNull(operation(id, revision, 0))
            // Alarm clocks avoid Doze's 9-minute idle throttling that would exceed the 60s window.
            val info = AlarmManager.AlarmClockInfo(triggerAtMillis, showIntent())
            alarms.setAlarmClock(info, alarm)
            ScheduleResult.SCHEDULED
        } catch (error: SecurityException) {
            Log.w("BellScheduler", "정확한 알람 권한이 없어 종소리를 예약하지 못했습니다.", error)
            cancel(id, revision)
            ScheduleResult.PERMISSION_DENIED
        } catch (error: RuntimeException) {
            // Permission can change during registration. The system also limits pending alarms.
            Log.w("BellScheduler", "종소리를 예약하지 못했습니다.", error)
            cancel(id, revision)
            if (!canSchedule()) ScheduleResult.PERMISSION_DENIED else ScheduleResult.FAILED
        }
    }

    override fun cancel(id: Long, revision: Long) {
        try {
            val alarm = operation(id, revision, PendingIntent.FLAG_NO_CREATE) ?: return
            alarms.cancel(alarm)
            alarm.cancel()
        } catch (error: RuntimeException) {
            // The receiver still checks Room if the system delivers this obsolete alarm.
            Log.w("BellScheduler", "이전 예약을 취소하지 못했습니다.", error)
        }
    }
}
