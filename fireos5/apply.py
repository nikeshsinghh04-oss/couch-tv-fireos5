#!/usr/bin/env python3
"""
couch-tv-fireos5 patcher: turns an upstream Seagey/couch-tv checkout into an on-TV app that
installs and runs on Fire OS 5 (Android 5.1, API 22: Fire TV Stick 2nd gen and friends).

    python3 fireos5/apply.py <couch-tv checkout> <owner/repo of this fork>

Every patch checks that it found what it expects. If upstream changes a spot, this fails loudly
instead of building something half-ported, and the last good release stays in place.
Android lint (NewApi, as an error) then proves nothing above API 22 is left un-guarded.
"""
import pathlib
import re
import shutil
import sys

if len(sys.argv) != 3:
    sys.exit(__doc__)
UP = pathlib.Path(sys.argv[1]).resolve()
FORK = sys.argv[2]
HERE = pathlib.Path(__file__).resolve().parent
APP = UP / "on-tv/android/app"
SRC = APP / "src/main/java/dev/couchtv/ontv"
log = []


def edit(path, fn, what):
    p = SRC / path if not str(path).startswith("/") else pathlib.Path(path)
    before = p.read_text()
    after = fn(before)
    if after == before:
        sys.exit(f"apply.py: '{what}' changed nothing in {p.relative_to(UP)}; upstream moved, update the patch")
    p.write_text(after)
    log.append(f"{p.relative_to(UP)}: {what}")


def sub(pattern, repl, count_min=1):
    def fn(text):
        new, n = re.subn(pattern, repl, text)
        if n < count_min:
            return text
        return new
    return fn


def sub_all(pattern, repl, files, what):
    total = 0
    for f in files:
        t = f.read_text()
        new, n = re.subn(pattern, repl, t)
        if n:
            f.write_text(new)
            total += n
            log.append(f"{f.relative_to(UP)}: {what} x{n}")
    return total


kts = sorted(SRC.glob("*.kt"))

# 1. Gradle: minSdk 22, and lint fails the build on any call newer than the TV.
edit(APP / "build.gradle.kts", sub(r"minSdk = 23\b.*", "minSdk = 22          // couch-tv-fireos5: Android 5.1 (Fire OS 5)"), "minSdk 23 -> 22")
edit(APP / "build.gradle.kts", sub(r"(\n    compileOptions \{)",
     "\n    // couch-tv-fireos5: any API newer than Fire OS 5 that is not version-guarded fails the build\n"
     "    lint { checkOnly += setOf(\"NewApi\"); abortOnError = true; checkReleaseBuilds = false; textReport = true }\\1"),
     "lint NewApi as error")

# 2. The compatibility layer and the current root certificates.
shutil.copy(HERE / "Fo5Compat.kt", SRC / "Fo5Compat.kt")
roots = APP / "src/main/assets/fo5-roots"
roots.mkdir(parents=True, exist_ok=True)
for pem in sorted((HERE / "certs").glob("*.pem")):
    shutil.copy(pem, roots / pem.name)
log.append(f"added Fo5Compat.kt and {len(list(roots.glob('*.pem')))} root certificates")

# 3. Mechanical API swaps across the app (each must hit at least once).
checks = [
    (r"\.checkSelfPermission\(", ".fo5CheckSelfPermission(", "checkSelfPermission -> fo5CheckSelfPermission"),
    (r"(?:android\.provider\.)?Settings\.canDrawOverlays\(", "Fo5.canDrawOverlays(", "Settings.canDrawOverlays -> Fo5"),
    (r"\bgetSystemService\(((?:[A-Za-z0-9_]+\.)*[A-Za-z0-9_]+)::class\.java\)", r"fo5Service(\1::class.java)",
     "getSystemService(Class) -> fo5Service"),
    (r"\b([A-Za-z_][A-Za-z0-9_]*)\.getLinkProperties\(\1\.activeNetwork\)", r"Fo5.activeLinkProperties(\1)",
     "activeNetwork -> Fo5.activeLinkProperties"),
    (r"\b([A-Za-z_][A-Za-z0-9_]*)\.isStreamMute\(", r"Fo5.isStreamMute(\1, ", "isStreamMute -> Fo5"),
]
for pat, repl, what in checks:
    if sub_all(pat, repl, kts, what) == 0:
        sys.exit(f"apply.py: '{what}' found nothing; upstream moved, update the patch")

