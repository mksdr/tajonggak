package com.mksdr.tajonggak

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

internal fun isBootCompletedAction(action: String?): Boolean =
    action == Intent.ACTION_BOOT_COMPLETED

class BellBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!isBootCompletedAction(intent.action)) return
        if (!dispatch(context, intent)) {
            Log.e("BellBootReceiver", "재부팅 후 종소리 복구 작업을 등록하지 못했습니다.")
        }
    }

    internal fun dispatch(
        context: Context,
        intent: Intent,
        enqueue: (Context) -> Boolean = BellBootJobService::enqueue
    ): Boolean {
        if (!isBootCompletedAction(intent.action)) return false
        return enqueue(context)
    }
}
