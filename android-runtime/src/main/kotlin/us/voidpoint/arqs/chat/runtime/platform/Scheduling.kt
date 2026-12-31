package us.voidpoint.arqs.chat.runtime.platform

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Best-effort background execution. The system may delay or drop it. */
interface WorkScheduler {
    fun ensurePeriodic()
    fun scheduleIn(delayMs: Long)
    fun cancel()

    /** Asks to be run when a network that is not mobile data is there, or no longer asks. */
    fun awaitWifi(wanted: Boolean) {}
}

/**
 * [JobScheduler] work that needs a network and survives a device restart: a periodic catch-up and
 * one job for the next persisted deadline. There is no foreground service and no push.
 */
class AndroidWorkScheduler(context: Context) : WorkScheduler {
    private val context = context.applicationContext
    private val jobs = this.context.getSystemService(JobScheduler::class.java)

    override fun ensurePeriodic() {
        // Rescheduling would restart the period every time.
        if (jobs.getPendingJob(PERIODIC) != null) return
        jobs.schedule(builder(PERIODIC).setPeriodic(PERIOD_MS).build())
    }

    override fun scheduleIn(delayMs: Long) {
        // Replacing a running job would stop it, so the one-shot job alternates between two IDs.
        val id = if (DUE in running) DUE_ALTERNATE else DUE
        val other = if (id == DUE) DUE_ALTERNATE else DUE
        if (other !in running) jobs.cancel(other)
        jobs.schedule(builder(id).setMinimumLatency(delayMs.coerceAtLeast(0)).build())
    }

    override fun cancel() {
        for (id in listOf(PERIODIC, DUE, DUE_ALTERNATE, WIFI)) jobs.cancel(id)
    }

    override fun awaitWifi(wanted: Boolean) {
        // A running job ends by itself; cancelling it would stop what it is doing.
        if (WIFI in running) return
        if (!wanted) return jobs.cancel(WIFI)
        if (jobs.getPendingJob(WIFI) != null) return
        jobs.schedule(
            builder(WIFI).setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setBackoffCriteria(WIFI_RETRY_MS, JobInfo.BACKOFF_POLICY_LINEAR).build(),
        )
    }

    private fun builder(id: Int) = JobInfo.Builder(id, ComponentName(context, ChatSyncJobService::class.java))
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        .setPersisted(true)

    companion object {
        const val PERIODIC = 0x41520001
        const val DUE = 0x41520002
        const val DUE_ALTERNATE = 0x41520003
        /** Waits for a download that may not go on over mobile data. */
        const val WIFI = 0x41520004
        const val WIFI_RETRY_MS = 60_000L
        const val PERIOD_MS = 15L * 60 * 1000
        internal val running: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    }
}

/**
 * Implemented by the `Application`, so that a job started in a new process reaches the one runtime
 * of that process. Called off the main thread; return the same instance every time.
 */
interface ChatRuntimeOwner {
    fun chatRuntime(): ChatRuntime

    /** Android cut short a download that had waited for Wi-Fi, while Wi-Fi was still there. */
    fun downloadDelayed() {}
}

class ChatSyncJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = ConcurrentHashMap<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val owner = application as? ChatRuntimeOwner ?: return false
        run(params.jobId, owner) { retry -> jobFinished(params, retry) }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        active.remove(params.jobId)?.cancel()
        AndroidWorkScheduler.running.remove(params.jobId)
        if (params.jobId == AndroidWorkScheduler.WIFI) {
            val owner = application as? ChatRuntimeOwner
            if (owner != null && owner.chatRuntime().wifiDownloadDelayed()) owner.downloadDelayed()
        }
        return true
    }

    internal fun run(jobId: Int, owner: ChatRuntimeOwner, finished: (retry: Boolean) -> Unit): Job {
        AndroidWorkScheduler.running.add(jobId)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val retry = try {
                val runtime = owner.chatRuntime()
                runtime.sync()
                jobId == AndroidWorkScheduler.WIFI && runtime.wantsWifi()
            } catch (e: CancellationException) {
                throw e // onStopJob has asked for a retry
            } catch (_: Exception) {
                true
            }
            active.remove(jobId)
            AndroidWorkScheduler.running.remove(jobId)
            finished(retry)
        }
        active[jobId] = job
        job.start()
        return job
    }
}
