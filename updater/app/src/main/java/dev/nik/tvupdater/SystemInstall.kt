package dev.nik.tvupdater

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import java.io.File

/**
 * Fire OS 7.7+ (and other TVs) stop an app from using the TV's own ADB (Amazon's fix for CVE-2024-27350),
 * so there the update goes through Android's own installer instead: a session, and Android shows its
 * "Do you want to install an update?" screen. ConfirmService presses Install on that screen for this
 * updater's own session only, when it is switched on (Settings > Accessibility, or set up from a computer).
 */
object SystemInstall {
    private const val TAG = "tvupdater"
    const val ACTION = "dev.nik.tvupdater.INSTALL_RESULT"

    /** Until when ConfirmService may press Install (0 = never). Set while our own session waits. */
    @Volatile var confirmUntil = 0L

    /** "" when installed, else why not. Blocks up to 6 minutes. */
    fun install(c: Context, file: File, pkg: String): String {
        val pi = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(pkg)
        val id = pi.createSession(params)
        val p = Updater.prefs(c)
        p.edit().remove("result_$id").commit()
        pi.openSession(id).use { s ->
            s.openWrite("base.apk", 0, file.length()).use { out ->
                file.inputStream().use { it.copyTo(out, 64 * 1024) }
                s.fsync(out)
            }
            val i = Intent(ACTION).setClass(c, InstallResult::class.java).putExtra("sid", id)
            val pending = PendingIntent.getBroadcast(c, id, i, PendingIntent.FLAG_UPDATE_CURRENT)
            confirmUntil = System.currentTimeMillis() + 5 * 60_000L
            s.commit(pending.intentSender)
        }
        val until = System.currentTimeMillis() + 6 * 60_000L
        try {
            while (System.currentTimeMillis() < until) {
                Thread.sleep(1000)
                val r = Updater.prefs(c).getString("result_$id", null) ?: continue
                return r
            }
        } finally { confirmUntil = 0L }
        runCatching { pi.abandonSession(id) }
        return "nobody pressed Install within 6 minutes"
    }
}

/** Android's answer for our session: ask the person (the install screen), or the final result. */
class InstallResult : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val id = i.getIntExtra("sid", -1)
        val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val p = Updater.prefs(c)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> p.edit().putString("result_$id", "").commit()
            else -> {
                val msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status $status"
                Log.w("tvupdater", "system install: $msg")
                p.edit().putString("result_$id", if (status == PackageInstaller.STATUS_FAILURE_ABORTED) "cancelled on the TV" else msg.take(200)).commit()
            }
        }
    }
}
