'use strict';

/* ------------------------------------------------------------------
 * LAX south-runway card. Polls the lax-runways service on the
 * 8gigapi (home-assistant-config repo, lax-runways/) and, while a
 * plane is on a south runway
 * (takeoffs from 25L/25R, landings on 7L/7R, go-arounds on either)
 * shows a card over the weather: airline logo, flight,
 * runway, where it's going or coming from, type and altitude. The card
 * also shows over the screensaver. Tap it for the full board.
 * A go-around also plays a short chime (laxChime), once per go-around, except in quiet hours (10 PM-7 AM).
 * ------------------------------------------------------------------ */

const LAX = {
  base: 'http://192.168.4.98:8771/',
  everyMs: 5000,
  quiet: { from: 22, to: 7 },   // no go-around chime from 10 PM to 7 AM (the card still shows)
};

function laxQuietNow(d = new Date()) {
  const h = d.getHours(), q = LAX.quiet;
  return q.from > q.to ? (h >= q.from || h < q.to) : (h >= q.from && h < q.to);
}

let laxShown = '';
const laxAlerted = new Set();   // go-arounds already chimed for (hex|start)

/* Go-around chime: a soft rising two-note "ding-dong", twice. Uses the WebAudio context the timer alarm
 * shares (features.js); the WebView plays audio without a tap first (MainActivity). */
function laxChime() {
  try {
    audioCtx = audioCtx || new (window.AudioContext || window.webkitAudioContext)();
    if (audioCtx.state === 'suspended') audioCtx.resume();
    const t0 = audioCtx.currentTime + 0.05;
    [[0, 660], [0.32, 990], [1.0, 660], [1.32, 990]].forEach(([dt, f]) => {
      const o = audioCtx.createOscillator(), g = audioCtx.createGain();
      o.type = 'sine'; o.frequency.value = f;
      g.gain.setValueAtTime(0.0001, t0 + dt);
      g.gain.exponentialRampToValueAtTime(0.6, t0 + dt + 0.02);
      g.gain.exponentialRampToValueAtTime(0.0001, t0 + dt + 0.6);
      o.connect(g).connect(audioCtx.destination);
      o.start(t0 + dt); o.stop(t0 + dt + 0.65);
    });
  } catch (e) { /* no audio: the card still shows the go-around */ }
}

function laxAlert(live) {
  for (const m of live) {
    const key = m.hex + '|' + m.start;
    if (m.kind === 'goaround' && !laxAlerted.has(key)) { laxAlerted.add(key); if (!laxQuietNow()) laxChime(); }
  }
  if (laxAlerted.size > 200) laxAlerted.clear();
}

function laxEsc(t) { return String(t == null ? '' : t).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c])); }

function laxFlight(m) { return m.flightIata ? m.flightIata.replace(/^([A-Z0-9]{2})(\d)/, '$1 $2') : (m.callsign || m.reg || m.hex.toUpperCase()); }

function laxLine(m) {
  const o = (m.route || {}).other;
  const where = o ? `${m.kind === 'takeoff' ? 'to' : 'from'} ${o.municipality || o.name} (${o.iata_code || o.icao_code})` : '';
  return [where, m.typeName || m.type].filter(Boolean).join(' · ');
}

