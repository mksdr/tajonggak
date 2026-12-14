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
        receivedAtMillis: Long
    ) {
        val (id, revision) = intent.deliveryFor(context.packageName) ?: return
        val request = Intent(context, BellPlaybackService::class.java)
            .setData(intent.data)
            .putExtra(BELL_RECEIVED_AT_MILLIS, receivedAtMillis)
        // An alarm broadcast is one-shot. Retry a transient rejection once while goAsync is active.
        repeat(2) { attempt ->
            if (!repository.isCurrent(id, revision)) return
            try {
                checkNotNull(context.startForegroundService(request))
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IllegalStateException) {
                if (attempt == 1) {
                    repository.failDelivery(id, revision)
                    throw error
                }
                delay(500)
            } catch (error: SecurityException) {
                repository.failDelivery(id, revision)
                throw error
            }
        }
    }
}
