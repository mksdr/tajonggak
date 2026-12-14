package com.mksdr.tajonggak

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context

internal const val EXACT_ALARM_PERMISSION_JOB_ID = 1002

class BellExactAlarmPermissionJobService : BellReconcileJobService() {
    override val logTag: String = "BellExactAlarmPermissionJobService"
    override val failureLogMessage: String =
        "정확한 알람 권한 변경 후 종소리를 복구하지 못했습니다."

    override suspend fun runJob(repository: BellRepository) {
        repository.reconcile(rearmInDeliveryWindow = true)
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
        ): Boolean = BellReconcileJobService.enqueue(
            context = context,
            jobId = EXACT_ALARM_PERMISSION_JOB_ID,
            serviceClass = BellExactAlarmPermissionJobService::class.java,
            logTag = "BellExactAlarmPermissionJobService",
            expeditedFallbackLogMessage = "긴급 복구 작업 예약에 실패해 일반 작업으로 대체합니다.",
            failureLogMessage = "정확한 알람 권한 복구 작업을 등록하지 못했습니다.",
            schedule = schedule
        )

        internal fun buildJobInfo(context: Context, expedited: Boolean): JobInfo =
            BellReconcileJobService.buildJobInfo(
                context = context,
                jobId = EXACT_ALARM_PERMISSION_JOB_ID,
                serviceClass = BellExactAlarmPermissionJobService::class.java,
                expedited = expedited
            )
    }
}
