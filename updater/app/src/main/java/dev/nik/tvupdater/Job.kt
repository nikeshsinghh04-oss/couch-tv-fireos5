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
        if (android.os.Build.VERSION.SDK_INT < 23) {
            // Android 5.1 stops a job after 60 s; a download takes minutes on a Fire TV Stick 2nd gen
            startService(Intent(this, WorkService::class.java))
            return false
        }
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
            val b = JobInfo.Builder(PERIODIC, cn)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
            // Android 7+ runs a periodic job anywhere in [interval, interval + flex]: 15 min + 5 min flex keeps a
            // remote trigger under ~20 min. Android 5.1/6 run it once per interval.
            if (android.os.Build.VERSION.SDK_INT >= 24) b.setPeriodic(15 * 60_000L, 5 * 60_000L) else b.setPeriodic(Rules.POLL_MS)
            js.schedule(b.build())   // replaces the job with the same id, so new timings apply after an update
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

/** Android 5.1 only: runs one Updater pass outside the job's 60 s limit, then stops. */
class WorkService : android.app.Service() {
    @Volatile private var busy = false
    override fun onBind(i: Intent?) = null
    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        if (!busy) {
            busy = true
            Thread {
                runCatching { Updater.run(applicationContext, false) }
                busy = false
                stopSelf()
            }.start()
        }
        return START_NOT_STICKY
    }
}
