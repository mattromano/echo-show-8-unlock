package com.quakenode;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * A spare phone as an extra earthquake sensor for desk-sense (the Office Pi's seismograph).
 * Runs as a foreground service with a partial wake lock so the accelerometer keeps sampling with the screen off.
 * Each axis is filtered to 1-15 Hz (as desk-sense does); every second it records the peak and RMS shaking in mg,
 * the sample count, and whether the screen was on. Rows are posted every 10 s:
 *   POST <url> {"dev": <name>, "model": ..., "rows": [[epoch_s, peak_mg, rms_mg, n, screen_on], ...]}
 * Prefs ("node"): url (default http://192.168.4.34:8768/remote), name (default "office-phone").
 */
public class NodeService extends Service implements SensorEventListener {
    static final String TAG = "QuakeNode";
    static final String PREFS = "node";
    private static final double G = 9.80665;

    static volatile long events, uploads, rowsSent;
    static volatile double lastPeak, rate;
    static volatile String lastError = "", sensorName = "";

    private PowerManager power;
    private PowerManager.WakeLock wake;
    private HandlerThread thread;
    private Thread uploader;
    private final List<double[]> pending = new ArrayList<>();
    private Biquad[] hp, lp;
    private long sec = -1, firstNs = -1, countForRate;
    private double peak, sumSq;
    private int n, warm;
    private long offsetMs;

    static void start(Context ctx) {
        Intent i = new Intent(ctx, NodeService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i); else ctx.startService(i);
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (thread != null) return START_STICKY;
        startForeground(1, notification());
        power = (PowerManager) getSystemService(POWER_SERVICE);
        wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "QuakeNode:sensor");
        wake.acquire();
        SensorManager sm = (SensorManager) getSystemService(SENSOR_SERVICE);
        Sensor acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (acc == null) { lastError = "no accelerometer"; return START_STICKY; }
        sensorName = acc.getName() + " (" + acc.getVendor() + "), res " + acc.getResolution() + " m/s2";
        thread = new HandlerThread("quake-node-sensor");
        thread.start();
        offsetMs = System.currentTimeMillis() - SystemClock.elapsedRealtime();
        sm.registerListener(this, acc, SensorManager.SENSOR_DELAY_FASTEST, new Handler(thread.getLooper()));
        uploader = new Thread(this::uploadLoop, "quake-node-upload");
        uploader.setDaemon(true);
        uploader.start();
        Log.i(TAG, "started: " + sensorName);
        return START_STICKY;
    }

    private Notification notification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel("node", "Quake sensor", NotificationManager.IMPORTANCE_MIN));
            b = new Notification.Builder(this, "node");
        } else {
            b = new Notification.Builder(this);
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        return b.setContentTitle("Quake sensor running").setContentText("Sending shaking to the Office Pi")
                .setSmallIcon(android.R.drawable.ic_menu_compass).setContentIntent(pi).setOngoing(true).build();
    }

    @Override public void onAccuracyChanged(Sensor s, int a) { }

    @Override public void onSensorChanged(SensorEvent e) {
        events++;
        // Measure the real sample rate over the first 3 s, then build the filters for it.
        if (hp == null) {
            if (firstNs < 0) firstNs = e.timestamp;
            countForRate++;
            double dt = (e.timestamp - firstNs) / 1e9;
            if (dt < 3) return;
            rate = countForRate / dt;
            double fs = rate, fhi = Math.min(15.0, fs * 0.4);
            hp = new Biquad[3]; lp = new Biquad[3];
            for (int i = 0; i < 3; i++) { hp[i] = Biquad.highpass(fs, 1.0); lp[i] = Biquad.lowpass(fs, fhi); }
            Log.i(TAG, "sample rate " + rate + " Hz");
        }
        long ms = offsetMs + e.timestamp / 1_000_000L;
        long s = ms / 1000;
        if (s != sec) {
            if (sec > 0 && n > 0) finishSecond();
            sec = s; peak = 0; sumSq = 0; n = 0;
            offsetMs = System.currentTimeMillis() - SystemClock.elapsedRealtime();
        }
        double m2 = 0;
        for (int i = 0; i < 3; i++) { double v = lp[i].step(hp[i].step(e.values[i] / G)); m2 += v * v; }
        if (warm < (int) (rate * 3)) { warm++; return; }      // let the filters settle
        double m = Math.sqrt(m2) * 1000;
        if (m > peak) peak = m;
        sumSq += m * m; n++;
    }

    private void finishSecond() {
        lastPeak = peak;
        double[] row = {sec, Math.round(peak * 100) / 100.0, Math.round(Math.sqrt(sumSq / n) * 100) / 100.0, n,
                power.isInteractive() ? 1 : 0};
        synchronized (pending) {
            pending.add(row);
            if (pending.size() > 3600) pending.remove(0);
        }
    }

    private void uploadLoop() {
        while (true) {
            try { Thread.sleep(10_000); } catch (InterruptedException e) { return; }
            List<double[]> rows;
            synchronized (pending) { rows = new ArrayList<>(pending); }
            if (rows.isEmpty()) continue;
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            try {
                JSONArray a = new JSONArray();
                for (double[] r : rows) {
                    a.put(new JSONArray().put((long) r[0]).put(r[1]).put(r[2]).put((int) r[3]).put((int) r[4]));
                }
                byte[] body = new JSONObject().put("dev", p.getString("name", "office-phone"))
                        .put("model", Build.MANUFACTURER + " " + Build.MODEL).put("rate", Math.round(rate))
                        .put("rows", a).toString().getBytes("UTF-8");
                HttpURLConnection c = (HttpURLConnection) new URL(p.getString("url", "http://192.168.4.34:8768/remote")).openConnection();
                c.setConnectTimeout(3000); c.setReadTimeout(5000);
                c.setRequestMethod("POST"); c.setDoOutput(true);
                c.setFixedLengthStreamingMode(body.length);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream o = c.getOutputStream()) { o.write(body); }
                int code = c.getResponseCode();
                c.disconnect();
                uploads++;
                if (code == 200) {
                    synchronized (pending) { pending.subList(0, Math.min(rows.size(), pending.size())).clear(); }
                    rowsSent += rows.size(); lastError = "";
                } else lastError = "HTTP " + code;
            } catch (Exception e) { lastError = String.valueOf(e); }
        }
    }

    @Override public void onDestroy() {
        ((SensorManager) getSystemService(SENSOR_SERVICE)).unregisterListener(this);
        if (thread != null) thread.quitSafely();
        if (uploader != null) uploader.interrupt();
        if (wake != null && wake.isHeld()) wake.release();
        super.onDestroy();
    }

    /** RBJ-cookbook 2nd-order Butterworth section. */
    static final class Biquad {
        final double b0, b1, b2, a1, a2;
        double x1, x2, y1, y2;
        Biquad(double b0, double b1, double b2, double a0, double a1, double a2) {
            this.b0 = b0 / a0; this.b1 = b1 / a0; this.b2 = b2 / a0; this.a1 = a1 / a0; this.a2 = a2 / a0;
        }
        static Biquad lowpass(double fs, double f) {
            double w = 2 * Math.PI * f / fs, al = Math.sin(w) / Math.sqrt(2), c = Math.cos(w);
            return new Biquad((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + al, -2 * c, 1 - al);
        }
        static Biquad highpass(double fs, double f) {
            double w = 2 * Math.PI * f / fs, al = Math.sin(w) / Math.sqrt(2), c = Math.cos(w);
            return new Biquad((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al);
        }
        double step(double x) {
            double y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1; x1 = x; y2 = y1; y1 = y;
            return y;
        }
    }
}
