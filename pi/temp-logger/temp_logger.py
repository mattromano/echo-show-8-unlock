#!/usr/bin/env python3
"""
Kitchen Home temperature logger. Runs on the always-on Office Pi.

Every 5 minutes it reads each room sensor (the Pis' sensor_server.py, Home Assistant entities)
plus the outdoor temperature from Open-Meteo, and stores them in SQLite.
It serves the history for the Echo's dashboard:

  GET http://<pi>:8766/history?hours=24     -> {"series": {"Office": [[ts, temp_f, humidity|null], ...], ...}}
  GET http://<pi>:8766/latest               -> last reading per room
  GET http://<pi>:8766/                     -> phone/browser dashboard (dashboard.html)

Config: /etc/kitchen-logger/sources.json (see sources.example.json). Home Assistant token: /etc/kitchen-logger/ha_token
Only the Python standard library is used.
"""
import json
import os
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
    """Returns (temp_f, humidity or None)."""
    kind = src['type']
    if kind == 'pi':
        r = get_json(src['url'])
        if not r.get('ok'):
            raise RuntimeError(r.get('error', 'sensor not ok'))
        return r['temp_f'], r.get('humidity')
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
        return tf, h
    if kind == 'open-meteo':
        r = get_json('https://api.open-meteo.com/v1/forecast?latitude=%s&longitude=%s'
                     '&current=temperature_2m,relative_humidity_2m&temperature_unit=fahrenheit'
                     % (src['lat'], src['lon']))
        return r['current']['temperature_2m'], r['current'].get('relative_humidity_2m')
    raise ValueError('unknown source type ' + kind)


def db():
    os.makedirs(os.path.dirname(DB_PATH), exist_ok=True)
    con = sqlite3.connect(DB_PATH, timeout=10)
    con.execute('CREATE TABLE IF NOT EXISTS readings (ts INTEGER, room TEXT, temp_f REAL, humidity REAL)')
    con.execute('CREATE INDEX IF NOT EXISTS idx_readings_ts ON readings (ts)')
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
    rows = []
    con = db()
    for src in load_sources():
        try:
            tf, h = read_source(src)
            tf += float(src.get('offset_f', 0))
            reading = (round(tf, 2), None if h is None else round(float(h), 1))
            if src['type'] == 'open-meteo':  # weather data, not a sensor: real hourly steps, no glitches
                rows.append((now, src['room']) + reading)
            else:
                rows += accept(con, src['room'], now, reading)
        except Exception as e:
            print('read failed for %s: %s' % (src.get('room'), e), flush=True)
    con.close()
    if rows:
        con = db()
        con.executemany('INSERT INTO readings VALUES (?, ?, ?, ?)', rows)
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
    con.close()
    return {'hours': hours, 'bucket_s': bucket, 'series': series}


def latest():
    con = db()
    cur = con.execute('SELECT room, ts, temp_f, humidity FROM readings r WHERE ts = '
                      '(SELECT MAX(ts) FROM readings WHERE room = r.room)')
    out = {room: {'ts': ts, 'temp_f': t, 'humidity': h} for room, ts, t, h in cur}
    con.close()
    return out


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
    ThreadingHTTPServer(('0.0.0.0', PORT), Handler).serve_forever()
