#!/bin/bash
# =====================================================================================
#  couch-tv-fireos5 installer (macOS / Linux)
#  Installs couch-tv (Fire OS 5 port) on a Fire TV Stick 2nd gen as the home screen,
#  with a full backup and a one-command undo.
#
#    bash install.sh report  [ip]          read-only: device, Fire OS, WebView, RAM, what is installed
#    bash install.sh install [ip] [apk]    install + Home takeover + speed tweaks (apk: newest
#                                          couch-tv-ontv-watch*.apk in ~/Downloads if not given)
#    bash install.sh update  [ip] [apk]    install a newer APK over the top (keeps settings)
#    bash install.sh debloat [ip] [--dry-run]   switch off Amazon telemetry / ads (reversible)
#    bash install.sh undo    [ip] [--uninstall] put the TV back exactly as it was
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
case "$MODE" in report|install|update|debloat|undo) ;; *) sed -n '2,14p' "$0"; exit 1;; esac

WORK="${FTVR_HOME:-$HOME/FireTV-Revamp}"; mkdir -p "$WORK"
LOG="$WORK/log-$(date +%Y%m%d-%H%M%S).txt"; STATE="$WORK/couchtv-state"
PKG=dev.couchtv.ontv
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
  if [ -n "$last" ] && nc -z -G 1 "$last" 5555 2>/dev/null; then TVIP=$last; log "Using the TV from last time: $TVIP"; return; fi
  log "Looking for your Fire TV on this Wi-Fi (ADB port 5555)..."
  local sub; sub=$( (ipconfig getifaddr en0 || ipconfig getifaddr en1 || hostname -I 2>/dev/null | awk '{print $1}') 2>/dev/null | head -1 | cut -d. -f1-3)
  [ -z "$sub" ] && die "Could not tell which Wi-Fi network you are on. Run again with the TV's IP."
  local i; for i in $(seq 1 254); do ( nc -z -G 1 "$sub.$i" 5555 2>/dev/null || nc -z -w 1 "$sub.$i" 5555 2>/dev/null ) && echo "$sub.$i" & done > "$WORK/scan.txt"; wait
  TVIP=$(head -1 "$WORK/scan.txt")
  [ -z "$TVIP" ] && die "No Fire TV found on $sub.x. On the TV: Settings > My Fire TV > Developer Options > ADB Debugging ON."
  ok "Found a TV at $TVIP"
}

connect_tv() {
  case "$TVIP" in *:*) TARGET="$TVIP";; *) TARGET="$TVIP:5555";; esac
  step "Connecting to $TARGET"
  "$ADB" start-server >/dev/null 2>&1
  local i out st
  for i in $(seq 1 45); do
    out=$("$ADB" connect "$TARGET" 2>&1 | tr -d '\r'); st=$("$ADB" -s "$TARGET" get-state 2>&1 | tr -d '\r')
    [ "$st" = device ] && { ok "Connected."; state_set tv_ip "$TVIP"; return; }
    [ "$i" = 1 ] && warn '>>> On the TV: tick "Always allow from this computer" and press OK <<<'
    sleep 2
  done
  die "Could not connect ($out). Is ADB Debugging on, and did you press OK on the TV?"
}

check_device() {
  MODEL=$(Sh 'getprop ro.product.model'); SDK=$(Sh 'getprop ro.build.version.sdk'); FOS=$(Sh 'getprop ro.build.version.name')
  log "Model: $MODEL | Android API: $SDK | $FOS"
}

pick_apk() {
  [ -n "$APK" ] || APK=$(ls -t "$HOME"/Downloads/couch-tv-ontv-watch*.apk 2>/dev/null | head -1)
  [ -n "$APK" ] && [ -f "$APK" ] || die "No APK. Download couch-tv-ontv-watch.apk (the file Claude sent) to Downloads, or pass its path."
  log "APK: $APK  sha256 $(shasum -a 256 "$APK" 2>/dev/null | cut -d' ' -f1)"
}

installed_ver() { Sh "dumpsys package $1" | grep -o 'versionName=[^ ]*' | head -1 | cut -d= -f2; }

do_report() {
  step "Report (read-only)"
  local wv; wv=$(Sh 'dumpsys package com.amazon.webview.chromium | grep -m1 versionName; dumpsys package com.android.webview | grep -m1 versionName' | tr -s ' ' | tr '\n' ' ')
  {
    echo "Device: $MODEL | API $SDK | $FOS"
    echo "WebView: ${wv:-unknown}"
    Sh 'cat /proc/meminfo | head -3'
    Sh 'df /data | tail -1'
    echo "couch-tv installed: $(installed_ver $PKG)"
    echo "Home takeover: alias_enabled=$(Sh "dumpsys package $PKG" | grep -A20 enabledComponents | grep -c HomeAlias) a11y=$(Sh 'settings get secure enabled_accessibility_services')"
    echo "Animations: $(for k in $ANIMS; do printf '%s ' "$(Sh "settings get global $k")"; done)"
    if [ "${SDK:-0}" -ge 22 ] 2>/dev/null; then echo "couch-tv-fireos5 compatible: YES (needs API 22+)"; else echo "couch-tv-fireos5 compatible: NO (needs API 22+)"; fi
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

home_takeover() {
  step "Home button takeover"
  Sh "pm grant $PKG android.permission.WRITE_SECURE_SETTINGS" >/dev/null
  Sh "appops set $PKG SYSTEM_ALERT_WINDOW allow" >/dev/null
  Sh "appops set $PKG GET_USAGE_STATS allow" >/dev/null
  Sh "pm enable $ALIAS" >/dev/null
  local cur new; cur=$(Sh 'settings get secure enabled_accessibility_services')
  case "$cur" in ""|null) new=$SVC;; *"$SVC"*) new=$cur;; *) new="$cur:$SVC";; esac
  Sh "settings put secure enabled_accessibility_services $new" >/dev/null
  Sh 'settings put secure accessibility_enabled 1' >/dev/null
  ok "Grants done; watcher: $(Sh 'settings get secure enabled_accessibility_services')"
}

do_install() {
  pick_apk; backup_once
  step "Install couch-tv (Fire OS 5 build)"
  local r; r=$(A install -r "$APK")
  case "$r" in *Success*) ok "Installed $(installed_ver $PKG).";; *) die "Install failed: $r";; esac
  home_takeover
  step "Speed tweaks"
  local k; for k in $ANIMS; do Sh "settings put global $k 0.5" >/dev/null; done
  Sh 'am kill-all' >/dev/null; ok "Animations halved; background cache cleared."
  step "Open couch-tv"
  Sh "am start -n $PKG/.SetupActivity" >/dev/null
  warn '>>> On the TV: press "Use as home screen" (turn it off and on if it is already on), then press Home. <<<'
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
  Sh "pm disable $ALIAS" >/dev/null 2>&1
  if [ $UNINSTALL = 1 ] || [ -z "$(state_get had_pkg)" ]; then log "Uninstall couch-tv: $(A uninstall $PKG)"; fi
  Sh 'input keyevent KEYCODE_HOME' >/dev/null
  rm -f "$STATE"
  ok "Done: Amazon's home screen is back exactly as before."
}

log "couch-tv-fireos5 installer | $MODE | log: $LOG" "$c_cyan"
ensure_adb; find_tv; connect_tv; check_device
case "$MODE" in report) do_report;; install) do_install;; update) do_update;; debloat) do_debloat;; undo) do_undo;; esac
log "Finished. Log: $LOG" "$c_cyan"
