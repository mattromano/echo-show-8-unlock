#!/usr/bin/env python3
"""
Kitchen Home temperature logger. Runs on the always-on Office Pi.

Every 5 minutes it reads each room sensor (the Pis' sensor_server.py, Home Assistant entities)
plus the outdoor temperature from Open-Meteo, and stores them in SQLite.
It serves the history for the Echo's dashboard:

  GET http://<pi>:8766/history?hours=24     -> {"series": {"Office": [[ts, temp_f, humidity|null], ...], ...}}
  GET http://<pi>:8766/latest               -> last reading per room
  GET http://<pi>:8766/comfort              -> per-room dew point, humidity and how long it's been above 60%,
                                               plus barometric pressure with its 3-hour trend (for Home Assistant)
  GET http://<pi>:8766/summary              -> today's high/low per room, difference from Outside, sunrise warm-up
  GET http://<pi>:8766/system               -> Pi health (CPU temp, disks, uptime, load) and internet outages
  GET http://<pi>:8766/                     -> phone/browser dashboard (dashboard.html)

Config: /etc/kitchen-logger/sources.json (see sources.example.json). Home Assistant token: /etc/kitchen-logger/ha_token
Only the Python standard library is used.
"""
import datetime
import json
import math
import os
import socket
import sqlite3
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

CONF_DIR = '/etc/kitchen-logger'
DB_PATH = os.environ.get('KL_DB', '/var/lib/kitchen-logger/temps.db')
PORT = int(os.environ.get('KL_PORT', '8766'))
EVERY = int(os.environ.get('KL_EVERY', '300'))


def load_sources():
    with open(os.path.join(CONF_DIR, 'sources.json'), encoding='utf-8-sig') as f:
        return json.load(f)


def ha_token():
    try:
        with open(os.path.join(CONF_DIR, 'ha_token'), encoding='utf-8-sig') as f:
            return f.read().strip()
    except FileNotFoundError:
        return ''


def get_json(url, headers=None, timeout=10):
    req = urllib.request.Request(url, headers=headers or {})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode())


def read_source(src):
    """Returns (temp_f, humidity or None, pressure_hpa or None)."""
    kind = src['type']
    if kind == 'pi':
        r = get_json(src['url'])
        if not r.get('ok'):
            raise RuntimeError(r.get('error', 'sensor not ok'))
        return r['temp_f'], r.get('humidity'), r.get('pressure_hpa')
    if kind == 'ha':
        hdr = {'Authorization': 'Bearer ' + ha_token()}
        t = get_json('%s/api/states/sensor.%s_temperature' % (src['url'], src['entity']), hdr)
        tf = float(t['state'])
        if (t['attributes'].get('unit_of_measurement') or '').endswith('C'):
            tf = tf * 9 / 5 + 32
        h = None
        try:
            hs = get_json('%s/api/states/sensor.%s_humidity' % (src['url'], src['entity']), hdr)
            h = float(hs['state'])
        except Exception:
            pass
        return tf, h, None
    if kind == 'open-meteo':
        r = get_json('https://api.open-meteo.com/v1/forecast?latitude=%s&longitude=%s'
                     '&current=temperature_2m,relative_humidity_2m&temperature_unit=fahrenheit'
                     % (src['lat'], src['lon']))
        return r['current']['temperature_2m'], r['current'].get('relative_humidity_2m'), None
    raise ValueError('unknown source type ' + kind)


def db():
    os.makedirs(os.path.dirname(DB_PATH), exist_ok=True)
    con = sqlite3.connect(DB_PATH, timeout=10)
    con.execute('CREATE TABLE IF NOT EXISTS readings (ts INTEGER, room TEXT, temp_f REAL, humidity REAL)')
    con.execute('CREATE INDEX IF NOT EXISTS idx_readings_ts ON readings (ts)')
    # Pressure lives in its own table so the readings rows (and the spike filter) stay (temp, humidity).
    con.execute('CREATE TABLE IF NOT EXISTS pressure (ts INTEGER, room TEXT, hpa REAL)')
    con.execute('CREATE INDEX IF NOT EXISTS idx_pressure_ts ON pressure (ts)')
    # Internet outages, one row each. last_down is the last failed check: if the logger stops mid-outage,
    # that becomes the end, so a Pi reboot isn't logged as a long outage.
    con.execute('CREATE TABLE IF NOT EXISTS outages (start INTEGER, last_down INTEGER, end INTEGER)')
    return con


