#!/usr/bin/env python3
"""
Kitchen Home room sensor: serves this Pi's temperature (and humidity/pressure when available)
as JSON on the LAN so the Echo's home screen can show it.

  GET http://<pi>:8765/reading  ->  {"room": "...", "temp_c": 21.4, "temp_f": 70.5, ...}
  GET http://<pi>:8765/health   ->  {"cpu_c", "uptime_s", "load": [1m, 5m, 15m], "disks": [{"path", "used_pct", "free_gb"}]}

Config comes from /etc/kitchen-sensor.conf (KEY=VALUE lines) or the environment:
  ROOM      display name, e.g. "Office"
  SENSOR    sensehat | dht22 (Python libs) | dht22-iio (kernel driver: dtoverlay=dht11,gpiopin=4)
  DHT_PIN   GPIO (BCM) number for the AM2302/DHT22 data pin (default 4)
  CPU_K     Sense HAT self-heating correction: room = t - CPU_K * (cpu - t)   (default 0.35)
  OFFSET_C  extra calibration offset in degrees C (default 0)
  PORT      HTTP port (default 8765)
Only the Python standard library is needed, plus the sensor's own library.
"""
import json
import math
import os
import statistics
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


def load_config():
    cfg = {}
    try:
        with open('/etc/kitchen-sensor.conf', encoding='utf-8-sig') as f:  # tolerate a BOM
            for line in f:
                line = line.strip()
                if line and not line.startswith('#') and '=' in line:
                    k, v = line.split('=', 1)
                    cfg[k.strip()] = v.strip().strip('"')
    except FileNotFoundError:
        pass
    for k in ('ROOM', 'SENSOR', 'DHT_PIN', 'CPU_K', 'OFFSET_C', 'PORT'):
        if k in os.environ:
            cfg[k] = os.environ[k]
    return cfg


CFG = load_config()
ROOM = CFG.get('ROOM', os.uname().nodename)
SENSOR = CFG.get('SENSOR', 'sensehat').lower()
CPU_K = float(CFG.get('CPU_K', '0.35'))
OFFSET_C = float(CFG.get('OFFSET_C', '0'))
PORT = int(CFG.get('PORT', '8765'))
SAMPLE_EVERY = 15  # seconds
WINDOW = 8  # median over the last N samples (2 minutes)


def cpu_temp():
    with open('/sys/class/thermal/thermal_zone0/temp') as f:
        return int(f.read()) / 1000.0


def rh_at(rh, t_meas_c, t_room_c):
    """Relative humidity measured at t_meas_c (a sensor warmed by the Pi), re-expressed at the room
    temperature t_room_c: same dew point, so same water vapour, at the cooler air (Magnus formula)."""
    def es(t):
        return 6.112 * math.exp(17.62 * t / (243.12 + t))
    return max(0.0, min(100.0, rh * es(t_meas_c) / es(t_room_c)))


def health():
    """CPU temperature, uptime, load and disk use of this Pi: the root disk plus any disk mounted under
    /mnt or /media (e.g. 8gigapi's /mnt/usb1 HDD)."""
    out = {'host': os.uname().nodename}
    try:
        out['cpu_c'] = round(cpu_temp(), 1)
    except OSError:
        pass
    with open('/proc/uptime') as f:
        out['uptime_s'] = int(float(f.read().split()[0]))
    out['load'] = [round(v, 2) for v in os.getloadavg()]
    paths = ['/']
    with open('/proc/mounts') as f:
        for line in f:
            dev, mnt = line.split()[:2]
            if dev.startswith('/dev/') and mnt.startswith(('/mnt/', '/media/')):
                paths.append(mnt)
    out['disks'] = []
    for p in paths:
        st = os.statvfs(p)
        total = st.f_blocks * st.f_frsize
        free = st.f_bavail * st.f_frsize
        used = total - st.f_bfree * st.f_frsize
        out['disks'].append({'path': p, 'size_gb': round(total / 1e9, 1), 'free_gb': round(free / 1e9, 1),
                             'used_pct': round(100.0 * used / max(1, used + free), 1)})
    return out


class SenseHatReader:
    def __init__(self):
        from sense_hat import SenseHat
        self.s = SenseHat()
        self.has_humidity = True
        try:
            self.s.get_humidity()
        except OSError:
            self.has_humidity = False  # HTS221 missing/dead; pressure chip still gives temperature

    def read(self):
        raw = self.s.get_temperature_from_pressure()
        if raw == 0:  # first read after init is often 0
            time.sleep(0.5)
            raw = self.s.get_temperature_from_pressure()
        if raw == 0 and self.s.get_pressure() == 0:
            # 2026-12-13: a hung I2C bus makes the LPS25H read 0 C / 0 hPa; the CPU correction then gave 28-106 F
            raise RuntimeError("Sense HAT pressure chip reads 0 (I2C bus hung? power-cycle the Pi)")
        cpu = cpu_temp()
        out = {
            'raw_c': round(raw, 2),
            'cpu_c': round(cpu, 1),
            'temp_c': raw - CPU_K * (cpu - raw) + OFFSET_C,
            'pressure_hpa': round(self.s.get_pressure(), 1),
        }
        if self.has_humidity:
            # The HTS221 sits on the warm HAT, so its RH is for air at its own temperature. Re-express it
            # at the corrected room temperature (same dew point). On the Office HAT the chip doesn't answer
            # on I2C (no 0x5f), so this path is currently unused there.
            try:
                t_h = self.s.get_temperature_from_humidity()
                out['humidity_raw'] = round(self.s.get_humidity(), 1)
                out['humidity'] = round(rh_at(out['humidity_raw'], t_h, out['temp_c']), 1)
            except OSError:
                pass
        return out


