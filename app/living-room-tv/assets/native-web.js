/* Browser stand-in for the TV app's Native bridge, so ha.html and rain.html also run inside Home Assistant
   (copied to config/www/tv/ and shown in an iframe at /local/tv/...). On the TV, Native comes from the app and this
   file does nothing.
   Home Assistant data comes from the parent HA page (same origin, already signed in), LAX and rain from the files
   lax-runways and rain-views write next to it in www/, the weather from Open-Meteo at HA's own home location. */
(function () {
  if (window.Native) return;

  const hass = () => {
    try { const el = window.parent !== window && window.parent.document.querySelector("home-assistant"); return el && el.hass ? el.hass : null; }
    catch (e) { return null; }
  };
  // HA fills in its frontend a moment after the iframe loads: wait up to ~15 s for it.
  const ready = async () => { for (let i = 0; i < 60; i++) { const h = hass(); if (h && h.states) return h; await new Promise((r) => setTimeout(r, 250)); } return null; };
  const reply = (kind, d) => { if (window.onNative) window.onNative(kind, d); };
  const getJson = (url) => fetch(url + (url.includes("?") ? "&" : "?") + "t=" + Date.now(), { cache: "no-store" }).then((r) => r.ok ? r.json() : null);
  const num = (s) => { const v = parseFloat(s); return isNaN(v) ? null : v; };

  // Rooms for the climate card, in the TV's order; offset matches the TV config (living room sensor reads low).
  const ROOMS = [["office", "Office", 0], ["living_room", "Living room", 1.4], ["bedroom", "Bedroom", 0]];
  const HISTORY = ["sensor.living_room_temperature", "sensor.office_temperature", "sensor.bedroom_temperature"];

  const loaders = {
    laxraw: () => getJson("/local/lax/state.json"),
    rain: () => getJson("/local/rain/data.json"),
    async weather() {
      const h = await ready(); if (!h) return null;
      const ll = `latitude=${h.config.latitude.toFixed(2)}&longitude=${h.config.longitude.toFixed(2)}`;
      return getJson("https://api.open-meteo.com/v1/forecast?" + ll
        + "&current=temperature_2m,apparent_temperature,weather_code,is_day,wind_speed_10m,cloud_cover,precipitation"
        + "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,sunrise,sunset"
        + "&hourly=temperature_2m,precipitation_probability,precipitation,weather_code&forecast_hours=24"
        + "&minutely_15=precipitation,precipitation_probability&forecast_minutely_15=12&precipitation_unit=inch"
        + "&temperature_unit=fahrenheit&wind_speed_unit=mph&timezone=auto&forecast_days=5");
    },
    async temps() {
      const h = await ready(); if (!h) return null;
      const out = [];
      for (const [id, room, off] of ROOMS) {
        const t = h.states["sensor." + id + "_temperature"], hu = h.states["sensor." + id + "_humidity"];
        let f = t && num(t.state); if (f == null) continue;
        if ((t.attributes.unit_of_measurement || "").endsWith("C")) f = f * 9 / 5 + 32;
        out.push({ room, temp_f: f + off, humidity: hu ? num(hu.state) : null, updated: Math.round(Date.parse(t.last_updated) / 1000) });
      }
      return out;
    },
    async history() {
      const h = await ready(); if (!h) return null;
      const start = new Date(Date.now() - 24 * 3600e3).toISOString();
      const all = await h.callApi("GET", `history/period/${start}?filter_entity_id=${HISTORY.join(",")}&minimal_response&no_attributes`);
      const out = {};
      for (const series of all || []) {
        if (!series.length) continue;
        const step = Math.max(1, Math.floor(series.length / 60)), pts = [];
        for (let k = 0; k < series.length; k += step) {
          const p = series[k], v = num(p.state);
          if (v != null) pts.push([Math.round(Date.parse(p.last_changed || p.last_updated) / 1000), Math.round(v * 10) / 10]);
        }
        out[series[0].entity_id] = pts;
      }
      return out;
    },
    prefs: async () => ({ background: "sky" }),
  };

  window.Native = {
    async ha(idsJson) {
      const h = await ready(); if (!h) return reply("ha", null);
      const out = {};
      for (const id of JSON.parse(idsJson)) {
        const e = h.states[id]; if (!e) continue;
        out[id] = { s: e.state, u: e.attributes.unit_of_measurement || "", n: e.attributes.friendly_name || id, a: e.attributes };
      }
      reply("ha", out);
    },
    async load(kind) {
      let d = null;
      try { d = loaders[kind] ? await loaders[kind]() : null; } catch (e) { d = null; }
      reply(kind, d);
    },
  };
})();
