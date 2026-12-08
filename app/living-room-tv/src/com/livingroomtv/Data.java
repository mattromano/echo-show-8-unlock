package com.livingroomtv;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Data for the Home panel and the screensaver, all from the local network or open APIs (no keys in the page):
 *   weather  Open-Meteo, 5 days, at the config lat/lon rounded to 0.01°
 *   temps    room sensors, config "sensors" (Kitchen Home's format): "192.168.4.34" = a Pi serving :8765/reading,
 *            "ha:living_room=+1.4" = Home Assistant sensor.living_room_temperature/_humidity (needs "ha_url" and
 *            "ha_token" in config), "=±N" = a °F calibration offset
 *   quote    the Office Pi's quote of the day
 *   lax      lax-runways' state.json: south-runway (25L/25R) takeoffs live and recent, today's counts, flow, go-arounds,
 *            plus lax-spotter's special aircraft on the south runways (Home Assistant www/lax-spotter, no login)
 *   calendar the private iCal feeds in config "calendars" ([{name, url, color}], copied from Kitchen Home), raw text
 *   photos   Bing's daily photos (about two weeks of them), cached for 6 hours
 */
final class Data {
    private Data() { }

    static String weather(Context c) throws Exception {
        JSONObject cfg = Config.get(c);
        if (!cfg.has("lat")) return "null";
        String ll = String.format(Locale.US, "latitude=%.2f&longitude=%.2f", cfg.optDouble("lat"), cfg.optDouble("lon"));
        return Net.request("GET", "https://api.open-meteo.com/v1/forecast?" + ll
                + "&current=temperature_2m,apparent_temperature,weather_code,is_day,wind_speed_10m,cloud_cover,precipitation"
                + "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,sunrise,sunset"
                + "&hourly=temperature_2m,precipitation_probability,precipitation,weather_code&forecast_hours=24"
                + "&minutely_15=precipitation,precipitation_probability&forecast_minutely_15=12&precipitation_unit=inch"
                + "&temperature_unit=fahrenheit&wind_speed_unit=mph&timezone=auto&forecast_days=5", null, 8000);
    }

    static JSONArray sensors(Context c) {
        JSONArray s = Config.get(c).optJSONArray("sensors");
        return s != null ? s : new JSONArray().put("192.168.4.34").put("192.168.4.98");
    }

    /** [{room, temp_f, humidity?, updated}] in config order; a sensor that doesn't answer is left out. */
    static JSONArray temps(Context c) {
        JSONArray out = new JSONArray(), list = sensors(c);
        for (int i = 0; i < list.length(); i++) {
            String e = list.optString(i);
            double off = 0;
            int eq = e.lastIndexOf('=');
            if (eq > 0) { try { off = Double.parseDouble(e.substring(eq + 1)); } catch (Exception ignored) { } e = e.substring(0, eq); }
            try {
                JSONObject r = e.startsWith("ha:") ? ha(c, e.substring(3)) : new JSONObject(Net.request("GET",
                        (e.startsWith("http") ? e : "http://" + e + (e.contains(":") ? "" : ":8765")) + "/reading", null, 4000));
                if (r == null || !r.has("temp_f")) continue;
                r.put("temp_f", r.getDouble("temp_f") + off);
                out.put(new JSONObject().put("room", r.optString("room", e)).put("temp_f", r.getDouble("temp_f"))
                        .put("humidity", r.opt("humidity")).put("updated", r.optLong("updated")));
            } catch (Exception ignored) { }
        }
        return out;
    }

    private static JSONObject ha(Context c, String name) throws Exception {
        JSONObject cfg = Config.get(c);
        String url = cfg.optString("ha_url", ""), tok = cfg.optString("ha_token", "");
        if (url.isEmpty() || tok.isEmpty()) return null;
        JSONObject t = new JSONObject(Net.get(url + "/api/states/sensor." + name + "_temperature", tok));
        double f = Double.parseDouble(t.getString("state"));
        if (t.getJSONObject("attributes").optString("unit_of_measurement").endsWith("C")) f = f * 9 / 5 + 32;
        JSONObject r = new JSONObject().put("temp_f", f).put("updated", System.currentTimeMillis() / 1000)
                .put("room", t.getJSONObject("attributes").optString("friendly_name", name).replaceAll("(?i)\\s*temperature$", ""));
        try { r.put("humidity", Double.parseDouble(new JSONObject(Net.get(url + "/api/states/sensor." + name + "_humidity", tok)).getString("state"))); }
        catch (Exception ignored) { }
        return r;
    }

    static String quote(Context c) throws Exception {
        return Net.request("GET", Config.str(c, "quote_url", "http://192.168.4.34:8767") + "/quote", null, 4000);
    }

    /** {live, recent (takeoffs 25L/25R, newest first), today, flow, goArounds, special}. */
    static String lax(Context c) throws Exception {
        JSONObject s = new JSONObject(Net.request("GET", Config.str(c, "lax_url", "http://192.168.4.98:8771") + "/state.json", null, 4000));
        JSONArray live = s.optJSONArray("live"), out = new JSONArray();
        for (int i = 0; live != null && i < live.length(); i++) {
            JSONObject m = live.getJSONObject(i);
            String rw = m.optString("runway");
            if ("takeoff".equals(m.optString("kind")) && (rw.equals("25L") || rw.equals("25R"))) out.put(m);
        }
        JSONArray rec = s.optJSONArray("recent"), last = new JSONArray();
        for (int i = 0; rec != null && i < rec.length() && last.length() < 12; i++) {
            JSONObject m = rec.getJSONObject(i);
            String rw = m.optString("runway");
            if ("takeoff".equals(m.optString("kind")) && (rw.equals("25L") || rw.equals("25R"))) last.put(m);
        }
        JSONObject ga = s.optJSONObject("goAroundStats");
        JSONObject res = new JSONObject().put("live", out).put("recent", last).put("today", s.opt("today")).put("flow", s.opt("flow"))
                .put("goArounds", ga == null ? null : new JSONObject().put("today", ga.opt("today")).put("typical", ga.opt("typical")));
        JSONArray special = new JSONArray();
        try {
            JSONObject sp = new JSONObject(Net.request("GET", Config.str(c, "spotter_url", "http://192.168.4.98:8123/local/lax-spotter") + "/state.json", null, 4000));
            for (String k : new String[]{"live", "recent"}) {
                JSONArray a = sp.optJSONArray(k);
                for (int i = 0; a != null && i < a.length() && special.length() < 4; i++) {
                    JSONObject m = a.getJSONObject(i);
                    if (m.optString("runway").contains("south")) special.put(m.put("isLive", k.equals("live")));
                }
            }
        } catch (Exception ignored) { }
        return res.put("special", special).toString();
    }

    /** Attributes the HA layout may see; everything else (GPS on person.*, media ids, tokens) stays on the TV. */
    private static final java.util.Set<String> HA_ATTRS = new java.util.HashSet<>(java.util.Arrays.asList(
            "brightness", "temperature", "humidity", "race_name", "next_race_name", "days_until_next_race", "round",
            "circuit_name", "installed_version", "latest_version", "today", "typical", "cloud_coverage"));

    /** {entity_id: {s: state, u: unit, n: friendly name, a: {whitelisted attributes}}} for the ids asked for. */
    static String ha(Context c, JSONArray ids) throws Exception {
        JSONObject cfg = Config.get(c);
        String url = cfg.optString("ha_url", ""), tok = cfg.optString("ha_token", "");
        if (url.isEmpty() || tok.isEmpty()) return "null";
        java.util.Set<String> want = new java.util.HashSet<>();
        for (int i = 0; i < ids.length(); i++) want.add(ids.optString(i));
        JSONArray all = new JSONArray(Net.request("GET", url + "/api/states", null, 8000, tok));
        JSONObject out = new JSONObject();
        for (int i = 0; i < all.length(); i++) {
            JSONObject e = all.getJSONObject(i);
            String id = e.optString("entity_id");
            if (!want.contains(id)) continue;
            JSONObject a = e.optJSONObject("attributes"), keep = new JSONObject();
            for (java.util.Iterator<String> it = a.keys(); it.hasNext(); ) { String k = it.next(); if (HA_ATTRS.contains(k)) keep.put(k, a.get(k)); }
            out.put(id, new JSONObject().put("s", e.optString("state")).put("u", a.optString("unit_of_measurement", ""))
                    .put("n", a.optString("friendly_name", id)).put("a", keep));
        }
        return out.toString();
    }

    /** rain-views' data.json for the El Segundo gauge (home-assistant-config repo, rain-views/): bucket tips, the
     *  current storm, NWS forecast, GOES lightning. Public county data. */
    static String rain(Context c) throws Exception {
        return Net.request("GET", Config.str(c, "rain_url", "http://192.168.4.98:8770/data.json"), null, 8000);
    }

    /** Raining right now: the gauge tipped in the last 30 minutes, or Open-Meteo has rain falling at the moment. */
    static boolean raining(Context c) {
        try {
            JSONObject r = new JSONObject(Net.request("GET", Config.str(c, "rain_url", "http://192.168.4.98:8770/data.json"), null, 8000));
            if (r.optDouble("hoursSinceTip", 99) <= 0.5) return true;
        } catch (Exception ignored) { }
        try {
            JSONObject cfg = Config.get(c);
            if (!cfg.has("lat")) return false;
            String ll = String.format(Locale.US, "latitude=%.2f&longitude=%.2f", cfg.optDouble("lat"), cfg.optDouble("lon"));
            JSONObject cur = new JSONObject(Net.request("GET", "https://api.open-meteo.com/v1/forecast?" + ll
                    + "&current=precipitation,weather_code&precipitation_unit=inch", null, 8000)).getJSONObject("current");
            int code = cur.optInt("weather_code");
            boolean wet = (code >= 51 && code <= 67) || (code >= 80 && code <= 82) || code >= 95;
            return wet && cur.optDouble("precipitation") >= 0.005;
        } catch (Exception e) {
            return false;
        }
    }

    /** lax-runways' whole state.json (local, public data): the HA layout's charts use today, recent and goAroundStats. */
    static String laxRaw(Context c) throws Exception {
        return Net.request("GET", Config.str(c, "lax_url", "http://192.168.4.98:8771") + "/state.json", null, 5000);
    }

    /** {entity_id: [[epoch_s, value], ...]} over the last `hours`, at most ~60 points each (Home Assistant history). */
    static String history(Context c, JSONArray ids, int hours) throws Exception {
        JSONObject cfg = Config.get(c);
        String url = cfg.optString("ha_url", ""), tok = cfg.optString("ha_token", "");
        if (url.isEmpty() || tok.isEmpty() || ids.length() == 0) return "null";
        java.text.SimpleDateFormat iso = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        iso.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        StringBuilder f = new StringBuilder();
        for (int i = 0; i < ids.length(); i++) f.append(i > 0 ? "," : "").append(ids.optString(i));
        String start = iso.format(new java.util.Date(System.currentTimeMillis() - hours * 3600_000L));
        JSONArray all = new JSONArray(Net.request("GET", url + "/api/history/period/" + start + "?filter_entity_id=" + f
                + "&minimal_response&no_attributes", null, 10000, tok));
        JSONObject out = new JSONObject();
        for (int i = 0; i < all.length(); i++) {
            JSONArray series = all.getJSONArray(i);
            if (series.length() == 0) continue;
            String id = series.getJSONObject(0).optString("entity_id");
            JSONArray pts = new JSONArray();
            int step = Math.max(1, series.length() / 60);
            for (int k = 0; k < series.length(); k += step) {
                JSONObject p = series.getJSONObject(k);
                try {
                    double v = Double.parseDouble(p.optString("state"));
                    String t = p.optString("last_changed", p.optString("last_updated"));
                    pts.put(new JSONArray().put(parseIso(t)).put(Math.round(v * 10) / 10.0));
                } catch (Exception ignored) { }
            }
            out.put(id, pts);
        }
        return out.toString();
    }

    private static long parseIso(String t) {
        try {
            String s = t.replaceFirst("\\.\\d+", "").replace("+00:00", "Z");
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssX", Locale.US);
            return f.parse(s).getTime() / 1000;
        } catch (Exception e) { return 0; }
    }

    /** [{name, color, ics}] for each feed in config "calendars"; a feed that fails is left out. */
    static String calendar(Context c) {
        JSONArray feeds = Config.get(c).optJSONArray("calendars"), out = new JSONArray();
        for (int i = 0; feeds != null && i < feeds.length(); i++) {
            JSONObject f = feeds.optJSONObject(i);
            if (f == null) continue;
            try {
                String url = f.optString("url").trim().replaceFirst("(?i)^webcal://", "https://");
                out.put(new JSONObject().put("name", f.optString("name")).put("color", f.opt("color")).put("i", i).put("ics", Net.request("GET", url, null, 20000)));
            } catch (Exception ignored) { }
        }
        return out.toString();
    }

    private static JSONArray photoCache;
    private static long photoAt;

    static synchronized JSONArray photos() {
        if (photoCache != null && System.currentTimeMillis() - photoAt < 6 * 3600_000L) return photoCache;
        JSONArray out = new JSONArray();
        for (int idx : new int[]{0, 7}) {
            try {
                JSONArray im = new JSONObject(Net.request("GET", "https://www.bing.com/HPImageArchive.aspx?format=js&idx=" + idx + "&n=8&mkt=en-US", null, 8000))
                        .getJSONArray("images");
                for (int i = 0; i < im.length(); i++) {
                    JSONObject o = im.getJSONObject(i);
                    out.put(new JSONObject().put("url", "https://www.bing.com" + o.getString("urlbase") + "_1920x1080.jpg").put("credit", o.optString("copyright")));
                }
            } catch (Exception ignored) { }
        }
        if (out.length() > 0) { photoCache = out; photoAt = System.currentTimeMillis(); }
        return photoCache != null ? photoCache : out;
    }
}
