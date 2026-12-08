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
 * Long-polls the Office Pi's desk seismograph (desk-sense, http://192.168.4.34:8768/alert?wait=25&have=id:rev) from
 * a background thread: the Pi holds the request until the alert changes, so a new alert or each update (stations,
 * distance, USGS) arrives within a few milliseconds, even while Netflix or Spotify is in front. An alert that is
 * already withdrawn (the stations showed it wasn't a quake) when first seen is not raised.
 * A new alert brings Kitchen Home to the front (MainActivity.raiseQuake); updates to the same alert
 * (USGS confirmation, final numbers) are passed to the page only. Closed alerts are remembered
 * (prefs "quake.dismissed") and never shown again.
 */
final class QuakeWatcher {
    private static final String TAG = "KitchenHome";
    static final String PREFS = "kh";
    private static final String URL_ = "http://192.168.4.34:8768/alert";
    private static Thread thread;
    private static volatile MainActivity act;           // the live MainActivity (a relaunch makes a new one)
    private static String raisedId = "";
    private static int raisedRev = -1;
    private static String have = "";                    // id:rev of the last answer, for the Pi's long-poll

    static synchronized void start(final MainActivity a) {
        act = a;
        if (thread != null && thread.isAlive()) return;
        thread = new Thread(() -> {
            while (true) {
                long t0 = System.currentTimeMillis(), wait;
                try {
                    // an answer that came back at once with nothing new (an older desk-sense): poll every second
                    wait = poll(act) ? 0 : Math.max(0, 1000 - (System.currentTimeMillis() - t0));
                } catch (Exception e) { wait = 2000; /* Pi unreachable: try again */ }
                try { if (wait > 0) Thread.sleep(wait); } catch (InterruptedException e) { return; }
            }
        }, "quake-watcher");
        thread.setDaemon(true);
        thread.start();
    }

    /** One long-poll; true if the alert changed. */
    private static boolean poll(MainActivity act) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(URL_ + "?wait=25&have=" + java.net.URLEncoder.encode(have, "UTF-8")).openConnection();
        c.setConnectTimeout(2000);
        c.setReadTimeout(35000);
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
        int rev = a.optInt("rev", 0);
        String now = id + ":" + rev;
        boolean changed = !now.equals(have);
        have = now;
        if (id.isEmpty() || isDismissed(act, id)) return changed;
        if (!id.equals(raisedId)) {
            raisedId = id;
            raisedRev = rev;
            if ("withdrawn".equals(a.optString("status"))) return changed;     // never shown: nothing to take back
            Log.i(TAG, "quake alert " + id);
            act.raiseQuake(body, true);
        } else if (rev != raisedRev) {
            raisedRev = rev;
            act.raiseQuake(body, false);
        }
        return changed;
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
