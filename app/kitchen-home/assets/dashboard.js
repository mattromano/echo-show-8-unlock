'use strict';

/* ------------------------------------------------------------------
 * Temperature history dashboard. Data comes from the logger on the
 * Office Pi (pi/temp-logger), which records every room plus Outside
 * every 5 minutes. Opened by tapping the room temperatures.
 * Uses helpers from app.js ($, store, fetchJson, closeSheets).
 * ------------------------------------------------------------------ */

const loggerUrl = () => store.get('logger.url', 'http://192.168.4.34:8766').replace(/\/+$/, '');
// Colours for red-green colour blindness: orange vs light blue (yellow-blue contrast) and white vs grey
// (light-dark contrast). Bedroom is white because pink and yellow looked like the blue and orange.
// Outside is a neutral grey dashed line, and every line is also labelled with its name at the right end,
// so nothing depends on telling colours apart.
const ROOM_COLORS = { Office: '#E69F00', 'Living room': '#56B4E9', Bedroom: '#FFFFFF', Outside: '#BBBBBB' };
// Outside is told apart by its dashes, not its colour: dashed line, dashed outline bar, dashed swatch.
const OUTSIDE_BAR = ' fill-opacity=".18" stroke="#BBBBBB" stroke-width="1.5" stroke-dasharray="3 2"';
const swatch = (r, c) => (r === 'Outside'
  ? `width:16px;height:0;border-radius:0;border-top:2px dashed ${c}`
  : `background:${c}`);
const roomColor = (r, i) => ROOM_COLORS[r] || ['#F0E442', '#009E73', '#D55E00'][i % 3];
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

const gapLimit = (hours) => Math.max(900, hours * 3600 / 100); // a longer gap breaks the line (a Pi was offline)

/* Three views of the same readings (same as the phone page, pi/temp-logger/dashboard.html):
 *   Lines    - the readings. 7 d / 30 d are lightly smoothed so heating spikes don't tangle the lines.
 *   Average  - a moving average over a long window (2 h / 1 day / 3 days): just the trend.
 *   High/Low - a bar per room for each day (24 h: each 3 hours) from its lowest to its highest reading. */
const LINE_WIN = (h) => (h <= 24 ? 0 : h <= 168 ? 4 : 12) * 3600;
const AVG_WIN = (h) => (h <= 24 ? 2 : h <= 168 ? 24 : 72) * 3600;

// Averages each point with its neighbours within ±win/2, never across a gap. With `taper` the window narrows
// toward the ends of each run so the line finishes exactly on the current reading.
function smoothSeries(pts, hours, win, taper) {
  if (!win || pts.length < 3) return pts;
  const out = [];
  for (let s = 0; s < pts.length;) {
    let e = s;
    while (e + 1 < pts.length && pts[e + 1][0] - pts[e][0] <= gapLimit(hours)) e++;
    for (let i = s; i <= e; i++) {
      const t = pts[i][0], half = taper ? Math.min(win / 2, t - pts[s][0], pts[e][0] - t) : win / 2;
      let sum = 0, n = 0;
      for (let j = i; j >= s && t - pts[j][0] <= half; j--) { sum += pts[j][1]; n++; }
      for (let j = i + 1; j <= e && pts[j][0] - t <= half; j++) { sum += pts[j][1]; n++; }
      out.push([t, sum / n]);
    }
    s = e + 1;
  }
  return out;
}

// Local midnights between t0 and t1, every `every` days (setDate keeps them on midnight across DST).
function midnights(t0, t1, every) {
  const out = [], d = new Date(t0 * 1000);
  for (d.setHours(24, 0, 0, 0); d.getTime() / 1000 < t1; d.setDate(d.getDate() + every)) out.push(d.getTime() / 1000);
  return out;
}

// High/Low: split the range into local days (24 h: 3-hour blocks) and find each room's low and high in each.
// Points are [ts, avg, min, max]; the logger sends each bucket's true min/max, so these are real extremes.
function hiLoGroups(series, t0, t1, hours) {
  const starts = [], d = new Date(t0 * 1000);
  if (hours <= 24) d.setHours(Math.floor(d.getHours() / 3) * 3, 0, 0, 0); else d.setHours(0, 0, 0, 0);
  for (;;) {
    starts.push(d.getTime() / 1000);
    if (d.getTime() / 1000 >= t1) break;
    if (hours <= 24) d.setHours(d.getHours() + 3); else d.setDate(d.getDate() + 1);
  }
  const groups = starts.slice(0, -1).map((s, i) => ({ s, e: starts[i + 1], rooms: {} }));
  Object.keys(series).forEach((n) => {
    let gi = 0;
    series[n].forEach((p) => {
      while (gi < groups.length - 1 && p[0] >= groups[gi].e) gi++;
      const g = groups[gi];
      if (p[0] < g.s || p[0] >= g.e) return;
      const r = g.rooms[n] || (g.rooms[n] = [Infinity, -Infinity]);
      r[0] = Math.min(r[0], p[2]); r[1] = Math.max(r[1], p[3]);
    });
  });
  return groups.filter((g) => Object.keys(g.rooms).length);
}

