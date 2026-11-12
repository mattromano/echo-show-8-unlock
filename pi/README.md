# Room sensors (Raspberry Pis)

Each Pi runs `kitchen-sensor/sensor_server.py` as the `kitchen-sensor` systemd service.
It serves `http://<pi>:8765/reading` as JSON, and Kitchen Home polls it every minute
(the addresses are under Settings → Room sensors).
It also serves `http://<pi>:8765/health` with the CPU temperature, uptime, load, and disk use for `/` plus any disk under `/mnt` or `/media`. The logger's System section reads it.

| Pi | Address | Sensor | Room name | Notes |
|---|---|---|---|---|
| Pi 4 (`raspberrypi`, Raspberry Pi OS 11) | 192.168.4.34 | Sense HAT on ribbon cable | **Office** | HTS221 humidity chip doesn't respond on I2C (no 0x5f), so temp comes from the LPS25H pressure chip. Pressure is reported too. Config: `CPU_K=0`, `OFFSET_C=-2.1`. |
| Pi 3 B/B+ running **Home Assistant OS 4.11 / Core 0.112.4** | **192.168.4.37** (Wi-Fi, TheBearDen); 192.168.4.36 when on Ethernet | AM2302 module on GPIO4 (+ to pin 1 3.3 V, out to pin 7, − to pin 6) | **Living room** | Read by HA's `dht` platform (`sensor.living_room_temperature`, `sensor.living_room_humidity`). Kitchen Home reads it via the HA REST API (`ha:living_room` entry + long-lived token in Settings). |

| Bedroom Pi | not set up yet | ? | **Bedroom** | Planned: Raspberry Pi Imager with Wi-Fi + this PC's SSH key, then `install.sh` |

### Home Assistant Pi (192.168.4.37)

- **Admin SSH (host):** port 22222, root, **RSA key only**. Dropbear 2019.78 predates ed25519.
  Key: `~/.ssh/id_rsa_haos`, imported from `CONFIG/authorized_keys` on the `hassos-boot` partition. HAOS deletes the CONFIG folder after importing it.
  The login lands in the `ha >` console and needs a real terminal, so use the Terminal panel:
  `ssh -i C:\Users\mattr\.ssh\id_rsa_haos -o PubkeyAcceptedAlgorithms=+ssh-rsa -o HostkeyAlgorithms=+ssh-rsa -p 22222 root@192.168.4.37`, then type `login` for the host shell.
- **Wi-Fi:** `nmcli device wifi connect TheBearDen password '…'` (typed by the user). NetworkManager keeps it across reboots. Reserve .37 in the router.
- **Config:** `/mnt/data/supervisor/homeassistant/configuration.yaml`. The AM2302 entry was appended to the existing `sensor:` list (backup `configuration.yaml.bak`):
  ```yaml
    - platform: dht
      sensor: AM2302
      pin: 4
      name: Living room   # renamed from Kitchen
      monitored_conditions: [temperature, humidity]
  ```
  Check with `docker exec homeassistant python -m homeassistant --script check_config -c /config`, then `docker restart homeassistant`.
- **First readings:** 76.1 °F, 57.3 % (2026-11-04).
- **Calibration:** placed next to the Office Sense HAT and the AcuRite (both ~77 °F), the AM2302 read a steady 75.6 °F, so it's **1.4 °F low**.
  The fix is applied in Kitchen Home (`ha:living_room=+1.4`), not in Home Assistant, because 0.112's `dht` `temperature_offset` is unreliable with °F units.
  Home Assistant's own UI still shows the raw value. Humidity isn't calibrated (no reference).
- The old Home Assistant is "Unsupported/Unhealthy" because of its age, but it runs fine. The web UI takes several minutes after boot on the Pi 3.

## Install / update on a Pi

From the repo root on the PC (needs key-based SSH, see below):

```powershell
scp -r pi\kitchen-sensor pi@192.168.4.34:/home/pi/
ssh pi@192.168.4.34 "bash ~/kitchen-sensor/install.sh"
```

Then set the room in `/etc/kitchen-sensor.conf` and run `sudo systemctl restart kitchen-sensor`:

```
ROOM=Office
SENSOR=sensehat
CPU_K=0.35      # Sense HAT self-heating correction: room = raw - CPU_K * (cpu - raw)
OFFSET_C=0      # fine-tune against a real thermometer
```

**Sense HAT calibration:** this HAT is on a **ribbon cable away from the Pi**, so the CPU self-heating correction is off (`CPU_K=0`).
Calibrated 2026-11-04 against the AcuRite indoor display: raw 26.9 °C (80.4 °F) vs AcuRite 76.6 °F, giving `OFFSET_C=-2.1`, and the corrected reading is 76.6 °F.
(The first default, `CPU_K=0.35`, assumed the HAT sat on the Pi and wrongly showed ~69 °F.)
If you ever mount a HAT directly on a Pi, use `CPU_K` around 0.35 and recalibrate.
**Second check, same afternoon:** the HAT reported 79.0 °F (raw 28.2 °C, CPU 53 °C) while the AcuRite read 78.1 °F, up from 76.6.
The room itself warmed. A two-point fit gives only `CPU_K ≈ 0.13`, which is about 0.5 °F of CPU influence.
The ~0.9 °F gap matches the AcuRite sitting on the floor while the HAT is at desk height, so the calibration was **left as-is** on purpose.

