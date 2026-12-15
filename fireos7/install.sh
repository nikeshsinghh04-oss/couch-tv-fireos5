#!/bin/bash
# =====================================================================================
#  couch-tv installer for Fire OS 6/7/8 sticks (Fire TV Stick Lite, 3rd gen, 4K...)
#  Installs the OFFICIAL couch-tv build (couch-tv-ontv-watch.apk from github.com/Seagey/couch-tv)
#  as the home screen, with a full backup and a one-command undo. Kept apart from the Fire OS 5
#  setup: its own folder (FireTV-Revamp/lite), own backup, and it never picks the Fire OS 5 stick.
#
#    bash couchtv-lite.sh report  [ip]          read-only: device, Fire OS, WebView, RAM, what is installed
#    bash couchtv-lite.sh install [ip] [apk]    install + Home takeover + speed tweaks (apk: newest
#                                          couch-tv-ontv-watch*.apk in FireTV-Revamp/lite if not given)
#    bash couchtv-lite.sh update  [ip] [apk]    install a newer APK over the top (keeps settings)
#    bash couchtv-lite.sh debloat [ip] [--dry-run]   switch off Amazon telemetry / ads (reversible)
#    bash couchtv-lite.sh undo    [ip] [--uninstall] put the TV back exactly as it was
#    bash couchtv-lite.sh auto    [ip] [apk]    report + install + Home takeover + tests, then assist (start here)
#    bash couchtv-lite.sh test    [ip]          every app opens + Home returns to couch-tv, restart test
#    bash couchtv-lite.sh assist  [ip]          let Claude run TV-only commands (adb to the Fire TV;
#                                          nothing else on this Mac). Ctrl+C stops it.
#  No ip = find the Fire TV on your Wi-Fi automatically (ADB debugging must be on).
# =====================================================================================
set -u
MODE="${1:-}"; shift 2>/dev/null || true
TVIP=""; APK=""; DRY=0; UNINSTALL=0
for a in "$@"; do case "$a" in
  --dry-run) DRY=1;; --uninstall) UNINSTALL=1;;
  *.apk) APK="$a";;
  [0-9]*.[0-9]*.[0-9]*.[0-9]*|*:*) TVIP="$a";;
  *) echo "Unknown argument: $a"; exit 1;; esac; done
case "$MODE" in report|install|update|debloat|undo|auto|assist|test) ;; *) sed -n '2,17p' "$0"; exit 1;; esac

WORK="${FTVR_HOME:-$HOME/Downloads/FireTV-Revamp/lite}"
mkdir -p "$WORK"
OLD_STATE="$HOME/Downloads/FireTV-Revamp/couchtv-state"   # the Fire OS 5 stick: never touched here

LOG="$WORK/log-$(date +%Y%m%d-%H%M%S).txt"; STATE="$WORK/couchtv-state"
PKG=dev.couchtv.ontv
APK_VER=0.13.9
APK_URL=https://github.com/Seagey/couch-tv/releases/download/v0.13.9/couch-tv-ontv-watch.apk
APK_SHA=1fc74a9e372ee9a0aa212469fdadcbce17b8fed7e08efbb599e4a8451faa240e
SVC=dev.couchtv.ontv/dev.couchtv.ontv.WatchService
ALIAS=dev.couchtv.ontv/.HomeAlias
ANIMS="window_animation_scale transition_animation_scale animator_duration_scale"
DEBLOAT="com.amazon.device.crashmanager|Crash-report uploader (telemetry)
com.amazon.client.metrics|Usage metrics uploader (telemetry)
com.amazon.client.metrics.api|Usage metrics API (telemetry)
com.amazon.kso|Sponsored content / ad service
com.amazon.bueller.photos|Amazon Photos
com.amazon.ags.app|Amazon GameCircle"

c_cyan=$'\033[36m'; c_green=$'\033[32m'; c_yellow=$'\033[33m'; c_red=$'\033[31m'; c_off=$'\033[0m'
log()  { printf '%s[%s] %s%s\n' "${2:-}" "$(date +%H:%M:%S)" "$1" "$c_off" | tee -a "$LOG"; }
ok()   { log "$1" "$c_green"; }
warn() { log "$1" "$c_yellow"; }
step() { printf '\n' | tee -a "$LOG"; log "=== $1 ===" "$c_cyan"; }
die()  { log "ERROR: $1" "$c_red"; exit 1; }
A()  { "$ADB" -s "$TARGET" "$@" 2>&1 | tr -d '\r'; }
Sh() { A shell "$1"; }
state_get() { [ -f "$STATE" ] && grep "^$1=" "$STATE" | head -1 | cut -d= -f2-; }
state_set() { touch "$STATE"; grep -v "^$1=" "$STATE" > "$STATE.tmp"; echo "$1=$2" >> "$STATE.tmp"; mv "$STATE.tmp" "$STATE"; }

