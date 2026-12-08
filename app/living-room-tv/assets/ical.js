'use strict';

/* ICS parsing and recurrence for the screensaver calendar, copied from kitchen-home/assets/calendar.js
 * (lines 21-282: CAL, time zones, parseIcs, RRULE expansion, occurrences). Keep the two in step. */
const CAL = {
  days: 4,                       // today + 3
  refreshMs: 10 * 60 * 1000,
  palette: ['#4ea1ff', '#34c47c', '#f2b45a', '#e5677a', '#b48cff', '#3fc6c6'],
};

/* ------------------------------ time zones ------------------------------ */
const WIN_TZ = {
  'Pacific Standard Time': 'America/Los_Angeles', 'Mountain Standard Time': 'America/Denver',
  'US Mountain Standard Time': 'America/Phoenix', 'Central Standard Time': 'America/Chicago',
  'Eastern Standard Time': 'America/New_York', 'Alaskan Standard Time': 'America/Anchorage',
  'Hawaiian Standard Time': 'Pacific/Honolulu', 'Atlantic Standard Time': 'America/Halifax',
  'GMT Standard Time': 'Europe/London', 'Greenwich Standard Time': 'Atlantic/Reykjavik',
  'W. Europe Standard Time': 'Europe/Berlin', 'Romance Standard Time': 'Europe/Paris',
  'Central Europe Standard Time': 'Europe/Budapest', 'Central European Standard Time': 'Europe/Warsaw',
  'E. Europe Standard Time': 'Europe/Bucharest', 'India Standard Time': 'Asia/Kolkata',
  'China Standard Time': 'Asia/Shanghai', 'Tokyo Standard Time': 'Asia/Tokyo',
  'AUS Eastern Standard Time': 'Australia/Sydney', 'UTC': 'UTC', 'Coordinated Universal Time': 'UTC',
};
const fmtCache = {};
function zoneName(tzid) {
  if (!tzid) return null;
  const t = tzid.replace(/^"|"$/g, '').replace(/^\/[^/]*\//, ''); // strip quotes / "/mozilla.org/..." prefixes
  if (WIN_TZ[t]) return WIN_TZ[t];
  try { new Intl.DateTimeFormat('en-US', { timeZone: t }); return t; } catch (e) { return null; }
}
function tzOffsetMs(utcMs, tz) {
  let f = fmtCache[tz];
  if (!f) {
    f = fmtCache[tz] = new Intl.DateTimeFormat('en-US', {
      timeZone: tz, hourCycle: 'h23', year: 'numeric', month: 'numeric', day: 'numeric',
      hour: 'numeric', minute: 'numeric', second: 'numeric',
    });
  }
  const p = {};
  f.formatToParts(new Date(utcMs)).forEach((x) => { p[x.type] = +x.value; });
  return Date.UTC(p.year, p.month - 1, p.day, p.hour % 24, p.minute, p.second) - utcMs;
}
/** Wall-clock fields in `tz` (null = device local) → epoch ms. */
function wallToMs(y, mo, d, h, mi, s, tz) {
  if (tz === 'UTC') return Date.UTC(y, mo, d, h, mi, s);
  if (!tz) return new Date(y, mo, d, h, mi, s).getTime();
  const guess = Date.UTC(y, mo, d, h, mi, s);
  let ms = guess - tzOffsetMs(guess, tz);
  const off2 = tzOffsetMs(ms, tz);
  if (guess - off2 !== ms) ms = guess - off2;
  return ms;
}

/* ------------------------------ ICS parsing ----------------------------- */
function parseProp(line) {
  // NAME;PARAM=V;PARAM="V:x":VALUE   (colon inside quotes doesn't end the name part)
  let i = 0, q = false;
  for (; i < line.length; i++) {
    const c = line[i];
    if (c === '"') q = !q;
    else if (c === ':' && !q) break;
  }
  const head = line.slice(0, i), value = line.slice(i + 1);
  const parts = head.split(';');
  const params = {};
  parts.slice(1).forEach((p) => {
    const k = p.indexOf('=');
    if (k > 0) params[p.slice(0, k).toUpperCase()] = p.slice(k + 1).replace(/^"|"$/g, '');
  });
  return { name: parts[0].toUpperCase(), params, value };
}
const unescapeText = (s) => s.replace(/\\n/gi, ' ').replace(/\\([,;\\])/g, '$1').trim();

/** "20261105" / "20261105T093000" / "...Z" → {y,mo,d,h,mi,s,allDay,tz} */
function parseDate(value, params) {
  const m = /^(\d{4})(\d{2})(\d{2})(?:T(\d{2})(\d{2})(\d{2})?(Z)?)?/.exec(value.trim());
  if (!m) return null;
  const allDay = !m[4] || (params && params.VALUE === 'DATE');
  return {
    y: +m[1], mo: +m[2] - 1, d: +m[3],
    h: allDay ? 0 : +m[4], mi: allDay ? 0 : +m[5], s: allDay ? 0 : +(m[6] || 0),
    allDay, tz: m[7] ? 'UTC' : allDay ? null : zoneName(params && params.TZID),
  };
}
const dtMs = (dt) => wallToMs(dt.y, dt.mo, dt.d, dt.h, dt.mi, dt.s, dt.allDay ? null : dt.tz);

function parseDuration(v) {
  const m = /^([+-])?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?$/.exec(v.trim());
  if (!m) return 0;
  const ms = ((+m[2] || 0) * 7 * 86400 + (+m[3] || 0) * 86400 + (+m[4] || 0) * 3600 + (+m[5] || 0) * 60 + (+m[6] || 0)) * 1000;
  return m[1] === '-' ? -ms : ms;
}

function parseIcs(text) {
  const lines = text.replace(/\r\n?/g, '\n').replace(/\n[ \t]/g, '').split('\n');
  const events = [];
  let ev = null, depth = 0;
  for (const raw of lines) {
    if (!raw) continue;
    if (raw === 'BEGIN:VEVENT') { ev = { exdates: [] }; depth = 0; continue; }
    if (!ev) continue;
    if (raw.startsWith('BEGIN:')) { depth++; continue; }       // VALARM etc.
    if (raw.startsWith('END:') && depth) { depth--; continue; }
    if (raw === 'END:VEVENT') { if (ev.start) events.push(ev); ev = null; continue; }
    if (depth) continue;
    const p = parseProp(raw);
    switch (p.name) {
      case 'UID': ev.uid = p.value; break;
      case 'SUMMARY': ev.title = unescapeText(p.value); break;
      case 'LOCATION': ev.location = unescapeText(p.value); break;
      case 'STATUS': ev.status = p.value.toUpperCase(); break;
      case 'DTSTART': ev.start = parseDate(p.value, p.params); break;
      case 'DTEND': ev.end = parseDate(p.value, p.params); break;
      case 'DURATION': ev.duration = parseDuration(p.value); break;
      case 'RRULE': ev.rrule = p.value; break;
      case 'RECURRENCE-ID': ev.recurId = parseDate(p.value, p.params); break;
      case 'EXDATE': p.value.split(',').forEach((v) => { const d = parseDate(v, p.params); if (d) ev.exdates.push(d); }); break;
      case 'TRANSP': ev.transp = p.value; break;
      default: break;
    }
  }
  return events;
}

/* ---------------------------- recurrence ------------------------------- */
const WD = { SU: 0, MO: 1, TU: 2, WE: 3, TH: 4, FR: 5, SA: 6 };
function parseRrule(s) {
  const r = {};
  s.split(';').forEach((kv) => { const [k, v] = kv.split('='); if (k && v) r[k.toUpperCase()] = v; });
  return {
    freq: r.FREQ, interval: Math.max(1, +r.INTERVAL || 1), count: r.COUNT ? +r.COUNT : null,
    until: r.UNTIL ? parseDate(r.UNTIL, {}) : null,
    byday: r.BYDAY ? r.BYDAY.split(',').map((x) => { const m = /^([+-]?\d+)?([A-Z]{2})$/.exec(x); return m ? { n: m[1] ? +m[1] : 0, wd: WD[m[2]] } : null; }).filter(Boolean) : null,
    bymonthday: r.BYMONTHDAY ? r.BYMONTHDAY.split(',').map(Number) : null,
    bymonth: r.BYMONTH ? r.BYMONTH.split(',').map((x) => +x - 1) : null,
    bysetpos: r.BYSETPOS ? r.BYSETPOS.split(',').map(Number) : null,
    wkst: WD[r.WKST] !== undefined ? WD[r.WKST] : 1,
  };
}
// Dates are handled as UTC-midnight "day numbers" so DST never shifts them.
const dayNum = (y, mo, d) => Math.floor(Date.UTC(y, mo, d) / 86400000);
const fromDay = (n) => { const x = new Date(n * 86400000); return { y: x.getUTCFullYear(), mo: x.getUTCMonth(), d: x.getUTCDate(), wd: x.getUTCDay() }; };
const daysInMonth = (y, mo) => new Date(Date.UTC(y, mo + 1, 0)).getUTCDate();

/** Candidate day numbers within one month for BYDAY / BYMONTHDAY rules. */
function monthDays(y, mo, rule, defDay) {
  const dim = daysInMonth(y, mo);
  let out = [];
  if (rule.byday) {
    rule.byday.forEach(({ n, wd }) => {
      const all = [];
      for (let d = 1; d <= dim; d++) if (fromDay(dayNum(y, mo, d)).wd === wd) all.push(d);
      if (!n) out.push(...all);
      else { const d = n > 0 ? all[n - 1] : all[all.length + n]; if (d) out.push(d); }
    });
    if (rule.bymonthday) out = out.filter((d) => rule.bymonthday.some((md) => (md > 0 ? md : dim + md + 1) === d));
  } else if (rule.bymonthday) {
    rule.bymonthday.forEach((md) => { const d = md > 0 ? md : dim + md + 1; if (d >= 1 && d <= dim) out.push(d); });
  } else if (defDay <= dim) {
    out.push(defDay);
  }
  out = [...new Set(out)].sort((a, b) => a - b);
  if (rule.bysetpos) out = rule.bysetpos.map((p) => (p > 0 ? out[p - 1] : out[out.length + p])).filter(Boolean);
  return out.map((d) => dayNum(y, mo, d));
}

/** Start day numbers of every occurrence of `ev` up to `endDay` (inclusive). */
function expandDays(ev, rule, fromDayN, endDay) {
  const s = ev.start;
  const startDay = dayNum(s.y, s.mo, s.d);
  const startWd = fromDay(startDay).wd;
  const untilDay = rule.until ? dayNum(rule.until.y, rule.until.mo, rule.until.d) : Infinity;
  const res = [];
  let produced = 0;
  const push = (dn) => {
    if (dn < startDay || dn > untilDay) return true;
    if (rule.count && produced >= rule.count) return false;
    produced++;
    if (dn >= fromDayN && dn <= endDay) res.push(dn);
    return true;
  };
  const LIMIT = 4000;
  if (rule.freq === 'DAILY' || rule.freq === 'WEEKLY') {
    const period = rule.freq === 'DAILY' ? 1 : 7;
    const base = rule.freq === 'WEEKLY' ? startDay - ((startWd - rule.wkst + 7) % 7) : startDay;
    let k = 0;
    if (!rule.count) {                                       // jump close to the window
      const skip = Math.floor((fromDayN - base) / (period * rule.interval)) - 1;
      if (skip > 0) k = skip;
    }
    for (let i = 0; i < LIMIT; i++, k++) {
      const p0 = base + k * period * rule.interval;
      if (p0 > endDay || p0 > untilDay) break;
      let days;
      if (rule.freq === 'DAILY') days = [p0];
      else {
        const wds = rule.byday ? rule.byday.map((b) => b.wd) : [startWd];
        days = wds.map((wd) => p0 + ((wd - rule.wkst + 7) % 7)).sort((a, b) => a - b);
      }
      let go = true;
      for (const dn of days) {
        const f = fromDay(dn);
        if (rule.freq === 'DAILY' && rule.byday && !rule.byday.some((b) => b.wd === f.wd)) continue;
        if (rule.bymonth && !rule.bymonth.includes(f.mo)) continue;
        if (!(go = push(dn))) break;
      }
      if (!go) break;
    }
  } else if (rule.freq === 'MONTHLY' || rule.freq === 'YEARLY') {
    for (let k = 0; k < LIMIT; k++) {
      let go = true;
      if (rule.freq === 'MONTHLY') {
        const t = s.mo + k * rule.interval;
        const y = s.y + Math.floor(t / 12), mo = ((t % 12) + 12) % 12;
        if (dayNum(y, mo, 1) > endDay || dayNum(y, mo, 1) > untilDay) break;
        if (rule.bymonth && !rule.bymonth.includes(mo)) continue;
        for (const dn of monthDays(y, mo, rule, s.d)) if (!(go = push(dn))) break;
      } else {
        const y = s.y + k * rule.interval;
        if (dayNum(y, 0, 1) > endDay || dayNum(y, 0, 1) > untilDay) break;
        for (const mo of (rule.bymonth || [s.mo])) {
          for (const dn of monthDays(y, mo, rule, s.d)) if (!(go = push(dn))) break;
          if (!go) break;
        }
      }
      if (!go) break;
    }
  } else {
    push(startDay);
  }
  return res;
}

/* --------------------- feed → occurrences in window --------------------- */
function occurrences(events, winStart, winEnd, source) {
  const out = [];
  const keyOf = (uid, ms) => uid + '|' + ms;
  const overrides = new Set();
  events.forEach((e) => { if (e.recurId) overrides.add(keyOf(e.uid, dtMs(e.recurId))); });
  const winStartDay = Math.floor((winStart - 86400000 * 31) / 86400000);
  const winEndDay = Math.floor(winEnd / 86400000) + 1;

  events.forEach((e) => {
    if (e.status === 'CANCELLED') return;
    const s0 = dtMs(e.start);
    let dur = e.end ? dtMs(e.end) - s0 : (e.duration || (e.start.allDay ? 86400000 : 0));
    if (dur < 0) dur = 0;
    const emit = (startMs) => {
      const endMs = startMs + dur;
      if (startMs >= winEnd || (endMs <= winStart && startMs < winStart)) return;
      out.push({ title: e.title || '(No title)', location: e.location || '', start: startMs, end: endMs,
        allDay: e.start.allDay, source });
    };
    if (!e.rrule || e.recurId) { emit(s0); return; }
    const rule = parseRrule(e.rrule);
    const ex = new Set(e.exdates.map(dtMs));
    expandDays(e, rule, winStartDay, winEndDay).forEach((dn) => {
      const f = fromDay(dn);
      const ms = wallToMs(f.y, f.mo, f.d, e.start.h, e.start.mi, e.start.s, e.start.allDay ? null : e.start.tz);
      if (ex.has(ms) || overrides.has(keyOf(e.uid, ms))) return;
      emit(ms);
    });
  });
  return out;
}

