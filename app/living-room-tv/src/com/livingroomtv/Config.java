package com.livingroomtv;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * Settings that must not be in the (public) repo, read from the app's own folder on the TV:
 *   /sdcard/Android/data/com.livingroomtv/files/config.json  (put there with adb push)
 *   {"hue_host": "192.168.x.x", "hue_key": "<Hue bridge application key>", "lat": 33.9, "lon": -118.4,
 *    "rooms": ["Living room", "Office", "Bedroom"],            // Hue rooms, in panel order (default: all)
 *    "alert_url": "http://192.168.4.34:8768/alert",           // desk-sense
 *    "desk_url": "http://192.168.4.34:8768", "port": 8771}
 * See config.example.json.
 */
final class Config {
    private static JSONObject cached;
    private static long cachedAt;

    static synchronized JSONObject get(Context c) {
        if (cached != null && System.currentTimeMillis() - cachedAt < 30_000) return cached;
        JSONObject o = new JSONObject();
        try {
            File f = new File(c.getExternalFilesDir(null), "config.json");
            byte[] b = new byte[(int) f.length()];
            try (FileInputStream in = new FileInputStream(f)) { int n = 0; while (n < b.length) n += in.read(b, n, b.length - n); }
            o = new JSONObject(new String(b, StandardCharsets.UTF_8));
        } catch (Exception e) { /* no config yet: defaults */ }
        cached = o; cachedAt = System.currentTimeMillis();
        return o;
    }

    static String str(Context c, String k, String def) { return get(c).optString(k, def); }
    static int port(Context c) { return get(c).optInt("port", 8771); }
    static String deskUrl(Context c) { return str(c, "desk_url", "http://192.168.4.34:8768"); }
    static String alertUrl(Context c) { return str(c, "alert_url", deskUrl(c) + "/alert"); }
    static JSONArray rooms(Context c) { return get(c).optJSONArray("rooms"); }
}
