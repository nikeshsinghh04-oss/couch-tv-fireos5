package dev.nik.tvupdater

import org.json.JSONObject

/**
 * The plain rules of the TV updater, with no Android in them, so RulesTest checks them on a computer.
 *
 * What it updates, from where:
 *  - couch-tv (dev.couchtv.ontv, the Home button "watch" build):
 *      Fire OS 5 (Android 5.1, API 22)  -> this fork's own Fire OS 5 port
 *      newer Fire OS                    -> the official Seagey/couch-tv releases
 *  - this updater itself (dev.nik.tvupdater) -> this fork's releases
 *
 * Nothing is installed unless: the file is on that repo's own GitHub release download address, its size
 * and SHA-256 match what GitHub lists, it is the same app, it has a higher versionCode, and it is signed by
 * the installed app's key (or, Android 9+, a key whose rotation history includes it). Android's installer
 * makes the key and version checks again.
 */
object Rules {
    const val FORK = "nikeshsinghh04-oss/couch-tv-fireos5"
    const val UPSTREAM = "Seagey/couch-tv"
    const val COUCHTV = "dev.couchtv.ontv"
    const val COUCHTV_ASSET = "couch-tv-ontv-watch.apk"
    const val SELF_ASSET = "tv-updater.apk"

    /** Remote trigger: change this file's text (Actions, "Update TVs now") and every TV updates within ~30 min. */
    // GitHub's API (fresh within a minute), not raw.githubusercontent.com, whose CDN can serve an old copy
    const val TRIGGER_URL = "https://api.github.com/repos/$FORK/contents/remote/update-now.txt?ref=main"

    const val POLL_MS = 30 * 60 * 1000L          // how often the trigger file is read
    const val CHECK_MS = 6 * 60 * 60 * 1000L     // how often releases are checked without a trigger

    const val TMP_APK = "/data/local/tmp/tv-updater-install.apk"
    const val TMP_LOG = "/data/local/tmp/tv-updater-install.txt"
    const val STATUS_FILE = "/data/local/tmp/tv-updater-status.txt"

    data class Target(val pkg: String, val repo: String, val asset: String)

    /** couch-tv first, this updater last (installing itself stops this run). */
    fun targets(sdk: Int, selfPkg: String): List<Target> = listOf(
        Target(COUCHTV, if (sdk < 23) FORK else UPSTREAM, COUCHTV_ASSET),
        Target(selfPkg, FORK, SELF_ASSET),
    )

    data class Asset(val tag: String, val url: String, val digest: String, val size: Long)

    private val SHA256 = Regex("[0-9a-f]{64}")

    /** GitHub's /releases/latest answer, read: null for a draft, a pre-release, a test tag or no usable file. */
    fun read(json: String, repo: String, asset: String): Asset? {
        val j = JSONObject(json)
        val tag = j.optString("tag_name").trim()
        if (tag.isEmpty() || j.optBoolean("draft") || j.optBoolean("prerelease")) return null
        if (tag.removePrefix("v").substringBefore('+').contains('-')) return null
        val a = j.optJSONArray("assets") ?: return null
        for (i in 0 until a.length()) {
            val x = a.getJSONObject(i)
            if (x.optString("name") != asset) continue
            val url = x.optString("browser_download_url")
            if (!url.startsWith("https://github.com/$repo/releases/download/") || url.contains("..") || !url.endsWith("/$asset")) return null
            val digest = x.optString("digest").removePrefix("sha256:").lowercase()
            if (!SHA256.matches(digest)) return null
            val size = x.optLong("size", 0L)
            if (size <= 0L || size > 300L * 1024 * 1024) return null
            return Asset(tag, url, digest, size)
        }
        return null
    }

    /** GitHub's download hosts and nowhere else, for every redirect hop. */
    fun gitHubHost(host: String): Boolean =
        host == "github.com" || host == "api.github.com" || host == "raw.githubusercontent.com" ||
            host.endsWith(".githubusercontent.com")

    /**
     * Same signer, or (Android 9+) a new signer whose rotation history lists the installed one. Some Android 9
     * builds read no signer from a file that is not installed yet: an empty set is left to Android's installer,
     * which refuses any other key itself (couch-tv's UpdateRules.signerOk, same reasoning).
     */
    fun signerOk(mine: Set<String>, theirs: Set<String>, theirHistory: List<String>): Boolean =
        mine.isEmpty() || theirs.isEmpty() || mine == theirs || (mine.size == 1 && theirHistory.containsAll(mine))

    /** The trigger file's text, cleaned: its first line, at most 100 characters. */
    fun trigger(text: String): String = text.lineSequence().firstOrNull()?.trim()?.take(100) ?: ""

    /** Run now? A manual press, a changed trigger, or the regular check is due. */
    fun due(manual: Boolean, triggerChanged: Boolean, now: Long, lastCheck: Long): Boolean =
        manual || triggerChanged || now - lastCheck >= CHECK_MS || now < lastCheck

    /** Package names and paths that go into a shell line: nothing but safe characters. */
    fun safe(s: String): Boolean = Regex("[A-Za-z0-9_./-]+").matches(s)

    /**
     * The shell line that installs the copied file, detached from this app's ADB link (Android stops an
     * app it replaces, which closes the link). On Success it reopens couch-tv only if it was on screen.
     * The trailing sleep lets the child leave the shell's process group first (couch-tv's finding on real TVs).
     */
    fun installScript(pkg: String, reopen: Boolean): String {
        require(safe(pkg))
        val back = if (reopen) "; grep -q Success $TMP_LOG && am start -n $pkg/.SetupActivity --ez updated true --ez couchtv_own_open true" else ""
        val body = "pm install -r $TMP_APK > $TMP_LOG 2>&1; rm -f $TMP_APK$back"
        return "rm -f $TMP_LOG; \$(command -v setsid) nohup sh -c '$body' > /dev/null 2>&1 < /dev/null & sleep 2"
    }

    /** What `pm install -r` wrote: null while running, "" for Success, else a short reason. */
    fun installResult(out: String): String? {
        val o = out.trim()
        if (o.isEmpty()) return null
        if (o.lines().any { it.trim() == "Success" }) return ""
        if (!o.contains("Failure") && !o.contains("Error") && !o.contains("Exception")) return null
        return when {
            o.contains("INSUFFICIENT_STORAGE") || o.contains("No space left", true) -> "space"
            o.contains("UPDATE_INCOMPATIBLE") || o.contains("INCONSISTENT_CERTIFICATES") || o.contains("SIGNATURE") -> "other_key"
            o.contains("VERSION_DOWNGRADE") -> "not_newer"
            else -> "failed"
        }
    }

    /** couch-tv's top activity line from `dumpsys window`: is couch-tv on screen? */
    fun onScreen(dumpsysWindow: String, pkg: String): Boolean =
        dumpsysWindow.lines().any { (it.contains("mCurrentFocus") || it.contains("mFocusedApp")) && it.contains("$pkg/") }
}
