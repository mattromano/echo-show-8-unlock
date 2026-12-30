/* Heavy-rain alert: a full-screen card from rain-views on the 8gigapi (/alert, heavy.py). RainWatcher.java long-polls
 * it and calls window.onRainAlert(alert) for a new alert (bringing Kitchen Home to the front) or fresh numbers for the
 * card on screen. The card closes itself after 5 minutes; a quake card always sits above it.
 * Alert: {id, rev, kind, time, updated, time_text, amount, rate, peak, source, test}
 * Sound: two soft falling tones when it first appears, silent from 10 PM to 7 AM.
 */
const RAINALERT = { quiet: { from: 22, to: 7 }, closeMs: 5 * 60000 };
let rainAlertShown = null, rainAlertRev = 0, rainAlertTimer = null;

function rainChime() {
  const h = new Date().getHours();
  if (h >= RAINALERT.quiet.from || h < RAINALERT.quiet.to) return;
  try {
    audioCtx = audioCtx || new (window.AudioContext || window.webkitAudioContext)();
    if (audioCtx.state === 'suspended') audioCtx.resume();
    const t0 = audioCtx.currentTime;
    [[0, 880], [0.35, 587], [1.3, 880], [1.65, 587]].forEach(([dt, f]) => {
      const o = audioCtx.createOscillator(), g = audioCtx.createGain();
      o.type = 'sine'; o.frequency.value = f;
      g.gain.setValueAtTime(0.0001, t0 + dt);
      g.gain.exponentialRampToValueAtTime(0.5, t0 + dt + 0.03);
      g.gain.exponentialRampToValueAtTime(0.0001, t0 + dt + 0.6);
      o.connect(g).connect(audioCtx.destination); o.start(t0 + dt); o.stop(t0 + dt + 0.65);
    });
  } catch (e) { /* no audio: the card still shows */ }
}

function rainAlertClose() {
  if (rainAlertShown && window.Native && Native.dismissRain) Native.dismissRain(rainAlertShown);
  $('#rainalert').classList.add('hidden');
  clearTimeout(rainAlertTimer);
  rainAlertShown = null;
}

window.onRainAlert = (a) => {
  if (!a || !a.id) return;
  const fresh = rainAlertShown !== a.id;
  if (!fresh && (a.rev || 0) < rainAlertRev) return;      // an older copy
  rainAlertShown = a.id; rainAlertRev = a.rev || 0;
  const n = (v) => (v == null ? '–' : Number(v).toFixed(2));
  $('#rainalert-head').textContent = (a.test ? 'Test: ' : '') + 'Heavy rain';
  $('#rainalert-when').textContent = a.time_text || '';
  $('#rainalert-stats').innerHTML = [[n(a.amount) + ' in', 'Last 15 minutes', ''], [n(a.rate) + ' in/h', 'Falling now', '']]
    .map((s) => `<div class="qs"><b>${s[0]}</b><span>${s[1]}</span><i>${s[2]}</i></div>`).join('');
  $('#rainalert-extra').textContent = a.source ? 'Station: ' + a.source : '';
  if (!fresh) return;
  hideSaver && hideSaver();
  closeSheets && closeSheets();
  $('#rainalert').classList.remove('hidden');
  rainChime();
  clearTimeout(rainAlertTimer);
  rainAlertTimer = setTimeout(rainAlertClose, RAINALERT.closeMs);
};

$('#rainalert-close').addEventListener('click', rainAlertClose);
$('#rainalert-report').addEventListener('click', () => { rainAlertClose(); rainOpen('report'); });
