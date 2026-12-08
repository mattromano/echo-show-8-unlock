/* Earthquake alert: a full-screen card from the Office Pi's desk seismograph (desk-sense /alert).
 * QuakeWatcher.java long-polls the Pi and calls window.onQuakeAlert(alert) for a new alert (bringing Kitchen Home
 * to the front) or each update to the one on screen. The card stays until Close; closed alerts are remembered
 * natively and never come back. A local alert fills in as evidence lands (a.stage): detected (Office Pi + Kitchen
 * phone, within about a second of the shaking) -> stations (LAX fire / Playa del Rey seismometers moved, ~5 s)
 * -> distance (the quake's distance from the LAX station by its S-P timing: shown, not used for the magnitude) -> usgs (published, usually 1-3 min). withdrawn: the stations stayed still,
 * so it wasn't a quake; the card says so and closes itself.
 * Alert: {id, rev, kind: local|usgs, status: detected|confirmed|unconfirmed|withdrawn, stage, time, why,
 *   est: {mmi, mmi_text, mag, assumed_km, lax_km}, measured: {peak_mg, dur_s, snr},
 *   stations: {dev: peak_mg}, usgs: {mag, place, dist_km, depth_km, time, cdi, felt}, trace}
 * Sound: a short three-tone alert when it first appears; quiet from 10 PM to 7 AM unless the shaking is
 * estimated at MMI IV+ or USGS says M4.0+.
 */
