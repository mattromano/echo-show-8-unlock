package com.kitchenhome;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Long-polls the heavy-rain alert of rain-views on the 8gigapi (http://192.168.4.98:8770/alert?wait=25&have=id:rev,
 * home-assistant-config repo, rain-views/heavy.py). A new alert brings Kitchen Home to the front, like a quake; later
 * revisions only refresh an open card. An alert first seen more than 10 minutes late (the app was off) is skipped, and
 * a closed one never comes back (pref "rain.dismissed" holds the last id).
 */
final class RainWatcher {
    private static final String TAG = "KitchenHome";
    private static final String URL_ = "http://192.168.4.98:8770/alert";
    private static final int LATE_S = 600;
    private static Thread thread;
    private static volatile MainActivity act;           // the live MainActivity (a relaunch makes a new one)
    private static String raisedId = "", have = "";

    static synchronized void start(final MainActivity a) {
        act = a;
        if (thread != null && thread.isAlive()) return;
        thread = new Thread(() -> {
            while (true) {
                long t0 = System.currentTimeMillis(), wait;
                try {
                    wait = poll() ? 0 : Math.max(0, 5000 - (System.currentTimeMillis() - t0));
                } catch (Exception e) { wait = 10000; /* Pi unreachable: try again */ }
                try { if (wait > 0) Thread.sleep(wait); } catch (InterruptedException e) { return; }
            }
        }, "rain-watcher");
        thread.setDaemon(true);
        thread.start();
    }

    /** One long-poll; true if the alert changed. */
    private static boolean poll() throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(URL_ + "?wait=25&have=" + java.net.URLEncoder.encode(have, "UTF-8")).openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(35000);
        String body;
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            body = out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
        JSONObject a = new JSONObject(body);
        String id = a.optString("id", ""), now = id + ":" + a.optInt("rev", 0);
        if (now.equals(have)) return false;
        have = now;
        if (id.isEmpty() || id.equals(prefs(act).getString("rain.dismissed", ""))) return true;
        boolean fresh = !id.equals(raisedId);
        if (fresh && System.currentTimeMillis() / 1000.0 - a.optDouble("time", 0) > LATE_S) return true;
        if (fresh) Log.i(TAG, "rain alert " + id);
        raisedId = id;
        act.raiseCard("rainAlert", "onRainAlert", body, fresh);
        return true;
    }

    private static android.content.SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(QuakeWatcher.PREFS, Context.MODE_PRIVATE);
    }

    static void dismiss(Context ctx, String id) { prefs(ctx).edit().putString("rain.dismissed", id).apply(); }
}
