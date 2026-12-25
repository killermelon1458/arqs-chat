package us.voidpoint.arqs.chat.runtime.qualification

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.voidpoint.arqs.chat.runtime.platform.AndroidWorkScheduler
import us.voidpoint.arqs.chat.runtime.platform.ChatSyncJobService

/**
 * The library's jobs in the real JobScheduler. The test package's `Application` is no
 * `ChatRuntimeOwner`, so a job that starts returns at once and does no sync work.
 */
@RunWith(AndroidJUnit4::class)
class JobSchedulingTest {
    private val context = IntFixture.context
    private val jobs = context.getSystemService(JobScheduler::class.java)
    private val scheduler = AndroidWorkScheduler(context)

    private val periodic get() = jobs.getPendingJob(AndroidWorkScheduler.PERIODIC)
    private val due get() = jobs.getPendingJob(AndroidWorkScheduler.DUE)

    private fun reportPending() = IntFixture.report("pending_jobs", jobs.allPendingJobs.map { it.id }.sorted())

    @Test fun register() {
        IntFixture.requirePhase("register")
        IntFixture.reportProcess()
        scheduler.cancel()
        scheduler.ensurePeriodic()
        scheduler.scheduleIn(7_200_000)
        scheduler.ensurePeriodic()
        scheduler.scheduleIn(3_600_000)

        check(periodic!!)
        check(due!!)
        assertTrue(periodic!!.isPeriodic)
        assertEquals(AndroidWorkScheduler.PERIOD_MS, periodic!!.intervalMillis)
        assertEquals("the later delay replaces the earlier", 3_600_000, due!!.minLatencyMillis)
        assertEquals(2, jobs.allPendingJobs.size)
        reportPending()
    }

    @Suppress("DEPRECATION")
    private fun check(job: JobInfo) {
        assertEquals(ComponentName(context, ChatSyncJobService::class.java), job.service)
        assertTrue("persisted across restarts", job.isPersisted)
        assertEquals(JobInfo.NETWORK_TYPE_ANY, job.networkType)
    }

    @Test fun present() {
        IntFixture.requirePhase("present")
        IntFixture.reportProcess()
        reportPending()
        assertNotNull(periodic)
        assertNotNull(due)
    }

    /** After the forced run of the one-shot job: it is consumed, the periodic one stays. */
    @Test fun afterRun() {
        IntFixture.requirePhase("afterRun")
        IntFixture.reportProcess()
        reportPending()
        assertNotNull(periodic)
        assertNull(due)
    }

    /**
     * After `am force-stop`. What the system kept is reported, not asserted. A new runtime over the
     * state `ProcessDeathTest.seed` left registers both jobs again.
     */
    @Test fun restoreAfterForceStop() = runBlocking {
        IntFixture.requirePhase("restoreAfterForceStop")
        IntFixture.reportProcess()
        reportPending()
        val now = IntFixture.loadState().getLong("now") - 3_600_000 // keeps the due job far away
        val runtime = IntFixture.runtime(IntFixture.open("int-a.db"), OfflineTransport(), scheduler) { now }
        runtime.schedule()
        assertNotNull(periodic)
        assertTrue(due!!.minLatencyMillis >= 3_600_000)
        reportPending()
    }

    /** Without any enrollment or cleanup work the runtime withdraws its jobs. */
    @Test fun cancelWithoutEnrollment() = runBlocking {
        IntFixture.requirePhase("cancelWithoutEnrollment")
        IntFixture.reportProcess()
        scheduler.ensurePeriodic()
        scheduler.scheduleIn(3_600_000)
        context.deleteDatabase("int-empty.db")
        val chat = IntFixture.open("int-empty.db")
        IntFixture.runtime(chat, OfflineTransport(), scheduler, System::currentTimeMillis).schedule()
        assertTrue(jobs.allPendingJobs.isEmpty())
    }
}
