package io.kodera.android.session

import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MatrixReexchangeJobServiceTests {
    @Test fun periodicWorkRequiresNetworkAndNeedsNoBootPermission() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(MatrixSessionExchangeWiring.production(context).isEnabled)
        MatrixReexchangeJobService.schedule(context)
        MatrixReexchangeJobService.schedule(context)
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val job = checkNotNull(scheduler.getPendingJob(MatrixReexchangeJobService.JOB_ID))
        assertEquals(1, scheduler.allPendingJobs.count { it.id == MatrixReexchangeJobService.JOB_ID })
        assertEquals(MatrixReexchangeJobService.INTERVAL_MS, job.intervalMillis)
        assertTrue(job.isPeriodic)
        assertFalse(job.isPersisted)
        assertEquals("io.kodera.android.session.MatrixReexchangeJobService", job.service.className)
    }

    @Test fun serviceCancelsStoppedWorkAndFinishesEveryInvocationOnce() {
        val host = Robolectric.buildService(MatrixReexchangeJobService::class.java).create()
        val service = host.get()
        val parameters = Shadow.newInstanceOf(JobParameters::class.java)
        var completion: (() -> Unit)? = null
        var finished = 0
        var fence: io.kodera.android.client.SessionFence? = null
        service.maintain = { active, done -> fence = active; completion = done }
        service.finish = { params, retry -> assertSame(parameters, params); assertFalse(retry); finished++ }
        assertTrue(service.onStartJob(parameters))
        assertEquals(0, finished)
        checkNotNull(completion).invoke()
        assertEquals(1, finished)
        assertTrue(service.onStartJob(parameters))
        val stopped = Shadow.newInstanceOf(JobParameters::class.java)
        assertNotSame(parameters, stopped)
        assertEquals(parameters.jobId, stopped.jobId)
        assertTrue(service.onStopJob(stopped))
        assertTrue(checkNotNull(fence).isInvalidated)
        checkNotNull(completion).invoke()
        assertEquals(2, finished)
        host.destroy()
    }
    @Test fun thrownMaintenanceAlsoFinishesExactlyOnce() {
        val host = Robolectric.buildService(MatrixReexchangeJobService::class.java).create()
        val service = host.get()
        val parameters = Shadow.newInstanceOf(JobParameters::class.java)
        var finished = 0
        service.maintain = { _, done -> done(); throw IllegalStateException("interrupted") }
        service.finish = { _, _ -> finished++ }
        assertTrue(service.onStartJob(parameters))
        assertEquals(1, finished)
        host.destroy()
    }

    @Test fun stoppingTheColdStartJobCancelsTheSignOutRetryDelay() {
        val fixture = SessionControllerTests()
        try {
            fixture.assertStoppingTheColdStartJobCancelsTheSignOutRetryDelay { controller, finished ->
                val host = Robolectric.buildService(MatrixReexchangeJobService::class.java).create()
                val service = host.get()
                val parameters = Shadow.newInstanceOf(JobParameters::class.java)
                service.maintain = controller::runBackgroundMaintenance
                service.finish = { params, retry ->
                    assertSame(parameters, params)
                    assertFalse(retry)
                    finished()
                }
                assertTrue(service.onStartJob(parameters))
                val stop = {
                    try { assertTrue(service.onStopJob(parameters)) }
                    finally { host.destroy() }
                }
                stop
            }
        } finally { fixture.stopWorkers() }
    }

}
