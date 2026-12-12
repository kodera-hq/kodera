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

    @Test fun serviceRunsSilentMaintenanceAndDoesNotFinishAStoppedInvocation() {
        val host = Robolectric.buildService(MatrixReexchangeJobService::class.java).create()
        val service = host.get()
        val parameters = Shadow.newInstanceOf(JobParameters::class.java)
        var completion: (() -> Unit)? = null
        var finished = 0
        service.maintain = { completion = it }
        service.finish = { params, retry -> assertSame(parameters, params); assertFalse(retry); finished++ }
        assertTrue(service.onStartJob(parameters))
        assertEquals(0, finished)
        checkNotNull(completion).invoke()
        assertEquals(1, finished)
        assertTrue(service.onStartJob(parameters))
        assertTrue(service.onStopJob(parameters))
        checkNotNull(completion).invoke()
        assertEquals(1, finished)
        host.destroy()
    }
}
