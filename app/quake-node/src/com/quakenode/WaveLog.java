package com.quakenode;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * The raw accelerometer, kept on the phone for a few days so a quake's waveform can be pulled afterwards.
 *
 * Samples are averaged into 100 bins a second (10 ms each; the phone delivers ~400/s) and written once a second to
 * <external files>/wave/YYYYMMDD-HH.bin (local time) in desk-sense's waveform format: each record is
 * [epoch start, float64][n, uint16] then n x (x, y, z) int16 little-endian, here in units of 1/8192 g
 * (0.122 mg, +/-4 g), unfiltered (gravity included). A bin the phone skipped repeats the one before.
 * About 52 MB a day; files older than KEEP_DAYS are deleted. Readable over adb without root.
 */
final class WaveLog {
    static final int FS = 100;
    static final double COUNTS_PER_G = 8192.0;
    static final int KEEP_DAYS = 3;
    private static final double G = 9.80665;

    static volatile long records, bytes;
    static volatile String error = "";

    private final File dir;
    private final double[] sum = new double[FS * 3];
    private final int[] cnt = new int[FS];
    private long recSec = -1, lastPrune;
    private FileOutputStream out;
    private String outName = "";
    private final SimpleDateFormat hourName = new SimpleDateFormat("yyyyMMdd-HH", Locale.US);

    WaveLog(File dir) {
        this.dir = dir;
        if (!dir.isDirectory() && !dir.mkdirs()) error = "can't make " + dir;
    }

    File dir() { return dir; }

    /** One accelerometer sample: epoch milliseconds and the three axes in m/s^2. */
    void add(long ms, float x, float y, float z) {
        long s = Math.floorDiv(ms, 1000);
        if (s != recSec) {
            if (recSec > 0) flush();
            recSec = s;
            java.util.Arrays.fill(sum, 0); java.util.Arrays.fill(cnt, 0);
        }
        int b = (int) Math.min(FS - 1, Math.floorMod(ms, 1000) * FS / 1000);
        sum[b * 3] += x; sum[b * 3 + 1] += y; sum[b * 3 + 2] += z; cnt[b]++;
    }

    private void flush() {
        int first = -1;
        for (int b = 0; b < FS; b++) if (cnt[b] > 0) { first = b; break; }
        if (first < 0) return;
        ByteBuffer bb = ByteBuffer.allocate(10 + FS * 6).order(ByteOrder.LITTLE_ENDIAN);
        bb.putDouble(recSec).putShort((short) FS);
        int src = first;
        for (int b = 0; b < FS; b++) {
            if (cnt[b] > 0) src = b;
            for (int k = 0; k < 3; k++) {
                double g = sum[src * 3 + k] / cnt[src] / G;
                long c = Math.round(g * COUNTS_PER_G);
                bb.putShort((short) Math.max(-32768, Math.min(32767, c)));
            }
        }
        try {
            String name = hourName.format(new Date(recSec * 1000)) + ".bin";
            if (out == null || !name.equals(outName)) {
                if (out != null) out.close();
                out = new FileOutputStream(new File(dir, name), true); outName = name;
            }
            out.write(bb.array());
            out.flush();
            records++; bytes += bb.capacity();
        } catch (Exception e) {
            error = String.valueOf(e);
            out = null;
        }
        if (recSec - lastPrune > 3600) { lastPrune = recSec; prune(); }
    }

    private void prune() {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        long cut = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L;
        for (File f : fs) if (f.getName().endsWith(".bin") && f.lastModified() < cut && !f.delete()) error = "can't delete " + f;
    }

    void close() {
        try { if (out != null) out.close(); } catch (Exception ignored) { }
        out = null;
    }
}