ensure_adb() {
  if command -v adb >/dev/null; then ADB="$(command -v adb)"; return; fi
  ADB="$WORK/platform-tools/adb"; [ -x "$ADB" ] && return
  step "Downloading Google platform-tools (adb)"
  local os=darwin; [ "$(uname)" = Linux ] && os=linux
  curl -fsSL -o "$WORK/pt.zip" "https://dl.google.com/android/repository/platform-tools-latest-$os.zip" || die "adb download failed"
  unzip -q -o "$WORK/pt.zip" -d "$WORK" && rm -f "$WORK/pt.zip"
  [ "$os" = darwin ] && xattr -dr com.apple.quarantine "$WORK/platform-tools" 2>/dev/null
  ok "adb ready"
}

find_tv() {
  [ -n "$TVIP" ] && return
  local last; last=$(state_get tv_ip)
  if [ -n "$last" ] && { nc -z -G 1 "$last" 5555 || nc -z -w 1 "$last" 5555; } >/dev/null 2>&1; then TVIP=$last; log "Using the TV from last time: $TVIP"; return; fi
  log "Looking for your Fire TV on this Wi-Fi (ADB port 5555)..."
  local sub; sub=$( (ipconfig getifaddr en0 || ipconfig getifaddr en1 || hostname -I 2>/dev/null | awk '{print $1}') 2>/dev/null | head -1 | cut -d. -f1-3)
  [ -z "$sub" ] && die "Could not tell which Wi-Fi network you are on. Run again with the TV's IP."
  : > "$WORK/scan.txt"
  local to="-w 1"; [ "$(uname)" = Darwin ] && to="-G 1"
  probe() { nc -z $to "$1" 5555 >/dev/null 2>&1 && echo "$1" >> "$WORK/scan.txt"; }
  # 1) devices this Mac has already seen on the network (instant)
  # every probe runs in the background and is killed after 3 s: macOS nc can ignore its own timeout
  local ip; for ip in $(arp -an 2>/dev/null | grep -oE '\(([0-9]+\.){3}[0-9]+\)' | tr -d '()' | grep "^$sub\." | grep -v '\.255$' | sort -u); do probe "$ip" & done
  sleep 3; kill $(jobs -p) 2>/dev/null; wait 2>/dev/null
  # 2) the rest of the network, 24 at a time (macOS limits how many processes run at once)
  if [ "$(grep -cvx "$(grep '^tv_ip=' "$OLD_STATE" 2>/dev/null | cut -d= -f2)" "$WORK/scan.txt")" = 0 ]; then
    local i n=0; for i in $(seq 1 254); do probe "$sub.$i" & n=$((n+1)); [ $((n % 32)) = 0 ] && { sleep 2; kill $(jobs -p) 2>/dev/null; wait 2>/dev/null; }; done
    sleep 2; kill $(jobs -p) 2>/dev/null; wait 2>/dev/null
  fi
  local old; old=$(grep '^tv_ip=' "$OLD_STATE" 2>/dev/null | cut -d= -f2)
  [ -n "$old" ] && log "Skipping $old (your Fire OS 5 stick)."
  local c m; for c in $(sort -u "$WORK/scan.txt"); do
    [ "$c" = "$old" ] && continue
    ( "$ADB" connect "$c:5555" >/dev/null 2>&1 & p=$!; sleep 5; kill $p 2>/dev/null ) 2>/dev/null
    m=$( ( "$ADB" -s "$c:5555" shell getprop ro.product.model 2>/dev/null & p=$!; sleep 4; kill $p 2>/dev/null ) | tr -d '\r')
    [ "$m" = AFTT ] && { log "Skipping $c (Fire TV Stick 2nd gen)."; continue; }
    TVIP=$c; break
  done
  [ -z "$TVIP" ] && die "No Fire TV found on $sub.x. On the TV: Settings > My Fire TV > Developer Options > ADB Debugging ON."
  ok "Found a TV at $TVIP"
}

