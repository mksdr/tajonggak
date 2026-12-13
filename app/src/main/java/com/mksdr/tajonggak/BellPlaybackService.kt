package com.mksdr.tajonggak

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// Android 17 silences background audio without a foreground service, even for exact alarms.
class BellPlaybackService : Service() {
    private val scope = MainScope()
    private val playback = Mutex()

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel("bells", "종소리 재생", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java)!!.createNotificationChannel(channel)
        val notification = Notification.Builder(this, channel.id)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("종소리 재생 중")
            .setCategory(Notification.CATEGORY_ALARM)
            .setOngoing(true)
            .build()
        startForeground(1, notification)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        scope.launch {
            try {
                // Accept deliveries in order, after startForeground has succeeded.
                playback.withLock {
                    val (id, revision) = intent?.deliveryFor(packageName) ?: return@withLock
                    val repository = (application as BellApplication).repository
                    if (repository.consume(id, revision)) {
                        withContext(Dispatchers.IO) { playBell() }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("BellPlaybackService", "종소리를 재생하지 못했습니다.", error)
            } finally {
                stopSelf(startId)
            }
        }
        // A prompt restart can recover queued bells. consume() skips expired occurrences.
        return START_REDELIVER_INTENT
    }

    override fun onBind(intent: Intent?) = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun playBell() {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        for (type in listOf(RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE)) {
            val player = MediaPlayer()
            try {
                try {
                    player.setAudioAttributes(attributes)
                    player.setDataSource(this, RingtoneManager.getDefaultUri(type))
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
