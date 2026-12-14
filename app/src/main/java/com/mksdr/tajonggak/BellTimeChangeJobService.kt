package com.mksdr.tajonggak

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context

internal const val TIME_CHANGE_JOB_ID = 1001

class BellTimeChangeJobService : BellReconcileJobService() {
    override val logTag: String = "BellTimeChangeJobService"
    override val failureLogMessage: String =
        "시각 또는 시간대 변경 후 종소리를 다시 예약하지 못했습니다."

    override suspend fun runJob(repository: BellRepository) {
        repository.recalculateForTimeChange()
    }

    internal fun startRecalculation(
        repository: BellRepository,
        finish: (wantsReschedule: Boolean) -> Unit
    ): Boolean = startWork(repository, finish)

    internal fun stopRecalculation(): Boolean = stopWork()

    companion object {
        internal fun enqueue(
            context: Context,
            schedule: (JobInfo) -> Int = { info ->
                context.getSystemService(JobScheduler::class.java)?.schedule(info)
                    ?: JobScheduler.RESULT_FAILURE
            }
        ): Boolean = BellReconcileJobService.enqueue(
            context = context,
            jobId = TIME_CHANGE_JOB_ID,
            serviceClass = BellTimeChangeJobService::class.java,
            logTag = "BellTimeChangeJobService",
            expeditedFallbackLogMessage = "긴급 작업 예약에 실패해 일반 작업으로 대체합니다.",
            failureLogMessage = "재예약 작업을 등록하지 못했습니다.",
            schedule = schedule
        )

        internal fun buildJobInfo(context: Context, expedited: Boolean): JobInfo =
            BellReconcileJobService.buildJobInfo(
                context = context,
                jobId = TIME_CHANGE_JOB_ID,
                serviceClass = BellTimeChangeJobService::class.java,
                expedited = expedited
            )
    }
}