# 3a. Any other ConnectivityManager.activeNetwork (Android 6+), e.g. ConnectCheck (0.13.2x+). Soft: may be 0.
#     Covers sub-packages too (matter/Discovery.kt), so the call is fully qualified.
sub_all(r"\b([A-Za-z_][A-Za-z0-9_]*)\.activeNetwork\b(?!Info)", r"dev.couchtv.ontv.Fo5.activeNetwork(\1)",
        [k for k in sorted(SRC.rglob("*.kt")) if k.name != "Fo5Compat.kt"], "activeNetwork -> Fo5.activeNetwork")

# 3a'. Bare checkSelfPermission(...) inside an Activity (FixItActivity, SetupActivity: 0.13.2x+). Soft.
sub_all(r"(?<![.\w])checkSelfPermission\(", "fo5CheckSelfPermission(",
        [k for k in sorted(SRC.rglob("*.kt")) if k.name != "Fo5Compat.kt"], "bare checkSelfPermission -> fo5CheckSelfPermission")

# 3a''. The shared Home Assistant code (tv-home/android/shared/java, package app.couchtv.ha) is compiled
#     into the on-TV app too. Same swaps there, fully qualified (other package). Soft.
SHARED = UP / "tv-home/android/shared/java"
shared_kts = sorted(SHARED.rglob("*.kt")) if SHARED.is_dir() else []
sub_all(r"\b([A-Za-z_][A-Za-z0-9_.]*)\.getSystemService\(((?:[A-Za-z0-9_]+\.)*[A-Za-z0-9_]+)::class\.java\)",
        r"dev.couchtv.ontv.Fo5.service(\1, \2::class.java)", shared_kts, "shared: getSystemService(Class) -> Fo5.service")
sub_all(r"\b([A-Za-z_][A-Za-z0-9_]*)\.getLinkProperties\(\1\.activeNetwork\)", r"dev.couchtv.ontv.Fo5.activeLinkProperties(\1)",
        shared_kts, "shared: activeNetwork -> Fo5.activeLinkProperties")
sub_all(r"\b([A-Za-z_][A-Za-z0-9_]*)\.activeNetwork\b(?!Info)", r"dev.couchtv.ontv.Fo5.activeNetwork(\1)",
        shared_kts, "shared: activeNetwork -> Fo5.activeNetwork")
sub_all(r"(?<![.\w])checkSelfPermission\(", "dev.couchtv.ontv.Fo5.checkSelfPermission(this, ", shared_kts,
        "shared: bare checkSelfPermission")
sub_all(r"\b([A-Za-z_][A-Za-z0-9_.]*)\.checkSelfPermission\(", r"dev.couchtv.ontv.Fo5.checkSelfPermission(\1, ", shared_kts,
        "shared: checkSelfPermission")

# 3a'''. Java/Android calls newer than 5.1 in upstream code from 0.13.2x on (all soft: 0 once upstream changes).
ALL_KTS = [k for k in sorted(SRC.rglob("*.kt")) if k.name != "Fo5Compat.kt"] + shared_kts
#      ConcurrentHashMap.newKeySet is Android 7 (Matter.kt, HomeAssistant.kt): the classic equivalent.
sub_all(r"\bConcurrentHashMap\.newKeySet<([^>()]+)>\(\)",
        r"java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<\1, Boolean>())", ALL_KTS,
        "ConcurrentHashMap.newKeySet<T>() -> Collections.newSetFromMap")
