# Echo Show 8 → Kitchen Dashboard

How to turn an **Amazon Echo Show 8 (1st gen, 2019, codename `crown`)** into an Alexa-free kitchen screen:
rooted Fire OS, Amazon's tracking and voice stack removed, and a custom home screen with weather, a calendar,
room temperatures, Hue lights, timers, and Netflix / Peacock / Spotify / YouTube.

![Kitchen Home on the Echo](docs/img/kitchen-home-calendar-echo.png)

This repo is a log of one real build, written up so someone else can follow it. Each module below is independent
after Part 1, so pick the pieces you want. Addresses like `192.168.4.x` and the El Segundo weather location are
ours; swap in your own (the spots to change are listed in [Part 5](#5-kitchen-home-the-custom-home-screen)).

> [!WARNING]
> **Check your Fire OS version first.** The unlock exploit was **patched in Fire OS 6575.1** (Nov 2026).
> 6574.1 and older work. Keep the Echo's **Wi-Fi off** from the moment you decide to do this until it's unlocked,
> or it may auto-update and close the door for good. Read the first post and the last page of the
> [XDA thread](https://xdaforums.com/t/unlock-root-twrp-unbrick-amazon-echo-show-8-1st-gen-2019-crown.4766687/)
> before you start; things change. You can brick the device. You do this at your own risk.

## Contents

| Part | Module | Needs |
|---|---|---|
| 0 | [PC setup](#0-pc-setup) | Windows PC |
| 1 | [Unlock + root](#1-unlock-and-root) | micro-USB data cable |
| 2 | [Block updates + remove Alexa/Amazon](#2-block-updates-and-remove-alexa--amazon) | Part 1 |
| 3 | [Make it fast](#3-make-it-fast) | Part 1 |
| 4 | [Streaming apps](#4-streaming-apps) | Part 1 |
| 5 | [Kitchen Home (the custom home screen)](#5-kitchen-home-the-custom-home-screen) | Part 1, JDK + Android SDK |
| 6 | [Wi-Fi adb + screen mirroring](#6-wi-fi-adb-and-screen-mirroring) | Part 1 |
| 7 | [Room temperature sensors](#7-room-temperature-sensors-raspberry-pi) | a Raspberry Pi + Sense HAT or AM2302/DHT22 |
| 8 | [Temperature history dashboard](#8-temperature-history-dashboard) | Part 7 |
| 9 | [Calendar card](#9-calendar-card) | Part 5 |
| 10 | [Quake Node (a spare phone as a quake sensor)](#10-quake-node-a-spare-phone-as-a-quake-sensor) | any Android 7+ phone, the desk-sense Pi |
| 11 | [Living Room TV (Google TV: lights, alerts, dashboard screensaver)](#11-living-room-tv-google-tv-lights-alerts-dashboard-screensaver) | a Google TV / Android TV 9+ box with adb, a Hue bridge |
| — | [Undo / recovery](#undo-and-recovery), [Known issues](#known-issues), [Repo map](#repo-map) | |

**Echo Show 5 (1st gen, `checkers`)?** Same exploit, different files. See [docs/show5-checkers-notes.md](docs/show5-checkers-notes.md).
**Never** mix crown and checkers/cronos files: same names, different contents, boot loop.

---

## 0. PC setup

1. **Platform Tools** (adb + fastboot) from Google:
   `https://dl.google.com/android/repository/platform-tools-latest-windows.zip` → unzip to `tools/platform-tools/`.
   All scripts in `scripts/` use this copy.
2. **USB driver:** the Amazon Kindle Fire driver (Google's USB driver as a fallback). In fastboot the Echo shows up as
   "Android Bootloader Interface".
3. **Plug straight into a motherboard USB port** with a good data cable. A USB hub caused every stall and dropped transfer we hit.
4. Clone this repo. `tools/`, `downloads/`, `backups/`, `build/` and `keystore/` are gitignored; you fill them yourself.

## 1. Unlock and root

Full checklist with what we saw at each step: [docs/runbook.md](docs/runbook.md).

**Downloads** (XDA attachments, sign in to download), into `downloads/`:
- `amonet-crown-v2.0.2.zip` (post #1 of the unlock thread). Our review against the source: [docs/amonet-package-review.md](docs/amonet-package-review.md).
  Windows Defender may flag it (ML false positive on the exploit tools).
- `boot-root.zip` for **crown** (post #2). Review: [docs/boot-root-review.md](docs/boot-root-review.md).

**Boot modes** (hold the button(s) while plugging in power):

| Mode | Buttons |
|---|---|
| Stock fastboot | all three top buttons |
| Hacked fastboot (after unlock) | Volume Down |
| TWRP recovery (after unlock) | Volume Up |

**Steps:**
1. Wi-Fi off. Power off. Hold all three buttons + plug in power → stock fastboot. Connect USB.
   `scripts\check-device.ps1` should list it; `fastboot getvar product` should say `CROWN`.
2. In the unzipped amonet folder, run `fastbrick.bat` and type `YES`.
   **Don't touch anything once it starts (up to ~5 min). Interrupting it is a permanent brick.**
   It ends by rebooting into TWRP.
3. Back up in TWRP if you can (we saved the small partitions; see the runbook). Turn off the TWRP screen timeout or adb drops.
4. Enter hacked fastboot (`adb reboot bootloader` from TWRP), then:
   ```powershell
   fastboot oem flags 61
   fastboot flash boot downloads\boot-root\boot-root.img
   fastboot reboot
   ```
   Our first boot fell back to fastboot; a second `fastboot reboot` booted Fire OS.
5. In Fire OS: `adb shell settings put global disable_bouncer 1`. `adb shell id` should now show `uid=0` (root).

Option B (LineageOS 18.1 instead of Fire OS) is sketched in the runbook; we stayed on rooted Fire OS
because Netflix's Echo build and the Widevine L1 DRM work there.

## 2. Block updates and remove Alexa / Amazon

**Block updates before you ever turn Wi-Fi on:**
```powershell
adb shell pm disable-user --user 0 com.amazon.device.software.ota
adb shell pm disable-user --user 0 com.amazon.device.software.ota.override
adb shell pm disable-user --user 0 com.amazon.device.smarthome.ota
```

**Remove ~58 Amazon packages** (Alexa voice/UI, Drop In, ad ID, analytics, telemetry, Sidewalk radios, the stock launcher).
The list, with a comment per package, is [config/debloat.txt](config/debloat.txt); edit it to keep anything you want.
```powershell
scripts\debloat.ps1               # remove (pm uninstall -k --user 0; APKs stay in /system)
scripts\debloat.ps1 -Restore      # put everything back
scripts\debloat.ps1 -Restore -Only amazon.speech.sim
```
- Use uninstall-for-user, **not** `pm disable`. Disabled *persistent* apps get relaunched and crash-loop ("SpeechUI has stopped").
- Install a replacement launcher (Part 5) **before** removing `com.amazon.paladin`, or you'll have no home screen.
- A couple of persistent core apps (`amazon.speech.sim`, `davcservice`) came back at boot anyway; we renamed their APKs
  under `/system` (dm-verity is off on this build). That works but leads to the [System UI issue](#known-issues).
- Result: CPU during Peacock playback dropped from 279% to 153% of one core.

## 3. Make it fast

Fire OS installs sideloaded apps **uncompiled** (`interpret-only`), which made Spotify unusable. After every sideload:
```powershell
adb shell cmd package compile -m speed-profile -f com.spotify.music   # big apps
adb shell cmd package compile -m speed -f com.kitchenhome             # small apps
```
Also turn animations off:
```powershell
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
```
Turn off Spotify Canvas, and close scrcpy when you're not using it.

## 4. Streaming apps

The Echo is Android 7.1.2 (API 25), 32-bit ARM (`armeabi-v7a`), 1280×800. Install with `adb install`, then compile (Part 3).

| Service | How | Notes |
|---|---|---|
| Netflix | preinstalled Echo build | keep it; works with the DRM |
| YouTube | [SmartTube](https://github.com/yuliskov/SmartTube) (armeabi-v7a APK from GitHub) | no ads |
| Spotify | APKMirror `.apkm`: `adb install-multiple base.apk split_config.armeabi_v7a.apk split_config.en.apk split_config.tvdpi.apk` | sign-in opens Kitchen Home's browser |
| Peacock | **website** in Kitchen Home's built-in browser | ~540p; the Android apps are retired or 64-bit only |
| Hulu | website tile (the Fire tablet app needs an Appstore entitlement) | untested after sign-in |

Peacock needed tricks: Kitchen Home's browser reports desktop Chrome 131 and maps the Widevine `SW_SECURE_DECODE`
request to `SW_SECURE_CRYPTO`. Details are in the runbook (Kitchen Home 0.3/0.4).

## 5. Kitchen Home (the custom home screen)

A tiny Android app (`com.kitchenhome`) that is the HOME screen and shows a local HTML dashboard in a WebView.
Clock, weather (Open-Meteo, no key), calendar, room temps, 6 app tiles, Hue lights pop-up, kitchen timers that ring over
other apps, now playing controls, rotating photo background, optional screensaver, and a built-in browser.
Feature list and internals: [app/kitchen-home/README.md](app/kitchen-home/README.md).

**Build tools** (no Gradle, no Android Studio), unzipped into `tools/`:
- JDK 17 (we used Eclipse Temurin 17) → `tools/jdk/<jdk folder>/`
- Android command-line tools → `tools/android-sdk/cmdline-tools/latest/`, then
  `sdkmanager "build-tools;34.0.0" "platforms;android-34"` so you have `tools/android-sdk/build-tools/34.0.0` and `platforms/android-34`.

**Make it yours** before building:

| What | Where |
|---|---|
| Weather location | `app/kitchen-home/assets/app.js` (`lat`, `lon`, `place`, `tz`) and the placeholder in `index.html` |
| Room sensor addresses | `features.js` → `sensorAddrs` default (also editable on the Echo in ⚙ Settings) |
| Home Assistant address | `features.js` → `haUrl` default (also in ⚙ Settings) |
| Temperature logger address | `dashboard.js` → `loggerUrl` |

Everything else (Hue pairing, app tiles, calendars, HA token) is set on the Echo in ⚙ Settings and stored only there.

**Build, install, make it home:**
```powershell
scripts\build-kitchen-home.ps1 -Install     # creates a signing key in keystore/ the first time; keep it
adb shell cmd package set-home-activity com.kitchenhome/.MainActivity
adb shell pm grant com.kitchenhome android.permission.READ_EXTERNAL_STORAGE
adb shell pm grant com.kitchenhome android.permission.WRITE_EXTERNAL_STORAGE
adb shell pm grant com.kitchenhome android.permission.RECORD_AUDIO    # room loudness (0.9.0)
adb shell settings put secure enabled_notification_listeners com.kitchenhome/com.kitchenhome.MediaListener
```
- **Hue:** ⚙ Settings → Connect Hue bridge, then press the bridge's button.
- **Your photos:** copy them to `Pictures/KitchenHome` on the Echo (File Explorer → Echo Show 8 → Internal Storage).
- **Debug the dashboard:** `chrome://inspect` on the PC with the Echo on USB.
- **Room loudness (0.9.0).** `NoiseLogger` reads the mic and sends one row a second to desk-sense
  (`POST http://192.168.4.34:8768/remote`, every 10 s) as `kitchen-show8` or `office-show5`, in the Quake Node row
  layout with only the mic columns filled: `[epoch_s, null, null, 0, screen_on, null, null, mic_rms_db, mic_peak_db]`.
  dBFS, uncalibrated (quiet room: Show 8 about -60, Show 5 about -75). Audio is reduced to these two numbers on the
  Echo and never stored or sent. It holds the mic, so Alexa's wake word may not work; the mic-off button gives zeros.

## 6. Wi-Fi adb and screen mirroring

- **Mirror and control the Echo from the PC** (handy for typing passwords): [scrcpy](https://github.com/Genymobile/scrcpy) unzipped into `tools/`,
  then `scripts\echo-screen.ps1`. Ctrl+V pastes the PC clipboard; Alt+H is Home.
- **adb over Wi-Fi** (no cable):
  ```powershell
  adb shell setprop persist.adb.tcp.port 5555
  adb tcpip 5555
  scripts\echo-connect.ps1 -EchoIp <echo ip>
  ```
  ⚠ With the rooted boot image this is **unauthenticated root adb for anything on your LAN**. Only do it on a trusted network.
  Undo: `adb shell setprop persist.adb.tcp.port ""`, then `adb usb`. Reserve the Echo's IP in your router.

## 7. Room temperature sensors (Raspberry Pi)

Each Pi runs a tiny stdlib-only HTTP service, `http://<pi>:8765/reading` → JSON, and Kitchen Home shows one pill per room
on one line, to a tenth of a degree. Supported sensors:

| `SENSOR=` | Hardware |
|---|---|
| `sensehat` | Raspberry Pi Sense HAT |
| `dht22-iio` | AM2302/DHT22 via the kernel driver (recommended): run `pi/enable-dht-overlay.sh`, reboot |
| `dht22` | AM2302/DHT22 via a Python library |

AM2302 wiring we used: **+ → pin 1 (3.3 V), out → pin 7 (GPIO4), − → pin 6 (GND)**. Pins 1 and 7 are on the *inner* header row
(the odd pins); our first try on the outer row read nothing.

Install from the PC (needs SSH keys: `scripts\copy-ssh-key.ps1`):
```powershell
scp -r pi\kitchen-sensor pi@<pi>:~/
ssh pi@<pi> "bash ~/kitchen-sensor/install.sh 'Office' sensehat"
```
Calibrate in `/etc/kitchen-sensor.conf` (`OFFSET_C`, `CPU_K` for a HAT sitting on the Pi) or on the Echo with a `=+1.4` °F suffix.
A sensor already in **Home Assistant** works too: add `ha:<name>` in Settings plus a long-lived HA token.
All of this, including our Home Assistant OS quirks: [pi/README.md](pi/README.md).

## 8. Temperature history dashboard

`pi/temp-logger` runs on one Pi, polls every room (and outside, from Open-Meteo) every 5 minutes into SQLite,
and serves `:8766/history`. Tap the room temperatures on the Echo for 24 h / 7 day / 30 day charts.
```powershell
scp -r pi\temp-logger pi@<pi>:~/
ssh pi@<pi> "bash ~/temp-logger/install.sh"
```
Then edit `/etc/kitchen-logger/sources.json` (start from [sources.example.json](pi/temp-logger/sources.example.json)).
For a Home Assistant source, `scripts\set-logger-token.ps1` asks for the token (hidden) and writes it on the Pi only.

## 9. Calendar card

Shows today + the next 3 days from any number of calendars, merged, under the clock.
- **Google:** calendar settings → Integrate calendar → *Secret address in iCal format*.
- **Outlook / Microsoft 365:** Outlook on the web → Settings → Calendar → Shared calendars → Publish a calendar → ICS link.
- Paste each link on the Echo in ⚙ Settings → **Calendars** (scrcpy + Ctrl+V). Links stay on the Echo, never in the repo.
- **Work calendar only publishes free/busy?** The [phone calendar relay](pi/phone-calendar/README.md) uses an iPhone Shortcut
  to send your phone's events to a Pi, which serves them back as an iCal feed.

## 10. Quake Node (a spare phone as a quake sensor)

A small app (`com.quakenode`, `app/quake-node`) that turns a spare Android phone into a second earthquake sensor for
**desk-sense**, the Office Pi's Sense HAT seismograph (home-assistant-config repo, `desk-sense/`). We use an old
Galaxy S7 edge (Android 8).

- **What it does.** A foreground service (with a partial wake lock, so it keeps going with the screen off) reads the
  accelerometer as fast as the phone allows, measures the real rate over the first 3 s, then band-passes each axis to
  1-15 Hz like desk-sense. Every second it records `[epoch_s, peak_mg, rms_mg, samples, screen_on]` and posts it to
  `POST http://192.168.4.34:8768/remote` as `{"dev": "office-phone", "model": ..., "rows": [...]}` as soon as the
  second is complete (0.5.0: 300 ms after it ends, for its other-sensor values; it reaches desk-sense about 0.7 s after
  the second ends, as fast as the Pi's own sensor; 0.4.0 and earlier posted every 10 s). 0.6.0 also posts each
  quarter-second's peak as it ends (`"fast": [[start, peak_mg], ...]`, about 4 posts a second) for desk-sense's
  quarter-second alert; a quarter not sent within 1 s is dropped, never retried. Unsent rows are kept (up to an
  hour) and go with the next post, retried every 2 s. It starts on boot and after an update.
- **Other sensors (0.2.0).** Each row also carries `hpa, hpa_jump, mic_rms_db, mic_peak_db, lux, prox_cm, gyro_dps,
  batt_c` (null when a sensor is missing or the mic isn't allowed): mean pressure and the largest change within the
  second (door slams), mic loudness in dBFS (uncalibrated; computed on the phone from 100 ms buffers, audio is never
  stored or sent), light, proximity (S7 edge: 0 near, 8 far), the largest rotation rate in deg/s (handling or tilting),
  and battery temperature once a minute (rows where `epoch_s % 60 == 0`). desk-sense only uses the first columns, so
  these are logged for later. The app asks for the microphone on first open (or `adb shell pm grant com.quakenode
  android.permission.RECORD_AUDIO`).
- **How desk-sense uses it.** Since 0.6.0 the quick path: the Pi and the phone each at 4 mg or more in the same 1.5 s
  (Pi in 2 quarter-seconds, phone in 1) raise the alert about 1 s after the shaking reaches home; Kitchen Home 0.11.0
  long-polls desk-sense (`/alert?wait=25`), so the card is up within milliseconds and fills in as the seismic stations,
  LAX distance and USGS arrive (or says "Not an earthquake" and closes if the stations stayed still). The slower
  per-second path: the Sense HAT above
  its threshold for 3 s in a row (2 s for a sharp jolt) and the phone at 5 mg or more at the same time, with peaks within
  5x of each other (the desk-sense README has the numbers). A bump or someone moving one sensor can't raise the alert. If the phone has sent nothing for 60 s,
  the Sense HAT alerts alone.
- **Build and install** (from the 8gigapi, which has the build tools and the signing key):
  ```sh
  APP=quake-node scripts/build-kitchen-home.sh --install 192.168.4.38:5555
  ```
  Then open **Quake Node** once on the phone. It shows the sensor, sample rate, last second's peak and rows sent.
  The upload address and device name are the defaults in `NodeService.java` (there is no settings screen yet).
- **Placing the phone.** Flat, plugged in, somewhere nobody bumps it. On the S7 edge, a quiet spot measured a median
  of 1.8 mg per second (p99 3.1, max 4.0), so its alert threshold is 5 mg.
- **Wi-Fi adb on the phone.** `adb tcpip 5555` over USB, then `adb connect <ip>:5555`. It turns off when the phone
  restarts, so plug it into the PC and run `adb tcpip 5555` again after a reboot.
- **Cost.** Sampling at the full rate (about 400 Hz on the S7 edge, unbatched) keeps a CPU core busy in the sensor
  service and holds the phone awake: on the S7 it uses about half a core between the sensor HAL and `system_server`.
  Keep it on a charger. A lower rate with batching would be much cheaper; quake shaking only needs about 50-100 Hz.

## 11. Living Room TV (Google TV: lights, alerts, dashboard screensaver)

`app/living-room-tv` (`com.livingroomtv`, shows as **Home**) on the onn 4K Plus (Android 14) in the living room:

- **Home panel.** The **star button** on the remote (or the Home tile, or `POST http://<tv>:8771/home`) opens a panel
  on the right. Lights: each Hue room in `rooms` with its state, then On/Off, dimmer, brighter, Bright, Movie, Night
  and the room's saved Hue scenes, via the Hue bridge's local API (about 0.1 s, works without Home Assistant).
  Weather (Open-Meteo: now, high/low, the next days) and each room's temperature. **Dashboard**, at the top, shows the screensaver page full screen (any button closes it). Up/Down picks a row, Left/Right an
  action, OK runs it, Back or star closes.
- **Remote buttons.** `KeyService`, an accessibility service that only filters key presses: star closes any alert or
  notification card that is up, otherwise opens or closes the Home panel; Back closes a card while one is up and
  otherwise works as usual. Star is `KEYCODE_MACRO_1` (313; the settings cog is `KEYCODE_NOTIFICATION`, 83, and is left alone). Star only reaches the TV when Google TV's remote-button setup isn't using it for the receiver's input (Settings → Remotes & Accessories → Set up remote buttons → Input: none). Set `"home_key"` in config.json to use another keycode
  (`adb logcat -s LRTV.key` prints every press). Keys sent with `adb shell input keyevent` don't pass through
  accessibility filters, so test with a real press or a virtual device (`adb shell uinput -`).
- **Notifications.** A foreground service listens on port 8771: `POST /notify {"title", "message", "priority":
  "high"|"normal", "seconds"}` draws a card over whatever is playing (normal: bottom-right, 10 s; high: top-centre,
  amber edge, 30 s). Cards never take focus, so the remote keeps driving the app underneath. Home Assistant's
  `script.notify_tv` (home-assistant-config `packages/living_room_tv.yaml`) sends them.
- **Quake alerts.** The same service long-polls desk-sense's `/alert` like Kitchen Home, so the card appears within
  milliseconds of the Office Pi's alert and fills in with stations, LAX distance and USGS. Alerts older than 3 min when
  first seen, and withdrawn ones, aren't shown.
- **Screensaver.** `DashDream` is laid out like Kitchen Home on the Echo Show 8, minus the app tiles and media.
  Background: a living sky (`assets/sky.js`) whose colour follows the sun from dawn through golden hour to night,
  with the sun or moon on its arc, clouds by the current cloud cover, rain or snow falling, fog, lightning in
  thunderstorms and stars on clear nights; config `"background": "photos"` switches to Bing photos. Left: clock, the Office Pi's quote of the day, the calendar (config `"calendars"`, the same
  `[{name, url, color}]` private iCal links as Kitchen Home, parsed by `assets/ical.js`, a copy of Kitchen Home's
  parser), the lights. Right: weather with a 5-day strip and room temperatures, and a LAX south-runway panel from
  `lax-runways` and `lax-spotter`: today's 25L/25R takeoffs, heavies, go-arounds against the typical rate, east/west
  flow, a live card while a departure is rolling or climbing out, special aircraft (rare types, VIP, military), the
  latest takeoffs with airline logos, and today's top airlines. It drifts a little every minute. Alerts and
  notifications draw over it.
- **Screensaver, Home Assistant version** (config `"layout": "ha"`, `assets/ha.html`): the Home dashboard's
  LAX and climate as one animated screen over the same living sky. Header: clock, weather now and the next three
  days (high, low, chance of rain), home/away with sunrise/sunset on a sun arc, and the dashboard's badges. LAX south
  runways (most of the screen, refreshed every 6 s from `lax-runways`): the live departure (or the last one) with
  airline logo, destination, aircraft and distance and altitude/speed/climb gauges; a climb-out radar with the
  runways, the coast, live planes with trails and where recent departures were last seen; today's takeoffs as a ring
  split by airline; 25R/25L, heavies, go-arounds against typical, the last hour's takeoffs, international flights
  and longest trip; takeoffs per 5 minutes over the last hour; the latest departures; the hour's top destinations;
  and go-arounds per day over the last 60 days. In east flow the same panel shows 7L/7R landings instead (final
  approach radar, origins), and both when planes land and take off over the ocean. Right: climate, a big gauge per room (humidity, 24-hour range, 3-hour
  trend) over 24 hours of history from Home Assistant. `Native.ha(ids)` reads Home Assistant on the Java side and passes
  only states, units and a short list of safe attributes to the page (no GPS from `person.*`, no token).
- **Super min** (Home panel, Living room row): one lamp at 1% and the rest of the room off (config
  `"super_min_room"`, default `"Living room"`, and `"super_min_light"`, default `"Living Room 2"`).
- **Star button keeps working**: force-stopping the app makes Android drop KeyService from the enabled accessibility
  services, which silently turns off the star and Back buttons. With WRITE_SECURE_SETTINGS granted, HubService adds
  it back whenever it starts (config `"keep_keys": false` turns that off). Avoid `am force-stop com.livingroomtv`.
- **Rain screen** (`assets/rain.html`): while it's raining the screensaver (and DashActivity) switch to a rain
  page and switch back when it stops. "Raining" = the El Segundo gauge tipped in the last 30 minutes (rain-views'
  `data.json`, config `"rain_url"`), or Open-Meteo has rain falling now; checked every 2 minutes. Config
  `"rain_screen"`: `"auto"` (default), `"always"` (for testing) or `"off"`. The page: how hard it's raining (from the
  last 15 minutes) and rain by window (15 min to season); a 2-hour radar loop (RainViewer, free tier: zoom 7, past
  frames only) over Esri's dark gray canvas with range rings and GOES lightning from the last hour; this storm
  (total, start, duration, peak, rain per interval with a running total, rank among storms on record); the next 3
  hours in 15-minute steps (Open-Meteo) and the chance of rain over the next 12 (NWS); this season against last
  season on the same date.
- **Timing**: the screensaver starts after the system `screen_off_timeout` and the box sleeps at the secure
  `sleep_timeout`, both counted from the last button press. Here: 5 minutes idle, then 45 minutes of dashboard
  (`settings put system screen_off_timeout 300000`, `settings put secure sleep_timeout 3000000`).
- **Dashboard on demand**: `DashActivity` shows the same page as an ordinary full-screen app (any button except
  volume closes it), so Home Assistant can wake the TV into it: `am start -n com.livingroomtv/.DashActivity` over adb,
  or `POST /dash` on port 8771. (Apps can't start the real screensaver without root; `cmd dreams start-dreaming`
  needs root on Google TV 14.) It doesn't keep the screen on, so the screensaver takes over after the idle time.
  The home-assistant-config repo's `packages/living_room_tv.yaml` does this when someone gets home.
- **Room temperatures** (`Data.temps`, config `"sensors"`, Kitchen Home's format): `"192.168.4.34"` is a Pi serving
  `:8765/reading` (Office, Bedroom by default); `"ha:living_room=+1.4"` reads Home Assistant's
  `sensor.living_room_temperature`/`_humidity`, which needs `"ha_url"` and `"ha_token"` in the TV's config.json.
- **In Home Assistant too**: `app/living-room-tv/publish-ha.sh` (run on the HA host) copies `ha.html`, `rain.html`
  and `sky.js` to HA's `www/tv/`, so they open at `/local/tv/ha.html` and `/local/tv/rain.html` inside an iframe card.
  There, `native-web.js` stands in for the app's Native bridge: entity states and history come from the parent HA
  page (same origin, already signed in), LAX and rain from `/local/lax/state.json` and `/local/rain/data.json`, the
  weather from Open-Meteo at HA's home location. On the TV the app's bridge exists and the file does nothing. The
  home-assistant-config repo's **Screens** dashboard (`/home-screens`) has a tab for each.
- **Setup** (the app's private settings live only on the TV, never in this public repo; see
  `app/living-room-tv/config.example.json`):
  ```sh
  APP=living-room-tv ACTIVITY=.HomeActivity scripts/build-kitchen-home.sh --install <tv-ip>
  adb shell mkdir -p /sdcard/Android/data/com.livingroomtv/files
  adb push config.json /sdcard/Android/data/com.livingroomtv/files/config.json   # Hue host + key, lat/lon, rooms
  adb shell appops set com.livingroomtv SYSTEM_ALERT_WINDOW allow                    # draw over other apps
  adb shell settings put secure screensaver_components com.livingroomtv/.DashDream
  adb shell am broadcast -n com.livingroomtv/.BootReceiver                           # start the service now
  # star / Back buttons: add KeyService to the enabled accessibility services, keeping any that are already there
  adb shell settings put secure enabled_accessibility_services "$(adb shell settings get secure enabled_accessibility_services | tr -d '\r\n'):com.livingroomtv/com.livingroomtv.KeyService"
  adb shell settings put secure accessibility_enabled 1
  # lets the app put KeyService back if Android drops it (a force-stop turns accessibility services off)
  adb shell pm grant com.livingroomtv android.permission.WRITE_SECURE_SETTINGS
  ```
  Undo the screensaver with `adb shell settings delete secure screensaver_components` (back to Google's).
  `adb shell screencap -p /sdcard/s.png` captures the dashboard for checking it.

## Undo and recovery

- **Re-enable any Amazon package:** `scripts\debloat.ps1 -Restore` (or `-Only <pkg>`), and `adb shell pm enable <pkg>` for the OTA packages.
- **Boot loop after a package change:** boot TWRP (Volume Up), then `adb shell rm /data/system/users/0/package-restrictions.xml`.
  This resets *every* per-user install/enable state, including the OTA block, so re-block updates before Wi-Fi.
- **Back to the stock launcher:** `adb shell cmd package install-existing com.amazon.paladin`.
- **Brick / restore stock:** the XDA thread has `restore-stock-crown.zip` and the USBDL unbrick (Mute + Volume Down).
- In TWRP, wipe **only** system, data and cache. Never touch lk, preloader or tee.

## Known issues

- **"System UI has stopped"** can pop up after the deep debloat: Amazon's System UI waits for a speech service we removed.
  We're still working on it; restoring `amazon.speech.sim` makes it go away at the cost of the CPU savings.
- Peacock is capped around 540p (WebView only gets software-secure Widevine).
- Hulu playback hasn't been tested yet.

## Repo map

```
app/kitchen-home/      the home screen app (Java + HTML/JS/CSS), README with all features
app/quake-node/        Quake Node: a spare phone as a second quake sensor for desk-sense
app/living-room-tv/    Living Room TV: Hue light panel, on-screen notifications and quake alerts, dashboard screensaver
config/debloat.txt     packages removed in Part 2
docs/runbook.md        the full step-by-step log with everything we hit
docs/*-review.md       what we checked in the amonet and boot-root downloads before running them
docs/show5-checkers-notes.md   Echo Show 5 1st gen notes
pi/                    sensor service, temperature logger, phone calendar relay, Pi notes
scripts/               build, debloat, connect, mirror, DevTools helpers (PowerShell, Windows)
```

## Credits

- Unlock, TWRP and boot-root by **Rortiz2 (R0rt1z2)**: [XDA thread](https://xdaforums.com/t/unlock-root-twrp-unbrick-amazon-echo-show-8-1st-gen-2019-crown.4766687/),
  [amonet source](https://github.com/R0rt1z2/amonet/tree/mt8163-echo-show).
- [Derek Seaman's guide](https://www.derekseaman.com/2025/11/home-assistant-hacking-your-echo-show-5-and-8.html).
- [LineageOS 18.1 for crown](https://xdaforums.com/t/rom-unofficial-11-crown-lineageos-18-1-for-the-amazon-echo-show-8-2019.4766709/), [device tree](https://github.com/amazon-oss/android_device_amazon_crown).
- Weather from [Open-Meteo](https://open-meteo.com/); background photos from Bing's daily image.
