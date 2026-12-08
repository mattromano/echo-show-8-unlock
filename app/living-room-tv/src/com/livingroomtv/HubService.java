package com.livingroomtv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Always-on part of the app (foreground service, started on boot and by the Lights tile / screensaver):
 *  - a tiny HTTP server on config "port" (8771):
 *      POST /notify {"title", "message", "priority": "high"|"normal", "seconds"}  -> on-screen card over anything
 *      POST /dash                                                               -> shows the screensaver dashboard
 *      POST /lights                                                             -> opens the Home panel (/lights too)
 *      GET  /status
 *  - the desk-sense quake alert, long-polled like Kitchen Home's QuakeWatcher (/alert?wait=25&have=id:rev): a new
 *    alert shows a card over whatever is playing within milliseconds, and each update (stations, LAX distance,
 *    USGS) refreshes it. Alerts older than 3 minutes when first seen (after a restart) and withdrawn ones are not shown.
 */
public class HubService extends Service {
    static final String TAG = "LivingRoomTV";
    private static final String CH = "hub";
    private Thread server, quakes;
    private ServerSocket socket;

    static void start(Context c) {
        c.startForegroundService(new Intent(c, HubService.class));
    }

    @Override public IBinder onBind(Intent i) { return null; }

    /**
     * Android drops an app's accessibility service from the enabled list when the app is force-stopped, which turns
     * off the star and Back buttons. If WRITE_SECURE_SETTINGS was granted (adb shell pm grant com.livingroomtv
     * android.permission.WRITE_SECURE_SETTINGS), add KeyService back, keeping the other services. Config
     * "keep_keys": false turns this off.
     */
    static void ensureKeyService(Context c) {
        try {
            if (!Config.get(c).optBoolean("keep_keys", true)) return;
            if (c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
            android.content.ContentResolver cr = c.getContentResolver();
            String me = c.getPackageName() + "/" + KeyService.class.getName();
            String cur = android.provider.Settings.Secure.getString(cr, "enabled_accessibility_services");
            if (cur != null && cur.contains(KeyService.class.getName())) return;
            android.provider.Settings.Secure.putString(cr, "enabled_accessibility_services", cur == null || cur.isEmpty() ? me : cur + ":" + me);
            android.provider.Settings.Secure.putString(cr, "accessibility_enabled", "1");
            Log.i("LRTV.key", "KeyService was off the accessibility list; added it back");
        } catch (Exception e) {
            Log.w("LRTV.key", "couldn't check the accessibility list: " + e.getMessage());
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH, "Living Room TV", NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, CH).setContentTitle("Living Room TV")
                .setContentText("Notifications, quake alerts and lights").setSmallIcon(android.R.drawable.ic_dialog_info).build();
        startForeground(1, n);
        Overlay.init(this);
        ensureKeyService(this);
        server = new Thread(this::serve, "notify-server"); server.setDaemon(true); server.start();
        quakes = new Thread(this::watchQuakes, "quake-watch"); quakes.setDaemon(true); quakes.start();
    }

    @Override public int onStartCommand(Intent i, int f, int id) { return START_STICKY; }

    @Override public void onDestroy() {
        try { if (socket != null) socket.close(); } catch (Exception ignored) { }
        if (quakes != null) quakes.interrupt();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- HTTP server
    private void serve() {
        while (true) {
            try (ServerSocket ss = new ServerSocket(Config.port(this))) {
                socket = ss;
                while (true) {
                    final Socket s = ss.accept();
                    new Thread(() -> handle(s), "notify-req").start();
                }
            } catch (Exception e) {
                Log.w(TAG, "server: " + e);
                try { Thread.sleep(5000); } catch (InterruptedException ie) { return; }
            }
        }
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(5000);
            InputStream in = sock.getInputStream();
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int b, last4 = 0;
            while ((b = in.read()) >= 0) {             // headers end at \r\n\r\n
                head.write(b);
                last4 = (last4 << 8) | b;
                if (last4 == 0x0d0a0d0a || head.size() > 16384) break;
            }
            String[] lines = head.toString("UTF-8").split("\r\n");
            String[] req = lines[0].split(" ");
            int len = 0;
            for (String l : lines) if (l.toLowerCase().startsWith("content-length:")) len = Integer.parseInt(l.substring(15).trim());
            byte[] body = new byte[Math.min(len, 65536)];
            int n = 0;
            while (n < body.length) { int r = in.read(body, n, body.length - n); if (r < 0) break; n += r; }
            String method = req[0], path = req.length > 1 ? req[1] : "/";
            int code = 200;
            JSONObject out = new JSONObject().put("ok", true);
            if (method.equals("POST") && path.equals("/notify")) {
                JSONObject j = new JSONObject(new String(body, 0, n, StandardCharsets.UTF_8));
                boolean high = "high".equals(j.optString("priority"));
                Overlay.notify(j.optString("title", ""), j.optString("message", ""), high, j.optInt("seconds", high ? 30 : 10));
            } else if (method.equals("POST") && path.equals("/dash")) {
                startActivity(new Intent(this, DashActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } else if (method.equals("POST") && (path.equals("/home") || path.equals("/lights"))) {
                startActivity(new Intent(this, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } else if (method.equals("GET") && path.equals("/status")) {
                out.put("version", getPackageManager().getPackageInfo(getPackageName(), 0).versionName)
                        .put("overlay", android.provider.Settings.canDrawOverlays(this)).put("cards", Overlay.anyShowing());
            } else {
                code = 404; out = new JSONObject().put("error", "not found");
            }
            byte[] r = out.toString().getBytes(StandardCharsets.UTF_8);
            OutputStream o = sock.getOutputStream();
            o.write(("HTTP/1.1 " + code + (code == 200 ? " OK" : " Not Found") + "\r\nContent-Type: application/json\r\nContent-Length: "
                    + r.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            o.write(r);
            o.flush();
        } catch (Exception e) {
            Log.w(TAG, "request: " + e.getClass().getSimpleName());
        }
    }

    // ---------------------------------------------------------------- desk-sense quake alerts
    private void watchQuakes() {
        String have = "", shown = "", skipped = "";
        int shownRev = -1;
        while (!Thread.currentThread().isInterrupted()) {
            long t0 = System.currentTimeMillis(), wait;
            try {
                String body = Net.request("GET", Config.alertUrl(this) + "?wait=25&have=" + URLEncoder.encode(have, "UTF-8"), null, 35000);
                JSONObject a = new JSONObject(body);
                String id = a.optString("id", "");
                int rev = a.optInt("rev", 0);
                String now = id + ":" + rev;
                boolean changed = !now.equals(have);
                have = now;
                if (id.isEmpty() && !shown.isEmpty()) { shown = ""; Overlay.clearQuake(); }        // cleared on the Pi
                if (!id.isEmpty() && !id.equals(skipped)) {
                    if (!id.equals(shown)) {
                        double age = System.currentTimeMillis() / 1000.0 - a.optDouble("time", 0);
                        if (age > 180 || "withdrawn".equals(a.optString("status"))) skipped = id;      // old or not a quake
                        else { shown = id; shownRev = rev; Log.i(TAG, "quake alert " + id); Overlay.quake(a, true); }
                    } else if (rev != shownRev) {
                        shownRev = rev; Overlay.quake(a, false);
                    }
                }
                wait = changed ? 0 : Math.max(0, 1000 - (System.currentTimeMillis() - t0));
            } catch (Exception e) {
                wait = 2000;
            }
            try { if (wait > 0) Thread.sleep(wait); } catch (InterruptedException e) { return; }
        }
    }
}
