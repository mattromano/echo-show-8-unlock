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
 *   lax      lax-runways' state.json, only south-runway (25L/25R) takeoffs: live ones and the last five
 *   photos   Bing's daily photos (about two weeks of them), cached for 6 hours
 */
final class Data {
    private Data() { }

    static String weather(Context c) throws Exception {
        JSONObject cfg = Config.get(c);
        if (!cfg.has("lat")) return "null";
        String ll = String.format(Locale.US, "latitude=%.2f&longitude=%.2f", cfg.optDouble("lat"), cfg.optDouble("lon"));
        return Net.request("GET", "https://api.open-meteo.com/v1/forecast?" + ll
                + "&current=temperature_2m,apparent_temperature,weather_code,is_day,wind_speed_10m"
                + "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max"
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

    /** {"live": [...], "recent": [...]} with only 25L/25R takeoffs, newest first. */
    static String lax(Context c) throws Exception {
        JSONObject s = new JSONObject(Net.request("GET", Config.str(c, "lax_url", "http://192.168.4.98:8771") + "/state.json", null, 4000));
        JSONArray live = s.optJSONArray("live"), out = new JSONArray();
        for (int i = 0; live != null && i < live.length(); i++) {
            JSONObject m = live.getJSONObject(i);
            String rw = m.optString("runway");
            if ("takeoff".equals(m.optString("kind")) && (rw.equals("25L") || rw.equals("25R"))) out.put(m);
        }
        JSONArray rec = s.optJSONArray("recent"), last = new JSONArray();
        for (int i = 0; rec != null && i < rec.length() && last.length() < 5; i++) {
            JSONObject m = rec.getJSONObject(i);
            String rw = m.optString("runway");
            if ("takeoff".equals(m.optString("kind")) && (rw.equals("25L") || rw.equals("25R"))) last.put(m);
        }
        return new JSONObject().put("live", out).put("recent", last).toString();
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