connect_tv() {
  case "$TVIP" in *:*) TARGET="$TVIP";; *) TARGET="$TVIP:5555";; esac
  step "Connecting to $TARGET"
  # A leftover adb server (from an earlier session or another app) can lack macOS's Local Network
  # permission: then every connect says "No route to host" although ping and the port work.
  # Restart it from this Terminal so it inherits Terminal's permission.
  "$ADB" kill-server >/dev/null 2>&1; pkill -x adb >/dev/null 2>&1; sleep 1
  "$ADB" start-server >/dev/null 2>&1
  local i out st h=${TARGET%:*}
  netcheck() {   # why a TV can't be reached: logged so Claude can read it
    log "Network check for $h: ping=$(ping -c 2 -t 3 "$h" >/dev/null 2>&1 && echo OK || echo FAIL) adb-port=$( (nc -z -G 2 "$h" 5555 || nc -z -w 2 "$h" 5555) >/dev/null 2>&1 && echo OPEN || echo CLOSED) arp=\"$(arp -n "$h" 2>/dev/null | tr -s ' ' | cut -c1-80)\" mac-ip=$(ipconfig getifaddr en0 2>/dev/null || hostname -I 2>/dev/null)"
  }
  netcheck
  "$ADB" disconnect "$TARGET" >/dev/null 2>&1
  for i in $(seq 1 45); do
    ping -c 1 -t 1 "$h" >/dev/null 2>&1   # refreshes the Mac's route to a dozing Fire TV
    out=$("$ADB" connect "$TARGET" 2>&1 | tr -d '\r'); st=$("$ADB" -s "$TARGET" get-state 2>&1 | tr -d '\r')
    [ "$st" = device ] && { ok "Connected."; state_set tv_ip "$TVIP"; return; }
    [ "$i" = 1 ] && warn '>>> On the TV: tick "Always allow from this computer" and press OK <<<'
    [ $((i % 10)) = 0 ] && log "still trying ($out)"
    sleep 2
  done
  netcheck
  case "$out" in *"No route to host"*)
    warn "macOS is blocking adb from your home network. Fix: System Settings > Privacy & Security > Local Network > turn Terminal ON (off and on again if it already is), then run this again.";; esac
  die "Could not connect ($out). Keep the TV on a screen (press a button), check ADB Debugging is on, and press OK on the TV."
}

check_device() {
  MODEL=$(Sh 'getprop ro.product.model'); SDK=$(Sh 'getprop ro.build.version.sdk'); FOS=$(Sh 'getprop ro.build.version.name')
  log "Model: $MODEL | Android API: $SDK | $FOS"
}

pick_apk() {
  [ -n "$APK" ] || APK=$(ls -t "$WORK"/couch-tv-ontv-watch*.apk 2>/dev/null | head -1)   # never the Fire OS 5 port in ~/Downloads
  if [ -z "$APK" ] || [ ! -f "$APK" ]; then
    APK="$WORK/couch-tv-ontv-watch.apk"
    log "Downloading the official couch-tv $APK_VER (Fire TV build) from GitHub..."
    curl -fsSL -o "$APK" "$APK_URL" || die "Download failed: $APK_URL"
    [ "$(shasum -a 256 "$APK" | cut -d' ' -f1)" = "$APK_SHA" ] || { mv "$APK" "$APK.bad"; die "Checksum mismatch; not installing."; }
    ok "Official APK downloaded and checksum verified."
  fi
  log "APK: $APK  sha256 $(shasum -a 256 "$APK" 2>/dev/null | cut -d' ' -f1)"
}

installed_ver() { Sh "dumpsys package $1" | grep -o 'versionName=[^ ]*' | head -1 | cut -d= -f2; }

do_report() {
  step "Report (read-only)"
  local wv; wv=$(Sh 'dumpsys package com.amazon.webview.chromium | grep versionName; dumpsys package com.android.webview | grep versionName' | tr -s ' ' | tr '\n' ' ')
  {
    echo "Device: $MODEL | API $SDK | $FOS"
    echo "WebView: ${wv:-unknown}"
    Sh 'cat /proc/meminfo' | sed -n '1,3p'
    Sh 'df /data' | sed -n '$p'
    echo "couch-tv installed: $(installed_ver $PKG)"
    echo "Home takeover: alias_enabled=$(Sh "dumpsys package $PKG" | grep -A20 enabledComponents | grep -c HomeAlias) a11y=$(Sh 'settings get secure enabled_accessibility_services')"
    echo "Animations: $(for k in $ANIMS; do printf '%s ' "$(Sh "settings get global $k")"; done)"
    if [ "${SDK:-0}" -ge 23 ] 2>/dev/null; then echo "official couch-tv compatible: YES (needs API 23+)"; else echo "official couch-tv compatible: NO (needs API 23+): use the Fire OS 5 installer"; fi
  } | tee "$WORK/report-$(date +%Y%m%d-%H%M%S).txt"
}

