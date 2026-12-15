package com.mksdr.tajonggak

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

// Android 17 silences background audio without a foreground service, even for exact alarms.
class BellPlaybackService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var notification: Notification
    private var controller: BellPlaybackController? = null

    override fun onCreate() {
        super.onCreate()
        notification = createPlaybackNotification()
        promoteToForeground(notification)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteToForeground(notification)
        val restarted = flags and (START_FLAG_REDELIVERY or START_FLAG_RETRY) != 0
        val delivery = intent?.deliveryFor(packageName)
        val handoffToken = if (restarted) null else intent?.handoffTokenOrNull()
        val hasWork = getOrCreateController().onStartCommand(
            startId = startId,
            delivery = delivery,
            handoffToken = handoffToken,
            restarted = restarted
        )
        // A prompt restart can recover unconsumed bells; consumeForPlayback() enforces the 60s window.
        return if (hasWork) START_REDELIVER_INTENT else START_NOT_STICKY
    }

    override fun onBind(intent: Intent?) = null

    override fun onDestroy() {
        controller?.destroy()
        controller = null
        scope.cancel()
        super.onDestroy()
    }

    private fun getOrCreateController(): BellPlaybackController {
        controller?.let { return it }
        val app = application as BellApplication
        val repository = app.repository
        return BellPlaybackController(
            repository = repository,
            audioPlayer = app.createBellAudioPlayer(),
            audioAssets = app.audioAssetRepository,
            playbackCoordinator = app.playbackCoordinator,
            scope = scope,
            onIdle = { startId -> stopSelf(startId) },
            onDurableRecoveryNeeded = { triggerAtMillis ->
                BellDeliveryRecoveryJobService.enqueue(
                    context = applicationContext,
                    triggerAtMillis = triggerAtMillis,
                    currentTimeMillis = repository.currentTimeMillis()
                )
            }
        ).also { controller = it }
    }

    private fun createPlaybackNotification(): Notification {
        val channel = NotificationChannel("bells", "종소리 재생", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        return Notification.Builder(this, channel.id)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("종소리 재생 중")
            .setCategory(Notification.CATEGORY_ALARM)
            .setOngoing(true)
            .build()
    }

    private fun promoteToForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private companion object {
        const val NOTIFICATION_ID = 1
    }
}
