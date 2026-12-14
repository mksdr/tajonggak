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
        val startedAtMillis = System.currentTimeMillis()
        val restarted = flags and (START_FLAG_REDELIVERY or START_FLAG_RETRY) != 0
        // After a restart, check whether the delivery is still timely when it re-enters the queue.
        val receivedAtMillis = if (restarted) startedAtMillis else
            intent?.getLongExtra(BELL_RECEIVED_AT_MILLIS, startedAtMillis) ?: startedAtMillis

        scope.launch {
            try {
                val delivery = intent?.deliveryFor(packageName) ?: return@launch
                val repository = (application as BellApplication).repository
                repository.withQueuedDelivery(delivery) {
                    playback.withLock {
                        if (repository.consume(delivery.id, delivery.revision, receivedAtMillis)) {
                            withContext(Dispatchers.IO) { playBell() }
                        }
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
