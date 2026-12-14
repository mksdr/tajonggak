package com.mksdr.tajonggak

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.time.ZoneId
import java.util.TimeZone

// Intent.EXTRA_TIMEZONE requires API 30; the broadcast extra key has been "time-zone" since API 1.
internal const val EXTRA_TIMEZONE = "time-zone"

internal fun parseZoneId(zoneId: String): ZoneId? =
    runCatching { ZoneId.of(zoneId) }.getOrNull()

internal fun parseTimeChangeZone(intent: Intent): ZoneId? = when (intent.action) {
    Intent.ACTION_TIMEZONE_CHANGED -> intent.getStringExtra(EXTRA_TIMEZONE)?.let(::parseZoneId)
    else -> null
}

class BellTimeChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!dispatch(context, intent)) {
            val action = intent.action
            if (action == Intent.ACTION_TIME_CHANGED || action == Intent.ACTION_TIMEZONE_CHANGED) {
                Log.e("BellTimeChangeReceiver", "시각 또는 시간대 변경 재예약 작업을 등록하지 못했습니다.")
            }
        }
    }

    internal fun dispatch(
        context: Context,
        intent: Intent,
        enqueue: (Context, String?) -> Boolean = BellTimeChangeJobService::enqueue
    ): Boolean {
        val action = intent.action
        if (action != Intent.ACTION_TIME_CHANGED && action != Intent.ACTION_TIMEZONE_CHANGED) {
            return false
        }
        if (action == Intent.ACTION_TIMEZONE_CHANGED) {
            // Clear the cached default zone so subsequent lookups read the updated system zone.
            TimeZone.setDefault(null)
        }
        return enqueue(context, parseTimeChangeZone(intent)?.id)
    }
}
