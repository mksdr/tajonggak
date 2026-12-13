package com.mksdr.tajonggak

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BellReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val uri = intent.data ?: return
        if (uri.scheme != "bell" || uri.authority != context.packageName) return
        val parts = uri.pathSegments
        if (parts.size != 2) return
        val id = parts[0].toLongOrNull() ?: return
        val revision = parts[1].toLongOrNull() ?: return
        val app = context.applicationContext as BellApplication
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (app.repository.consume(id, revision)) {
                    app.startForegroundService(Intent(app, BellPlaybackService::class.java))
                }
            } catch (error: Exception) {
                Log.e("BellReceiver", "종소리를 처리하지 못했습니다.", error)
            } finally {
                pending.finish()
            }
        }
    }
}
