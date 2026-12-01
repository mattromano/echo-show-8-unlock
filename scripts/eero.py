"""Small client for the eero cloud API (the unofficial one the eero app uses).

The session token is kept in %USERPROFILE%\\.eero\\session, outside the repo, and is never printed.
Revoke it any time from the eero app (sign out other sessions).

  python scripts/eero.py login                 # run by you: asks for your eero email/phone and the code eero sends
  python scripts/eero.py devices               # list devices: name, MAC, IP, wired/wireless
  python scripts/eero.py reservations          # list DHCP reservations
  python scripts/eero.py reserve MAC IP NAME   # add a DHCP reservation
  python scripts/eero.py unreserve MAC         # remove a reservation
  python scripts/eero.py get PATH              # raw GET, e.g. networks/{id}/forwards (read-only)
"""
import json
import os
import sys
import urllib.error
import urllib.request

API = 'https://api-user.e2ro.com/2.2/'
SESSION = os.path.join(os.path.expanduser('~'), '.eero', 'session')


def _token():
    try:
        with open(SESSION, encoding='utf8') as f:
            return f.read().strip()
    except FileNotFoundError:
        sys.exit('Not signed in. Run: python scripts/eero.py login')


def _save(token):
    os.makedirs(os.path.dirname(SESSION), exist_ok=True)
    with open(SESSION, 'w', encoding='utf8') as f:
        f.write(token)


def call(method, path, body=None, token=None):
    """Call the API and return its 'data' field. path is relative to /2.2/ or a full /2.2/... url."""
    url = API + path.removeprefix('/2.2/').lstrip('/')
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header('Content-Type', 'application/json')
    req.add_header('User-Agent', 'eero-cli')
    tok = token if token is not None else _token()
    if tok:
        req.add_header('Cookie', 's=' + tok)
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return json.load(r).get('data')
    except urllib.error.HTTPError as e:
        detail = e.read().decode(errors='replace')[:300]
        if e.code == 401 and token is None:  # a saved session was used and rejected
            sys.exit('eero says the session is no longer valid. Run: python scripts/eero.py login')
        sys.exit(f'eero API error {e.code} on {method} {path}: {detail}')


def network_url():
    nets = call('GET', 'account')['networks']['data']
    if len(nets) != 1:
        names = ', '.join(n.get('name', '?') for n in nets)
        sys.exit(f'Expected one eero network, found {len(nets)}: {names}')
    return nets[0]['url']


def norm_mac(mac):
    m = mac.lower().replace('-', ':')
    if len(m.split(':')) != 6:
        sys.exit(f'Not a MAC address: {mac}')
    return m


def login():
    ident = input('eero account email or phone (e.g. +15551234567): ').strip()
    user_token = call('POST', 'login', {'login': ident}, token='')['user_token']
    code = input('Code eero just sent you: ').strip()
    call('POST', 'login/verify', {'code': code}, token=user_token)
    _save(user_token)
    nets = call('GET', 'account')['networks']['data']
    print(f'Signed in. Session saved to {SESSION}. Networks: ' + ', '.join(n.get('name', '?') for n in nets))


def devices():
    for d in call('GET', network_url() + '/devices'):
        name = d.get('nickname') or d.get('hostname') or d.get('manufacturer') or '?'
        conn = 'wired' if d.get('wireless') is False else 'wifi'
        state = 'online' if d.get('connected') else 'offline'
        print(f"{name[:32]:32} {d.get('mac', ''):17} {d.get('ip') or '':15} {conn:5} {state}")


def reservations():
    for r in call('GET', network_url() + '/reservations'):
        print(f"{r.get('description') or '':32} {r.get('mac', ''):17} {r.get('ip', '')}")


def reserve(mac, ip, name):
    print(json.dumps(call('POST', network_url() + '/reservations',
                          {'mac': norm_mac(mac), 'ip': ip, 'description': name}), indent=1))


def unreserve(mac):
    mac = norm_mac(mac)
    for r in call('GET', network_url() + '/reservations'):
        if r.get('mac', '').lower() == mac:
            call('DELETE', r['url'])
            print('Removed reservation for', mac)
            return
    sys.exit(f'No reservation for {mac}')


def main(argv):
    cmds = {'login': login, 'devices': devices, 'reservations': reservations,
            'reserve': reserve, 'unreserve': unreserve,
            'get': lambda p: print(json.dumps(call('GET', p.replace('{id}', network_url().rsplit('/', 1)[1])), indent=1))}
    if not argv or argv[0] not in cmds:
        sys.exit(__doc__)
    cmds[argv[0]](*argv[1:])


if __name__ == '__main__':
    main(sys.argv[1:])
