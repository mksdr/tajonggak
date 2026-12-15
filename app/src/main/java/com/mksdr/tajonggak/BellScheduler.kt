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

internal interface AlarmOperationHandle {
    fun cancel()
}

internal interface AlarmManagerGateway {
    fun canScheduleExactAlarms(): Boolean
    fun createOperation(id: Long, revision: Long): AlarmOperationHandle?
    fun findOperation(id: Long, revision: Long): AlarmOperationHandle?
    fun setAlarmClock(triggerAtMillis: Long, operation: AlarmOperationHandle)
    fun cancelAlarm(operation: AlarmOperationHandle)
}

private class AndroidAlarmOperationHandle(val pendingIntent: PendingIntent) : AlarmOperationHandle {
    override fun cancel() {
        pendingIntent.cancel()
    }
}

private class AndroidAlarmManagerGateway(private val context: Context) : AlarmManagerGateway {
    private val alarms = context.getSystemService(AlarmManager::class.java)!!

    // BellScheduler.canSchedule() only invokes this when sdkInt >= Build.VERSION_CODES.S.
    @SuppressLint("NewApi")
    override fun canScheduleExactAlarms(): Boolean = alarms.canScheduleExactAlarms()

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

    override fun createOperation(id: Long, revision: Long): AlarmOperationHandle? =
        operation(id, revision, 0)?.let(::AndroidAlarmOperationHandle)

    override fun findOperation(id: Long, revision: Long): AlarmOperationHandle? =
        operation(id, revision, PendingIntent.FLAG_NO_CREATE)?.let(::AndroidAlarmOperationHandle)

    override fun setAlarmClock(triggerAtMillis: Long, operation: AlarmOperationHandle) {
        val handle = operation as AndroidAlarmOperationHandle
        val info = AlarmManager.AlarmClockInfo(triggerAtMillis, showIntent())
        alarms.setAlarmClock(info, handle.pendingIntent)
    }

    override fun cancelAlarm(operation: AlarmOperationHandle) {
        val handle = operation as AndroidAlarmOperationHandle
        alarms.cancel(handle.pendingIntent)
    }
}

internal class BellScheduler internal constructor(
    private val gateway: AlarmManagerGateway,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val logWarning: (String, Throwable) -> Unit = { message, error ->
        Log.w("BellScheduler", message, error)
    }
) : AlarmScheduler {
    constructor(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT
    ) : this(AndroidAlarmManagerGateway(context), sdkInt)

    override fun canSchedule(): Boolean =
        canScheduleExactAlarms(sdkInt) { gateway.canScheduleExactAlarms() }

    override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult {
        return try {
            if (!canSchedule()) return ScheduleResult.PERMISSION_DENIED
            val alarm = checkNotNull(gateway.createOperation(id, revision))
            // Alarm clocks avoid Doze's 9-minute idle throttling that would exceed the 60s window.
            gateway.setAlarmClock(triggerAtMillis, alarm)
            ScheduleResult.SCHEDULED
        } catch (error: SecurityException) {
            logWarning("정확한 알람 권한이 없어 종소리를 예약하지 못했습니다.", error)
            cancel(id, revision)
            if (sdkInt >= Build.VERSION_CODES.S) ScheduleResult.PERMISSION_DENIED
            else ScheduleResult.FAILED
        } catch (error: RuntimeException) {
            // Permission can change during registration. The system also limits pending alarms.
            logWarning("종소리를 예약하지 못했습니다.", error)
            cancel(id, revision)
            val hasPermission = try {
                canSchedule()
            } catch (_: RuntimeException) {
                true
            }
            if (!hasPermission) ScheduleResult.PERMISSION_DENIED else ScheduleResult.FAILED
        }
    }

    override fun cancel(id: Long, revision: Long) {
        val alarm = try {
            gateway.findOperation(id, revision)
        } catch (error: RuntimeException) {
            logWarning("이전 예약을 조회하지 못했습니다.", error)
            null
        } ?: return
        try {
            gateway.cancelAlarm(alarm)
        } catch (error: RuntimeException) {
            // The receiver still checks Room if the system delivers this obsolete alarm.
            logWarning("이전 예약을 취소하지 못했습니다.", error)
        } finally {
            try {
                alarm.cancel()
            } catch (error: RuntimeException) {
                logWarning("이전 PendingIntent를 취소하지 못했습니다.", error)
            }
        }
    }
}