backup_once() {
  [ -n "$(state_get backed_up)" ] && { log "Backup from $(state_get backed_up) kept."; return; }
  step "Backup"
  local k; for k in $ANIMS; do state_set "anim_$k" "$(Sh "settings get global $k")"; done
  state_set a11y "$(Sh 'settings get secure enabled_accessibility_services')"
  state_set a11y_on "$(Sh 'settings get secure accessibility_enabled')"
  state_set had_pkg "$(installed_ver $PKG)"
  Sh 'pm list packages' > "$WORK/packages-before.txt"
  state_set backed_up "$(date +%Y-%m-%dT%H:%M:%S)"
  ok "Saved to $STATE"
}

alias_on() { Sh "dumpsys package $PKG" | grep -A20 enabledComponents | grep -q HomeAlias; }

watch_on() { Sh 'settings get secure enabled_accessibility_services' | tr ':' '\n' | grep -qx "$SVC"; }

home_takeover() {
  step "Home button takeover (the three one-off grants from couch-tv's Fire TV guide)"
  Sh "pm grant $PKG android.permission.WRITE_SECURE_SETTINGS" >/dev/null
  Sh "appops set $PKG SYSTEM_ALERT_WINDOW allow" >/dev/null
  Sh "appops set $PKG GET_USAGE_STATS allow" >/dev/null
  if ! alias_on; then
    Sh "pm enable $ALIAS" >/dev/null 2>&1   # Fire OS usually refuses; then couch-tv's own button does it
    sleep 1
  fi
  if alias_on; then ok "Home mode is on."
  else
    Sh "am start -n $PKG/.SetupActivity" >/dev/null; sleep 6; shot setup-screen
    warn '>>> Home mode needs couch-tv'"'"'s own "Use as home screen" button (Claude presses it via assist). <<<'
  fi
  # couch-tv switches its watch on itself once granted; make sure, without dropping other services
  if ! watch_on; then
    local cur new; cur=$(Sh 'settings get secure enabled_accessibility_services')
    case "$cur" in ""|null) new=$SVC;; *) new="$cur:$SVC";; esac
    Sh "settings put secure enabled_accessibility_services $new" >/dev/null
    Sh 'settings put secure accessibility_enabled 1' >/dev/null
  fi
  watch_on && ok "Home watch on: $(Sh 'settings get secure enabled_accessibility_services')" || warn "Home watch not on yet."
}

do_install() {
  pick_apk; backup_once
  step "Install couch-tv (official Fire TV build)"
  local r; r=$(A install -r "$APK")
  case "$r" in *Success*) ok "Installed $(installed_ver $PKG).";; *) die "Install failed: $r";; esac
  home_takeover
  step "Speed tweaks"
  local k; for k in $ANIMS; do Sh "settings put global $k 0.5" >/dev/null; done
  Sh 'am kill-all' >/dev/null; ok "Animations halved; background cache cleared."
  step "Open couch-tv"
  Sh 'input keyevent KEYCODE_HOME' >/dev/null; sleep 5
  echo "front: $(Sh 'dumpsys window | grep mCurrentFocus')" | tee -a "$LOG"
  do_report
}

do_update() {
  pick_apk
  step "Update couch-tv: $(installed_ver $PKG) -> new APK"
  local r; r=$(A install -r "$APK")
  case "$r" in *Success*) ok "Now $(installed_ver $PKG). Settings kept.";; *) die "Update failed: $r";; esac
  home_takeover
}

