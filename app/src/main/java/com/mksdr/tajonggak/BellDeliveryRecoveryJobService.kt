package com.mksdr.tajonggak

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.util.Log

internal const val DELIVERY_RECOVERY_JOB_ID = 1004
internal const val DELIVERY_RECOVERY_DEADLINE_MILLIS = DELIVERY_WINDOW_MILLIS * 2

class BellDeliveryRecoveryJobService : BellReconcileJobService() {
    override val logTag: String = "BellDeliveryRecoveryJobService"
    override val failureLogMessage: String =
        "미정리 종소리 회차를 복구하지 못했습니다."

    override suspend fun runJob(repository: BellRepository) {
        // Never re-arm occurrences inside the delivery window; retire elapsed ones and arm future ones.
        repository.reconcile(rearmInDeliveryWindow = false)
    }

    internal fun startRecovery(
        repository: BellRepository,
        finish: (wantsReschedule: Boolean) -> Unit
    ): Boolean = startWork(repository, finish)

    internal fun stopRecovery(): Boolean = stopWork()

    companion object {
        internal fun enqueue(
            context: Context,
            schedule: (JobInfo) -> Int = { info ->
                context.getSystemService(JobScheduler::class.java)?.schedule(info)
                    ?: JobScheduler.RESULT_FAILURE
            }
        ): Boolean = try {
            schedule(buildJobInfo(context)) == JobScheduler.RESULT_SUCCESS
        } catch (error: RuntimeException) {
            Log.e("BellDeliveryRecoveryJobService", "회차 복구 작업을 등록하지 못했습니다.", error)
            false
        }

        // Wait past the 60s delivery window so a delivery whose retirement failed is guaranteed to expire
        // and be retired/advanced cleanly without re-arming the already-fired occurrence.
        internal fun buildJobInfo(context: Context): JobInfo =
            JobInfo.Builder(
                DELIVERY_RECOVERY_JOB_ID,
                ComponentName(context, BellDeliveryRecoveryJobService::class.java)
            ).apply {
                setPersisted(true)
                setMinimumLatency(DELIVERY_WINDOW_MILLIS)
                setOverrideDeadline(DELIVERY_RECOVERY_DEADLINE_MILLIS)
            }.build()
    }
}
