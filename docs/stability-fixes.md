# Stability fixes: Wi-Fi adb "offline" and "System UI has stopped"

2026-11-05. Applies to both unlocked Echos (Show 8 `crown`, Show 5 `checkers`) unless noted.

## Wi-Fi adb going "offline"

**Symptom:** `adb devices` shows the Echo as `offline`. The Echo answers ping and port 5555 is open, but nothing works until it is power-cycled.

**Cause:** Fire OS adbd serves one network client at a time. While one connection is open, new connections are accepted by the kernel and queued unread. If the PC's connection dies without a clean close (adb server restart, Wi-Fi blip, PC sleep), adbd keeps waiting on it forever, so every reconnect queues behind a dead connection.

How this was confirmed:
- While the PC was connected, a test handshake from another socket got no reply.
- Its bytes sat unread in the socket's receive queue (`/proc/net/tcp6`).
- With the PC disconnected, the same handshake was answered instantly.

**Fix: adbd watchdog**
- Script: `scripts/device/adbd-watchdog.sh`, installed as `/system/bin/kh-adbd-watchdog.sh`.
- Every 30 s it checks for port-5555 sockets that still hold unread data. If one has been waiting at two checks in a row, it runs `setprop ctl.restart adbd`. That drops the dead connection, and the PC's next `adb connect` works.
- Test: a stuck connection was recovered in about 47 s, and the watchdog survived the adbd restart.

**How it starts at boot:**
- Init can't start it. An `/system/etc/init/*.rc` service with `seclabel u:r:su:s0` fails with `cannot execve('/system/bin/sh'): Permission denied`, because there's no init→su transition. The `fosflags` domain only accepts `rootfs` entrypoints.
- Instead, Kitchen Home (`AdbWatchdog.java`) opens a local adb connection to `127.0.0.1:5555`, 20 s after it starts, and runs `setsid /system/bin/sh /system/bin/kh-adbd-watchdog.sh & sleep 5`.
  - adbd runs as root (`u:r:su:s0`), and `ro.adb.secure=0` on these units, so no key is needed.
  - The `sleep 5` matters. When the shell exits, adbd kills the session's process group, and under boot load that killed the watchdog before `setsid` ran.
  - The watchdog writes its pid to `debug.kh.adbdwd`, which resets on reboot. While that is set, the app does nothing. The app can't see root processes in `/proc`, so the property is its only check.
  - If the PC holds adbd when the app tries, the app's connection never gets an answer, and it gives up after 15 s. The app retries every 5 minutes for up to 4 hours.
- Tested on the Show 8 from a cold boot, with the PC off adb: the app connected at about 40 s and the watchdog started.
- Check it:
  - `adb shell getprop debug.kh.adbdwd` (a pid)
  - `adb shell logcat -d -s kh-adbd-watchdog`
  - the app's own notes: `adb shell cat /data/data/com.kitchenhome/files/adbd-watchdog.log`

**Side effect:** if two adb clients use the same Echo at once (for example two PCs), the watchdog restarts adbd after about 30–60 s and drops the first one.

The Show 5 also got `persist.adb.tcp.port=5555`, so Wi-Fi adb survives reboots. The Show 8 already had it.

## "System UI has stopped" (Show 8 only)

**Symptom:** a "System UI has stopped" dialog about every 15 minutes.

**Cause:**
- `KnightSystemUI.apk`'s `com.amazon.systemui.common.SimConnectionListerner` is a 10-minute `CountDownTimer`. Every 10 s it retries `SimClient.createClient()`, which connects to the Alexa speech service (`amazon.speech.sim`). If it never connects, `onFinish()` throws `RuntimeException("SimClient was never got created")`.
- The Show 8's speech service is disabled (`/system/priv-app/SpeechInteractionManager.disabled-kitchenhome`, `amazon.speech.davs.davcservice.disabled-kitchenhome`, done by the media-center session because it kept crashing). So System UI crashed every time the timer ran out, then restarted and crashed again.
- Restoring the speech service stopped the System UI crash. But other Alexa background services then crashed until the Echo rebooted itself every few minutes, so that wasn't an option.

**Fix:** `onFinish()` patched to log a warning and return.
- Disassembled `classes.dex` with baksmali 2.5.2 (`tools/smali/`, from bitbucket.org/JesusFreke/smali, not committed).
- Replaced the method body with `Log.w(...)` and `return-void`, then reassembled with smali `--api 25`.
- Rebuilt the APK with the new `classes.dex` and the original `META-INF` v1 signature files, but **without the APK Signature Scheme v2 block**. The v2 block covers the whole file, so any change breaks it. Then `zipalign -p 4`.
  - Android 7 accepts this for apps in `/system`. Without a v2 block it falls back to v1, and for the system partition it only verifies `AndroidManifest.xml` (unchanged). It doesn't enforce the v2 anti-stripping header.
- Installed over `/system/priv-app/KnightSystemUI/KnightSystemUI.apk` (root:root 644, `system_file`), removed its dalvik-cache odex, and rebooted. System UI came up from the patched APK.

**Files:**

| File | SHA256 |
|---|---|
| Original (`echo-show-8-unlock\backups\2026-11-05-crown-systemui\KnightSystemUI.apk`, also on the device at `/data/local/tmp/KnightSystemUI.apk.orig`) | `8bf3083cf8f1f412dfc112cc87c128574c7b51ce4a6e934a2a87724a0ba411fe` |
| Patched | `6ea94e317e2e68f129ed1a1b84e46329e8ef592012cd98c650731b82cd3ab278` |

**Undo:** copy the original back over the patched APK (remount `/system` rw, same owner, mode and label), delete `/data/dalvik-cache/arm/system@priv-app@KnightSystemUI@KnightSystemUI.apk@classes.dex`, and reboot.

The Show 5 doesn't need this: its speech service is still installed, and it had no System UI crashes.
