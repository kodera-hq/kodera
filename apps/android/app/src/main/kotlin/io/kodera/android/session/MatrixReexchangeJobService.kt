package io.kodera.android.session

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/** Same-process maintenance: shares the controller's realm owner and account refresh locks. */
class MatrixReexchangeJobService : JobService() {
    internal var maintain: (() -> Unit) -> Unit = { done -> SessionController.get(this).runBackgroundMaintenance(done) }
    internal var finish: (JobParameters, Boolean) -> Unit = ::jobFinished
    private var running: JobParameters? = null

    override fun onStartJob(params: JobParameters): Boolean {
        running = params
        maintain {
            if (running === params) {
                running = null
                finish(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (running === params) running = null
        return true
    }

    companion object {
        const val INTERVAL_MS = 20 * 3600 * 1000L
        internal const val JOB_ID = 27003

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(JOB_ID) != null) return
            scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, MatrixReexchangeJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(INTERVAL_MS)
                .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build())
        }
    }
}
