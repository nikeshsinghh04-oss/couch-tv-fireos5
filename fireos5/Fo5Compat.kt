package dev.couchtv.ontv

// couch-tv-fireos5: compatibility layer for Fire OS 5 (Android 5.1, API 22).
// Copied into the on-TV app by fireos5/apply.py; every call here falls straight through to the
// normal Android API on Android 6 and newer, so the same APK still behaves like upstream there.

import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.NotificationManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.util.Log
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

object Fo5 {
    private const val TAG = "couchtv.fo5"

    /** Before Android 6 "draw over other apps" is granted at install time. */
    fun canDrawOverlays(c: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 23) Settings.canDrawOverlays(c) else true

    /** ConnectivityManager.activeNetwork is Android 6+; on 5.1 find the connected network of the active type. */
    fun activeLinkProperties(cm: ConnectivityManager): LinkProperties? {
        if (Build.VERSION.SDK_INT >= 23) return cm.getLinkProperties(cm.activeNetwork)
        return runCatching {
            @Suppress("DEPRECATION") val active = cm.activeNetworkInfo ?: return null
            @Suppress("DEPRECATION")
            cm.allNetworks.firstOrNull { n ->
                val i = cm.getNetworkInfo(n)
                i != null && i.type == active.type && i.isConnected
            }?.let { cm.getLinkProperties(it) }
        }.getOrNull()
    }

    /** For code in other packages (the shared Home Assistant code): same as Context.fo5Service. */
    fun <T> service(c: Context, cls: Class<T>): T = c.fo5Service(cls)

    /** For code in other packages: same as Context.fo5CheckSelfPermission. */
    fun checkSelfPermission(c: Context, permission: String): Int = c.fo5CheckSelfPermission(permission)

    /** ConnectivityManager.activeNetwork is Android 6+; on 5.1 the connected network of the active type. */
    fun activeNetwork(cm: ConnectivityManager): android.net.Network? {
        if (Build.VERSION.SDK_INT >= 23) return cm.activeNetwork
        return runCatching {
            @Suppress("DEPRECATION") val active = cm.activeNetworkInfo ?: return null
            @Suppress("DEPRECATION")
            cm.allNetworks.firstOrNull { n ->
                val i = cm.getNetworkInfo(n)
                i != null && i.type == active.type && i.isConnected
            }
        }.getOrNull()
    }

    /**
     * The app's own task whose top screen is [topClass]. RecentTaskInfo.topActivity is Android 6+;
     * on 5.1 read the top screen from getRunningTasks (still allowed for the app's own tasks) and
     * match the task by id.
     */
    fun appTaskWithTop(am: ActivityManager, topClass: String): ActivityManager.AppTask? {
        if (Build.VERSION.SDK_INT >= 23) return am.appTasks.firstOrNull { it.taskInfo.topActivity?.className == topClass }
        @Suppress("DEPRECATION")
        val ids = am.getRunningTasks(20).filter { it.topActivity?.className == topClass }.map { it.id }.toSet()
        if (ids.isEmpty()) return null
        return am.appTasks.firstOrNull { it.taskInfo.id in ids }
    }

    /** AudioManager.isStreamMute is public from Android 6; on 5.1 it exists as a hidden method. */
    fun isStreamMute(a: AudioManager, stream: Int): Boolean {
        if (Build.VERSION.SDK_INT >= 23) return a.isStreamMute(stream)
        return runCatching {
            AudioManager::class.java.getMethod("isStreamMute", Int::class.javaPrimitiveType).invoke(a, stream) as Boolean
        }.getOrDefault(false)
    }

    /**
     * Android 5.1 trusts the root certificates of 2015: no ISRG Root X1 (Let's Encrypt), no Google
     * Trust Services, no Amazon roots, so HTTPS to weather, posters, GitHub and most of today's web
     * fails with "Trust anchor for certification path not found". Add the current roots shipped in
     * assets/fo5-roots to the system ones, for this app's own connections only. Hostname checks
     * are unchanged. Android 7.1.1+ already has them, so this does nothing there.
     */
    fun installTrust(c: Context) {
        if (Build.VERSION.SDK_INT >= 25) return
        runCatching {
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            val sys = KeyStore.getInstance("AndroidCAStore").apply { load(null, null) }
            for (alias in sys.aliases()) sys.getCertificate(alias)?.let { ks.setCertificateEntry("sys:$alias", it) }
            val cf = CertificateFactory.getInstance("X.509")
            var added = 0
            c.assets.list("fo5-roots")?.forEach { f ->
                c.assets.open("fo5-roots/$f").use { ks.setCertificateEntry("fo5:$f", cf.generateCertificate(it)); added++ }
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
            val ctx = SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
            SSLContext.setDefault(ctx)
            HttpsURLConnection.setDefaultSSLSocketFactory(ctx.socketFactory)
            Log.i(TAG, "trust: system roots + $added current roots")
        }.onFailure { Log.w(TAG, "trust update failed", it) }
    }
}

/** Context.checkSelfPermission is Android 6+; checkPermission for our own pid/uid is the same check. */
fun Context.fo5CheckSelfPermission(permission: String): Int =
    if (Build.VERSION.SDK_INT >= 23) checkSelfPermission(permission)
    else checkPermission(permission, Process.myPid(), Process.myUid())

// Only classes that exist on Android 5.1 may appear here (a missing class would fail to load).
private val FO5_SERVICES: Map<Class<*>, String> = mapOf(
    ActivityManager::class.java to Context.ACTIVITY_SERVICE,
    AppOpsManager::class.java to Context.APP_OPS_SERVICE,
    AudioManager::class.java to Context.AUDIO_SERVICE,
    ConnectivityManager::class.java to Context.CONNECTIVITY_SERVICE,
    NotificationManager::class.java to Context.NOTIFICATION_SERVICE,
    PowerManager::class.java to Context.POWER_SERVICE,
    UsageStatsManager::class.java to "usagestats",
    WifiManager::class.java to Context.WIFI_SERVICE,
)

/** Context.getSystemService(Class) is Android 6+; map the class to its service name on 5.1. */
@Suppress("UNCHECKED_CAST")
fun <T> Context.fo5Service(cls: Class<T>): T =
    if (Build.VERSION.SDK_INT >= 23) getSystemService(cls)
    else getSystemService(FO5_SERVICES[cls] ?: error("couch-tv-fireos5: no service name for ${cls.name}")) as T
