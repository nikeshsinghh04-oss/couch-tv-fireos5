package dev.nik.tvupdater

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One run: read the remote trigger; when due, check couch-tv and this updater against their GitHub
 * releases and install what is newer over the TV's own ADB link. Every step is written to a status log
 * (the app's own screen, and /data/local/tmp/tv-updater-status.txt for a computer to read).
 */
object Updater {
    private const val TAG = "tvupdater"
    private const val PREFS = "u"

    fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun run(c: Context, manual: Boolean): String {
        val app = c.applicationContext
        val p = prefs(app)
        val log = StringBuilder()
        fun say(s: String) { Log.i(TAG, s); log.append(stamp()).append(' ').append(s).append('\n') }

        val trig = runCatching { Rules.trigger(fetch(Rules.TRIGGER_URL, raw = true)) }.getOrElse { say("trigger: ${it.message}"); null }
        Log.i(TAG, "poll: trigger=$trig seen=${p.getString("trigger", null)} manual=$manual")
        val changed = trig != null && trig.isNotEmpty() && trig != p.getString("trigger", null)
        val now = System.currentTimeMillis()
        val pendingHome = p.getBoolean("pending", false) && homeInFront(app)
        if (!Rules.due(manual, changed || pendingHome, now, p.getLong("checked", 0L))) return "not due"
        say(if (manual) "check (pressed)" else if (changed) "check (remote trigger: $trig)" else "check (regular)")

        var link: AdbLink? = null
        try {
            for (t in Rules.targets(Build.VERSION.SDK_INT, app.packageName)) {
                val r = try { one(app, t, manual, { link ?: openLink(app, manual)?.also { l -> link = l } }, ::say) } catch (e: Exception) {
                    "error: ${e.message}"
                }
                say("${t.pkg}: $r")
            }
            p.edit().putLong("checked", now).apply()
            if (trig != null && trig.isNotEmpty()) p.edit().putString("trigger", trig).apply()
        } finally {
            val text = log.toString()
            val old = p.getString("log", "") ?: ""
            p.edit().putString("log", (text + old).take(6000)).putString("last", text).apply()
            runCatching {
                link?.let {
                    val esc = text.take(3000).replace("'", "")
                    it.shell("printf '%s' '$esc' > ${Rules.STATUS_FILE}")
                }
            }
            link?.close()
        }
        return log.toString()
    }

    private fun openLink(c: Context, manual: Boolean): AdbLink? {
        val l = AdbLink(c)
        // the first time the TV asks "Allow USB debugging?"; wait longer when someone pressed the button
        return if (l.connect(if (manual) 90 else 30)) l else { l.close(); null }
    }

    private fun one(c: Context, t: Rules.Target, manual: Boolean, link: () -> AdbLink?, say: (String) -> Unit): String {
        val pm = c.packageManager
        val mine = installed(pm, t.pkg) ?: return "not installed"
        val json = fetch("https://api.github.com/repos/${t.repo}/releases/latest")
        val a = Rules.read(json, t.repo, t.asset) ?: return "no usable release in ${t.repo}"
        val p = prefs(c)
        if (a.digest == sha256(File(mine.applicationInfo!!.sourceDir))) return "up to date (${mine.versionName}, ${a.tag})"
        if (a.digest == p.getString("rejected_${t.pkg}", "")) return "already checked ${a.tag}: not installable here"

        if (!manual && p.getBoolean("adb_blocked", false)) {
            val auto = ConfirmService.enabled(c)
            val age = homeAge(c)
            val pw = c.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            val why = when {
                age == null -> "when the couch-tv home is next on screen"          // never over a show
                !pw.isInteractive -> "when the TV is next on"                       // never wake a TV in standby
                !auto && age > 10 * 60_000L -> "next time someone uses the TV (press OK once)"   // nobody there to press OK
                !auto && System.currentTimeMillis() < p.getLong("nag_until", 0L) -> "later (the last install screen was not answered)"
                else -> ""
            }
            if (why.isNotEmpty()) {
                p.edit().putBoolean("pending", true).apply()
                return "update ${a.tag} ready: it installs $why"
            }
        }

        val dir = File(c.cacheDir, "dl").apply { mkdirs() }
        val file = File(dir, t.asset)
        try {
            if (dir.usableSpace < a.size * 3) return "not enough space for ${a.tag}"
            say("${t.pkg}: downloading ${a.tag} (${a.size / 1_000_000} MB)")
            download(a.url, file, a.size)
            if (file.length() != a.size || sha256(file) != a.digest) return "download did not match GitHub's SHA-256"
            val theirs = archive(pm, file) ?: return "not an app file"
            val why = when {
                theirs.packageName != t.pkg -> "another app inside (${theirs.packageName})"
                code(theirs) <= code(mine) -> "not newer (${theirs.versionName} vs ${mine.versionName})"
                !Rules.signerOk(signers(mine), signers(theirs), history(theirs)) -> "signed with another key"
                else -> ""
            }
            if (why.isNotEmpty()) { p.edit().putString("rejected_${t.pkg}", a.digest).apply(); return why }

            val l = if (p.getBoolean("adb_blocked", false)) null else link()
            if (l == null) {
                // Fire OS 7.7+ blocks an app's own ADB: Android's installer instead (ConfirmService presses Install)
                val wasBlocked = p.getBoolean("adb_blocked", false)
                p.edit().putBoolean("adb_blocked", true).apply()
                // first time ADB turned out blocked: the screen-and-show checks above were skipped, so wait a poll
                if (!manual && !wasBlocked) { p.edit().putBoolean("pending", true).apply(); return "update ${theirs.versionName} ready: installs at the next check" }
                say("${t.pkg}: installing ${theirs.versionName} over ${mine.versionName} with Android's installer")
                if (!manual) {
                    // a screensaver would hide Android's install screen (16:50 on the Fire TV Lite): end it first.
                    // Only reached when the screen is already on (checked above), so a TV in standby is never woken.
                    val pw = c.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                    @Suppress("DEPRECATION")
                    runCatching {
                        pw.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "tvupdater:install")
                            .acquire(3000)
                    }
                    Thread.sleep(1500)
                }
                val r = SystemInstall.install(c, file, t.pkg)
                p.edit().putBoolean("pending", r.isNotEmpty()).apply()
                if (r.startsWith("nobody") && !manual) p.edit().putLong("nag_until", System.currentTimeMillis() + 6 * 60 * 60_000L).apply()
                if (r.isNotEmpty() && r != "cancelled on the TV" && !r.startsWith("nobody")) p.edit().putString("rejected_${t.pkg}", a.digest).apply()
                return if (r.isEmpty()) "updated to ${theirs.versionName}" else "install failed: $r"
            }
            say("${t.pkg}: installing ${theirs.versionName} over ${mine.versionName}")
            l.shell("rm -f ${Rules.TMP_APK} ${Rules.TMP_LOG}")
            l.push(file, Rules.TMP_APK)
            file.delete()
            val reopen = t.pkg == Rules.COUCHTV && Rules.onScreen(runCatching { l.shell("dumpsys window windows") }.getOrDefault(""), t.pkg)
            l.shell(Rules.installScript(t.pkg, reopen), 15_000)
            if (t.pkg == c.packageName) return "installing itself ${theirs.versionName} (this run stops here)"
            val until = System.currentTimeMillis() + 5 * 60_000L
            while (System.currentTimeMillis() < until) {
                Thread.sleep(1500)
                val out = runCatching { l.shell("cat ${Rules.TMP_LOG} 2>/dev/null") }.getOrDefault("")
                val r = Rules.installResult(out) ?: continue
                if (r.isNotEmpty()) p.edit().putString("rejected_${t.pkg}", a.digest).apply()
                return if (r.isEmpty()) "updated to ${theirs.versionName}" else "install failed: $r (${out.trim().take(200)})"
            }
            return "install did not finish in 5 min"
        } finally {
            file.delete()
        }
    }

    /** couch-tv is the last app in front: since how many ms (null: another app, or unknown). */
    fun homeAge(c: Context): Long? = try {
        val usm = c.getSystemService("usagestats") as android.app.usage.UsageStatsManager
        val now = System.currentTimeMillis()
        val ev = usm.queryEvents(now - 6 * 60 * 60_000L, now)
        val e = android.app.usage.UsageEvents.Event()
        var last = ""; var at = 0L
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e)
            @Suppress("DEPRECATION")
            if (e.eventType == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND) { last = e.packageName ?: ""; at = e.timeStamp }
        }
        if (last == Rules.COUCHTV) (now - at).coerceAtLeast(0L) else null
    } catch (e: Exception) { null }

    /** Was couch-tv the last app in front (usage stats, granted from a computer)? false when unknown. */
    fun homeInFront(c: Context): Boolean = try {
        val usm = c.getSystemService("usagestats") as android.app.usage.UsageStatsManager
        val now = System.currentTimeMillis()
        val ev = usm.queryEvents(now - 6 * 60 * 60_000L, now)
        val e = android.app.usage.UsageEvents.Event()
        var last = ""
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e)
            @Suppress("DEPRECATION")
            if (e.eventType == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND) last = e.packageName ?: ""
        }
        last == Rules.COUCHTV
    } catch (e: Exception) { false }

    // ------------------------------------------------------------------ packages

    @SuppressLint("PackageManagerGetSignatures")
    @Suppress("DEPRECATION")
    private fun flags(): Int =
        if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    private fun installed(pm: PackageManager, pkg: String): PackageInfo? =
        try { pm.getPackageInfo(pkg, flags()) } catch (e: PackageManager.NameNotFoundException) { null }

    private fun archive(pm: PackageManager, f: File): PackageInfo? =
        pm.getPackageArchiveInfo(f.path, flags())?.also { it.applicationInfo?.let { ai -> ai.sourceDir = f.path; ai.publicSourceDir = f.path } }

    @Suppress("DEPRECATION")
    private fun code(p: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun signers(p: PackageInfo): Set<String> {
        val list: Array<Signature>? = if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.apkContentsSigners else p.signatures
        return list.orEmpty().map { hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }.toSet()
    }

    private fun history(p: PackageInfo): List<String> =
        if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.signingCertificateHistory.orEmpty()
            .map { hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) } else emptyList()

    // ------------------------------------------------------------------ network (GitHub only)

    fun fetch(url: String, raw: Boolean = false): String {
        val c = connect(url, json = !raw, raw = raw)
        try {
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode} from ${URL(url).host}")
            return c.inputStream.bufferedReader().use { it.readText().take(2_000_000) }
        } finally { c.disconnect() }
    }

    private fun download(url: String, f: File, size: Long) {
        val c = connect(url, json = false)
        try {
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            var n = 0L
            c.inputStream.use { inp -> f.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val r = inp.read(buf); if (r < 0) break
                    n += r; if (n > size) throw IOException("bigger than GitHub said")
                    out.write(buf, 0, r)
                }
            } }
        } finally { c.disconnect() }
    }

    /** Follows redirects by hand so every hop stays on GitHub over HTTPS. */
    private fun connect(start: String, json: Boolean, raw: Boolean = false): HttpURLConnection {
        var url = URL(start)
        repeat(5) {
            if (url.protocol != "https" || !Rules.gitHubHost(url.host)) throw IOException("refused host ${url.host}")
            val c = url.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", "tv-updater")
            if (json) c.setRequestProperty("Accept", "application/vnd.github+json")
            if (raw) c.setRequestProperty("Accept", "application/vnd.github.raw")
            c.useCaches = false
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw IOException("redirect without Location")
                c.disconnect()
                url = URL(url, loc)
            } else return c
        }
        throw IOException("too many redirects")
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { val b = ByteArray(64 * 1024); while (true) { val n = it.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return hex(md.digest())
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun stamp() = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
}
