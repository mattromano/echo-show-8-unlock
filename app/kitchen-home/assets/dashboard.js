'use strict';

/* ------------------------------------------------------------------
 * Temperature history dashboard. Data comes from the logger on the
 * Office Pi (pi/temp-logger), which records every room plus Outside
 * every 5 minutes. Opened by tapping the room temperatures.
 * Uses helpers from app.js ($, store, fetchJson, closeSheets).
 * ------------------------------------------------------------------ */

const loggerUrl = () => store.get('logger.url', 'http://192.168.4.34:8766').replace(/\/+$/, '');
// Okabe-Ito colours (readable with red-green colour blindness), picked to differ in lightness too.
// Outside is a neutral grey dashed line, and every line is also labelled with its name at the right end,
// so nothing depends on telling colours apart.
const ROOM_COLORS = { Office: '#E69F00', 'Living room': '#56B4E9', Bedroom: '#F0E442', Outside: '#BBBBBB' };
const roomColor = (r, i) => ROOM_COLORS[r] || ['#CC79A7', '#009E73', '#D55E00'][i % 3];
let dashHours = store.get('dash.hours', 24);

function fmtTick(ts, hours) {
  const d = new Date(ts * 1000);
  if (hours <= 24) {
    let h = d.getHours();
    const ap = h >= 12 ? 'p' : 'a';
    h = h % 12 || 12;
    return h + ap;
  }
  return d.toLocaleDateString('en-US', { month: 'numeric', day: 'numeric' });
}

/** Draws a multi-series line chart into an <svg>. series: {name: [[ts, value], ...]} */
function drawChart(svg, series, hours, unit) {
  const W = svg.clientWidth || 900, H = svg.clientHeight || 260;
  const padL = 36, padR = 96, padT = 8, padB = 20;
  svg.setAttribute('viewBox', `0 0 ${W} ${H}`);
  const names = Object.keys(series).filter((n) => series[n].length);
  if (!names.length) { svg.innerHTML = `<text x="${W / 2}" y="${H / 2}" text-anchor="middle">No data yet</text>`; return; }
  const now = Date.now() / 1000;
  const t0 = now - hours * 3600, t1 = now;
  let lo = Infinity, hi = -Infinity;
  names.forEach((n) => series[n].forEach((p) => { lo = Math.min(lo, p[1]); hi = Math.max(hi, p[1]); }));
  // Round gridlines (every 1, 2, 5, 10, 20 or 25 units), with the range snapped to them.
  const span = Math.max(2, hi - lo);
  const ystep = [1, 2, 5, 10, 20, 25].find((s) => span * 1.2 / s <= 6) || 50;
  lo = Math.floor((lo - span * 0.1) / ystep) * ystep; hi = Math.ceil((hi + span * 0.1) / ystep) * ystep;
  if (unit === '%') { lo = Math.max(0, lo); hi = Math.min(100, hi); }
  const x = (t) => padL + (t - t0) / (t1 - t0) * (W - padL - padR);
  const y = (v) => padT + (hi - v) / (hi - lo) * (H - padT - padB);

  let g = '';
  for (let v = lo; v <= hi; v += ystep) {
    g += `<line x1="${padL}" x2="${W - padR}" y1="${y(v)}" y2="${y(v)}" stroke="rgba(255,255,255,.07)"/>`
      + `<text x="${padL - 6}" y="${y(v) + 4}" text-anchor="end">${v}${unit}</text>`;
  }
  const ticks = hours <= 24 ? 6 : hours <= 168 ? 7 : 6;
  for (let i = 0; i <= ticks; i++) {
    const t = t0 + (t1 - t0) * i / ticks;
    g += `<text x="${x(t)}" y="${H - 4}" text-anchor="${i === 0 ? 'start' : i === ticks ? 'end' : 'middle'}">${fmtTick(t, hours)}</text>`;
  }
  // A gap longer than 3 buckets breaks the line (e.g. a Pi was offline).
  names.forEach((n, i) => {
    const pts = series[n];
    let d = '';
    let prev = null;
    pts.forEach((p) => {
      const gap = prev && p[0] - prev[0] > Math.max(900, (t1 - t0) / 100);
      d += `${!prev || gap ? 'M' : 'L'}${x(p[0]).toFixed(1)},${y(p[1]).toFixed(1)}`;
      prev = p;
    });
    g += `<path d="${d}" fill="none" stroke="${roomColor(n, i)}" stroke-width="${n === 'Outside' ? 1.6 : 2.2}"`
      + `${n === 'Outside' ? ' stroke-dasharray="5 4"' : ''} stroke-linejoin="round" stroke-linecap="round"/>`;
  });
  // Name each line at its right end; nudge labels apart when lines finish close together.
  const labels = names.map((n, i) => {
    const last = series[n][series[n].length - 1];
    return { n, color: roomColor(n, i), ly: y(last[1]), lx: x(last[0]) };
  }).sort((a, b) => a.ly - b.ly);
  const gapY = 16;
  labels.forEach((l, i) => { l.ty = Math.max(l.ly, padT + 10, i ? labels[i - 1].ty + gapY : -Infinity); });
  for (let i = labels.length - 1; i >= 0; i--) {
    const max = i === labels.length - 1 ? H - padB - 4 : labels[i + 1].ty - gapY;
    labels[i].ty = Math.min(labels[i].ty, max);
  }
  labels.forEach((l) => {
    const tx = W - padR + 8;
    g += `<line x1="${l.lx.toFixed(1)}" y1="${l.ly.toFixed(1)}" x2="${tx - 2}" y2="${l.ty.toFixed(1)}" stroke="${l.color}" stroke-width="1" opacity=".6"/>`
      + `<text class="lbl" x="${tx}" y="${(l.ty + 4).toFixed(1)}" style="fill:${l.color}">${l.n}</text>`;
  });
  svg.innerHTML = g;
}

