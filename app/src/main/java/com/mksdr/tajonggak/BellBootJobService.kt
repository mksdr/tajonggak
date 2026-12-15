package com.mksdr.tajonggak

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context

internal const val BOOT_RECONCILE_JOB_ID = 1003

class BellBootJobService : BellReconcileJobService() {
    override val logTag: String = "BellBootJobService"
    override val failureLogMessage: String =
        "재부팅 후 종소리를 예약하지 못했습니다."

    override suspend fun runJob(repository: BellRepository) {
        repository.reconcile(afterBoot = true)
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
            jobId = BOOT_RECONCILE_JOB_ID,
            serviceClass = BellBootJobService::class.java,
            logTag = "BellBootJobService",
            expeditedFallbackLogMessage = "재부팅 긴급 복구 작업 예약에 실패해 일반 작업으로 대체합니다.",
            failureLogMessage = "재부팅 복구 작업을 등록하지 못했습니다.",
            schedule = schedule
        )

        internal fun buildJobInfo(context: Context, expedited: Boolean): JobInfo =
            BellReconcileJobService.buildJobInfo(
                context = context,
                jobId = BOOT_RECONCILE_JOB_ID,
                serviceClass = BellBootJobService::class.java,
                expedited = expedited
            )
    }
}
