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

abstract class BellReconcileJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var work: Job? = null

    protected abstract val logTag: String
    protected abstract val failureLogMessage: String

    internal open suspend fun runJob(repository: BellRepository) = Unit

    internal open suspend fun runJobAndCheckReschedule(repository: BellRepository): Boolean {
        runJob(repository)
        return false
    }

    override fun onStartJob(params: JobParameters): Boolean =
        startWork((application as BellApplication).repository) { wantsReschedule ->
            jobFinished(params, wantsReschedule)
        }

    override fun onStopJob(params: JobParameters): Boolean = stopWork()

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    internal fun startWork(
        repository: BellRepository,
        finish: (wantsReschedule: Boolean) -> Unit
    ): Boolean {
        // Refresh cached default zone so delayed or reboot-restored jobs use the live system zone.
        TimeZone.setDefault(null)
        work?.cancel()
        work = scope.launch {
            try {
                val wantsReschedule = runJobAndCheckReschedule(repository)
                currentCoroutineContext().ensureActive()
                finish(wantsReschedule)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(logTag, failureLogMessage, error)
                if (isActive) finish(true)
            }
        }
        return true
    }

    internal fun stopWork(): Boolean {
        work?.cancel()
        return true
    }

    internal suspend fun awaitWork() {
        work?.join()
    }

    companion object {
        internal fun enqueue(
            context: Context,
            jobId: Int,
            serviceClass: Class<out BellReconcileJobService>,
            logTag: String,
            expeditedFallbackLogMessage: String,
            failureLogMessage: String,
            schedule: (JobInfo) -> Int = { info ->
                context.getSystemService(JobScheduler::class.java)?.schedule(info)
                    ?: JobScheduler.RESULT_FAILURE
            }
        ): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val scheduled = try {
                    schedule(buildJobInfo(context, jobId, serviceClass, expedited = true)) ==
                        JobScheduler.RESULT_SUCCESS
                } catch (error: RuntimeException) {
                    Log.w(logTag, expeditedFallbackLogMessage, error)
                    false
                }
                if (scheduled) return true
            }
            return try {
                schedule(buildJobInfo(context, jobId, serviceClass, expedited = false)) ==
                    JobScheduler.RESULT_SUCCESS
            } catch (error: RuntimeException) {
                Log.e(logTag, failureLogMessage, error)
                false
            }
        }

        internal fun buildJobInfo(
            context: Context,
            jobId: Int,
            serviceClass: Class<out BellReconcileJobService>,
            expedited: Boolean
        ): JobInfo = JobInfo.Builder(jobId, ComponentName(context, serviceClass)).apply {
            setPersisted(true)
            if (expedited && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setExpedited(true)
            } else {
                setOverrideDeadline(0L)
            }
        }.build()
    }
}
