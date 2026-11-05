package com.echocam;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.List;

/**
 * Tiny HTTP camera server on port 8090, HTTP Basic auth (user "cam", random password generated on first start
 * and kept in the app's private files/password). The camera is only open while at least one request is
 * being served, so it costs nothing when nobody is watching.
 *
 *   GET /snapshot.jpg   one JPEG                    (403 while disarmed)
 *   GET /stream.mjpg    MJPEG stream, about 5 fps   (403 while disarmed)
 *   GET /status         JSON, includes "armed"
 *   POST /arm           body exactly "true" or "false" arms or disarms the camera (Home Assistant's switch).
 *                       Disarmed is the default and is remembered across restarts (files/armed).
 */
public class CamService extends Service {
    static final String TAG = "EchoCam";
    static final String ENABLED_FLAG = "enabled";
    static final int PORT = 8090;
    static final long FRAME_INTERVAL_MS = 200;   // encode at most 5 frames per second
    static final int WARMUP_FRAMES = 15;          // let auto-exposure settle before a snapshot

    static final String ARMED_FLAG = "armed";

    private volatile boolean running;
    private volatile boolean armed;
    private ServerSocket server;
    private byte[] expectedAuth;                  // SHA-256 of "cam:<password>"

    private final Object camLock = new Object();
    private Camera cam;
    private SurfaceTexture tex;
    private int clients;
    private int width, height;

