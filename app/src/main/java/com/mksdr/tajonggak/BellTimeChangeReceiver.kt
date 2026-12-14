package com.mksdr.tajonggak

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.time.ZoneId
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

// Intent.EXTRA_TIMEZONE requires API 30; the broadcast extra key has been "time-zone" since API 1.
internal const val EXTRA_TIMEZONE = "time-zone"

class BellTimeChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_TIME_CHANGED && action != Intent.ACTION_TIMEZONE_CHANGED) return
        if (action == Intent.ACTION_TIMEZONE_CHANGED) {
            // Clear the cached default zone so subsequent lookups read the updated system zone.
            TimeZone.setDefault(null)
        }

        val app = context.applicationContext as BellApplication
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                handle(intent, app.repository)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("BellTimeChangeReceiver", "시각 또는 시간대 변경 후 종소리를 다시 예약하지 못했습니다.", error)
            } finally {
                pending.finish()
            }
        }
    }

    internal suspend fun handle(intent: Intent, repository: BellRepository) {
        val zone = when (intent.action) {
            Intent.ACTION_TIME_CHANGED -> null
            Intent.ACTION_TIMEZONE_CHANGED -> intent.getStringExtra(EXTRA_TIMEZONE)?.let { zoneId ->
                runCatching { ZoneId.of(zoneId) }.getOrNull()
            }
            else -> return
        }
        repository.recalculateForTimeChange(zone)
    }
}