# Spike filter. DHT22/AM2302 sensors (the Living room one via Home Assistant) now and then return a
# corrupted reading (half the real value, or a few degrees / percent off). Home Assistant keeps showing
# that bad value until the next good read, so one glitch often lasts two of our 5-minute samples.
# A reading that jumps more than these limits from the room's last stored reading (taken within
# SPIKE_WINDOW) is held back. As soon as a reading agrees with the last stored one again, the held
# readings are dropped as a glitch. Only when SPIKE_CONFIRM held readings in a row agree with each other
# is the jump treated as a real change and stored (about 15 minutes late).
SPIKE_TEMP_F = 3.0
SPIKE_HUM = 5.0
SPIKE_CONFIRM = 3
SPIKE_WINDOW = 45 * 60
held = {}  # room -> [(ts, temp_f, humidity), ...] waiting for confirmation


def jumps(a, b):
    """True if reading b (temp_f, humidity) is implausibly far from reading a."""
    if abs(b[0] - a[0]) > SPIKE_TEMP_F:
        return True
    return a[1] is not None and b[1] is not None and abs(b[1] - a[1]) > SPIKE_HUM


def last_stored(con, room, now):
    r = con.execute('SELECT ts, temp_f, humidity FROM readings WHERE room = ? AND ts >= ? ORDER BY ts DESC LIMIT 1',
                    (room, now - SPIKE_WINDOW)).fetchone()
    return None if r is None else (r[1], r[2])


def accept(con, room, now, reading):
    """Applies the spike filter. Returns the rows to store for this room."""
    prev = last_stored(con, room, now)
    pending = held.get(room, [])
    if prev is None or not jumps(prev, reading):
        if pending:
            print('%s: dropped %d glitch reading(s) %s' % (
                room, len(pending), ', '.join('%.1f F / %s%%' % p[1:] for p in pending)), flush=True)
        held.pop(room, None)
        return [(now, room) + reading]
    # Keep only the held readings that agree with this one; a run that keeps changing isn't settled yet.
    pending = [p for p in pending if not jumps(p[1:], reading)] + [(now,) + reading]
    if len(pending) >= SPIKE_CONFIRM:
        held.pop(room, None)
        print('%s: jump to %.1f F / %s%% confirmed by %d readings, storing it'
              % (room, reading[0], reading[1], len(pending)), flush=True)
        return [(p[0], room) + p[1:] for p in pending]
    held[room] = pending
    print('%s: holding suspicious reading %.1f F / %s%% (last %.1f F / %s%%)'
          % (room, reading[0], reading[1], prev[0], prev[1]), flush=True)
    return []


def clean_history(dry_run=False):
    """Deletes stored glitches: a run of 1 to SPIKE_CONFIRM-1 readings that all jump away from the
    reading before them, when the reading after the run agrees with the one before (same room, all
    within SPIKE_WINDOW)."""
    con = db()
    bad = []
    weather = {s['room'] for s in load_sources() if s['type'] == 'open-meteo'}
    for (room,) in con.execute('SELECT DISTINCT room FROM readings').fetchall():
        if room in weather:
            continue
        rows = con.execute('SELECT rowid, ts, temp_f, humidity FROM readings WHERE room = ? ORDER BY ts',
                           (room,)).fetchall()
        i = 0
        while i < len(rows) - 2:
            p = rows[i]
            run = 0
            for k in range(1, SPIKE_CONFIRM):
                if i + k + 1 >= len(rows) or not jumps(p[2:], rows[i + k][2:]):
                    break
                n = rows[i + k + 1]
                if n[1] - p[1] <= SPIKE_WINDOW and not jumps(p[2:], n[2:]):
                    run = k
                    break
            for c in rows[i + 1:i + 1 + run]:
                bad.append(c[0])
                print('%s %s: %.1f F / %s%% (around it %.1f F / %s%%)' % (
                    room, time.strftime('%m-%d %H:%M', time.localtime(c[1])), c[2], c[3], p[2], p[3]), flush=True)
            i += run + 1
    if bad and not dry_run:
        con.executemany('DELETE FROM readings WHERE rowid = ?', [(b,) for b in bad])
        con.commit()
    con.close()
    print('%s %d spike(s)' % ('found' if dry_run else 'deleted', len(bad)), flush=True)


