package com.mksdr.tajonggak

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.util.Log
import java.time.ZoneId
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

    override fun onStartJob(params: JobParameters): Boolean {
        // Refresh cached default zone in case this process stayed alive across a zone change.
        TimeZone.setDefault(null)
        val zone = params.extras.getString(EXTRA_TIMEZONE)?.let(::parseZoneId)
        val repository = (application as BellApplication).repository
        work?.cancel()
        work = scope.launch {
            try {
                execute(repository, zone)
                currentCoroutineContext().ensureActive()
                jobFinished(params, false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("BellTimeChangeJobService", "시각 또는 시간대 변경 후 종소리를 다시 예약하지 못했습니다.", error)
                if (isActive) jobFinished(params, true)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    internal suspend fun execute(repository: BellRepository, zone: ZoneId?) {
        repository.recalculateForTimeChange(zone)
    }

    companion object {
        internal fun enqueue(context: Context, zoneId: String?): Boolean {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
            // Preserve a pending zone extra if TIME_SET arrives right after TIMEZONE_CHANGED.
            val effectiveZoneId = zoneId
                ?: scheduler.getPendingJob(TIME_CHANGE_JOB_ID)?.extras?.getString(EXTRA_TIMEZONE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val scheduled = try {
                    scheduler.schedule(buildJobInfo(context, effectiveZoneId, expedited = true)) ==
                        JobScheduler.RESULT_SUCCESS
                } catch (error: RuntimeException) {
                    Log.w("BellTimeChangeJobService", "긴급 작업 예약에 실패해 일반 작업으로 대체합니다.", error)
                    false
                }
                if (scheduled) return true
            }
            return try {
                scheduler.schedule(buildJobInfo(context, effectiveZoneId, expedited = false)) ==
                    JobScheduler.RESULT_SUCCESS
            } catch (error: RuntimeException) {
                Log.e("BellTimeChangeJobService", "재예약 작업을 등록하지 못했습니다.", error)
                false
            }
        }

        internal fun buildJobInfo(
            context: Context,
            zoneId: String?,
            expedited: Boolean
        ): JobInfo {
            val extras = PersistableBundle().apply {
                if (zoneId != null) putString(EXTRA_TIMEZONE, zoneId)
            }
            return JobInfo.Builder(
                TIME_CHANGE_JOB_ID,
                ComponentName(context, BellTimeChangeJobService::class.java)
            ).apply {
                setExtras(extras)
                setPersisted(true)
                if (expedited && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setExpedited(true)
                } else {
                    setOverrideDeadline(0L)
                }
            }.build()
        }
    }
}
