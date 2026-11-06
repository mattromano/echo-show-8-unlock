'use strict';

/* ------------------------------------------------------------------
 * Quote of the day: one Kindle highlight per day from the Office Pi
 * (pi/daily-quote, Readwise). Shown under the date, clipped to a few
 * lines; tap it for the whole quote with the book and author.
 * Uses helpers from app.js ($, store, fetchJson, closeSheets).
 * ------------------------------------------------------------------ */

const quoteUrl = () => store.get('quote.url', 'http://192.168.4.34:8767').replace(/\/+$/, '') + '/quote';
const qEsc = (t) => String(t).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));
const todayIso = () => { const d = new Date(); return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`; };

function quoteSource(q) {
  return [q.title, q.author].filter(Boolean).join(' · ');
}

function renderQuote(q) {
  const el = $('#quote');
  if (!q || !q.text) { el.classList.add('hidden'); return; }
  el.innerHTML = `<div class="q-text">“${qEsc(q.text)}”</div><div class="q-src">${qEsc(quoteSource(q))}</div>`;
  el.classList.remove('hidden');
  $('#quote-full').textContent = `“${q.text}”`;
  $('#quote-book').textContent = q.title || '';
  $('#quote-author').textContent = q.author || '';
}

async function refreshQuote() {
  const last = store.get('quote.last', null);
  if (last && last.date === todayIso()) { renderQuote(last); return; }
  try {
    const q = await fetchJson(quoteUrl(), {}, 15000);
    if (q && q.text) store.set('quote.last', q);
    renderQuote(q);
  } catch (e) {
    renderQuote(last); // Pi unreachable: keep showing the last quote we had
  }
}

$('#quote').addEventListener('click', () => { closeSheets(); $('#quote-sheet').classList.remove('hidden'); });
$('#quote-sheet').addEventListener('click', (e) => { if (e.target.closest('[data-close]')) $('#quote-sheet').classList.add('hidden'); });
{
  const prevBack = window.onBackPressed;
  window.onBackPressed = () => { $('#quote-sheet').classList.add('hidden'); if (prevBack) prevBack(); };
  const prevHome = window.onHomePressed;
  window.onHomePressed = () => { $('#quote-sheet').classList.add('hidden'); if (prevHome) prevHome(); };
}

refreshQuote();
// Cheap check: only asks the Pi when the cached quote is from an earlier day.
setInterval(refreshQuote, 10 * 60 * 1000);