    private final Object frameLock = new Object();
    private byte[] jpeg;
    private long seq;            // frames encoded since the camera opened
    private long framesSeen;     // frames delivered since the camera opened
    private long lastEncode;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            expectedAuth = sha256(("cam:" + loadOrCreatePassword()).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.e(TAG, "password", e);
            stopSelf();
            return;
        }
        Notification n = new Notification.Builder(this)
                .setContentTitle("Echo Cam server running")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .build();
        startForeground(1, n);
        armed = new File(getFilesDir(), ARMED_FLAG).exists();
        running = true;
        new Thread(new Runnable() { public void run() { acceptLoop(); } }, "echocam-accept").start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try { new File(getFilesDir(), ENABLED_FLAG).createNewFile(); } catch (IOException ignored) { }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        new File(getFilesDir(), ENABLED_FLAG).delete();
        try { if (server != null) server.close(); } catch (IOException ignored) { }
        synchronized (camLock) { clients = 0; closeCamera(); }
        super.onDestroy();
    }

    private String loadOrCreatePassword() throws IOException {
        File f = new File(getFilesDir(), "password");
        if (f.exists()) {
            byte[] b = new byte[(int) f.length()];
            try (FileInputStream in = new FileInputStream(f)) { int r = in.read(b); }
            String p = new String(b, StandardCharsets.UTF_8).trim();
            if (p.length() >= 12) return p;
        }
        byte[] raw = new byte[15];
        new SecureRandom().nextBytes(raw);
        String p = Base64.encodeToString(raw, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        try (FileOutputStream out = new FileOutputStream(f)) { out.write(p.getBytes(StandardCharsets.UTF_8)); }
        return p;
    }

    // ---------------------------------------------------------------- HTTP

    private void acceptLoop() {
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(PORT));
            while (running) {
                final Socket s = server.accept();
                new Thread(new Runnable() { public void run() { handle(s); } }, "echocam-client").start();
            }
        } catch (IOException e) {
            if (running) Log.e(TAG, "server", e);
        }
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(10000);
            BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.ISO_8859_1));
            String request = in.readLine();
            if (request == null) return;
            String auth = null;
            int contentLength = 0;
            for (String h; (h = in.readLine()) != null && !h.isEmpty(); ) {
                if (h.regionMatches(true, 0, "Authorization:", 0, 14)) auth = h.substring(14).trim();
                if (h.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                    try { contentLength = Math.min(1024, Integer.parseInt(h.substring(15).trim())); }
                    catch (NumberFormatException ignored) { }
                }
            }
            String[] parts = request.split(" ");
            String method = parts[0];
            String path = parts.length > 1 ? parts[1] : "/";
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            OutputStream out = sock.getOutputStream();

            if (!authorized(auth)) {
                SystemClock.sleep(1000);   // slow down password guessing
                write(out, "HTTP/1.0 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"Echo Cam\"\r\n"
                        + "Content-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }
            if (path.equals("/arm")) {
                // Only POST with a body of exactly "true" or "false" (Home Assistant's switch), so a stray GET or a
                // cross-site request from a browser with cached credentials can't flip it.
                char[] body = new char[contentLength];
                int got = 0;
                for (int r; got < contentLength && (r = in.read(body, got, contentLength - got)) > 0; ) got += r;
                String b = new String(body, 0, got).trim();
                if (!method.equals("POST") || !(b.equals("true") || b.equals("false"))) {
                    write(out, "HTTP/1.0 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                    return;
                }
                setArmed(b.equals("true"));
                status(out);
                return;
            }
            if ((path.equals("/snapshot.jpg") || path.equals("/stream.mjpg")) && !armed) {
                write(out, "HTTP/1.0 403 Forbidden\r\nContent-Type: text/plain\r\nContent-Length: 15\r\n"
                        + "Connection: close\r\n\r\ncamera disarmed");
                return;
            }
            sock.setSoTimeout(0);
            switch (path) {
                case "/snapshot.jpg": snapshot(out); break;
                case "/stream.mjpg":  stream(out); break;
                case "/status":       status(out); break;
                default: write(out, "HTTP/1.0 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
            }
        } catch (Exception e) {
            Log.w(TAG, "client: " + e);
        }
    }

    private void setArmed(boolean on) {
        File f = new File(getFilesDir(), ARMED_FLAG);
        try { if (on) f.createNewFile(); else f.delete(); } catch (IOException e) { Log.w(TAG, "armed flag: " + e); }
        armed = on;
        Log.i(TAG, on ? "armed" : "disarmed");
        if (!on) {   // open streams notice within one frame and close; this wakes any waiting ones
            synchronized (frameLock) { frameLock.notifyAll(); }
        }
    }

    private boolean authorized(String header) {
        if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) return false;
        try {
            byte[] given = Base64.decode(header.substring(6).trim(), Base64.DEFAULT);
            return MessageDigest.isEqual(sha256(given), expectedAuth);   // constant-time compare
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void snapshot(OutputStream out) throws IOException, InterruptedException {
        acquire();
        try {
            byte[] img = waitForFrame(-1, WARMUP_FRAMES, 8000);
            if (!armed) {   // disarmed while the camera was warming up: send nothing
                write(out, "HTTP/1.0 403 Forbidden\r\nContent-Type: text/plain\r\nContent-Length: 15\r\n"
                        + "Connection: close\r\n\r\ncamera disarmed");
                return;
            }
            if (img == null) {
                write(out, "HTTP/1.0 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }
            write(out, "HTTP/1.0 200 OK\r\nContent-Type: image/jpeg\r\nCache-Control: no-store\r\nContent-Length: "
                    + img.length + "\r\nConnection: close\r\n\r\n");
            out.write(img);
            out.flush();
        } finally {
            release();
        }
    }

    private void stream(OutputStream out) throws IOException, InterruptedException {
        acquire();
        try {
            write(out, "HTTP/1.0 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=echocamframe\r\n"
                    + "Cache-Control: no-store\r\nConnection: close\r\n\r\n");
            long last = 0;   // seq starts at 0 with no frame yet, so this waits for the first one
            while (running && armed) {
                byte[] img;
                long cur;
                synchronized (frameLock) {
                    long deadline = SystemClock.elapsedRealtime() + 5000;
                    while ((seq == last || jpeg == null) && running && armed) {
                        long left = deadline - SystemClock.elapsedRealtime();
                        if (left <= 0) throw new IOException("no frames from camera");
                        frameLock.wait(left);
                    }
                    if (!running || !armed || jpeg == null) break;
                    img = jpeg;
                    cur = seq;
                }
                last = cur;
                write(out, "--echocamframe\r\nContent-Type: image/jpeg\r\nContent-Length: " + img.length + "\r\n\r\n");
                out.write(img);
                write(out, "\r\n");
                out.flush();
            }
        } finally {
            release();   // client went away (write failed) or the service stopped
        }
    }

    private void status(OutputStream out) throws IOException {
        String body;
        synchronized (camLock) {
            body = "{\"armed\":" + armed + ",\"camera_open\":" + (cam != null) + ",\"clients\":" + clients
                    + ",\"width\":" + width + ",\"height\":" + height + "}";
        }
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        write(out, "HTTP/1.0 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + b.length
                + "\r\nConnection: close\r\n\r\n");
        out.write(b);
        out.flush();
    }

    private static void write(OutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static byte[] sha256(byte[] in) {
        try { return MessageDigest.getInstance("SHA-256").digest(in); }
        catch (Exception e) { throw new RuntimeException(e); }
    }

    // ---------------------------------------------------------------- camera

    private void acquire() throws IOException {
        synchronized (camLock) {
            clients++;
            if (cam == null) {
                try {
                    openCamera();
                } catch (RuntimeException | IOException e) {
                    clients--;
                    closeCamera();
                    throw new IOException("camera open failed: " + e);
                }
            }
        }
    }

    private void release() {
        synchronized (camLock) {
            if (--clients <= 0) { clients = 0; closeCamera(); }
        }
    }

    /** Waits for a frame newer than afterSeq, once at least minFramesSeen frames have arrived. */
    private byte[] waitForFrame(long afterSeq, long minFramesSeen, long timeoutMs) throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        synchronized (frameLock) {
            while (jpeg == null || seq <= afterSeq || framesSeen < minFramesSeen) {
                if (!armed || !running) return null;   // setArmed(false) wakes us; stop waiting
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0) return jpeg;
                frameLock.wait(left);
            }
            return jpeg;
        }
    }

    // Called with camLock held. Callbacks arrive on the main looper (the request threads have none).
    private void openCamera() throws IOException {
        cam = Camera.open(0);
        Camera.Parameters p = cam.getParameters();
        Camera.Size best = null;
        List<Camera.Size> sizes = p.getSupportedPreviewSizes();
        for (Camera.Size sz : sizes) {
            if (sz.width <= 1280 && sz.height <= 720 && (best == null || sz.width * sz.height > best.width * best.height)) best = sz;
        }
        if (best == null) best = sizes.get(0);
        width = best.width;
        height = best.height;
        p.setPreviewSize(width, height);
        p.setPreviewFormat(ImageFormat.NV21);
        cam.setParameters(p);
        tex = new SurfaceTexture(10);
        cam.setPreviewTexture(tex);
        int bufSize = width * height * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8;
        cam.addCallbackBuffer(new byte[bufSize]);
        cam.addCallbackBuffer(new byte[bufSize]);
        synchronized (frameLock) { jpeg = null; seq = 0; framesSeen = 0; lastEncode = 0; }
        final Rect rect = new Rect(0, 0, width, height);
        final int w = width, h = height;
        cam.setPreviewCallbackWithBuffer(new Camera.PreviewCallback() { public void onPreviewFrame(byte[] data, Camera camera) {
            long now = SystemClock.elapsedRealtime();
            boolean encode;
            synchronized (frameLock) {
                framesSeen++;
                encode = now - lastEncode >= FRAME_INTERVAL_MS;
                if (encode) lastEncode = now;
            }
            if (encode) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
                new YuvImage(data, ImageFormat.NV21, w, h, null).compressToJpeg(rect, 75, bos);
                synchronized (frameLock) {
                    jpeg = bos.toByteArray();
                    seq++;
                    frameLock.notifyAll();
                }
            }
            camera.addCallbackBuffer(data);
        } });
        cam.startPreview();
        Log.i(TAG, "camera open " + width + "x" + height);
    }

    // Called with camLock held.
    private void closeCamera() {
        if (cam != null) {
            try { cam.stopPreview(); } catch (RuntimeException ignored) { }
            cam.setPreviewCallbackWithBuffer(null);
            cam.release();
            cam = null;
            Log.i(TAG, "camera closed");
        }
        if (tex != null) { tex.release(); tex = null; }
        synchronized (frameLock) { jpeg = null; frameLock.notifyAll(); }
    }
}
