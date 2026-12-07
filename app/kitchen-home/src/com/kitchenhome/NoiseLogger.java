package com.kitchenhome;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * Room loudness from the Echo's microphone, one row per second, sent to desk-sense on the Office Pi
 * (POST http://192.168.4.34:8768/remote every 10 s) in the same row layout as the Quake Node phone, with only the
 * mic columns filled:
 *   [epoch_s, null, null, 0, screen_on, null, null, mic_rms_db, mic_peak_db, null, null, null, null,
 *    mic_low_db, mic_high_db]
 * mic_low_db is the 40-250 Hz band (planes, traffic, hum), mic_high_db above 2 kHz (voices, clatter); see Bands.
 * Loudness is dBFS (0 = full scale, uncalibrated). Each 100 ms buffer is reduced to a sum of squares and a peak
 * right away; the audio itself is never stored or sent. While this holds the mic, Alexa's wake word may not work.
 */
final class NoiseLogger {
    private static final String TAG = "KitchenHome";
    private static final String URL_ = "http://192.168.4.34:8768/remote";
    private static Thread mic, uploader;
    private static final List<Object[]> pending = new ArrayList<>();

    static String devName() {
        switch (Build.DEVICE) {
            case "crown": return "kitchen-show8";
            case "checkers": return "office-show5";
            default: return "echo-" + Build.DEVICE;
        }
    }

    static synchronized void start(final Context ctx) {
        if (mic != null && mic.isAlive()) return;
        final Context app = ctx.getApplicationContext();
        mic = new Thread(() -> micLoop(app), "noise-mic");
        mic.setDaemon(true);
        mic.start();
        uploader = new Thread(NoiseLogger::uploadLoop, "noise-upload");
        uploader.setDaemon(true);
        uploader.start();
    }

    private static double db(double v) { return Math.round(200 * Math.log10(Math.max(v, 1) / 32768.0)) / 10.0; }

    private static void micLoop(Context ctx) {
        final int fs = 16000, chunk = fs / 10;
        PowerManager power = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        boolean warned = false;
        while (true) {
            AudioRecord rec = null;
            try {
                if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    if (!warned) { Log.w(TAG, "noise mic: RECORD_AUDIO not granted (adb shell pm grant com.kitchenhome android.permission.RECORD_AUDIO)"); warned = true; }
                    Thread.sleep(30_000); continue;
                }
                int min = AudioRecord.getMinBufferSize(fs, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                rec = new AudioRecord(MediaRecorder.AudioSource.MIC, fs, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, Math.max(min, chunk * 2 * 4));
                if (rec.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("mic init");
                rec.startRecording();
                short[] buf = new short[chunk];
                Bands bands = new Bands(fs);
                long sec = -1; double ss = 0, pk = 0; int n = 0;
                while (true) {
                    int got = rec.read(buf, 0, chunk);
                    if (got <= 0) throw new IllegalStateException("mic read " + got);
                    long s = System.currentTimeMillis() / 1000;
                    if (s != sec) {
                        if (sec > 0 && n > 0) add(sec, Math.sqrt(ss / n), pk, Math.sqrt(bands.lowSs / n),
                                Math.sqrt(bands.highSs / n), power.isInteractive());
                        sec = s; ss = 0; pk = 0; n = 0; bands.lowSs = 0; bands.highSs = 0;
                    }
                    bands.add(buf, got);
                    for (int i = 0; i < got; i++) { double v = buf[i]; ss += v * v; if (Math.abs(v) > pk) pk = Math.abs(v); }
                    n += got;
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                Log.w(TAG, "noise mic: " + e);
                try { Thread.sleep(10_000); } catch (InterruptedException ie) { return; }
            } finally {
                if (rec != null) { try { rec.stop(); } catch (Exception ignored) { } rec.release(); }
            }
        }
    }

    private static void add(long sec, double rms, double peak, double low, double high, boolean screen) {
        Object n = JSONObject.NULL;
        Object[] row = {sec, n, n, 0, screen ? 1 : 0, n, n, db(rms), db(peak), n, n, n, n, db(low), db(high)};
        synchronized (pending) {
            pending.add(row);
            if (pending.size() > 3600) pending.remove(0);
        }
    }

    private static void uploadLoop() {
        while (true) {
            try { Thread.sleep(10_000); } catch (InterruptedException e) { return; }
            List<Object[]> rows;
            synchronized (pending) { rows = new ArrayList<>(pending); }
            if (rows.isEmpty()) continue;
            try {
                JSONArray a = new JSONArray();
                for (Object[] r : rows) { JSONArray j = new JSONArray(); for (Object v : r) j.put(v); a.put(j); }
                byte[] body = new JSONObject().put("dev", devName()).put("model", "Amazon " + Build.MODEL + " (mic)")
                        .put("rows", a).toString().getBytes("UTF-8");
                HttpURLConnection c = (HttpURLConnection) new URL(URL_).openConnection();
                c.setConnectTimeout(3000); c.setReadTimeout(5000);
                c.setRequestMethod("POST"); c.setDoOutput(true);
                c.setFixedLengthStreamingMode(body.length);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream o = c.getOutputStream()) { o.write(body); }
                int code = c.getResponseCode();
                c.disconnect();
                if (code == 200) synchronized (pending) { pending.subList(0, Math.min(rows.size(), pending.size())).clear(); }
            } catch (Exception e) { /* Pi unreachable: keep the rows and try again */ }
        }
    }
}