class IioDhtReader:
    """AM2302/DHT22 via the kernel driver (config.txt: dtoverlay=dht11,gpiopin=4), no Python libs needed."""
    def __init__(self):
        import glob
        devs = [d for d in glob.glob('/sys/bus/iio/devices/iio:device*')
                if os.path.exists(os.path.join(d, 'in_temp_input'))]
        if not devs:
            raise RuntimeError('no iio DHT device (add dtoverlay=dht11,gpiopin=4 and reboot)')
        self.dev = devs[0]

    def _read(self, name):
        with open(os.path.join(self.dev, name)) as f:
            return int(f.read().strip()) / 1000.0

    def read(self):
        for _ in range(6):  # the driver often returns EIO/timeouts; retry
            try:
                t = self._read('in_temp_input')
                h = self._read('in_humidityrelative_input')
                if -40 < t < 80 and 0 <= h <= 100:
                    return {'raw_c': round(t, 2), 'temp_c': t + OFFSET_C, 'humidity': round(h, 1)}
            except OSError:
                pass
            time.sleep(2.5)
        raise RuntimeError('DHT22 (iio) read failed')


class DhtReader:
    def __init__(self):
        pin = int(CFG.get('DHT_PIN', '4'))
        try:
            import adafruit_dht
            import board
            self.dev = adafruit_dht.DHT22(getattr(board, 'D%d' % pin), use_pulseio=False)
            self.mode = 'circuitpython'
        except ImportError:
            import Adafruit_DHT
            self.dev = Adafruit_DHT
            self.pin = pin
            self.mode = 'legacy'

    def read(self):
        for _ in range(5):  # DHT22 reads fail often; retry
            try:
                if self.mode == 'circuitpython':
                    t, h = self.dev.temperature, self.dev.humidity
                else:
                    h, t = self.dev.read_retry(self.dev.DHT22, self.pin, retries=3)
                if t is not None and h is not None:
                    return {'raw_c': round(t, 2), 'temp_c': t + OFFSET_C, 'humidity': round(h, 1)}
            except RuntimeError:
                pass
            time.sleep(2.5)
        raise RuntimeError('DHT22 read failed')


RETRY_INIT = 300  # seconds between looking for a sensor that isn't there


def open_reader():
    if SENSOR == 'sensehat':
        return SenseHatReader()
    if SENSOR in ('dht22-iio', 'iio'):
        return IioDhtReader()
    return DhtReader()


history = []
latest = {'room': ROOM, 'sensor': SENSOR, 'ok': False, 'error': 'warming up'}
lock = threading.Lock()


def sampler():
    global latest
    reader = None
    while True:
        # No sensor (e.g. the Office Pi's Sense HAT, gone since 2026-12-14): keep serving /health and "ok": false, and
        # look again every few minutes. Exiting instead made systemd restart this ~58,000 times in a week.
        if reader is None:
            try:
                reader = open_reader()
            except Exception as e:
                with lock:
                    latest = dict(latest, ok=False, error='no sensor: %s' % e)
                time.sleep(RETRY_INIT)
                continue
        try:
            r = reader.read()
            history.append(r['temp_c'])
            del history[:-WINDOW]
            t = statistics.median(history)
            snap = dict(r)
            snap.update({
                'room': ROOM, 'sensor': SENSOR, 'ok': True,
                'temp_c': round(t, 1), 'temp_f': round(t * 9 / 5 + 32, 1),
                'updated': int(time.time()),
            })
            with lock:
                latest = snap
        except Exception as e:  # keep serving the last good value
            with lock:
                # stale for over 10 min -> unavailable in HA instead of a frozen value
                latest = dict(latest, ok=bool(history) and time.time() - latest.get("updated", 0) < 600, error=str(e))
        time.sleep(SAMPLE_EVERY)


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        path = self.path.split('?')[0]
        if path == '/health':
            try:
                body = json.dumps(health()).encode()
            except Exception as e:
                self.send_error(500, str(e))
                return
        elif path in ('/', '/reading'):
            with lock:
                body = json.dumps(latest).encode()
        else:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Access-Control-Allow-Origin', '*')
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


if __name__ == '__main__':
    threading.Thread(target=sampler, daemon=True).start()
    ThreadingHTTPServer(('0.0.0.0', PORT), Handler).serve_forever()