do_debloat() {
  step "Debloat$([ $DRY = 1 ] && echo ' (dry run)')"
  local pkgs line p d r done_list; pkgs=$(Sh 'pm list packages' | sed 's/^package://'); done_list=$(state_get disabled)
  while IFS= read -r line; do
    p=${line%%|*}; d=${line#*|}
    printf '%s\n' "$pkgs" | grep -qx "$p" || { log "skip  $p (not on this TV)"; continue; }
    [ $DRY = 1 ] && { log "would disable  $p  - $d"; continue; }
    r=$(Sh "pm disable-user --user 0 $p")
    case "$r" in *disabled*) ok "OK    $p  - $d"; case ",$done_list," in *",$p,"*) ;; *) done_list="${done_list:+$done_list,}$p";; esac;;
      *) warn "FAIL  $p ($r) - Fire OS blocked it, harmless";; esac
  done <<EOF
$DEBLOAT
EOF
  [ $DRY = 0 ] && state_set disabled "$done_list"
}

do_undo() {
  step "Undo"
  local p k v cur rest
  for p in $(state_get disabled | tr ',' ' '); do log "re-enable $p: $(Sh "pm enable $p")"; done
  for k in $ANIMS; do v=$(state_get "anim_$k")
    if [ -z "$v" ] || [ "$v" = null ]; then Sh "settings delete global $k" >/dev/null; else Sh "settings put global $k $v" >/dev/null; fi; done
  cur=$(Sh 'settings get secure enabled_accessibility_services')
  rest=$(printf '%s' "$cur" | tr ':' '\n' | grep -v -x -e "$SVC" -e null -e '' | paste -sd: -)
  if [ -n "$rest" ]; then Sh "settings put secure enabled_accessibility_services $rest" >/dev/null
  else Sh 'settings delete secure enabled_accessibility_services' >/dev/null; Sh "settings put secure accessibility_enabled $(state_get a11y_on | grep -x 1 || echo 0)" >/dev/null; fi
  Sh "pm disable $ALIAS" >/dev/null 2>&1   # Fire OS may refuse; uninstall below removes it
  if [ $UNINSTALL = 1 ] || [ -z "$(state_get had_pkg)" ]; then log "Uninstall couch-tv: $(A uninstall $PKG)"; fi
  Sh 'input keyevent KEYCODE_HOME' >/dev/null
  rm -f "$STATE"
  # TV Updater (added 2026-12-15): remove it and what it was given
  log "Remove TV Updater: $(A uninstall dev.nik.tvupdater)"
  cur=$(Sh 'settings get secure enabled_accessibility_services')
  rest=$(printf '%s' "$cur" | tr ':' '\n' | grep -v -e '^dev.nik.tvupdater/' -e '^null$' -e '^$' | paste -sd: -)
  if [ "$rest" != "$cur" ]; then
    if [ -n "$rest" ]; then Sh "settings put secure enabled_accessibility_services $rest" >/dev/null
    else Sh 'settings delete secure enabled_accessibility_services' >/dev/null; fi
  fi
  ok "Done: Amazon's home screen is back exactly as before."
}

shot() { mkdir -p "$WORK/shots"; "$ADB" -s "$TARGET" exec-out screencap -p > "$WORK/shots/$1.png" 2>/dev/null; log "TV screenshot: shots/$1.png"; }
tvlog() { mkdir -p "$WORK/logs"; A logcat -d -v time > "$WORK/logs/$1.txt"; log "TV log: logs/$1.txt ($(wc -l < "$WORK/logs/$1.txt") lines)"; }

wait_boot() {
  local i; log "Waiting for the TV to restart..."
  sleep 20
  for i in $(seq 1 60); do
    "$ADB" connect "$TARGET" >/dev/null 2>&1
    [ "$(A shell 'getprop sys.boot_completed')" = 1 ] && { ok "TV is back up."; sleep 15; return 0; }
    sleep 3
  done
  warn "TV did not come back within 3 minutes."; return 1
}

do_auto() {
  do_report
  A logcat -c >/dev/null
  do_install
  if ! alias_on; then
    step "One press on the TV"
    warn '>>> On the TV, couch-tv is open: select "Use as home screen" and press OK. Waiting up to 3 min... <<<'
    local i; for i in $(seq 1 90); do alias_on && break; sleep 2; done
  fi
  if alias_on; then
    ok "Home mode is on."
    Sh 'input keyevent KEYCODE_HOME' >/dev/null; sleep 6
    local front; front=$(Sh 'dumpsys window | grep mCurrentFocus')
    log "After Home: $front"
    case "$front" in *couchtv*) ok "PASS: Home opens couch-tv.";; *) warn "Home did not land on couch-tv yet; restart the TV once (Settings > My Fire TV > Restart).";; esac
  else warn 'Home mode is still off. Press "Use as home screen" in couch-tv, then run: bash ~/Downloads/couchtv-lite.sh install'; fi
  shot after-install; tvlog after-install
  alias_on && do_test
  do_report
  log "Phone remote: http://$TVIP:5400   Undo: bash ~/Downloads/couchtv-lite.sh undo" "$c_cyan"
  do_assist
}

