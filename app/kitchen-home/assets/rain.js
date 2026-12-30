'use strict';

/* ------------------------------------------------------------------
 * Rain report and hourly forecast. Two buttons in the weather card
 * open a full-screen sheet showing the rain page served by the
 * rain-views service on the 8gigapi (home-assistant-config repo,
 * rain-views/). It serves on its own port because Home Assistant's
 * /local files refuse to load in another app's frame.
 * ------------------------------------------------------------------ */

const RAIN = {
  base: 'http://192.168.4.98:8770/',
  pages: {
    report: { title: 'Rain report', query: '?theme=dark' },
    hourly: { title: 'Hourly forecast', query: '?view=forecast&embed=1&theme=dark' },
  },
};

let rainKind = 'report';
let rainCheck = 0;

function rainOpen(kind) {
  closeSheets();
  $('#dash').classList.add('hidden');
  rainKind = kind;
  const page = RAIN.pages[kind];
  $('#rain-title').textContent = page.title;
  $('#rain-tabs').querySelectorAll('[data-rain]').forEach((b) => b.classList.toggle('on', b.dataset.rain === kind));
  $('#rain-msg').classList.add('hidden');
  $('#rain-frame').src = RAIN.base + page.query + '&k=' + Date.now();
  $('#rain-sheet').classList.remove('hidden');
  // The frame can't report a load error, so ask the service directly and explain if it's down.
  clearTimeout(rainCheck);
  rainCheck = setTimeout(() => {
    fetch(RAIN.base + 'data.json?t=' + Date.now(), { cache: 'no-store' })
      .then((r) => { if (!r.ok) throw new Error(r.status); })
      .catch(() => $('#rain-msg').classList.remove('hidden'));
  }, 1500);
}

function rainClose() {
  if ($('#rain-sheet').classList.contains('hidden')) return;
  $('#rain-sheet').classList.add('hidden');
  $('#rain-frame').src = 'about:blank';   // stop the page's own refresh timer
  clearTimeout(rainCheck);
}

$('#wx-rain').addEventListener('click', (e) => { e.stopPropagation(); rainOpen('report'); });
$('#wx-hourly').addEventListener('click', (e) => { e.stopPropagation(); rainOpen('hourly'); });
$('#rain-tabs').addEventListener('click', (e) => {
  const b = e.target.closest('[data-rain]');
  if (b && b.dataset.rain !== rainKind) rainOpen(b.dataset.rain);
});
$('#rain-sheet').addEventListener('click', (e) => { if (e.target.closest('[data-close]')) rainClose(); });

/* Live rate from rain-views' now.json (the station's 1-minute feed): a pill beside the date while it rains; tap for the report. */
async function rainLive() {
  let n = null;
  try { n = await fetchJson(RAIN.base + 'now.json?t=' + Date.now(), {}, 5000); } catch (e) { /* Pi unreachable: hide it */ }
  const on = !!n && n.raining && !n.stale && Date.now() / 1000 - n.time < 900;
  $('#rain-now').classList.toggle('hidden', !on);
  if (on) $('#rain-now b').textContent = n.rate.toFixed(2) + ' in/h';
}
$('#rain-now').addEventListener('click', (e) => { e.stopPropagation(); rainOpen('report'); });
rainLive(); setInterval(rainLive, 30000);

const rainPrevBack = window.onBackPressed;
window.onBackPressed = () => { rainClose(); if (rainPrevBack) rainPrevBack(); };
const rainPrevHome = window.onHomePressed;
window.onHomePressed = () => { rainClose(); if (rainPrevHome) rainPrevHome(); };
