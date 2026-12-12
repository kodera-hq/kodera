package io.kodera.android.session

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/** Same-process maintenance: shares the controller's realm owner and account refresh locks. */
class MatrixReexchangeJobService : JobService() {
    internal var maintain: (io.kodera.android.client.SessionFence, () -> Unit) -> Unit = { fence, done ->
        SessionController.get(this).runBackgroundMaintenance(fence, done)
    }
    internal var finish: (JobParameters, Boolean) -> Unit = ::jobFinished
    private class Execution(val parameters: JobParameters) {
        val fence = io.kodera.android.client.SessionFence()
        val finished = java.util.concurrent.atomic.AtomicBoolean()
    }
    private var running: Execution? = null

    private fun complete(execution: Execution) {
        if (execution.finished.compareAndSet(false, true)) {
            if (running === execution) running = null
            finish(execution.parameters, false)
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        running?.let { it.fence.invalidate(); complete(it) }
        val execution = Execution(params)
        running = execution
        try { maintain(execution.fence) { complete(execution) } }
        catch (_: Exception) { complete(execution) }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.takeIf { it.parameters.jobId == params.jobId }?.let { it.fence.invalidate(); complete(it) }
        return true
    }

    override fun onDestroy() {
        running?.let { it.fence.invalidate(); complete(it) }
        super.onDestroy()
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