const QUAKE = { quiet: { from: 22, to: 7 } };
const QROMAN = ['', 'I', 'II', 'III', 'IV', 'V', 'VI', 'VII', 'VIII', 'IX', 'X'];
const qRoman = (m) => (m == null ? '–' : QROMAN[Math.max(1, Math.min(10, Math.round(m)))]);
const quakeEsc = (s) => String(s == null ? '' : s).replace(/[&<>"']/g, (c) => '&#' + c.charCodeAt(0) + ';');
let quakeShown = null;      // id on screen
let quakeData = null;
let quakeAgoTimer = null;
let quakeHideTimer = null;
const QSTATION = { 'lax-fire': 'LAX fire station', 'playa-del-rey': 'Playa del Rey' };

function quakeChime(a) {
  const h = new Date().getHours();
  const quiet = h >= QUAKE.quiet.from || h < QUAKE.quiet.to;
  const big = (a.est && a.est.mmi >= 3.5) || (a.usgs && a.usgs.mag >= 4.0);
  if (quiet && !big) return;
  try {
    audioCtx = audioCtx || new (window.AudioContext || window.webkitAudioContext)();
    if (audioCtx.state === 'suspended') audioCtx.resume();
    const t0 = audioCtx.currentTime;
    [[0, 660], [0.28, 880], [0.56, 1100], [1.4, 660], [1.68, 880], [1.96, 1100]].forEach(([dt, f]) => {
      const o = audioCtx.createOscillator(), g = audioCtx.createGain();
      o.type = 'triangle'; o.frequency.value = f;
      g.gain.setValueAtTime(0.0001, t0 + dt);
      g.gain.exponentialRampToValueAtTime(0.7, t0 + dt + 0.02);
      g.gain.exponentialRampToValueAtTime(0.0001, t0 + dt + 0.25);
      o.connect(g).connect(audioCtx.destination); o.start(t0 + dt); o.stop(t0 + dt + 0.27);
    });
  } catch (e) { /* no audio: the card still shows */ }
}

function quakeAgo(t) {
  const s = Math.max(0, Date.now() / 1000 - t);
  if (s < 90) return 'just now';
  if (s < 3600) return Math.round(s / 60) + ' min ago';
  return Math.floor(s / 3600) + ' h ' + Math.round((s % 3600) / 60) + ' min ago';
}

function quakeTrace(a) {
  const cv = $('#quake-trace'), tr = a.trace;
  const W = cv.clientWidth, H = cv.clientHeight;
  cv.width = W * 2; cv.height = H * 2;
  const c = cv.getContext('2d'); c.scale(2, 2); c.clearRect(0, 0, W, H);
  if (!tr || !tr.mg || !tr.mg.length) { cv.style.visibility = 'hidden'; return; }
  cv.style.visibility = 'visible';
  const top = Math.max(...tr.mg) * 1.1 || 1, n = tr.mg.length;
  const col = a.status === 'confirmed' ? '#56B4E9' : '#E69F00';
  c.beginPath(); c.moveTo(0, H);
  tr.mg.forEach((v, i) => c.lineTo(i / (n - 1) * W, H - v / top * (H - 4)));
  c.lineTo(W, H); c.closePath();
  c.fillStyle = col + '55'; c.fill(); c.strokeStyle = col; c.lineWidth = 1.5; c.stroke();
  c.fillStyle = 'rgba(255,255,255,.6)'; c.font = '13px sans-serif'; c.textAlign = 'right';
  c.fillText(top.toFixed(1) + ' mg', W - 4, 14);
}

function renderQuake(a) {
  const el = $('#quake'), u = a.usgs || {}, est = a.est || {}, m = a.measured || {};
  el.className = 'quake ' + a.status;
  const st = Object.entries(a.stations || {}).map(([d, v]) => `${QSTATION[d] || d} ${v.toFixed(1)} mg`).join(', ');
  const head = a.status === 'withdrawn' ? 'Not an earthquake' :
    a.status === 'unconfirmed' ? 'Shaking detected' : 'Earthquake detected';
  const sub = a.status === 'withdrawn' ? quakeEsc(a.why || 'The seismic stations didn’t move.')
    : a.status === 'confirmed'
      ? (u.mag != null ? `USGS: M${u.mag.toFixed(2)} · ${quakeEsc(u.place)}` : 'Confirmed by USGS')
      : a.status === 'unconfirmed' ? 'USGS hasn’t reported a quake. Probably something at the desk.'
        : st ? `Seismic stations shaking too (${quakeEsc(st)}) · waiting for USGS…`
          : a.kind === 'local' && a.agree && a.agree.fast ? 'Kitchen and Office sensors both shaking · checking seismic stations…'
            : 'Checking with USGS…';
  const stats = [
    [qRoman(est.mmi), 'Est. intensity (MMI)', est.mmi_text || ''],
    [est.mag != null ? 'M' + est.mag.toFixed(2) : '–', 'Est. magnitude',
      (est.assumed_km ? `if ~${Math.round(est.assumed_km)} km away` : 'from the desk + USGS distance') +
        (est.lax_km != null && u.mag == null ? ` · ~${Math.round(est.lax_km)} km from LAX station` : '')],
    [m.peak_mg != null ? m.peak_mg + ' mg' : '–', 'Peak shaking', m.dur_s ? `${m.dur_s} s long` : (m.snr ? `${m.snr}× background` : '')],
  ];
  if (u.mag != null) stats.push([u.dist_km + ' km', 'Distance', `${u.depth_km} km deep`]);
  $('#quake-head').textContent = (a.test ? 'Test: ' : '') + head;
  $('#quake-sub').innerHTML = sub;
  $('#quake-stats').innerHTML = stats.map((s) => `<div class="qs"><b>${quakeEsc(s[0])}</b><span>${quakeEsc(s[1])}</span><i>${quakeEsc(s[2])}</i></div>`).join('');
  const extra = [];
  if (u.cdi) extra.push(`People nearby reported intensity ${qRoman(u.cdi)} (${u.felt || 0} reports)`);
  if (u.verdict) extra.push(`Desk: ${u.verdict}${u.snr ? ' (' + u.snr + '× background)' : ''}`);
  $('#quake-extra').textContent = extra.join(' · ');
  const when = new Date(a.time * 1000).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit', second: '2-digit' });
  $('#quake-when').textContent = when + ' · ' + quakeAgo(a.time);
  quakeTrace(a);
}

window.onQuakeAlert = (a) => {
  if (!a || !a.id) return;
  if (quakeData && quakeData.id === a.id && (a.rev || 0) < (quakeData.rev || 0)) return;   // an older copy
  const fresh = quakeShown !== a.id;
  quakeShown = a.id; quakeData = a;
  hideSaver && hideSaver();
  closeSheets && closeSheets();
  $('#quake').classList.remove('hidden');
  renderQuake(a);
  if (fresh && a.status !== 'withdrawn') quakeChime(a);
  clearTimeout(quakeHideTimer);
  if (a.status === 'withdrawn') quakeHideTimer = setTimeout(() => $('#quake-close').click(), 20000);
  clearInterval(quakeAgoTimer);
  quakeAgoTimer = setInterval(() => { if (quakeData) $('#quake-when').textContent =
    new Date(quakeData.time * 1000).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit', second: '2-digit' }) + ' · ' + quakeAgo(quakeData.time); }, 30000);
};

$('#quake-close').addEventListener('click', () => {
  if (quakeShown && window.Native && Native.dismissQuake) Native.dismissQuake(quakeShown);
  $('#quake').classList.add('hidden');
  clearInterval(quakeAgoTimer); clearTimeout(quakeHideTimer);
  quakeShown = null; quakeData = null;
});