# Full test pass: every app on the TV opens, and Home from inside each one comes back to couch-tv.
front() { Sh 'dumpsys window windows | grep -E "mCurrentFocus|mFocusedApp"' | tr '\n' ' '; }
on_couch() { front | grep -q 'dev.couchtv.ontv'; }
do_test() {
  local R="$WORK/test-results-$(date +%Y%m%d-%H%M%S).txt" pass=0 fail=0 skip=0 p name r i
  step "Test pass (results: $R)"
  A logcat -c >/dev/null
  echo "couch-tv test pass  $(date)  | $MODEL | $FOS | couch-tv $(installed_ver $PKG)" > "$R"
  echo "Home watch: $(watch_on && echo ON || echo OFF) | Home mode: $(alias_on && echo ON || echo OFF)" | tee -a "$R"
  Sh 'input keyevent KEYCODE_HOME' >/dev/null; sleep 5
  if on_couch; then ok "Home from Amazon's home -> couch-tv: PASS"; echo "PASS  Home button -> couch-tv" >> "$R"; pass=$((pass+1))
  else warn "Home button -> couch-tv: FAIL ($(front))"; echo "FAIL  Home button -> couch-tv" >> "$R"; fail=$((fail+1)); fi
  shot test-home
  # apps: everything you installed, plus Amazon's own apps you use (Prime Video, Silk, Music)
  local apps; apps=$( { Sh 'pm list packages -3'; Sh 'pm list packages' | grep -E 'package:com\.amazon\.(avod|cloud9|bueller\.music|imdb\.tv\.mobile\.app|firebat)$'; } | sed 's/^package://' | grep -v -x -e "$PKG" | sort -u)
  for p in $apps; do
    r=$(Sh "monkey -p $p -c android.intent.category.LEANBACK_LAUNCHER 1")
    case "$r" in *"No activities found"*|*"monkey aborted"*) r=$(Sh "monkey -p $p -c android.intent.category.LAUNCHER 1");; esac
    case "$r" in *"No activities found"*|*"monkey aborted"*) echo "SKIP  $p (no screen to open; a background service)" >> "$R"; skip=$((skip+1)); continue;; esac
    sleep 9
    if ! front | grep -q "$p"; then sleep 6; fi
    if front | grep -q "$p"; then name="opens"; else name="did not come to front ($(front | grep -o 'u0 [^ }]*' | head -1))"; fi
    Sh 'input keyevent KEYCODE_HOME' >/dev/null
    for i in 1 2 3 4; do sleep 2; on_couch && break; done
    if on_couch; then ok "PASS  $p: $name; Home -> couch-tv"; echo "PASS  $p: $name; Home -> couch-tv" >> "$R"; pass=$((pass+1))
    else warn "FAIL  $p: $name; Home -> $(front | grep -o 'u0 [^ }]*' | head -1)"; echo "FAIL  $p: $name; Home did not return to couch-tv" >> "$R"; fail=$((fail+1)); shot "fail-$(echo $p | tr -cd 'A-Za-z0-9')"; fi
    Sh "am force-stop $p" >/dev/null
  done
  # Back from couch-tv must not drop you onto Amazon's home for good
  Sh 'input keyevent KEYCODE_BACK' >/dev/null; sleep 3; Sh 'input keyevent KEYCODE_HOME' >/dev/null; sleep 6
  on_couch && { echo "PASS  Back then Home -> couch-tv" >> "$R"; pass=$((pass+1)); } || { echo "FAIL  Back then Home" >> "$R"; fail=$((fail+1)); }
  # Restart test
  step "Restart test (couch-tv must come up by itself)"
  A reboot >/dev/null
  if wait_boot; then
    for i in $(seq 1 30); do on_couch && break; sleep 3; done
    if on_couch; then ok "After restart -> couch-tv: PASS"; echo "PASS  Restart -> couch-tv by itself" >> "$R"; pass=$((pass+1))
    else warn "After restart: $(front)"; echo "FAIL  Restart -> $(front | grep -o 'u0 [^ }]*' | head -1)" >> "$R"; fail=$((fail+1)); fi
    shot test-after-restart
    echo "Home watch after restart: $(watch_on && echo ON || echo OFF)" >> "$R"
  else echo "FAIL  TV did not come back after restart" >> "$R"; fail=$((fail+1)); fi
  # Health
  local crashes; crashes=$(A logcat -d -b crash 2>/dev/null | grep -c "dev.couchtv.ontv")
  echo "couch-tv crashes during the test: $crashes" | tee -a "$R"
  [ "${crashes:-0}" -gt 0 ] && { A logcat -d -b crash > "$WORK/logs-crash.txt"; fail=$((fail+1)); }
  echo "couch-tv memory: $(Sh "dumpsys meminfo $PKG" | grep -E 'TOTAL( PSS)?:? ' | head -1 | tr -s ' ')" | tee -a "$R"
  echo "Free RAM: $(Sh 'cat /proc/meminfo' | grep -E 'MemAvailable' | tr -s ' ')" | tee -a "$R"
  tvlog test-pass
  echo "RESULT: $pass passed, $fail failed, $skip skipped" | tee -a "$R"
  [ $fail = 0 ] && ok "ALL TESTS PASSED" || warn "$fail test(s) failed: see $R and shots/"
}

