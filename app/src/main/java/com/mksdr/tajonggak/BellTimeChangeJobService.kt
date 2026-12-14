package com.mksdr.tajonggak

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal const val TIME_CHANGE_JOB_ID = 1001

class BellTimeChangeJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean =
        startRecalculation((application as BellApplication).repository) { wantsReschedule ->
            jobFinished(params, wantsReschedule)
        }

    override fun onStopJob(params: JobParameters): Boolean = stopRecalculation()

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    internal fun startRecalculation(
        repository: BellRepository,
        finish: (wantsReschedule: Boolean) -> Unit
    ): Boolean {
        // Refresh cached default zone so delayed or reboot-restored jobs use the live system zone.
        TimeZone.setDefault(null)
        work?.cancel()
        work = scope.launch {
            try {
                repository.recalculateForTimeChange()
                currentCoroutineContext().ensureActive()
                finish(false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(
                    "BellTimeChangeJobService",
                    "시각 또는 시간대 변경 후 종소리를 다시 예약하지 못했습니다.",
                    error
                )
                if (isActive) finish(true)
            }
        }
        return true
    }

    internal fun stopRecalculation(): Boolean {
        work?.cancel()
        return true
    }

    internal suspend fun awaitWork() {
        work?.join()
    }

    companion object {
        internal fun enqueue(
            context: Context,
            schedule: (JobInfo) -> Int = { info ->
                context.getSystemService(JobScheduler::class.java)?.schedule(info)
                    ?: JobScheduler.RESULT_FAILURE
            }
        ): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val scheduled = try {
                    schedule(buildJobInfo(context, expedited = true)) ==
                        JobScheduler.RESULT_SUCCESS
                } catch (error: RuntimeException) {
                    Log.w("BellTimeChangeJobService", "긴급 작업 예약에 실패해 일반 작업으로 대체합니다.", error)
                    false
                }
                if (scheduled) return true
            }
            return try {
                schedule(buildJobInfo(context, expedited = false)) ==
                    JobScheduler.RESULT_SUCCESS
            } catch (error: RuntimeException) {
                Log.e("BellTimeChangeJobService", "재예약 작업을 등록하지 못했습니다.", error)
                false
            }
        }

        internal fun buildJobInfo(context: Context, expedited: Boolean): JobInfo =
            JobInfo.Builder(
                TIME_CHANGE_JOB_ID,
                ComponentName(context, BellTimeChangeJobService::class.java)
            ).apply {
                setPersisted(true)
                if (expedited && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setExpedited(true)
                } else {
                    setOverrideDeadline(0L)
                }
            }.build()
    }
}
