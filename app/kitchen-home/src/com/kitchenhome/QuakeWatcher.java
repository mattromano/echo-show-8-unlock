package com.kitchenhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashSet;
import java.util.Set;

/**
 * Polls the Office Pi's desk seismograph (desk-sense, http://192.168.4.34:8768/alert) every 3 s from a
 * background thread, so an earthquake alert gets through even while Netflix or Spotify is in front.
 * A new alert brings Kitchen Home to the front (MainActivity.raiseQuake); updates to the same alert
 * (USGS confirmation, final numbers) are passed to the page only. Closed alerts are remembered
 * (prefs "quake.dismissed") and never shown again.
 */
final class QuakeWatcher {
    private static final String TAG = "KitchenHome";
    static final String PREFS = "kh";
    private static final String URL_ = "http://192.168.4.34:8768/alert";
    private static Thread thread;
    private static String raisedId = "";
    private static int raisedRev = -1;

    static synchronized void start(final MainActivity act) {
        if (thread != null && thread.isAlive()) return;
        thread = new Thread(() -> {
            while (true) {
                try { poll(act); } catch (Exception e) { /* Pi unreachable: try again */ }
                try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
            }
        }, "quake-watcher");
        thread.setDaemon(true);
        thread.start();
    }

    private static void poll(MainActivity act) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(URL_).openConnection();
        c.setConnectTimeout(2000);
        c.setReadTimeout(3000);
        String body;
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            body = out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
        JSONObject a = new JSONObject(body);
        String id = a.optString("id", "");
        if (id.isEmpty() || isDismissed(act, id)) return;
        int rev = a.optInt("rev", 0);
        if (!id.equals(raisedId)) {
            raisedId = id;
            raisedRev = rev;
            Log.i(TAG, "quake alert " + id);
            act.raiseQuake(body, true);
        } else if (rev != raisedRev) {
            raisedRev = rev;
            act.raiseQuake(body, false);
        }
    }

    static boolean isDismissed(Context ctx, String id) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet("quake.dismissed", new HashSet<>()).contains(id);
    }

    static void dismiss(Context ctx, String id) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Set<String> s = new HashSet<>(p.getStringSet("quake.dismissed", new HashSet<>()));
        s.add(id);
        if (s.size() > 200) s.clear();          // ids are unique per quake; old ones are never sent again
        s.add(id);
        p.edit().putStringSet("quake.dismissed", s).apply();
    }
}
