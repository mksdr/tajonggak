package com.mksdr.tajonggak

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class BellReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val bell = BellScheduler.resolve(intent) ?: return
        val app = context.applicationContext
        // Update on the main thread before playback so a later user toggle wins.
        val repeat = bell.selectedDays.isNotEmpty() && BellScheduler(app).schedule(bell)
        BellRepository.save(bell.copy(isEnabled = repeat))

        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                playBell(app)
            } catch (error: Exception) {
                Log.e("BellReceiver", "종소리를 재생하지 못했습니다.", error)
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun playBell(context: Context) {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        for (type in listOf(RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE)) {
            val player = MediaPlayer()
            try {
                try {
                    player.setAudioAttributes(attributes)
                    player.setDataSource(context, RingtoneManager.getDefaultUri(type))
                    player.isLooping = true
                    player.prepare()
                    player.start()
                } catch (error: Exception) {
                    if (type == RingtoneManager.TYPE_ALARM) continue
                    throw error
                }
                delay(5_000L)
                player.stop()
                return
            } finally {
                player.release()
            }
        }
    }
}