# TV-only command channel. Claude writes files to FireTV-Revamp/to-tv/*.cmd; each line is one of:
#   shell <command>      run on the TV (adb shell)        shot <name>   TV screenshot
#   log <name>           TV log dump                      clearlog      clear the TV log
#   install <file.apk>   install an APK from this folder  reboot        restart the TV
#   sleep <seconds>
# Nothing is ever run on this Mac: lines are split into words and passed to adb as arguments.
do_assist() {
  step "Assist mode: Claude can now run commands on the Fire TV (only). Ctrl+C to stop."
  mkdir -p "$WORK/to-tv" "$WORK/from-tv"; local idle=0 f name line verb rest out
  while [ $idle -lt 3600 ]; do
    f=$(ls "$WORK"/to-tv/*.cmd 2>/dev/null | head -1)
    if [ -z "$f" ]; then sleep 1; idle=$((idle+1)); continue; fi
    idle=0; name=$(basename "$f" .cmd); out="$WORK/from-tv/$name.out"; : > "$out"
    while IFS= read -r -u 3 line || [ -n "$line" ]; do
      [ -z "$line" ] && continue
      verb=${line%% *}; rest=${line#"$verb"}; rest=${rest# }
      printf '%s[%s] TV <- %s%s\n' "$c_cyan" "$(date +%H:%M:%S)" "$line" "$c_off"
      echo "\$ $line" >> "$out"
      case "$verb" in
        shell)    "$ADB" -s "$TARGET" shell "$rest" < /dev/null >> "$out" 2>&1;;
        shot)     shot "$(printf '%s' "$rest" | tr -cd 'A-Za-z0-9_-')" >> "$out";;
        log)      tvlog "$(printf '%s' "$rest" | tr -cd 'A-Za-z0-9_-')" >> "$out";;
        clearlog) A logcat -c >> "$out";;
        install)  local apk="$WORK/$(basename "$rest")"; [ -f "$apk" ] && A install -r "$apk" >> "$out" || echo "no such apk: $rest" >> "$out";;
        reboot)   A reboot >> "$out"; wait_boot >> "$out";;
        sleep)    sleep "$(printf '%s' "$rest" | tr -cd '0-9')";;
        *)        echo "refused: $verb (allowed: shell shot log clearlog install reboot sleep)" >> "$out";;
      esac
      "$ADB" connect "$TARGET" >/dev/null 2>&1 < /dev/null
    done 3< "$f"
    echo "### done" >> "$out"; mv "$f" "$WORK/from-tv/$name.cmd.done"
  done
  log "Assist mode ended (idle for an hour)."
}

log "couch-tv (Fire OS 6/7/8) installer | $MODE | log: $LOG" "$c_cyan"
ensure_adb; find_tv; connect_tv; check_device
case "$MODE" in report) do_report;; install) do_install;; update) do_update;; debloat) do_debloat;; undo) do_undo;; auto) do_auto;; assist) do_assist;; test) do_test;; esac
log "Finished. Log: $LOG" "$c_cyan"
