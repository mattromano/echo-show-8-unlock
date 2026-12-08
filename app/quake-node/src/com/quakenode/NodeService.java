package com.quakenode;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.BatteryManager;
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
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * A spare phone as an extra earthquake sensor for desk-sense (the Office Pi's seismograph).
 * Runs as a foreground service with a partial wake lock so the accelerometer keeps sampling with the screen off.
 * Each axis is filtered to 1-15 Hz (as desk-sense does); every second it records the peak and RMS shaking in mg,
 * the sample count, and whether the screen was on.
 * It also logs the phone's other sensors for each second (null when a sensor or the mic isn't available):
 *   hpa         barometer, mean pressure (hPa)
 *   hpa_jump    largest pressure change within the second (max - min, hPa): door slams show as pulses
 *   mic_rms_db, mic_peak_db  loudness in dBFS (0 = full scale, uncalibrated). Computed here from 100 ms buffers;
 *               the audio itself is never stored or sent.
 *   lux         ambient light (latest reading)
 *   prox_cm     proximity distance (latest reading; on the S7 edge 0 = near, 8 = far)
 *   gyro_dps    largest rotation rate within the second (deg/s): the phone being handled or tilted
 *   batt_c      battery temperature (C), only on rows where epoch_s % 60 == 0 (null otherwise)
 *   mic_low_db, mic_high_db  loudness of the 40-250 Hz band (planes, traffic, hum) and above 2 kHz (voices,
 *               clatter), dBFS; see Bands
 * Each second's row is posted as soon as it is complete: AUX_WAIT_MS after the second ends (for the last baro,
 * gyro and mic readings of that second to arrive), so shaking reaches desk-sense within about half a second,
 * as fast as the Pi's own sensor. Rows that fail to send are kept (up to an hour) and go with the next post:
 *   POST <url> {"dev": <name>, "model": ..., "rows": [[epoch_s, peak_mg, rms_mg, n, screen_on,
 *               hpa, hpa_jump, mic_rms_db, mic_peak_db, lux, prox_cm, gyro_dps, batt_c, mic_low_db, mic_high_db], ...]}
 * Every quarter-second (0.25 s) the peak shaking also goes out at once, in the same post, for desk-sense's
 * quarter-second alert (fastrule.py): "fast": [[quarter_start_epoch_s, peak_mg], ...]. A quarter that can't be sent
 * within FAST_MAX_AGE_MS is dropped rather than retried: late shaking must not line up with fresh shaking on the Pi.
 * Prefs ("node"): url (default http://192.168.4.34:8768/remote), name (default "office-phone").
 */
public class NodeService extends Service implements SensorEventListener {
    static final String TAG = "QuakeNode";
    static final String PREFS = "node";
    private static final double G = 9.80665;

    static volatile long events, uploads, rowsSent;
    static volatile double lastPeak, rate;
    static volatile String lastError = "", sensorName = "", extras = "";
    static volatile double[] lastRow;
    static final String[] AUX = {"hpa", "hpa_jump", "mic_rms_db", "mic_peak_db", "lux", "prox_cm", "gyro_dps", "batt_c",
            "mic_low_db", "mic_high_db"};

    private PowerManager power;
    private PowerManager.WakeLock wake;
    private HandlerThread thread;
    private Thread uploader;
    private final List<double[]> pending = new ArrayList<>();
    private final List<double[]> fast = new ArrayList<>();      // {quarter start (epoch s), peak mg}, guarded by pending
    private static final long FAST_MAX_AGE_MS = 1000;
    private long quarter = -1;                                // current quarter: epoch ms / 250
    private double qPeak;
    private Biquad[] hp, lp;
    private long sec = -1, firstNs = -1, countForRate;
    private double peak, sumSq;
    private int n, warm;
    private long offsetMs;
    private Sensor baro, gyro, light, prox;
    private double luxNow = Double.NaN, proxNow = Double.NaN;
    private static final long AUX_WAIT_MS = 300;            // a finished second waits this long for its aux values
    private Handler handler;                                // the sensor thread's handler
    private Thread mic;
    private WaveLog wave;                                   // raw accelerometer kept on the phone (WaveLog.java)
    // Per-second aggregates keyed by epoch second. baro: {sum, n, min, max}; gyro: {max}; mic: {sumSq, n, peak}
    private final Map<Long, double[]> baroSec = new HashMap<>(), gyroSec = new HashMap<>(), micSec = new HashMap<>();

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
        Handler h = new Handler(thread.getLooper()); handler = h;
        java.io.File ext = getExternalFilesDir(null);
        if (ext != null) wave = new WaveLog(new java.io.File(ext, "wave"));
        sm.registerListener(this, acc, SensorManager.SENSOR_DELAY_FASTEST, h);
        // The other sensors are optional: a missing one just leaves its columns null.
        baro = sm.getDefaultSensor(Sensor.TYPE_PRESSURE);
        gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        light = sm.getDefaultSensor(Sensor.TYPE_LIGHT);
        prox = sm.getDefaultSensor(Sensor.TYPE_PROXIMITY);
        StringBuilder x = new StringBuilder();
        for (Sensor s : new Sensor[]{baro, gyro, light, prox}) {
            if (s == null) continue;
            int rateUs = s == gyro ? 20_000 : s == baro ? 40_000 : SensorManager.SENSOR_DELAY_NORMAL;   // 50 / 25 Hz
            if (sm.registerListener(this, s, rateUs, h)) x.append(x.length() > 0 ? ", " : "").append(s.getName());
        }
        extras = x.toString();
        mic = new Thread(this::micLoop, "quake-node-mic");
        mic.setDaemon(true);
        mic.start();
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
        Sensor t = e.sensor;
        if (t != null && t.getType() != Sensor.TYPE_ACCELEROMETER) { auxEvent(e); return; }
        events++;
        if (wave != null) wave.add(offsetMs + e.timestamp / 1_000_000L, e.values[0], e.values[1], e.values[2]);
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
        long q = ms / 250;
        if (q != quarter) {
            if (quarter > 0 && qPeak > 0) {
                double[] f = {quarter / 4.0, Math.round(qPeak * 100) / 100.0};
                synchronized (pending) { fast.add(f); if (fast.size() > 40) fast.remove(0); pending.notifyAll(); }
            }
            quarter = q; qPeak = 0;
        }
        if (m > qPeak) qPeak = m;
        if (m > peak) peak = m;
        sumSq += m * m; n++;
    }

    private long evSec(SensorEvent e) { return (offsetMs + e.timestamp / 1_000_000L) / 1000; }

    private void auxEvent(SensorEvent e) {
        switch (e.sensor.getType()) {
            case Sensor.TYPE_PRESSURE: {
                double v = e.values[0];
                double[] a = baroSec.get(evSec(e));
                if (a == null) baroSec.put(evSec(e), new double[]{v, 1, v, v});
                else { a[0] += v; a[1]++; a[2] = Math.min(a[2], v); a[3] = Math.max(a[3], v); }
                break;
            }
            case Sensor.TYPE_GYROSCOPE: {
                double w = Math.toDegrees(Math.sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1]
                        + e.values[2] * e.values[2]));
                double[] a = gyroSec.get(evSec(e));
                if (a == null) gyroSec.put(evSec(e), new double[]{w}); else a[0] = Math.max(a[0], w);
                break;
            }
            case Sensor.TYPE_LIGHT: luxNow = e.values[0]; break;
            case Sensor.TYPE_PROXIMITY: proxNow = e.values[0]; break;
        }
    }

    /** Microphone loudness per second. Each 100 ms buffer is reduced to sums right away and then overwritten. */
    private void micLoop() {
        final int fs = 16000, chunk = fs / 10;
        while (true) {
            AudioRecord rec = null;
            try {
                if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    Thread.sleep(10_000); continue;            // not granted yet: open the app to allow it
                }
                int min = AudioRecord.getMinBufferSize(fs, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, fs, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, Math.max(min, chunk * 2 * 4));
                if (rec.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("mic init");
                rec.startRecording();
                short[] buf = new short[chunk];
                Bands bands = new Bands(fs);
                while (true) {
                    int got = rec.read(buf, 0, chunk);
                    if (got <= 0) throw new IllegalStateException("mic read " + got);
                    bands.lowSs = 0; bands.highSs = 0; bands.add(buf, got);
                    double ss = 0, pk = 0;
                    for (int i = 0; i < got; i++) { double v = buf[i]; ss += v * v; if (Math.abs(v) > pk) pk = Math.abs(v); }
                    long s = System.currentTimeMillis() / 1000;
                    synchronized (micSec) {
                        double[] a = micSec.get(s);
                        if (a == null) micSec.put(s, new double[]{ss, got, pk, bands.lowSs, bands.highSs});
                        else { a[0] += ss; a[1] += got; a[2] = Math.max(a[2], pk); a[3] += bands.lowSs; a[4] += bands.highSs; }
                    }
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                Log.w(TAG, "mic: " + e);
                try { Thread.sleep(10_000); } catch (InterruptedException ie) { return; }
            } finally {
                if (rec != null) { try { rec.stop(); } catch (Exception ignored) { } rec.release(); }
            }
        }
    }

    private static double r(double v, double scale) { return Double.isNaN(v) ? v : Math.round(v * scale) / scale; }
    private static double db(double v) { return 20 * Math.log10(Math.max(v, 1) / 32768.0); }

    private double batteryC() {
        Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int t = b == null ? Integer.MIN_VALUE : b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
        return t == Integer.MIN_VALUE ? Double.NaN : t / 10.0;
    }

    private void finishSecond() {
        lastPeak = peak;
        double[] row = new double[5 + AUX.length];
        row[0] = sec; row[1] = Math.round(peak * 100) / 100.0; row[2] = Math.round(Math.sqrt(sumSq / n) * 100) / 100.0;
        row[3] = n; row[4] = power.isInteractive() ? 1 : 0;
        row[9] = r(luxNow, 10); row[10] = r(proxNow, 10);    // on-change sensors: their value as this second ends
        // The baro, gyro and mic values for a second can still be arriving when it ends (mic buffers are 100 ms,
        // baro 25 Hz, gyro 50 Hz), so the row waits AUX_WAIT_MS on the sensor thread, then goes out.
        handler.postDelayed(() -> addAux(row), AUX_WAIT_MS);
    }

    private void addAux(double[] row) {
        long s = (long) row[0];
        double[] b = baroSec.get(s), g = gyroSec.get(s), m;
        synchronized (micSec) { m = micSec.get(s); }
        row[5] = b == null ? Double.NaN : r(b[0] / b[1], 1000);
        row[6] = b == null ? Double.NaN : r(b[3] - b[2], 1000);
        row[7] = m == null ? Double.NaN : r(db(Math.sqrt(m[0] / m[1])), 10);
        row[8] = m == null ? Double.NaN : r(db(m[2]), 10);
        row[11] = g == null ? Double.NaN : r(g[0], 100);
        row[12] = s % 60 == 0 ? batteryC() : Double.NaN;
        row[13] = m == null ? Double.NaN : r(db(Math.sqrt(m[3] / m[1])), 10);
        row[14] = m == null ? Double.NaN : r(db(Math.sqrt(m[4] / m[1])), 10);
        prune(baroSec, s); prune(gyroSec, s);
        synchronized (micSec) { prune(micSec, s); }
        lastRow = row;
        synchronized (pending) {
            pending.add(row);
            if (pending.size() > 3600) pending.remove(0);
            pending.notifyAll();                            // wake the uploader now
        }
    }

    private static void prune(Map<Long, double[]> m, long upTo) {
        for (Iterator<Long> it = m.keySet().iterator(); it.hasNext(); ) if (it.next() <= upTo) it.remove();
    }

    private void uploadLoop() {
        boolean failed = false;
        while (true) {
            List<double[]> rows, quarters;
            try {
                if (failed) Thread.sleep(2_000);            // Pi unreachable: retry every 2 s, rows keep queueing
                synchronized (pending) {
                    while (pending.isEmpty() && fast.isEmpty()) pending.wait(5_000);
                    rows = new ArrayList<>(pending);
                    quarters = new ArrayList<>(fast); fast.clear();     // quarters are sent once, never retried
                }
            } catch (InterruptedException e) { return; }
            long nowMs = System.currentTimeMillis();
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            try {
                JSONArray a = new JSONArray();
                for (double[] r : rows) {
                    JSONArray j = new JSONArray().put((long) r[0]).put(r[1]).put(r[2]).put((int) r[3]).put((int) r[4]);
                    for (int i = 5; i < r.length; i++) j.put(Double.isNaN(r[i]) ? JSONObject.NULL : (Object) r[i]);
                    a.put(j);
                }
                JSONArray fa = new JSONArray();
                for (double[] f : quarters)
                    if (nowMs - (long) (f[0] * 1000) - 250 <= FAST_MAX_AGE_MS) fa.put(new JSONArray().put(f[0]).put(f[1]));
                if (a.length() == 0 && fa.length() == 0) continue;
                JSONObject jo = new JSONObject().put("dev", p.getString("name", "office-phone"))
                        .put("model", Build.MANUFACTURER + " " + Build.MODEL).put("rate", Math.round(rate)).put("rows", a);
                if (fa.length() > 0) jo.put("fast", fa);
                byte[] body = jo.toString().getBytes("UTF-8");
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
                    rowsSent += rows.size(); lastError = ""; failed = false;
                } else { lastError = "HTTP " + code; failed = true; }
            } catch (Exception e) { lastError = String.valueOf(e); failed = true; }
        }
    }

    @Override public void onDestroy() {
        ((SensorManager) getSystemService(SENSOR_SERVICE)).unregisterListener(this);
        if (wave != null) wave.close();
        if (thread != null) thread.quitSafely();
        if (uploader != null) uploader.interrupt();
        if (mic != null) mic.interrupt();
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
