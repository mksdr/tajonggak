package com.mksdr.tajonggak

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.util.Log

internal const val DELIVERY_RECOVERY_JOB_ID = 1004
internal const val DELIVERY_RECOVERY_DEADLINE_SLACK_MILLIS = DELIVERY_WINDOW_MILLIS

internal fun deliveryRecoveryDelayMillis(
    triggerAtMillis: Long?,
    currentTimeMillis: Long
): Long = if (triggerAtMillis != null) {
    (triggerAtMillis + DELIVERY_WINDOW_MILLIS - currentTimeMillis).coerceAtLeast(0L)
} else {
    DELIVERY_WINDOW_MILLIS
}

class BellDeliveryRecoveryJobService : BellReconcileJobService() {
    override val logTag: String = "BellDeliveryRecoveryJobService"
    override val failureLogMessage: String =
        "미정리 종소리 회차를 복구하지 못했습니다."

    override suspend fun runJobAndCheckReschedule(repository: BellRepository): Boolean {
        // Never re-arm occurrences inside the delivery window; retire elapsed ones and arm future ones.
        // If any unprotected occurrence is still inside its 60s window (e.g. pre-trigger escalation or
        // a backward clock shift), request reschedule so recovery runs again once the window expires.
        val result = repository.reconcile(rearmInDeliveryWindow = false)
        return result.deferredInWindowIds.isNotEmpty()
    }

    internal fun startRecovery(
        repository: BellRepository,
        finish: (wantsReschedule: Boolean) -> Unit
    ): Boolean = startWork(repository, finish)

    internal fun stopRecovery(): Boolean = stopWork()

    companion object {
        internal fun enqueue(
            context: Context,
            triggerAtMillis: Long? = null,
            currentTimeMillis: Long = System.currentTimeMillis(),
            schedule: (JobInfo) -> Int = { info ->
                context.getSystemService(JobScheduler::class.java)?.schedule(info)
                    ?: JobScheduler.RESULT_FAILURE
            }
        ): Boolean = try {
            val minLatency = deliveryRecoveryDelayMillis(triggerAtMillis, currentTimeMillis)
            schedule(buildJobInfo(context, minLatency)) == JobScheduler.RESULT_SUCCESS
        } catch (error: RuntimeException) {
            Log.e("BellDeliveryRecoveryJobService", "회차 복구 작업을 등록하지 못했습니다.", error)
            false
        }

        // Delay until the occurrence's 60s delivery window expires (or 60s when trigger is unknown).
        // If an occurrence is still in-window when the job executes, runJobAndCheckReschedule requests retry.
        internal fun buildJobInfo(
            context: Context,
            minimumLatencyMillis: Long = DELIVERY_WINDOW_MILLIS
        ): JobInfo {
            val safeLatency = minimumLatencyMillis.coerceAtLeast(0L)
            return JobInfo.Builder(
                DELIVERY_RECOVERY_JOB_ID,
                ComponentName(context, BellDeliveryRecoveryJobService::class.java)
            ).apply {
                setPersisted(true)
                setMinimumLatency(safeLatency)
                setOverrideDeadline(safeLatency + DELIVERY_RECOVERY_DEADLINE_SLACK_MILLIS)
            }.build()
        }
    }
}