/** Draws the chart into an <svg>. series: {name: [[ts, avg, min, max], ...]}; view: 'lines' | 'avg' | 'hilo' */
function drawChart(svg, series, hours, unit, view) {
  const W = svg.clientWidth || 900, H = svg.clientHeight || 260;
  const hilo = view === 'hilo';
  const padL = 36, padR = hilo ? 10 : 96, padT = 8, padB = 20;
  svg.setAttribute('viewBox', `0 0 ${W} ${H}`);
  const names = Object.keys(series).filter((n) => series[n].length);
  if (!names.length) { svg.innerHTML = `<text x="${W / 2}" y="${H / 2}" text-anchor="middle">No data yet</text>`; return; }
  let t1 = Date.now() / 1000;
  // Long ranges start at the first reading when there isn't that much history yet, instead of leaving it blank.
  const asked = t1 - hours * 3600;
  let t0 = asked;
  if (hours > 24) t0 = Math.max(t0, Math.min.apply(null, names.map((n) => series[n][0][0])) - 3600);
  const lines = {};
  let groups = null, lo = Infinity, hi = -Infinity;
  if (hilo) {
    groups = hiLoGroups(series, t0, t1, hours);
    // Whole days (3-hour blocks at 24 h): drop a first one the range cut in half, and run the axis to the end of today's.
    if (groups.length > 1 && groups[0].s < asked) groups.shift();
    if (groups.length) { t0 = groups[0].s; t1 = groups[groups.length - 1].e; }
    groups.forEach((gr) => names.forEach((n) => { const r = gr.rooms[n]; if (r) { lo = Math.min(lo, r[0]); hi = Math.max(hi, r[1]); } }));
  } else {
    names.forEach((n) => {
      lines[n] = view === 'avg' ? smoothSeries(series[n], hours, AVG_WIN(hours), false)
        : smoothSeries(series[n], hours, LINE_WIN(hours), true);
      lines[n].forEach((p) => { lo = Math.min(lo, p[1]); hi = Math.max(hi, p[1]); });
    });
  }
  // Round gridlines (every 1, 2, 5, 10, 20 or 25 units), snapped to what's actually drawn with no extra padding.
  const span = Math.max(2, hi - lo);
  const ystep = [1, 2, 5, 10, 20, 25].find((s) => span * 1.2 / s <= 6) || 50;
  lo = Math.floor(lo / ystep) * ystep; hi = Math.max(Math.ceil(hi / ystep) * ystep, lo + ystep);
  if (unit === '%') { lo = Math.max(0, lo); hi = Math.min(100, hi); }
  const x = (t) => padL + (t - t0) / (t1 - t0) * (W - padL - padR);
  const y = (v) => padT + (hi - v) / (hi - lo) * (H - padT - padB);

  let g = '';
  // Humidity: shade everything above 60% as "too humid", bounded by a dashed line at 60%.
  if (unit === '%' && hi > HUMID) {
    const top = y(hi), b60 = y(Math.max(lo, HUMID));
    g += `<rect x="${padL}" y="${top}" width="${W - padL - padR}" height="${Math.max(0, b60 - top)}" fill="rgba(255,255,255,.06)"/>`
      + (lo < HUMID ? `<line x1="${padL}" x2="${W - padR}" y1="${b60}" y2="${b60}" stroke="rgba(255,255,255,.45)" stroke-dasharray="2 4"/>` : '')
      + `<text x="${padL + 8}" y="${top + 15}" style="fill:rgba(255,255,255,.6)">too humid (over ${HUMID}%)</text>`;
  }
  for (let v = lo; v <= hi; v += ystep) {
    g += `<line x1="${padL}" x2="${W - padR}" y1="${y(v)}" y2="${y(v)}" stroke="rgba(255,255,255,.07)"/>`
      + `<text x="${padL - 6}" y="${y(v) + 4}" text-anchor="end">${v}${unit}</text>`;
  }
  if (hilo) {
    // A faint line between days (blocks), each labelled under its bars: hour at 24 h, weekday at 7 d, date at 30 d.
    const every = hours <= 168 ? 1 : Math.ceil(groups.length / 8);
    groups.forEach((gr, i) => {
      if (i) g += `<line x1="${x(gr.s)}" x2="${x(gr.s)}" y1="${padT}" y2="${H - padB}" stroke="rgba(255,255,255,.07)"/>`;
      if ((groups.length - 1 - i) % every) return; // keep today labelled
      const label = hours <= 24 ? fmtTick(gr.s, 24) : hours <= 168
        ? new Date(gr.s * 1000).toLocaleDateString('en-US', { weekday: 'short' }) : fmtTick(gr.s, hours);
      g += `<text x="${x((gr.s + gr.e) / 2)}" y="${H - 4}" text-anchor="middle">${label}</text>`;
    });
  } else if (hours <= 24) {
    const ticks = 6;
    for (let i = 0; i <= ticks; i++) {
      const t = t0 + (t1 - t0) * i / ticks;
      g += `<text x="${x(t)}" y="${H - 4}" text-anchor="${i === 0 ? 'start' : i === ticks ? 'end' : 'middle'}">${fmtTick(t, hours)}</text>`;
    }
  } else {
    // Faint line at midnight; 7 d names the day in the middle of it, 30 d dates the line (about 8 labels).
    const week = hours <= 168;
    midnights(t0, t1, week ? 1 : Math.ceil((t1 - t0) / 86400 / 8)).forEach((t) => {
      g += `<line x1="${x(t)}" x2="${x(t)}" y1="${padT}" y2="${H - padB}" stroke="rgba(255,255,255,.07)"/>`;
      const lt = week ? t + 12 * 3600 : t;
      if (x(lt) < padL + 14 || x(lt) > W - padR - 14) return;
      const label = week ? new Date(lt * 1000).toLocaleDateString('en-US', { weekday: 'short' }) : fmtTick(lt, hours);
      g += `<text x="${x(lt)}" y="${H - 4}" text-anchor="middle">${label}</text>`;
    });
  }
  if (hilo) {
    // One rounded bar per room in each day, side by side in legend order; Outside is a faint bar with a dashed outline.
    groups.forEach((gr) => {
      const slot = x(gr.e) - x(gr.s), n = names.length;
      const bw = Math.max(2, Math.min(18, slot * 0.62 / (n + (n - 1) * 0.35))), gap = bw * 0.35;
      const tw = n * bw + (n - 1) * gap, cx = x((gr.s + gr.e) / 2);
      names.forEach((nm, i) => {
        const r = gr.rooms[nm];
        if (!r) return;
        const top = y(r[1]), h = Math.max(bw, y(r[0]) - top);
        g += `<rect x="${(cx - tw / 2 + i * (bw + gap)).toFixed(1)}" y="${top.toFixed(1)}" width="${bw.toFixed(1)}" height="${h.toFixed(1)}"`
          + ` rx="${(bw / 2).toFixed(1)}" fill="${roomColor(nm, i)}"${nm === 'Outside' ? OUTSIDE_BAR : ''}/>`;
      });
    });
    svg.innerHTML = g;
    return;
  }
  names.forEach((n, i) => {
    const pts = lines[n];
    let d = '';
    let prev = null;
    pts.forEach((p) => {
      const gap = prev && p[0] - prev[0] > gapLimit(hours);
      d += `${!prev || gap ? 'M' : 'L'}${x(p[0]).toFixed(1)},${y(p[1]).toFixed(1)}`;
      prev = p;
    });
    g += `<path d="${d}" fill="none" stroke="${roomColor(n, i)}" stroke-width="${n === 'Outside' ? 1.6 : view === 'avg' ? 2.6 : 2.2}"`
      + `${n === 'Outside' ? ' stroke-dasharray="5 4"' : ''} stroke-linejoin="round" stroke-linecap="round"/>`;
  });
  // Name each line at its right end; nudge labels apart when lines finish close together.
  const labels = names.map((n, i) => {
    const last = lines[n][lines[n].length - 1];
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

// What the one big chart shows: 'temp', 'hum' or 'pres' (barometric pressure, Office Sense HAT), drawn as
// 'lines', 'avg' or 'hilo'. The last fetch is kept so switching redraws instantly.
let dashMetric = store.get('dash.metric', 'temp');
let dashView = store.get('dash.view', 'lines');
let dashOutside = store.get('dash.outside', false); // hidden by default: it squashes the indoor lines
let dashData = null;
let dashComfort = null; // the logger's /comfort: dew points, damp-air runs, pressure trend
const HUMID = 60; // % RH above which a room counts as too humid (matches the logger)
const TREND = { rising: '↑', falling: '↓', steady: '→' };
const fmtDur = (s) => (s < 86400 ? (s / 3600).toFixed(1) + ' h' : (s / 86400).toFixed(1) + ' d');

function renderDashboard() {
  if (!dashData) return;
  const { rooms, temps, hums, pres } = dashData;
  const hum = dashMetric === 'hum', isPres = dashMetric === 'pres';
  // Outside can be hidden so the indoor lines get the whole vertical scale.
  const series = Object.assign({}, hum ? hums : isPres ? pres : temps);
  if (!dashOutside) delete series.Outside;
  const unit = hum ? '%' : isPres ? '' : '°';
  const fmt = (v) => (hum ? Math.round(v) + '%' : isPres ? v.toFixed(1) + ' hPa' : v.toFixed(1) + '°');
  const cr = (dashComfort && dashComfort.rooms) || {}, pr = (dashComfort && dashComfort.pressure) || {};
  $('#dash-legend').innerHTML = rooms.filter((r) => series[r]).map((r) => {
    const s = series[r], c = cr[r], p = pr[r];
    let v = fmt(s[s.length - 1][1]), extra = '';
    if (isPres && p) {
      // inHg up front, hPa and the 3-hour trend beside it.
      v = p.inhg.toFixed(2) + ' inHg';
      extra = `${p.hpa.toFixed(1)} hPa · ${p.trend ? `${TREND[p.trend]} ${p.trend}` : 'trend after 3 h of data'}`;
    } else if (!isPres && c && c.dew_point_f !== null && c.dew_point_f !== undefined) {
      extra = `dew ${c.dew_point_f.toFixed(0)}°`;
      if (c.humid_since && c.humid_warning) extra += ` · ⚠ over ${HUMID}% ${fmtDur(dashComfort.ts - c.humid_since)}`;
    }
    const range = `${fmt(Math.min.apply(null, s.map((q) => q[2])))}–${fmt(Math.max.apply(null, s.map((q) => q[3])))}`;
    return `<div class="dl${c && c.humid_warning && !isPres ? ' warn' : ''}"><span class="dot" style="${swatch(r, roomColor(r, rooms.indexOf(r)))}"></span>`
      + `<span class="n">${r}</span><span class="v">${v}</span>`
      + `<span class="mm">${isPres ? extra : range + (extra ? ' · ' + extra : '')}</span></div>`;
  }).join('');
  // Draw after layout so the SVG has its real size.
  requestAnimationFrame(() => drawChart($('#dash-svg'), series, dashData.hours, unit, dashView));
}

// An older logger sends [ts, temp, hum] only; then min and max just repeat the average.
const orDefault = (v, d) => (v === null || v === undefined ? d : v);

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
  const temps = {}, hums = {}, pres = data.pressure || {}; // pressure points are already [ts, avg, min, max]
  rooms.forEach((r) => {
    temps[r] = data.series[r].map((p) => [p[0], p[1], orDefault(p[3], p[1]), orDefault(p[4], p[1])]);
    const h = data.series[r].filter((p) => p[2] !== null).map((p) => [p[0], p[2], orDefault(p[5], p[2]), orDefault(p[6], p[2])]);
    if (h.length) hums[r] = h;
  });
  Object.keys(pres).forEach((r) => { if (rooms.indexOf(r) < 0) rooms.push(r); });
  dashData = { rooms, temps, hums, pres, hours: dashHours };
  renderDashboard();
  // Dew points, damp-air runs and the pressure trend; the chart doesn't wait for it.
  try { dashComfort = await fetchJson(`${loggerUrl()}/comfort`, {}, 8000); renderDashboard(); } catch (e) { /* older logger */ }
}

function markDashButtons() {
  document.querySelectorAll('#dash-range button').forEach((b) => b.classList.toggle('on', +b.dataset.hours === dashHours));
  document.querySelectorAll('#dash-metric button').forEach((b) => b.classList.toggle('on', b.dataset.metric === dashMetric));
  document.querySelectorAll('#dash-view button').forEach((b) => b.classList.toggle('on', b.dataset.view === dashView));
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

$('#dash-view').addEventListener('click', (e) => {
  const b = e.target.closest('[data-view]');
  if (!b) return;
  dashView = b.dataset.view;
  store.set('dash.view', dashView);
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