sub_all(r"\bConcurrentHashMap\.newKeySet\(\)",
        r"java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())", ALL_KTS,
        "ConcurrentHashMap.newKeySet() -> Collections.newSetFromMap")
#      ProcessBuilder.inheritIO is Android 8 (KeyPump.kt fallback for `input keyevent`; tiny output).
sub_all(r"\.inheritIO\(\)", ".redirectErrorStream(true)", ALL_KTS, "ProcessBuilder.inheritIO -> redirectErrorStream")
#      JobScheduler.getPendingJob is Android 7 (SelfRepair.kt).
sub_all(r"\b([A-Za-z_][A-Za-z0-9_]*)\.getPendingJob\(([^()]+)\) == null", r"\1.allPendingJobs.none { it.id == \2 }", ALL_KTS,
        "JobScheduler.getPendingJob -> allPendingJobs")

#      ConcurrentHashMap.keys: Kotlin calls Java 8's keySet(): KeySetView, missing on Android 5.1-6
#      (NoSuchMethodError at run time; Matter.kt `nodes.keys.forEach`). Read the keys through the Map interface.
for f in ALL_KTS:
    t = f.read_text()
    names = set(re.findall(r"\bva[lr] (\w+)(?:\s*:\s*[^=]+)?\s*=\s*(?:java\.util\.concurrent\.)?ConcurrentHashMap<", t))
    n = 0
    for name in names:
        t, k = re.subn(rf"(?<![.\w]){name}\.keys\b", f"java.util.Collections.unmodifiableMap({name}).keys", t)
        n += k
    if n:
        f.write_text(t); log.append(f"{f.relative_to(UP)}: ConcurrentHashMap.keys via Map x{n}")

# 3b. Finding the home's task: RecentTaskInfo.topActivity is Android 6+.
edit("FireHome.kt", sub(
    r"\b([A-Za-z_.]+\.fo5Service\(android\.app\.ActivityManager::class\.java\))\.appTasks\.firstOrNull \{\s*"
    r"it\.taskInfo\.topActivity\?\.className == HomeActivity::class\.java\.name\s*\}",
    r"Fo5.appTaskWithTop(\1, HomeActivity::class.java.name)"), "home task lookup without topActivity")

# 3c. Soft fixes for upstream code that is unguarded even for Android 6/7 (skipped once upstream fixes it).
#     AdaptiveIconDrawable is Android 8: an unguarded `is` check on it can throw on older TVs.
sub_all(r"\b(\w+) !is android\.graphics\.drawable\.AdaptiveIconDrawable\b(?!\))",
        r"(android.os.Build.VERSION.SDK_INT < 26 || \1 !is android.graphics.drawable.AdaptiveIconDrawable)",
        kts, "guard AdaptiveIconDrawable check (Android 8+)")

# 4. WebView errors: the (request, WebResourceError) overload is Android 6+, so on 5.1 a server
#    that is still starting left a blank page forever. Add the old overload with the same retry.
edit("HomeActivity.kt", sub(
    r"(\n(\s*)override fun onReceivedError\(view: WebView, req: WebResourceRequest, err: WebResourceError\) \{)",
    r'\n\2// couch-tv-fireos5: Android 5.1 only calls this older form (main frame errors only)\n'
    r'\2@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")\n'
    r'\2override fun onReceivedError(view: WebView, code: Int, desc: String?, failingUrl: String?) {\n'
    r'\2    if (android.os.Build.VERSION.SDK_INT < 23) { ready = false; main.postDelayed({ load() }, 700) }\n'
    r'\2}\1'), "legacy WebView onReceivedError")

# 4b. "Only the home page may load here" uses the Android 7 shouldOverrideUrlLoading(request);
#     Android 5.1/6 only call the (view, url) form, so add it with the same rule.
edit("HomeActivity.kt", sub(
    r"(\n(\s*)override fun shouldOverrideUrlLoading\(view: WebView, req: WebResourceRequest\) = !req\.url\.toString\(\)\.startsWith\((\"\$base/tv/\")\))",
    r'\n\2// couch-tv-fireos5: Android 5.1/6 only call this older form; same rule as below\n'
    r'\2@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")\n'
    r'\2override fun shouldOverrideUrlLoading(view: WebView, url: String) = android.os.Build.VERSION.SDK_INT < 24 && !url.startsWith(\3)\1'),
    "legacy shouldOverrideUrlLoading (home page only)")