## Gotchas

- Don't pipe text into the Pi from Windows PowerShell for config files: it adds a BOM. The server now tolerates it (`utf-8-sig`).
- Don't run `sed -i "s/\r$//"` inline through `ssh` from PowerShell: the backslash gets eaten and it strips every trailing **r**. The files in this repo are already LF.
- SSH key setup (the user types the password once):
  `type $env:USERPROFILE\.ssh\id_ed25519.pub | ssh pi@<ip> "mkdir -p ~/.ssh && cat >> ~/.ssh/authorized_keys && chmod 700 ~/.ssh && chmod 600 ~/.ssh/authorized_keys"`

## Temperature logger (Office Pi, port 8766)

`pi/temp-logger/temp_logger.py` runs as `kitchen-logger` on the Office Pi (192.168.4.34). Every 5 minutes it records each source in `/etc/kitchen-logger/sources.json` (Office, Living room via Home Assistant, Bedroom, Outside via Open-Meteo) into SQLite at `/var/lib/kitchen-logger/temps.db`.

- `GET :8766/history?hours=24`: per-room series, averaged into buckets so ranges up to 30+ days stay small. `GET :8766/latest`: the last reading per room.
- The Home Assistant token lives in `/etc/kitchen-logger/ha_token` (mode 600). Set it with `scripts\set-logger-token.ps1`. It is never committed.
- Per-room calibration: `offset_f` in sources.json (Living room +1.4 �F for now).
- **Spike filter:** the Living room DHT22 sometimes gives a bad reading. It can be half the real value, or a few °F or % off, such as 64 °F in a 75.5 °F room or 53% when it's really 60%.
  - Home Assistant keeps showing the bad value until its next good read, so one glitch often lasts **two** 5-minute samples. That's why the first filter, which only caught single-sample spikes, let some through.
  - The logger holds back any reading that jumps more than **3 °F or 5%** from the last stored reading.
  - As soon as a reading matches the last stored one again, the held readings are dropped.
  - If 3 held readings in a row agree with each other, the jump is real and they're all stored, about 15 minutes late.
  - Outside (Open-Meteo) isn't filtered, because its hourly steps are real.
- **Cleaning stored spikes:** `python3 ~/temp-logger/temp_logger.py --clean [--dry-run]` (with `KL_DB=/var/lib/kitchen-logger/temps.db`) removes spikes that were already stored, including two-sample ones.
  - 2026-11-05: removed 3 (backup `temps.db.bak-20261105-0801`).
  - 2026-11-06: removed 6 more (backup `temps.db.bak-20261106-*`).
- **Pressure** (added 2026-11-12): the Office Sense HAT's `pressure_hpa` is logged every 5 minutes into its own `pressure` table. `/history` returns it under `pressure` (hPa, `[ts, avg, min, max]`). The dashboards chart it in hPa and show inHg. The 3-hour trend counts as rising or falling at a change of at least 1 hPa, otherwise steady.
- **Dew point and damp air:** `GET :8766/comfort` is meant for Home Assistant alerts. A room's `humid_since` is the start of its current unbroken run above 60%; `humid_warning` turns true after 3 hours. Example:
  ```json
  {"ts": 1794524613, "humid_threshold": 60.0, "humid_warn_hours": 3.0, "any_humid_warning": true,
   "rooms": {"Bedroom": {"ts": 1794524608, "temp_f": 73.9, "humidity": 71.6, "dew_point_f": 64.1,
                         "humid": true, "humid_since": 1794345186, "humid_hours": 49.8, "humid_warning": true},
             "Outside": {"ts": 1794524608, "temp_f": 70.5, "humidity": 76.0, "dew_point_f": 62.6}},
   "pressure": {"Office": {"ts": 1794524608, "hpa": 1012.6, "inhg": 29.9, "change_3h_hpa": null, "trend": null}}}
  ```
  Outside gets a dew point only, with no damp-air fields. If a room's last reading is more than 45 minutes old, it gets `"stale": true` and never warns, so an offline sensor can't keep an alert going. An internet check that fails in the first 3 minutes after the Pi boots isn't logged as an outage. Office has no humidity yet: its HTS221 doesn't answer on I2C.
