# couch-tv for Fire OS 5

[couch-tv](https://github.com/Seagey/couch-tv) (MIT, by Seagey) as the home screen of a
**Fire TV Stick 2nd gen on Fire OS 5.2.x (Android 5.1, API 22)**. Upstream needs Android 6+.

This repo holds no copy of couch-tv. Each build fetches the latest upstream, applies the port in
`fireos5/apply.py`, and proves with Android lint (NewApi as an error) that no call newer than
Android 5.1 is left unguarded. A build runs on every push, by hand from the Actions tab, and every
Sunday, so upstream improvements keep coming. If upstream changes in a way the patch doesn't
expect, the build fails and the last good release stays.

## What the port changes

| Upstream (Android 6+) | Fire OS 5 port |
|---|---|
| `minSdk 23`: won't install on Android 5.1 | `minSdk 22`, with lint guarding every newer call |
| `checkSelfPermission`, `getSystemService(Class)`, `Settings.canDrawOverlays`, `activeNetwork`, `isStreamMute` | Routed through `Fo5Compat.kt`; same behaviour on Android 6+ |
| WebView error retry only on the Android 6 callback | Old callback added, so a slow start no longer leaves a blank home |
| Android 5.1 lacks today's root certificates (Let's Encrypt, Google, Amazon): weather, posters and HTTPS fail | 18 current roots added for the app's own connections |
| In-app "Update" points at upstream (APKs that can't install here) | Points at this repo's releases |
| Fire OS 5.2.9.x blocks the accessibility watcher, so after a reboot Amazon's home stayed up until Home was pressed | At start couch-tv looks back once and takes over if Amazon's home is what is in front |
| Home pressed inside an app: couch-tv moves its task to the front, which Fire OS 5 silently ignores | On Android 5.1 it starts the home normally (on screen in about 2.5 s) |

## Install / update / undo (from a Mac on the same Wi-Fi)

On the TV: Settings → My Fire TV → Developer Options → **ADB Debugging ON**.

```sh
bash fireos5/install.sh report                       # read-only check, finds the TV itself
bash fireos5/install.sh install ~/Downloads/couch-tv-ontv-watch.apk
bash fireos5/install.sh debloat --dry-run            # optional: list Amazon telemetry/ad apps
bash fireos5/install.sh debloat                      # switch them off (reversible)
bash fireos5/install.sh update  ~/Downloads/couch-tv-ontv-watch.apk
bash fireos5/install.sh undo                         # everything back exactly as it was
bash fireos5/install.sh auto                         # all of the above in one go, reboot test, then assist
bash fireos5/install.sh assist                       # TV-only command channel for remote fixing (Ctrl+C stops)
```

`install` backs up first (animation speeds, accessibility services, the package list), then
installs, makes the three Home-button grants, turns on couch-tv's watcher, and halves animations.
`undo` restores every backed-up value, removes the watcher and home alias, re-enables anything
debloat switched off, and uninstalls couch-tv.

The signing key lives in the `FO5_KEYSTORE` Actions secret. Every release uses the same key, so
updates install over the top and keep your settings.