# 4c. Boot on TVs where accessibility is locked (Fire OS 5.2.9.x refuses enabled_accessibility_services
#     even with WRITE_SECURE_SETTINGS): the usage-event watcher only sees *future* events, so the Amazon
#     home that came up during boot stayed in front. Look back once at start: if the last app to come to
#     the front is Amazon's home, jump (an app opened since then is left alone).
edit("FireHome.kt", sub(
    r"(\n(\s*)var since = System\.currentTimeMillis\(\)\n)",
    r'\1'
    r'\2// couch-tv-fireos5: at start, take over if the Amazon home is what is in front (boot, no accessibility)\n'
    r'\2runCatching {\n'
    r'\2    val ev0 = usm.queryEvents(since - 180_000, since); val e0 = UsageEvents.Event()\n'
    r'\2    var fPkg: String? = null; var fCls: String? = null\n'
    r'\2    while (ev0.getNextEvent(e0)) if (e0.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) { fPkg = e0.packageName; fCls = e0.className }\n'
    r'\2    if (fPkg != null && isAmazonHome(fPkg, fCls)) { Log.i(TAG, "the Amazon home is in front at start, jumping"); jump() }\n'
    r'\2}\n'), "take over at boot when only usage events are available")

# 4d. Bringing the home back after Home is pressed inside an app: couch-tv moves its own task to the
#     front on Fire TVs below Android 10 (an activity start is held 5 s there). On Fire OS 5 (Android 5.1)
#     the move is silently ignored and Amazon's home stays; a normal start works (seen on a Fire TV
#     Stick 2nd gen, 5.2.9.5: on screen in about 2.5 s). So below Android 6, start the home normally.
edit("FireHome.kt", sub(
    r"if \(sdk >= 30 \|\| \(sdk < 29 && !isFireTv\)\) \{ App\.openHome\(\); return \}",
    r"if (sdk >= 30 || sdk < 23 || (sdk < 29 && !isFireTv)) { App.openHome(); return }   // couch-tv-fireos5: sdk < 23"),
    "Fire OS 5: bring the home back with a normal start")

# 5. Current root certificates, right after Conscrypt is installed.
edit("App.kt", sub(
    r"(\n(\s*)runCatching \{ Security\.insertProviderAt\(org\.conscrypt\.Conscrypt\.newProvider\(\), 1\) \})",
    r"\1\n\2runCatching { Fo5.installTrust(this) }   // couch-tv-fireos5"), "install current root certificates")

# 7. The in-app "Update couch-tv" check looks at this fork's releases, not upstream's
#    (upstream APKs need Android 6 and would never install here).
edit("UpdateRules.kt", sub(r'const val REPO = "Seagey/couch-tv"', f'const val REPO = "{FORK}"'), "update check -> fork")

# 8. Upstream's test for the update instructions expects upstream's repo; it now names the fork.
t = UP / "on-tv/android/app/src/test/java/dev/couchtv/ontv/UpdateRulesTest.kt"
if t.exists():
    edit(t, sub(r"github\.com/Seagey/couch-tv/releases", f"github.com/{FORK}/releases"), "update test -> fork")
# Setup screen instructions name the download page too (soft: skipped if upstream rewords them).
sub_all(r"github\.com/Seagey/couch-tv/releases", f"github.com/{FORK}/releases",
        [SRC / "SetupWords.kt", UP / "on-tv/android/app/src/test/java/dev/couchtv/ontv/SetupWordsTest.kt"],
        "setup instructions -> fork")

print("couch-tv-fireos5: applied")
for line in log:
    print("  " + line)