- **Today:** `GET :8766/summary` gives each room's high and low with their times, plus the average difference from Outside. The `warm_rate_f_per_h` value is the rise over the first 3 hours after sunrise; sunrise comes from Open-Meteo for the Outside location. `warmed_fastest` names the room with the highest rate.
- **System:** `GET :8766/system` gives each Pi's health and the internet outages.
  - Pi health: CPU temperature, uptime, load, and the root disk plus anything mounted under `/mnt` or `/media`. It comes from each sensor Pi's `:8765/health`. The Home Assistant Pi has no sensor service, so it only shows whether its API answers and its `sensor.memory_free`.
  - Warnings: a disk over 85% full, or a CPU over 75 °C.
  - Internet: checked every minute with a TCP connect to 1.1.1.1:443 and 8.8.8.8:53, and counted as down only if both fail. Outages go in the `outages` table. An outage still open when the logger restarts is closed at its last failed check.
- The phone page shows all of these: a Pressure toggle, a "too humid" band above 60%, dew points, a damp-air banner, a Today table and a System section. The Echo dashboard has Pressure, the humid band, and dew point with a damp-air warning in the legend. The Today and System sections are on the phone page only.
- Install/update: `scp -r pi/temp-logger pi@192.168.4.34:/home/pi/` then `ssh pi@192.168.4.34 'bash ~/temp-logger/install.sh'`.
- Kitchen Home's dashboard (`assets/dashboard.js`) opens when you tap the room temperatures; it offers 24 h / 7 day / 30 day ranges and three views:
  - **Lines:** the readings. At 7 d / 30 d they're lightly smoothed (4 h / 12 h) and still end on the current reading.
  - **Average:** a moving average over 2 h / 1 day / 3 days, for the trend only.
  - **High/Low:** one bar per room for each day (24 h: each 3 hours), from its lowest to its highest reading.
  - `/history` points are `[ts, temp, hum, temp_min, temp_max, hum_min, hum_max]` per bucket; the min/max make High/Low exact.
- Phone/browser version: `http://192.168.4.34:8766/` serves `pi/temp-logger/dashboard.html`. It has the same colours and toggles (Temperature/Humidity, 24 h/7 d/30 d, Lines/Average/High/Low, Outside), and you can touch the chart to read values (High/Low: that bar's low and high). Choices are remembered per browser. Add it to the phone's home screen.

## Quote of the day (Office Pi, port 8767)

`pi/daily-quote/daily_quote.py` runs as `daily-quote` on the Office Pi. Once a day it pulls your Kindle highlights from Readwise, the same account `~/pitools/Kindle_Highlight_Emailer.py` emails from.

- **One quote per day.** `GET :8767/quote` returns that day's highlight: `text`, `title`, `author`. Every Echo gets the same quote that day.
- **No repeats.** Highlights are shown in a fixed shuffled order, so none repeats until all have been shown.
- **What's left out:** highlights longer than 320 characters (`max_chars`), and book 10962843, as the email script did. Both can be changed in `/etc/daily-quote/config.json`. On 2026-11-05 that left 300 of 677 highlights.
  On 2026-11-06 *Race Marxism* (20614890) and *Why Social Justice Is Not Biblical Justice* (10962671) were also excluded, which leaves 287.
  The config file lists the excluded titles under `_excluded`. That list is only a note to yourself; the service ignores it.
- **Offline:** if Readwise can't be reached, it keeps serving from yesterday's list (`/var/lib/daily-quote/highlights.json`). `?refresh=1` forces a new download.
- **Token:** in `/etc/daily-quote/readwise_token` (mode 600), never committed. To change it, run `scripts\set-readwise-token.ps1` from the PC; `-UpdateEmailer` also swaps it in the email script.
- **Install/update:** `scp -r pi/daily-quote pi@192.168.4.34:/home/pi/`, then `ssh pi@192.168.4.34 'bash ~/daily-quote/install.sh'`.
- **On the Echos:** `assets/quote.js` shows it under the date, clipped. On the Show 5 it's two lines with no book line. Tap it for the full quote, the book and the author.
- **Security note (2026-11-05):** `github.com/mattromano/pitools` is **public**, and `Kindle_Highlight_Emailer.py` there has the Readwise token written into it. Make a new token at https://readwise.io/access_token, then run `scripts\set-readwise-token.ps1 -UpdateEmailer`. Better still, have the email script read the token file instead of keeping it in the code.

## Remote access (Tailscale on the Office Pi)

Tailscale (1.104.5, from its signed apt repo `pkgs.tailscale.com/stable/raspbian bullseye`, set up 2026-11-05) puts the Office Pi on a private network with your phone. Nothing is exposed to the internet and no router changes are needed.

- The Pi's Tailscale name is `office-pi`. The dashboard from anywhere is `http://office-pi:8766/`, or the Pi's `100.x.y.z` address from `tailscale ip -4`.
- **Phone:** install the Tailscale app, sign in with the same account, and keep it connected. If you want, turn on "VPN On Demand" (iOS) or "Always-on VPN" (Android).
- **Logged out (for example after the key expired):** run `sudo tailscale up --hostname=office-pi` on the Pi and open the link it prints. To stop it expiring every 180 days, disable key expiry for `office-pi` in the Tailscale admin console.
