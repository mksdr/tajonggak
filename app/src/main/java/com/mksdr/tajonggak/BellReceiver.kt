package com.mksdr.tajonggak

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val BELL_RECEIVED_AT_MILLIS = "com.mksdr.tajonggak.extra.BELL_RECEIVED_AT_MILLIS"
internal const val BELL_HANDOFF_TOKEN = "com.mksdr.tajonggak.extra.BELL_HANDOFF_TOKEN"

internal data class BellDelivery(val id: Long, val revision: Long)

internal fun Intent.deliveryFor(packageName: String): BellDelivery? {
    val uri = data ?: return null
    if (uri.scheme != "bell" || uri.authority != packageName) return null
    val parts = uri.pathSegments
    if (parts.size != 2) return null
    val id = parts[0].toLongOrNull() ?: return null
    val revision = parts[1].toLongOrNull() ?: return null
    return BellDelivery(id, revision)
}

internal fun Intent.handoffTokenOrNull(): Long? =
    if (hasExtra(BELL_HANDOFF_TOKEN)) getLongExtra(BELL_HANDOFF_TOKEN, -1L).takeIf { it > 0L }
    else null

class BellReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val receivedAtMillis = System.currentTimeMillis()
        val app = context.applicationContext as BellApplication
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                handOff(app, intent, app.repository, receivedAtMillis)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("BellReceiver", "종소리를 처리하지 못했습니다.", error)
            } finally {
                pending.finish()
            }
        }
    }

    internal suspend fun handOff(
        context: Context,
        intent: Intent,
        repository: BellRepository,
        receivedAtMillis: Long,
        retryDelayMillis: Long = 500L
    ) {
        val delivery = intent.deliveryFor(context.packageName) ?: return
        val token = when (val start = repository.beginHandoff(delivery)) {
            HandoffStart.NotCurrent, HandoffStart.AlreadyInFlight -> return
            is HandoffStart.Acquired -> start.token
        }
        val request = Intent(context, BellPlaybackService::class.java)
            .setData(intent.data)
            .putExtra(BELL_RECEIVED_AT_MILLIS, receivedAtMillis)
            .putExtra(BELL_HANDOFF_TOKEN, token)
        var settled = false
        try {
            // An alarm broadcast is one-shot. Retry a transient rejection once while goAsync is active.
            repeat(2) { attempt ->
                if (attempt > 0 && !repository.isCurrent(delivery.id, delivery.revision)) {
                    repository.cancelHandoff(token)
                    settled = true
                    return
                }
                try {
                    checkNotNull(context.startForegroundService(request))
                    repository.markHandoffDispatched(token)
                    settled = true
                    return
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: IllegalStateException) {
                    if (attempt == 1) {
                        repository.failHandoff(token, delivery)
                        settled = true
                        throw error
                    }
                    if (retryDelayMillis > 0L) delay(retryDelayMillis)
                } catch (error: SecurityException) {
                    repository.failHandoff(token, delivery)
                    settled = true
                    throw error
                } catch (error: RuntimeException) {
                    repository.failHandoff(token, delivery)
                    settled = true
                    throw error
                }
            }
        } finally {
            if (!settled) {
                repository.cancelHandoff(token)
            }
        }
    }
}
