#!/usr/bin/env python3
"""
Quote of the day for Kitchen Home. Runs on the Office Pi next to the temperature logger.

Pulls your Kindle highlights from Readwise (the same account ~/pitools/Kindle_Highlight_Emailer.py
emails from) at most once a day, and picks one highlight per calendar day. Every Echo asking on the
same day gets the same quote. The order is a fixed shuffle, so quotes don't repeat until the whole
list has been shown (adding highlights reshuffles it).

  GET http://<pi>:8767/quote          -> {"date", "text", "title", "author", "id", "count"}
  GET http://<pi>:8767/quote?refresh=1   re-download the highlights first

Config:  /etc/daily-quote/readwise_token  (mode 600, never committed)
         /etc/daily-quote/config.json     optional: {"exclude_book_ids": [...], "max_chars": 320}
Cache:   /var/lib/daily-quote/highlights.json
Only the Python standard library is used.
"""
import datetime
import json
import os
import random
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

CONF_DIR = os.environ.get('DQ_CONF', '/etc/daily-quote')
CACHE = os.environ.get('DQ_CACHE', '/var/lib/daily-quote/highlights.json')
PORT = int(os.environ.get('DQ_PORT', '8767'))
REFRESH_S = 24 * 3600
API = 'https://readwise.io/api/v2/'
lock = threading.Lock()


def config():
    try:
        with open(os.path.join(CONF_DIR, 'config.json'), encoding='utf-8-sig') as f:
            c = json.load(f)
    except FileNotFoundError:
        c = {}
    # 10962843 was excluded by the original email script.
    c.setdefault('exclude_book_ids', [10962843])
    c.setdefault('max_chars', 320)  # longer highlights don't fit on the Echo Show 5
    return c


def token():
    with open(os.path.join(CONF_DIR, 'readwise_token'), encoding='utf-8-sig') as f:
        return f.read().strip()


def fetch_all(path, params):
    """Follows Readwise's pagination ('next') and returns every result."""
    url = API + path + '?' + urllib.parse.urlencode(params)
    out = []
    while url:
        req = urllib.request.Request(url, headers={'Authorization': 'Token ' + token()})
        for attempt in range(3):
            try:
                with urllib.request.urlopen(req, timeout=30) as r:
                    page = json.loads(r.read().decode())
                break
            except urllib.error.HTTPError as e:
                if e.code == 429 and attempt < 2:  # rate limited: wait as told
                    time.sleep(int(e.headers.get('Retry-After', '30')))
                    continue
                raise
        out += page.get('results', [])
        url = page.get('next')
    return out


def refresh():
    books = {b['id']: b for b in fetch_all('books/', {'page_size': 1000})}
    rows = []
    for h in fetch_all('highlights/', {'page_size': 1000}):
        b = books.get(h.get('book_id'), {})
        rows.append({'id': h['id'], 'text': (h.get('text') or '').strip(), 'book_id': h.get('book_id'),
                     'title': b.get('title') or '', 'author': b.get('author') or '',
                     'category': b.get('category') or ''})
    os.makedirs(os.path.dirname(CACHE), exist_ok=True)
    tmp = CACHE + '.tmp'
    with open(tmp, 'w', encoding='utf-8') as f:
        json.dump({'fetched': int(time.time()), 'highlights': rows}, f)
    os.replace(tmp, CACHE)
    print('fetched %d highlights from %d books' % (len(rows), len(books)), flush=True)


def load(force=False):
    with lock:
        fresh = os.path.exists(CACHE) and time.time() - os.path.getmtime(CACHE) < REFRESH_S
        if force or not fresh:
            try:
                refresh()
            except Exception as e:
                # Keep serving yesterday's list if Readwise is unreachable.
                print('refresh failed:', e, flush=True)
                if not os.path.exists(CACHE):
                    raise
        with open(CACHE, encoding='utf-8') as f:
            return json.load(f)['highlights']


def quote_for(day, force=False):
    c = config()
    pool = [h for h in load(force)
            if h['text'] and h['book_id'] not in c['exclude_book_ids'] and len(h['text']) <= c['max_chars']]
    if not pool:
        return None
    pool.sort(key=lambda h: h['id'])
    random.Random('kitchen-home-quotes').shuffle(pool)
    h = pool[day.toordinal() % len(pool)]
    return {'date': day.isoformat(), 'text': h['text'], 'title': h['title'], 'author': h['author'],
            'id': h['id'], 'count': len(pool)}


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        u = urlparse(self.path)
        if u.path != '/quote':
            self.send_error(404)
            return
        try:
            q = parse_qs(u.query)
            body = quote_for(datetime.date.today(), force=q.get('refresh') == ['1'])
            data = json.dumps(body).encode()
            self.send_response(200)
            self.send_header('Content-Type', 'application/json; charset=utf-8')
            self.send_header('Access-Control-Allow-Origin', '*')
            self.send_header('Cache-Control', 'no-store')
            self.end_headers()
            self.wfile.write(data)
        except Exception as e:
            self.send_error(500, str(e))

    def log_message(self, *args):
        pass


if __name__ == '__main__':
    ThreadingHTTPServer(('0.0.0.0', PORT), Handler).serve_forever()
