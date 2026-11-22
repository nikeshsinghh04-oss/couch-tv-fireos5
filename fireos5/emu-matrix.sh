#!/bin/bash
# Called inside the emulator. API 22: official must refuse to install, ours must pass.
# API 30 (WebView ~83, like the stick's Amazon WebView ~84): official and ours side by side.
set -u
API=$1; OUT=results/api-$API; mkdir -p "$OUT"
adb wait-for-device; sleep 20
if [ "$API" = 22 ]; then
  r=$(adb install -r apks/official.apk 2>&1 | tr -d '\r' | tail -1)
  case "$r" in *OLDER_SDK*|*requires*newer*) echo "PASS  official APK refuses Android 5.1 ($r)";; *) echo "INFO  official install on 5.1: $r";; esac > "$OUT/official-on-5.1.txt"
  adb uninstall dev.couchtv.ontv >/dev/null 2>&1
  bash fireos5/emu-test.sh apks/fireos5.apk fireos5 "$OUT/fireos5"
else
  bash fireos5/emu-test.sh apks/official.apk official "$OUT/official"
  bash fireos5/emu-test.sh apks/fireos5.apk fireos5 "$OUT/fireos5"
fi
exit 0