def log_once():
    now = int(time.time())
    rows, prs = [], []
    con = db()
    for src in load_sources():
        try:
            tf, h, hpa = read_source(src)
            if hpa:
                prs.append((now, src['room'], round(float(hpa), 1)))
            tf += float(src.get('offset_f', 0))
            reading = (round(tf, 2), None if h is None else round(float(h), 1))
            if src['type'] == 'open-meteo':  # weather data, not a sensor: real hourly steps, no glitches
                rows.append((now, src['room']) + reading)
            else:
                rows += accept(con, src['room'], now, reading)
        except Exception as e:
            print('read failed for %s: %s' % (src.get('room'), e), flush=True)
    con.close()
    if rows or prs:
        con = db()
        con.executemany('INSERT INTO readings VALUES (?, ?, ?, ?)', rows)
        con.executemany('INSERT INTO pressure VALUES (?, ?, ?)', prs)
        con.commit()
        con.close()


def logger_loop():
    while True:
        start = time.time()
        try:
            log_once()
        except Exception as e:
            print('log cycle failed:', e, flush=True)
        time.sleep(max(5, EVERY - (time.time() - start)))


def history(hours):
    """Readings for the last `hours`, averaged into buckets so long ranges stay small (<= ~300 points/room).
    Each point is [ts, temp, hum, temp_min, temp_max, hum_min, hum_max]; the min/max feed the High/Low chart."""
    since = int(time.time()) - int(hours * 3600)
    bucket = max(EVERY, int(hours * 3600 / 300) // EVERY * EVERY)
    con = db()
    cur = con.execute(
        'SELECT room, (ts / ?) * ? AS b, AVG(temp_f), AVG(humidity), MIN(temp_f), MAX(temp_f), MIN(humidity), MAX(humidity) '
        'FROM readings WHERE ts >= ? GROUP BY room, b ORDER BY b', (bucket, bucket, since))
    r1 = lambda v: None if v is None else round(v, 1)
    series = {}
    for room, b, t, h, tlo, thi, hlo, hhi in cur:
        series.setdefault(room, []).append([b, round(t, 2), r1(h), round(tlo, 2), round(thi, 2), r1(hlo), r1(hhi)])
    # Barometric pressure (hPa) in the same buckets: {room: [[ts, avg, min, max], ...]}
    pressure = {}
    for room, b, p, plo, phi in con.execute(
            'SELECT room, (ts / ?) * ? AS b, AVG(hpa), MIN(hpa), MAX(hpa) FROM pressure WHERE ts >= ? '
            'GROUP BY room, b ORDER BY b', (bucket, bucket, since)):
        pressure.setdefault(room, []).append([b, round(p, 1), round(plo, 1), round(phi, 1)])
    con.close()
    return {'hours': hours, 'bucket_s': bucket, 'series': series, 'pressure': pressure}


def latest():
    con = db()
    cur = con.execute('SELECT room, ts, temp_f, humidity FROM readings r WHERE ts = '
                      '(SELECT MAX(ts) FROM readings WHERE room = r.room)')
    out = {room: {'ts': ts, 'temp_f': t, 'humidity': h} for room, ts, t, h in cur}
    con.close()
    return out


# ------------------------------------------------------------ comfort: dew point, damp air, pressure
HUMID_RH = 60.0          # indoors above this, mould and dust mites thrive
HUMID_WARN_S = 3 * 3600  # warn once a room has stayed above HUMID_RH this long
HPA_TO_INHG = 0.0295300
TREND_HPA = 1.0          # 3-hour change that counts as rising/falling; smaller is steady
STALE_S = 45 * 60        # a room whose last reading is older than this is "stale" and never warns


def dew_point_f(temp_f, rh):
    """Dew point in °F (Magnus formula, Sonntag constants)."""
    if rh is None or rh <= 0:
        return None
    t = (temp_f - 32) * 5 / 9
    g = math.log(rh / 100.0) + 17.62 * t / (243.12 + t)
    return round((243.12 * g / (17.62 - g)) * 9 / 5 + 32, 1)


def weather_rooms():
    try:
        return {s['room'] for s in load_sources() if s['type'] == 'open-meteo'}
    except Exception:
        return {'Outside'}


def humid_since(con, room, now):
    """Start of the current unbroken run of readings above HUMID_RH (gaps under 45 min), or None."""
    rows = con.execute('SELECT ts, humidity FROM readings WHERE room = ? AND ts >= ? ORDER BY ts DESC',
                       (room, now - 14 * 86400)).fetchall()
    since = None
    for ts, h in rows:
        if h is None or h <= HUMID_RH or (since is not None and since - ts > 45 * 60):
            break
        since = ts
    return since


def pressure_info(con):
    out = {}
    for room, ts, hpa in con.execute('SELECT room, ts, hpa FROM pressure p WHERE ts = '
                                     '(SELECT MAX(ts) FROM pressure WHERE room = p.room)').fetchall():
        then = ts - 3 * 3600
        old = con.execute('SELECT hpa FROM pressure WHERE room = ? AND ts BETWEEN ? AND ? ORDER BY ABS(ts - ?) LIMIT 1',
                          (room, then - 1800, then + 1800, then)).fetchone()
        change = None if old is None else round(hpa - old[0], 1)
        trend = None if change is None else 'rising' if change >= TREND_HPA else 'falling' if change <= -TREND_HPA else 'steady'
        out[room] = {'ts': ts, 'hpa': hpa, 'inhg': round(hpa * HPA_TO_INHG, 2), 'change_3h_hpa': change, 'trend': trend}
    return out


def comfort():
    now = int(time.time())
    weather = weather_rooms()
    con = db()
    rooms = {}
    for room, ts, t, h in con.execute('SELECT room, ts, temp_f, humidity FROM readings r WHERE ts = '
                                      '(SELECT MAX(ts) FROM readings WHERE room = r.room)').fetchall():
        if h is None:
            continue
        r = {'ts': ts, 'temp_f': round(t, 1), 'humidity': h, 'dew_point_f': dew_point_f(t, h)}
        if now - ts > STALE_S:
            # The sensor stopped reporting: don't keep a damp-air warning alive on an old reading.
            r.update({'stale': True, 'humid': None, 'humid_since': None, 'humid_hours': None, 'humid_warning': False})
        elif room not in weather:
            since = humid_since(con, room, now)
            r.update({'humid': h > HUMID_RH, 'humid_since': since,
                      'humid_hours': None if since is None else round((now - since) / 3600, 1),
                      'humid_warning': since is not None and now - since >= HUMID_WARN_S})
        rooms[room] = r
    pressure = pressure_info(con)
    con.close()
    return {'ts': now, 'humid_threshold': HUMID_RH, 'humid_warn_hours': HUMID_WARN_S / 3600,
            'any_humid_warning': any(r.get('humid_warning') for r in rooms.values()),
            'rooms': rooms, 'pressure': pressure}


# ------------------------------------------------------------ today's summary
_sun = {}
WARM_WINDOW = 3 * 3600  # "warmed fastest": temperature rise over the first 3 hours after sunrise


def sunrise_today():
    """Today's sunrise (epoch s) from Open-Meteo at the Outside source's location, cached per day."""
    day = datetime.date.today().isoformat()
    if _sun.get('day') == day:
        return _sun.get('ts')
    try:
        src = next(s for s in load_sources() if s['type'] == 'open-meteo')
        r = get_json('https://api.open-meteo.com/v1/forecast?latitude=%s&longitude=%s&daily=sunrise'
                     '&timezone=auto&forecast_days=1' % (src['lat'], src['lon']))
        ts = int(time.mktime(time.strptime(r['daily']['sunrise'][0], '%Y-%m-%dT%H:%M')))  # local time, like the Pi
        _sun.update(day=day, ts=ts)
        return ts
    except Exception as e:
        print('sunrise lookup failed:', e, flush=True)
        return None


def summary():
    now = int(time.time())
    day = datetime.datetime.now().replace(hour=0, minute=0, second=0, microsecond=0)
    weather = weather_rooms()
    con = db()
    rows = con.execute('SELECT ts, room, temp_f FROM readings WHERE ts >= ? ORDER BY ts', (int(day.timestamp()),)).fetchall()
    con.close()
    by_room, outside = {}, {}
    for ts, room, t in rows:
        by_room.setdefault(room, []).append((ts, t))
        if room in weather:
            outside[ts] = t  # every source is read in the same cycle, so timestamps line up
    rise = sunrise_today()
    rooms = {}
    for room, pts in by_room.items():
        hi = max(pts, key=lambda p: p[1])
        lo = min(pts, key=lambda p: p[1])
        r = {'high_f': round(hi[1], 1), 'high_at': hi[0], 'low_f': round(lo[1], 1), 'low_at': lo[0]}
        if room not in weather:
            diffs = [t - outside[ts] for ts, t in pts if ts in outside]
            r['vs_outside_f'] = round(sum(diffs) / len(diffs), 1) if diffs else None
            if rise and now - rise >= 3600:
                end = min(rise + WARM_WINDOW, now)
                a = min(pts, key=lambda p: abs(p[0] - rise))
                b = min(pts, key=lambda p: abs(p[0] - end))
                if abs(a[0] - rise) < 1800 and abs(b[0] - end) < 1800 and b[0] > a[0]:
                    r['warm_rate_f_per_h'] = round((b[1] - a[1]) / ((b[0] - a[0]) / 3600), 2)
        rooms[room] = r
    rates = {n: r['warm_rate_f_per_h'] for n, r in rooms.items() if r.get('warm_rate_f_per_h') is not None}
    return {'day': day.date().isoformat(), 'sunrise': rise, 'warm_window_s': WARM_WINDOW,
            'warmed_fastest': max(rates, key=rates.get) if rates else None, 'rooms': rooms}


# ------------------------------------------------------------ Pi health and internet outages
DISK_WARN_PCT = 85
CPU_WARN_C = 75
NET_EVERY = 60
NET_TARGETS = [('1.1.1.1', 443), ('8.8.8.8', 53)]
net_state = {'up': None, 'checked': None}


def uptime_s():
    try:
        with open('/proc/uptime') as f:
            return float(f.read().split()[0])
    except OSError:
        return 1e9  # not Linux (tests): never "booting"


def internet_up():
    for host, port in NET_TARGETS:
        try:
            socket.create_connection((host, port), timeout=3).close()
            return True
        except OSError:
            pass
    return False  # down only when every target fails


def net_loop():
    db().close()  # creates the tables
    con = sqlite3.connect(DB_PATH, timeout=10)
    # An outage left open by a restart ends at its last failed check.
    con.execute('UPDATE outages SET end = last_down WHERE end IS NULL')
    con.commit()
    while True:
        now = int(time.time())
        try:
            up = internet_up()
            net_state.update(up=up, checked=now)
            row = con.execute('SELECT rowid FROM outages WHERE end IS NULL').fetchone()
            booting = uptime_s() < 180  # Wi-Fi may still be connecting: don't log the Pi's own boot as an outage
            if not up and not row and booting:
                pass
            elif not up and not row:
                con.execute('INSERT INTO outages VALUES (?, ?, NULL)', (now, now))
                print('internet down', flush=True)
            elif not up:
                con.execute('UPDATE outages SET last_down = ? WHERE rowid = ?', (now, row[0]))
            elif row:
                con.execute('UPDATE outages SET end = ? WHERE rowid = ?', (now, row[0]))
                print('internet back', flush=True)
            con.commit()
        except Exception as e:
            print('net check failed:', e, flush=True)
        time.sleep(NET_EVERY)


def pi_health():
    """Each Pi's /health (served next to /reading by its sensor service). The Home Assistant Pi has no
    sensor service, so it only shows whether its API answers and the free memory it reports itself."""
    out = []
    for src in load_sources():
        if src['type'] == 'pi':
            url = src['url'].rsplit('/', 1)[0] + '/health'
            item = {'name': src['room'] + ' Pi'}
            try:
                item.update(get_json(url, timeout=4))
                item['ok'] = True
            except Exception as e:
                item.update(ok=False, error=str(e))
        elif src['type'] == 'ha':
            item = {'name': src['room'] + ' Pi', 'host': 'Home Assistant', 'limited': True}
            try:
                m = get_json('%s/api/states/sensor.memory_free' % src['url'],
                             {'Authorization': 'Bearer ' + ha_token()}, timeout=6)
                item['ok'] = True
                try:
                    item['mem_free_mb'] = float(m['state'])
                except ValueError:
                    pass
            except Exception as e:
                item.update(ok=False, error=str(e))
        else:
            continue
        warn = []
        if not item['ok']:
            warn.append('not responding')
        if item.get('cpu_c') is not None and item['cpu_c'] > CPU_WARN_C:
            warn.append('CPU %.0f °C' % item['cpu_c'])
        for dsk in item.get('disks', []):
            if dsk['used_pct'] > DISK_WARN_PCT:
                warn.append('%s %.0f%% full' % (dsk['path'], dsk['used_pct']))
        item['warnings'] = warn
        out.append(item)
    return out


def system():
    now = int(time.time())
    con = db()
    rows = con.execute('SELECT start, end FROM outages ORDER BY start DESC LIMIT 20').fetchall()
    week = con.execute('SELECT COUNT(*), SUM(COALESCE(end, ?) - start) FROM outages WHERE start >= ?',
                       (now, now - 7 * 86400)).fetchone()
    con.close()
    return {'ts': now, 'disk_warn_pct': DISK_WARN_PCT, 'cpu_warn_c': CPU_WARN_C, 'pis': pi_health(),
            'internet': {'up': net_state['up'], 'checked': net_state['checked'],
                         'outages_7d': week[0] or 0, 'down_7d_s': week[1] or 0},
            'outages': [{'start': s, 'end': e, 'duration_s': (e if e is not None else now) - s, 'ongoing': e is None}
                        for s, e in rows]}


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        u = urlparse(self.path)
        try:
            if u.path in ('/', '/dashboard'):
                # Phone/browser version of the dashboard (dashboard.html next to this script).
                with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'dashboard.html'), 'rb') as f:
                    page = f.read()
                self.send_response(200)
                self.send_header('Content-Type', 'text/html; charset=utf-8')
                self.send_header('Cache-Control', 'no-cache')
                self.end_headers()
                self.wfile.write(page)
                return
            if u.path == '/history':
                hours = float(parse_qs(u.query).get('hours', ['24'])[0])
                body = history(min(max(hours, 1), 24 * 400))
            elif u.path == '/latest':
                body = latest()
            elif u.path == '/comfort':
                body = comfort()
            elif u.path == '/summary':
                body = summary()
            elif u.path == '/system':
                body = system()
            else:
                self.send_error(404)
                return
            data = json.dumps(body).encode()
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Access-Control-Allow-Origin', '*')
            self.send_header('Cache-Control', 'no-store')
            self.end_headers()
            self.wfile.write(data)
        except Exception as e:
            self.send_error(500, str(e))

    def log_message(self, *args):
        pass


if __name__ == '__main__':
    import sys
    if sys.argv[1:2] == ['--clean']:      # python3 temp_logger.py --clean [--dry-run]
        clean_history(dry_run='--dry-run' in sys.argv)
        sys.exit(0)
    threading.Thread(target=logger_loop, daemon=True).start()
    threading.Thread(target=net_loop, daemon=True).start()
    ThreadingHTTPServer(('0.0.0.0', PORT), Handler).serve_forever()