function laxRender(live) {
  const el = $('#lax-card');
  // hide while any full-screen panel or pop-up is open (the card sits above the screensaver, so above those too)
  const covered = document.querySelector('.sheet:not(.hidden), .modal:not(.hidden)');
  if (!live.length || covered) { el.classList.add('hidden'); laxShown = ''; return; }
  const m = live[0];
  const iata = (m.airline || {}).iata;
  const logo = iata
    ? `<img class="lax-logo" src="https://pics.avs.io/320/128/${laxEsc(iata)}.png" alt="" onerror="this.outerHTML='<div class=&quot;lax-logo lax-logo-t&quot;>${laxEsc((m.airline || {}).icao || '')}</div>'">`
    : `<div class="lax-logo lax-logo-t">${laxEsc((m.callsign || '').slice(0, 3) || '✈')}</div>`;
  const l = m.last || {};
  const verb = ({ takeoff: 'Taking off', landing: 'Landing', goaround: 'Go-around' })[m.kind] || '';
  const where = m.kind === 'takeoff' ? 'heading west over the ocean' : m.kind === 'landing' ? 'arriving from over the ocean' : 'aborted landing, climbing away';
  const o = (m.route || {}).other;
  const route = o ? `${m.routeUsual ? 'usually ' : ''}${m.kind === 'takeoff' ? 'to' : 'from'} <b>${laxEsc(o.municipality || o.name || o.iata_code)}</b> (${laxEsc(o.iata_code || o.icao_code)})${m.miles ? ` · ${m.miles.toLocaleString()} mi` : ''}` : '';
  const owner = (m.aircraft || {}).registered_owner;
  const typeLine = [m.typeName || m.type, m.reg || (m.aircraft || {}).registration,
                    owner && owner !== (m.airline || {}).name ? `owned by ${owner}` : ''].filter(Boolean).map(laxEsc).join(' · ');
  const stat = (k, v) => `<div class="lax-stat"><span>${k}</span><b>${v}</b></div>`;
  const rate = l.rate == null ? '–' : `${Math.abs(l.rate).toLocaleString()}<small> ft/min</small>`;
  const looked = 'airline' in m;   // set (to an airline or null) once the lookup finishes
  const chips = [m.kind === 'goaround' ? 'Go-around' : '', m.heavy ? 'Heavy' : '', looked && !m.airline ? 'Private / charter' : '',
                 o && o.country_iso_name && o.country_iso_name !== 'US' ? 'International' : '',
                 !looked ? '' : m.seenBefore ? `Seen ${m.seenBefore}× before` : 'First time seen'].filter(Boolean);
  el.className = `lax-card ${m.kind}`;
  el.innerHTML = `
    <div class="lax-head">${logo}<div class="lax-id"><b>${laxEsc(laxFlight(m))}</b><span>${laxEsc((m.airline || {}).name || owner || (looked ? 'Private / unlisted operator' : 'Looking up airline…'))}</span></div></div>
    <div class="lax-rw">${verb} · Runway ${laxEsc(m.runway)} <span>${where}</span></div>
    ${route ? `<div class="lax-route">${route}</div>` : ''}
    <div class="lax-type">${typeLine}</div>
    <div class="lax-stats">
      ${stat('Altitude', l.alt === 0 ? 'runway' : l.alt != null ? `${Number(l.alt).toLocaleString()}<small> ft</small>` : '–')}
      ${stat('Speed', l.gs ? `${Math.round(l.gs * 1.15078)}<small> mph</small>` : '–')}
      ${stat((l.rate || 0) >= 0 ? 'Climbing' : 'Descending', rate)}
    </div>
    <div class="lax-chips">${chips.map((c) => `<span>${laxEsc(c)}</span>`).join('')}${live.length > 1 ? `<span>+${live.length - 1} more on the runways</span>` : ''}</div>`;
  laxPlace();
  laxShown = m.hex + m.kind;
}

// Cover the weather card, so the clock, date and quote stay readable. On the Show 8 the room temperatures are the last
// row of that card: stop just above them. (On the Show 5 they live in the bottom row.)
function laxPlace() {
  const el = $('#lax-card'), wx = $('#weather'), rooms = $('#indoor');
  if (!wx) return;
  const w = wx.getBoundingClientRect();
  let bottom = w.bottom;
  if (rooms && wx.contains(rooms) && !rooms.classList.contains('hidden')) {
    const r = rooms.getBoundingClientRect();
    if (r.height && r.top - w.top >= 230) bottom = r.top;
  }
  el.style.left = Math.round(w.left) + 'px';
  el.style.top = Math.round(w.top) + 'px';
  el.style.width = Math.round(w.width) + 'px';
  el.style.height = Math.round(bottom - w.top) + 'px';
}
window.addEventListener('resize', () => { if (!$('#lax-card').classList.contains('hidden')) laxPlace(); });

function laxPoll() {
  fetch(LAX.base + 'state.json?t=' + Date.now(), { cache: 'no-store' })
    .then((r) => (r.ok ? r.json() : Promise.reject(r.status)))
    .then((s) => { laxAlert(s.live || []); laxRender(s.live || []); })
    .catch(() => laxRender([]));
}

function laxOpen() {
  if (typeof hideSaver === 'function') hideSaver();
  closeSheets();
  $('#lax-card').classList.add('hidden');
  $('#lax-frame').src = LAX.base + '?embed=1&theme=dark&k=' + Date.now();
  $('#lax-sheet').classList.remove('hidden');
}

function laxClose() {
  if ($('#lax-sheet').classList.contains('hidden')) return;
  $('#lax-sheet').classList.add('hidden');
  $('#lax-frame').src = 'about:blank';
}

$('#lax-card').addEventListener('pointerdown', (e) => { e.stopPropagation(); });
$('#lax-card').addEventListener('click', (e) => { e.stopPropagation(); laxOpen(); });
$('#lax-sheet').addEventListener('click', (e) => { if (e.target.closest('[data-close]')) laxClose(); });

const laxPrevBack = window.onBackPressed;
window.onBackPressed = () => { laxClose(); if (laxPrevBack) laxPrevBack(); };
const laxPrevHome = window.onHomePressed;
window.onHomePressed = () => { laxClose(); if (laxPrevHome) laxPrevHome(); };

laxPoll();
setInterval(laxPoll, LAX.everyMs);
