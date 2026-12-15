package dev.nik.tvupdater

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/** Runs Updater every 30 minutes while the TV has a network (it reads the trigger; releases every 6 h). */
class UpdateJob : JobService() {
    @Volatile private var worker: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        worker = Thread {
            runCatching { Updater.run(applicationContext, false) }
            jobFinished(params, false)
        }.apply { start() }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false

    companion object {
        private const val PERIODIC = 41
        private const val NOW = 42

        fun schedule(c: Context) {
            val js = c.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val cn = ComponentName(c, UpdateJob::class.java)
            if (js.allPendingJobs.none { it.id == PERIODIC }) {
                js.schedule(JobInfo.Builder(PERIODIC, cn)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(Rules.POLL_MS)
                    .setPersisted(true)
                    .build())
            }
        }

        /** Once, soon: after a restart or an update of this app. */
        fun soon(c: Context) {
            val js = c.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            js.schedule(JobInfo.Builder(NOW, ComponentName(c, UpdateJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(90_000L)       // let the TV finish starting up
                .setOverrideDeadline(10 * 60_000L)
                .build())
        }
    }
}

/** Restart or our own update: schedule again (Fire OS keeps persisted jobs, but not always). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Intent.ACTION_BOOT_COMPLETED && i.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        UpdateJob.schedule(c)
        UpdateJob.soon(c)
    }
}
