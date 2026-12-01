'use strict';

/* ------------------------------------------------------------------
 * LAX south-runway card. Polls the lax-runways service on the
 * 8gigapi (home-assistant-config repo, lax-runways/) and, while a
 * plane is taking off from 25L/25R or landing on 7L/7R (or 25L/25R),
 * shows a small card in the bottom-left corner: airline logo, flight,
 * runway, where it's going or coming from, type and altitude. The card
 * also shows over the screensaver. Tap it for the full board.
 * ------------------------------------------------------------------ */

const LAX = {
  base: 'http://192.168.4.98:8771/',
  everyMs: 5000,
};

let laxShown = '';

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
    ? `<img class="lax-logo" src="https://pics.avs.io/200/80/${laxEsc(iata)}.png" alt="" onerror="this.outerHTML='<div class=&quot;lax-logo lax-logo-t&quot;>${laxEsc((m.airline || {}).icao || '')}</div>'">`
    : `<div class="lax-logo lax-logo-t">${laxEsc((m.callsign || '').slice(0, 3) || '✈')}</div>`;
  const l = m.last || {};
  const alt = l.alt === 0 ? 'on the runway' : (l.alt != null ? `${Number(l.alt).toLocaleString()} ft` : '');
  el.className = `lax-card ${m.kind}`;
  el.innerHTML = `${logo}<div class="lax-body">
      <div class="lax-top"><b>${laxEsc(laxFlight(m))}</b><span class="lax-rw">${m.kind === 'takeoff' ? 'Taking off' : 'Landing'} · ${laxEsc(m.runway)}</span></div>
      <div class="lax-sub">${laxEsc(laxLine(m) || (m.airline || {}).name || 'Private / charter')}</div>
      <div class="lax-sub muted">${laxEsc(alt)}${l.gs ? ` · ${Math.round(l.gs * 1.15078)} mph` : ''}${live.length > 1 ? ` · +${live.length - 1} more` : ''}</div>
    </div>`;
  laxShown = m.hex + m.kind;
}

function laxPoll() {
  fetch(LAX.base + 'state.json?t=' + Date.now(), { cache: 'no-store' })
    .then((r) => (r.ok ? r.json() : Promise.reject(r.status)))
    .then((s) => laxRender(s.live || []))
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
