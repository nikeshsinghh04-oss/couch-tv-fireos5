#!/bin/bash
# Emulator test for one couch-tv APK: install, setup screen, home mode, home screen (WebView),
# phone remote over HTTP, HTTPS trust, crashes. Writes screenshots and logs to <out>.
#   emu-test.sh <apk> <label> <out>
set -u
APK=$1; LABEL=$2; OUT=$3; PKG=dev.couchtv.ontv
mkdir -p "$OUT"; R="$OUT/result.txt"; : > "$R"
pass() { echo "PASS  $*" | tee -a "$R"; }
fail() { echo "FAIL  $*" | tee -a "$R"; }
info() { echo "INFO  $*" | tee -a "$R"; }
sh_() { adb shell "$1" 2>&1 | tr -d '\r'; }
shot() { adb exec-out screencap -p > "$OUT/$1.png"; }

info "label=$LABEL api=$(sh_ 'getprop ro.build.version.sdk') webview=$(sh_ 'dumpsys package com.android.webview com.google.android.webview | grep -m1 versionName' | tr -d ' ')"
sh_ 'settings put global window_animation_scale 0; settings put global transition_animation_scale 0; settings put global animator_duration_scale 0' >/dev/null
adb uninstall $PKG >/dev/null 2>&1
r=$(adb install -r "$APK" 2>&1 | tr -d '\r' | tail -1)
case "$r" in *Success*) pass "install";; *) fail "install: $r"; exit 0;; esac
adb logcat -c

sh_ "pm grant $PKG android.permission.WRITE_SECURE_SETTINGS" >/dev/null
sh_ "appops set $PKG SYSTEM_ALERT_WINDOW allow" >/dev/null
sh_ "appops set $PKG GET_USAGE_STATS allow" >/dev/null

# 1. Setup screen
sh_ "am start -W -n $PKG/.SetupActivity" > "$OUT/start-setup.txt"
sleep 10; shot 1-setup
sh_ 'uiautomator dump /sdcard/ui.xml >/dev/null; cat /sdcard/ui.xml' > "$OUT/1-setup-ui.xml"
focus() { sh_ 'dumpsys window | grep -E "mCurrentFocus=|mFocusedApp="' | head -2 | tr -s ' ' | tr '\n' ' '; }
# Tap a button on screen by its text, as a person would (uiautomator gives its bounds).
tap_text() {
  sh_ 'uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; cat /sdcard/ui.xml' > "$OUT/ui-tmp.xml"
  local b; b=$(python3 - "$OUT/ui-tmp.xml" "$1" <<'PY'
import re, sys
xml, want = open(sys.argv[1], encoding="utf-8", errors="ignore").read(), sys.argv[2]
for m in re.finditer(r'<node [^>]*>', xml):
    n = m.group(0)
    if re.search(r'text="%s"' % re.escape(want), n):
        x1, y1, x2, y2 = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n).groups())
        print((x1 + x2) // 2, (y1 + y2) // 2); break
PY
)
  [ -n "$b" ] && { sh_ "input tap $b" >/dev/null; info "tapped \"$1\" at $b"; } || info "no \"$1\" on screen"
}
F=$(focus); echo "$F" > "$OUT/1-setup-focus.txt"; info "front after setup: $F"
echo "$F" | grep -q "$PKG/$PKG.SetupActivity\|$PKG/.SetupActivity" && pass "setup screen in front" || fail "setup screen not in front"

# 2. Home mode on (what "Use as home screen" does) + watcher
sh_ "pm enable $PKG/.HomeAlias" > /dev/null
sh_ "settings put secure enabled_accessibility_services $PKG/$PKG.WatchService; settings put secure accessibility_enabled 1" > /dev/null
sh_ "dumpsys package $PKG" | grep -A30 "enabledComponents" | grep -q HomeAlias && pass "home alias enabled" || info "home alias not reported enabled by dumpsys"

# 3. Home screen (the WebView TV page)
tap_text "Open the home"; sleep 3
if ! focus | grep -qE "HomeActivity|HomeAlias"; then
  sh_ "am start -W -a android.intent.action.MAIN -c android.intent.category.HOME -n $PKG/.HomeAlias" > "$OUT/start-home.txt"; info "opened home by intent (no on-screen button found)"
fi
sleep 25; shot 2-home
sh_ 'uiautomator dump /sdcard/ui.xml >/dev/null; cat /sdcard/ui.xml' > "$OUT/2-home-ui.xml"
F=$(focus); echo "$F" > "$OUT/2-home-focus.txt"; info "front after home: $F"
echo "$F" | grep -qE "$PKG/($PKG)?\.HomeActivity|$PKG/($PKG)?\.HomeAlias" && pass "home screen in front" || fail "home screen not in front"
# D-pad through the rows, as a remote would
for k in DPAD_DOWN DPAD_RIGHT DPAD_RIGHT DPAD_DOWN; do sh_ "input keyevent KEYCODE_$k" >/dev/null; sleep 1; done
sleep 2; shot 3-home-navigated

# 4. Built-in server: TV page + phone remote
adb forward tcp:5400 tcp:5400 >/dev/null
for u in / /tv/ /tv/app.js /tv/config.js; do
  c=$(curl -s -o "$OUT/http$(echo $u | tr '/.' '__').body" -w '%{http_code}' "http://127.0.0.1:5400$u")
  [ "$c" = 200 ] && pass "GET $u -> 200" || fail "GET $u -> $c"
done

# 5. HTTPS trust (Fire OS 5 port logs this at start; upstream does not have it)
sleep 3; adb logcat -d -v time > "$OUT/logcat.txt"
T=$(grep -m1 -o 'trust: system roots.*' "$OUT/logcat.txt")
if [ -n "$T" ]; then pass "trust layer ran: $T"; else info "no Fire OS 5 trust layer (expected for the official APK; Android 7.1.1+ also skips it)"; fi

# 6. Crashes / ANRs / page errors
grep -E "FATAL EXCEPTION|AndroidRuntime: Process: $PKG|ANR in $PKG|NoClassDefFoundError|NoSuchMethodError|NoSuchFieldError|VerifyError" "$OUT/logcat.txt" > "$OUT/crashes.txt"
[ -s "$OUT/crashes.txt" ] && fail "crash lines: $(wc -l < "$OUT/crashes.txt") (see crashes.txt)" || pass "no crashes, ANRs or missing-API errors"
grep -iE "chromium.*(Uncaught|SyntaxError|ReferenceError|TypeError)|I/chromium.*CONSOLE" "$OUT/logcat.txt" | head -40 > "$OUT/page-console.txt"
grep -qiE "Uncaught|SyntaxError" "$OUT/page-console.txt" && fail "page JS errors (see page-console.txt)" || pass "no page JS errors"
sh_ "pidof $PKG || ps | grep $PKG" | grep -q . && pass "app process alive at end" || fail "app process gone"
echo "---"; cat "$R"
echo "=== DIAG page console ($LABEL)"; cat "$OUT/page-console.txt"
echo "=== DIAG crashes ($LABEL)"; cat "$OUT/crashes.txt"
echo "=== DIAG app log ($LABEL)"; grep -E "couchtv|chromium|AndroidRuntime|ActivityManager: (Start|Displayed)" "$OUT/logcat.txt" | head -80
echo "=== DIAG end"
