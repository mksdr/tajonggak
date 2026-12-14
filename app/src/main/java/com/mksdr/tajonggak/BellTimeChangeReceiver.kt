package com.mksdr.tajonggak

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.TimeZone

class BellTimeChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_TIME_CHANGED && action != Intent.ACTION_TIMEZONE_CHANGED) return
        if (!dispatch(context, intent)) {
            Log.e("BellTimeChangeReceiver", "시각 또는 시간대 변경 재예약 작업을 등록하지 못했습니다.")
        }
    }

    internal fun dispatch(
        context: Context,
        intent: Intent,
        enqueue: (Context) -> Boolean = BellTimeChangeJobService::enqueue
    ): Boolean {
        val action = intent.action
        if (action != Intent.ACTION_TIME_CHANGED && action != Intent.ACTION_TIMEZONE_CHANGED) {
            return false
        }
        if (action == Intent.ACTION_TIMEZONE_CHANGED) {
            // Clear the cached default zone so subsequent lookups read the updated system zone.
            TimeZone.setDefault(null)
        }
        return enqueue(context)
    }
}