// What the one big chart shows: 'temp' or 'hum'. The last fetch is kept so switching redraws instantly.
let dashMetric = store.get('dash.metric', 'temp');
let dashOutside = store.get('dash.outside', false); // hidden by default: it squashes the indoor lines
let dashData = null;

function renderDashboard() {
  if (!dashData) return;
  const { rooms, temps, hums } = dashData;
  const hum = dashMetric === 'hum';
  // Outside can be hidden so the indoor lines get the whole vertical scale.
  const series = Object.assign({}, hum ? hums : temps);
  if (!dashOutside) delete series.Outside;
  const unit = hum ? '%' : '°';
  const fmt = (v) => (hum ? Math.round(v) : v.toFixed(1)) + unit;
  $('#dash-legend').innerHTML = rooms.filter((r) => series[r]).map((r) => {
    const vals = series[r].map((p) => p[1]);
    return `<div class="dl"><span class="dot" style="background:${roomColor(r, rooms.indexOf(r))}"></span>`
      + `<span class="n">${r}</span><span class="v">${fmt(vals[vals.length - 1])}</span>`
      + `<span class="mm">${fmt(Math.min(...vals))}–${fmt(Math.max(...vals))}</span></div>`;
  }).join('');
  // Draw after layout so the SVG has its real size.
  requestAnimationFrame(() => drawChart($('#dash-svg'), series, dashData.hours, unit));
}

async function loadDashboard() {
  $('#dash-msg').textContent = dashData ? '' : 'Loading…';
  let data;
  try {
    data = await fetchJson(`${loggerUrl()}/history?hours=${dashHours}`, {}, 8000);
    $('#dash-msg').textContent = '';
  } catch (e) {
    $('#dash-msg').textContent = `Couldn't reach the logger at ${loggerUrl()} (${e.message}).`;
    return;
  }
  const rooms = Object.keys(data.series).sort((a, b) => (a === 'Outside') - (b === 'Outside') || a.localeCompare(b));
  const temps = {}, hums = {};
  rooms.forEach((r) => {
    temps[r] = data.series[r].map((p) => [p[0], p[1]]);
    const h = data.series[r].filter((p) => p[2] !== null).map((p) => [p[0], p[2]]);
    if (h.length) hums[r] = h;
  });
  dashData = { rooms, temps, hums, hours: dashHours };
  renderDashboard();
}

function markDashButtons() {
  document.querySelectorAll('#dash-range button').forEach((b) => b.classList.toggle('on', +b.dataset.hours === dashHours));
  document.querySelectorAll('#dash-metric button').forEach((b) => b.classList.toggle('on', b.dataset.metric === dashMetric));
  $('#dash-outside').classList.toggle('on', dashOutside);
}

$('#dash-outside').addEventListener('click', () => {
  dashOutside = !dashOutside;
  store.set('dash.outside', dashOutside);
  markDashButtons();
  renderDashboard();
});

function openDashboard() {
  closeSheets();
  $('#dash').classList.remove('hidden');
  markDashButtons();
  if (dashData) renderDashboard();
  loadDashboard();
}

$('#dash-metric').addEventListener('click', (e) => {
  const b = e.target.closest('[data-metric]');
  if (!b) return;
  dashMetric = b.dataset.metric;
  store.set('dash.metric', dashMetric);
  markDashButtons();
  renderDashboard();
});

$('#indoor').addEventListener('click', openDashboard);
$('#dash-range').addEventListener('click', (e) => {
  const b = e.target.closest('[data-hours]');
  if (!b) return;
  dashHours = +b.dataset.hours;
  store.set('dash.hours', dashHours);
  markDashButtons();
  loadDashboard();
});
$('#dash').addEventListener('click', (e) => { if (e.target.closest('[data-close]')) $('#dash').classList.add('hidden'); });

// Keep it fresh while open; let Back/Home close it like the other sheets.
setInterval(() => { if (!$('#dash').classList.contains('hidden')) loadDashboard(); }, 5 * 60 * 1000);
const prevClose = window.onBackPressed;
window.onBackPressed = () => { $('#dash').classList.add('hidden'); if (prevClose) prevClose(); };
const prevHome = window.onHomePressed;
window.onHomePressed = () => { $('#dash').classList.add('hidden'); if (prevHome) prevHome(); };
