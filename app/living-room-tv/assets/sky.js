'use strict';

/* ------------------------------------------------------------------
 * Living sky background for the screensaver: one canvas, drawn at about
 * 20 frames a second.
 *  - Sky colour follows the sun: night, dawn, morning, midday, golden hour,
 *    dusk, from today's sunrise/sunset (Open-Meteo).
 *  - Sun or moon glow moves along an arc across the day / night.
 *  - Weather: cloud cover sets how many clouds drift by and how grey the sky
 *    gets; rain/drizzle/showers fall as streaks, snow as flakes, fog adds haze,
 *    thunderstorms flash now and then. Stars come out on clear nights.
 * Sky.weather(openMeteoJson) feeds it; Sky.start(canvas) runs it.
 * ------------------------------------------------------------------ */
const Sky = (() => {
  let cv, ctx, W = 0, H = 0, dpr = 1;
  const st = { code: 0, cloud: 0, rise: null, set: null, override: null };
  let stars = [], drops = [], clouds = [], flash = 0, last = 0;

  const lerp = (a, b, t) => a + (b - a) * t;
  const hex = (h) => [parseInt(h.slice(1, 3), 16), parseInt(h.slice(3, 5), 16), parseInt(h.slice(5, 7), 16)];
  const mix = (a, b, t) => a.map((v, i) => Math.round(lerp(v, b[i], t)));
  const rgb = (c, a = 1) => `rgba(${c[0]},${c[1]},${c[2]},${a})`;
  const q = (c) => c.map((v) => Math.round(v / 6) * 6);
  const clamp = (v, a = 0, b = 1) => Math.max(a, Math.min(b, v));

  // [sun elevation e (-1 night .. 1 noon), top colour, horizon colour]
  const KEYS = [
    [-1.0, '#03050c', '#0b1226'],
    [-0.35, '#060a1c', '#16203f'],
    [-0.12, '#141b45', '#5b3d6e'],
    [0.0, '#2c3f7a', '#e98b5a'],
    [0.12, '#3b6db8', '#f3c08a'],
    [0.35, '#2f73cc', '#9fc9ee'],
    [1.0, '#2366c9', '#8cc2f0'],
  ];
  function palette(e) {
    for (let i = 1; i < KEYS.length; i++) {
      if (e <= KEYS[i][0]) {
        const [e0, t0, h0] = KEYS[i - 1], [e1, t1, h1] = KEYS[i], t = (e - e0) / (e1 - e0);
        return [mix(hex(t0), hex(t1), t), mix(hex(h0), hex(h1), t)];
      }
    }
    return [hex(KEYS[KEYS.length - 1][1]), hex(KEYS[KEYS.length - 1][2])];
  }

  /** Sun elevation proxy in [-1, 1] and the fraction of the day/night arc travelled. */
  function sun(now) {
    if (st.override && st.override.e != null) return { e: st.override.e, f: st.override.f != null ? st.override.f : .5, day: st.override.e > 0 };
    const d = new Date(now);
    let rise = st.rise, set = st.set;
    if (!rise || !set || new Date(rise).toDateString() !== d.toDateString()) {   // fallback: 6:45 / 17:00
      rise = new Date(d.getFullYear(), d.getMonth(), d.getDate(), 6, 45).getTime();
      set = new Date(d.getFullYear(), d.getMonth(), d.getDate(), 17, 0).getTime();
    }
    if (now >= rise && now <= set) { const f = (now - rise) / (set - rise); return { e: Math.sin(Math.PI * f), f, day: true }; }
    const nightLen = 86400000 - (set - rise);
    const since = now > set ? now - set : now + 86400000 - set;
    const f = since / nightLen;
    // twilight: the first/last ~40 min stay near the horizon colours
    return { e: -Math.sin(Math.PI * f), f, day: false };
  }

  function kind() {
    const c = st.override && st.override.code != null ? st.override.code : st.code;
    if (c >= 95) return { rain: 1, storm: 1 };
    if (c >= 80 && c <= 82) return { rain: c === 82 ? 1 : .6 };
    if (c === 85 || c === 86 || (c >= 71 && c <= 77)) return { snow: 1 };
    if (c >= 61 && c <= 67) return { rain: c >= 65 ? 1 : c >= 63 ? .7 : .45 };
    if (c >= 51 && c <= 57) return { rain: .25 };
    if (c === 45 || c === 48) return { fog: 1 };
    return {};
  }
  const cover = () => clamp((st.override && st.override.cloud != null ? st.override.cloud : st.cloud) / 100);

  function makeCloud(x) {
    const w = (.25 + Math.random() * .3) * W, h = w * (.28 + Math.random() * .12);
    const c = document.createElement('canvas');
    c.width = Math.ceil(w); c.height = Math.ceil(h * 1.6);
    const g = c.getContext('2d');
    g.filter = `blur(${Math.round(h * .12)}px)`;
    g.fillStyle = '#fff';
    const n = 6 + Math.floor(Math.random() * 6);
    for (let i = 0; i < n; i++) {
      const cx = w * (.18 + .64 * Math.random()), r = h * (.25 + .3 * Math.random());
      const cy = h * .95 - r * (.4 + .5 * Math.random()) + h * .3;
      g.beginPath(); g.arc(cx, cy, r, 0, Math.PI * 2); g.fill();
    }
    g.fillRect(w * .15, h * 1.0, w * .7, h * .22);
    return { img: c, t: null, tint: '', x: x != null ? x : -w, y: H * (.04 + Math.random() * .5), v: (.004 + Math.random() * .008) * W / 20, depth: .5 + Math.random() * .5 };
  }

  function resize() {
    dpr = Math.min(window.devicePixelRatio || 1, 1.5);
    W = cv.clientWidth; H = cv.clientHeight;
    cv.width = Math.round(W * dpr); cv.height = Math.round(H * dpr);
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    stars = Array.from({ length: 160 }, () => ({ x: Math.random() * W, y: Math.random() * H * .7, r: Math.random() * 1.2 + .3, p: Math.random() * 6.28, s: .5 + Math.random() * 1.5 }));
    clouds = [];
  }

  function frame(t) {
    const now = st.override && st.override.now ? st.override.now : Date.now();
    const s = sun(now), k = kind(), c = cover();
    const grey = clamp(c * .75 + (k.rain || 0) * .25 + (k.fog || 0) * .4 + (k.snow ? .3 : 0));
    let [top, hor] = palette(s.e);
    const dayGrey = [[88, 98, 112], [140, 150, 162]], nightGrey = [[10, 12, 18], [26, 30, 40]];
    const gw = clamp((s.e + .15) / .5);   // how "day" the grey is
    top = mix(top, mix(nightGrey[0], dayGrey[0], gw), grey);
    hor = mix(hor, mix(nightGrey[1], dayGrey[1], gw), grey * .9);
    const g = ctx.createLinearGradient(0, 0, 0, H);
    g.addColorStop(0, rgb(top)); g.addColorStop(.75, rgb(hor)); g.addColorStop(1, rgb(mix(hor, [0, 0, 0], .25)));
    ctx.fillStyle = g; ctx.fillRect(0, 0, W, H);

    // stars
    const sa = clamp(-s.e * 2.2) * (1 - grey * 1.2);
    if (sa > .02) for (const p of stars) {
      ctx.fillStyle = `rgba(255,255,255,${(sa * (.55 + .45 * Math.sin(p.p + t / 1000 * p.s))).toFixed(3)})`;
      ctx.beginPath(); ctx.arc(p.x, p.y, p.r, 0, 6.283); ctx.fill();
    }

    // sun / moon glow along an arc
    const bx = W * lerp(.12, .88, s.f), by = H * (.9 - .72 * Math.abs(s.e));
    const vis = (1 - grey * .85);
    if (vis > .05) {
      const sunny = s.day, R = sunny ? H * .5 : H * .3;
      const col = sunny ? (s.e < .2 ? [255, 170, 110] : [255, 236, 200]) : [200, 214, 240];
      const rg = ctx.createRadialGradient(bx, by, 0, bx, by, R);
      rg.addColorStop(0, rgb(col, (sunny ? .55 : .3) * vis)); rg.addColorStop(.08, rgb(col, (sunny ? .35 : .18) * vis)); rg.addColorStop(1, rgb(col, 0));
      ctx.fillStyle = rg; ctx.fillRect(0, 0, W, H);
      ctx.fillStyle = rgb(sunny ? [255, 246, 228] : [226, 232, 244], (sunny ? .85 : .75) * vis);
      ctx.beginPath(); ctx.arc(bx, by, H * (sunny ? .035 : .028), 0, 6.283); ctx.fill();
    }

    // clouds
    const want = Math.round(c * 11 + (k.rain ? 4 : 0) + (k.fog ? 3 : 0));
    while (clouds.length < want) clouds.push(makeCloud(!last ? Math.random() * W * .9 : null));   // first frame: spread out
    if (clouds.length > want) clouds.length = want;
    const light = mix(mix([40, 46, 60], [235, 238, 244], clamp((s.e + .1) / .4)), [120, 126, 136], grey * .7);
    const warm = s.e > -.15 && s.e < .2 ? clamp(1 - Math.abs(s.e - .02) / .18) : 0;
    const tint = rgb(q(mix(light, [255, 160, 110], warm * .6)));
    for (const cl of clouds) {
      cl.x += cl.v;
      if (cl.x > W) Object.assign(cl, makeCloud(null));
      if (cl.tint !== tint) {          // recolour the cloud only when the sky colour has moved on
        cl.t = cl.t || document.createElement('canvas');
        cl.t.width = cl.img.width; cl.t.height = cl.img.height;
        const g2 = cl.t.getContext('2d');
        g2.drawImage(cl.img, 0, 0); g2.globalCompositeOperation = 'source-in'; g2.fillStyle = tint; g2.fillRect(0, 0, cl.t.width, cl.t.height);
        cl.tint = tint;
      }
      ctx.globalAlpha = (.5 + .4 * cl.depth) * (k.fog ? .8 : 1);
      ctx.drawImage(cl.t, cl.x, cl.y);
    }
    ctx.globalAlpha = 1;

    // fog
    if (k.fog) { const fg = ctx.createLinearGradient(0, H * .3, 0, H); fg.addColorStop(0, rgb(light, 0)); fg.addColorStop(1, rgb(light, .55)); ctx.fillStyle = fg; ctx.fillRect(0, 0, W, H); }

    // rain / snow
    const n = k.rain ? Math.round(80 + 260 * k.rain) : k.snow ? 140 : 0;
    while (drops.length < n) drops.push({ x: Math.random() * W, y: Math.random() * H, v: k.snow ? .6 + Math.random() : 14 + Math.random() * 10, l: 10 + Math.random() * 14, d: Math.random() * 6.28 });
    if (drops.length > n) drops.length = n;
    if (n) {
      ctx.strokeStyle = 'rgba(190,205,225,.35)'; ctx.lineWidth = 1.1; ctx.fillStyle = 'rgba(240,244,250,.8)';
      ctx.beginPath();
      for (const p of drops) {
        if (k.snow) { p.y += p.v; p.x += Math.sin(p.d + p.y / 60) * .6; ctx.moveTo(p.x + 2, p.y); ctx.arc(p.x, p.y, 2, 0, 6.283); }
        else { p.y += p.v; p.x -= p.v * .18; ctx.moveTo(p.x, p.y); ctx.lineTo(p.x + p.l * .18, p.y - p.l); }
        if (p.y > H + 20) { p.y = -20; p.x = Math.random() * W * 1.2; }
      }
      k.snow ? ctx.fill() : ctx.stroke();
    }

    // lightning
    if (k.storm) {
      if (flash <= 0 && Math.random() < .002) flash = 1;
      if (flash > 0) { ctx.fillStyle = `rgba(220,225,255,${(flash * .35).toFixed(3)})`; ctx.fillRect(0, 0, W, H); flash -= .12; }
    }
    last = t;
  }

  function loop(t) { frame(t); setTimeout(() => requestAnimationFrame(loop), 50); }

  return {
    start(canvas) { cv = canvas; ctx = cv.getContext('2d'); resize(); window.addEventListener('resize', resize); requestAnimationFrame(loop); },
    weather(w) {
      if (!w || !w.current) return;
      st.code = w.current.weather_code; st.cloud = w.current.cloud_cover != null ? w.current.cloud_cover : ({ 0: 0, 1: 20, 2: 50, 3: 95 }[st.code] ?? 70);
      const d = w.daily || {};
      if (d.sunrise && d.sunset) { st.rise = Date.parse(d.sunrise[0]); st.set = Date.parse(d.sunset[0]); }
    },
    preview(o) { st.override = o; clouds = []; drops = []; },   // for testing: {e, f, code, cloud}
  };
})();
