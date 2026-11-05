package com.kitchenhome;

import android.util.Log;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Starts the adbd watchdog (/system/bin/kh-adbd-watchdog.sh, see scripts/device/adbd-watchdog.sh)
 * once per boot.
 *
 * Init can't start it (SELinux won't let init run a shell as root), but the Echo's own adbd runs
 * as root and accepts unauthenticated connections from localhost on these unlocked units
 * (ro.adb.secure=0). So we open a local adb connection and run one shell command that launches
 * the watchdog detached. The watchdog sets debug.kh.adbdwd to its pid while it runs; system
 * properties reset on reboot, so this does nothing until the next boot.
 */
final class AdbWatchdog {
    private static final String TAG = "KitchenHome";
    private static final String PROP = "debug.kh.adbdwd";
    // The shell stays open a few seconds after backgrounding: when it exits, adbd tears down the
    // session's process group, and under boot load that killed the watchdog before setsid ran.
    private static final String CMD =
            "setsid /system/bin/sh /system/bin/kh-adbd-watchdog.sh </dev/null >/dev/null 2>&1 & sleep 5";
    private static final int A_CNXN = 0x4e584e43, A_OPEN = 0x4e45504f, A_OKAY = 0x59414b4f,
            A_CLSE = 0x45534c43, A_WRTE = 0x45545257;
    private static volatile boolean started;

    private AdbWatchdog() {}

    private static java.io.File logFile;

    /** Status lines for debugging, readable as root at /data/data/com.kitchenhome/files/adbd-watchdog.log. */
    private static void note(String msg) {
        Log.i(TAG, "adbd watchdog: " + msg);
        if (logFile == null) return;
        try (java.io.FileWriter w = new java.io.FileWriter(logFile, logFile.length() < 20000)) {
            w.write(new java.util.Date() + "  " + msg + "\n");
        } catch (IOException ignored) {
        }
    }

    /** Tries 20 s after start (lets boot settle), then every 5 minutes until the watchdog is running. */
    static void ensureRunning(android.content.Context ctx) {
        if (started) return;
        started = true;
        logFile = new java.io.File(ctx.getFilesDir(), "adbd-watchdog.log");
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int attempt = 0; attempt < 48; attempt++) {
                    try { Thread.sleep(attempt == 0 ? 20000 : 5 * 60 * 1000); } catch (InterruptedException e) { return; }
                    if (running()) { note("running (pid " + getprop(PROP) + ")"); return; }
                    try {
                        runShell(CMD);
                        Thread.sleep(1000);
                        if (running()) { note("started (pid " + getprop(PROP) + ")"); return; }
                        note("launch command ran but the watchdog is not running");
                    } catch (Exception e) {
                        note("attempt " + (attempt + 1) + " failed: " + e);
                    }
                }
            }
        }, "adbd-watchdog-launcher");
        t.setDaemon(true);
        t.start();
    }

    /** The watchdog sets the property when it starts; it resets on reboot. (Apps can't see root
     *  processes in /proc here, so the pid itself can't be checked.) */
    private static boolean running() {
        return !getprop(PROP).isEmpty();
    }

    private static String getprop(String name) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            return (String) sp.getMethod("get", String.class, String.class).invoke(null, name, "");
        } catch (Exception e) {
            return "";
        }
    }

    /** Minimal adb client: CNXN, OPEN shell:cmd, ack output until the stream closes. */
    private static void runShell(String cmd) throws IOException {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", 5555), 3000);
            // If another client (the PC) holds adbd, our connection just waits; give up after 15 s.
            s.setSoTimeout(15000);
            OutputStream out = s.getOutputStream();
            DataInputStream in = new DataInputStream(s.getInputStream());
            send(out, A_CNXN, 0x01000000, 4096, "host::\0");
            int[] h = read(in);
            if (h[0] != A_CNXN) throw new IOException("adbd answered 0x" + Integer.toHexString(h[0]) + ", not CNXN");
            note("connected to adbd");
            send(out, A_OPEN, 1, 0, "shell:" + cmd + "\0");
            while (true) {
                h = read(in);
                if (h[0] == A_WRTE) send(out, A_OKAY, 1, h[1], "");
                else if (h[0] == A_CLSE) { send(out, A_CLSE, 1, h[1], ""); return; }
            }
        }
    }

    private static void send(OutputStream out, int cmd, int a0, int a1, String data) throws IOException {
        byte[] d = data.getBytes(StandardCharsets.UTF_8);
        int sum = 0;
        for (byte b : d) sum += b & 0xff;
        ByteBuffer bb = ByteBuffer.allocate(24 + d.length).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(cmd).putInt(a0).putInt(a1).putInt(d.length).putInt(sum).putInt(~cmd).put(d);
        out.write(bb.array());
        out.flush();
    }

    /** Reads one packet; returns {command, arg0, arg1} and discards the payload. */
    private static int[] read(DataInputStream in) throws IOException {
        byte[] hdr = new byte[24];
        in.readFully(hdr);
        ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        int cmd = bb.getInt(), a0 = bb.getInt(), a1 = bb.getInt(), len = bb.getInt();
        if (len < 0 || len > 1 << 20) throw new IOException("bad adb packet");
        in.readFully(new byte[len]);
        return new int[]{cmd, a0, a1};
    }
}
