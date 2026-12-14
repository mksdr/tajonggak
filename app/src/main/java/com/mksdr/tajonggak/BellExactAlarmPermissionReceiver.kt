package com.mksdr.tajonggak

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

class BellExactAlarmPermissionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!isExactAlarmPermissionStateChangedAction(intent.action)) return
        if (!dispatch(context, intent)) {
            Log.e(
                "BellExactAlarmPermissionReceiver",
                "정확한 알람 권한 변경 복구 작업을 등록하지 못했습니다."
            )
        }
    }

    internal fun dispatch(
        context: Context,
        intent: Intent,
        sdkInt: Int = Build.VERSION.SDK_INT,
        enqueue: (Context) -> Boolean = BellExactAlarmPermissionJobService::enqueue
    ): Boolean {
        if (!isExactAlarmPermissionStateChangedAction(intent.action, sdkInt)) {
            return false
        }
        return enqueue(context)
    }
}
