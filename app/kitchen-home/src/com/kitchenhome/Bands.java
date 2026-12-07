package com.kitchenhome;

/**
 * Splits microphone samples into two loudness bands, so planes (low roar) can be told from voices, dishes and hiss.
 *   low   40-250 Hz: jet engines, traffic, rumble (and fridge hum); distant jets carry mostly here
 *   high  above 2 kHz: speech consonants, clatter, birds, water
 * Second-order Butterworth filters (RBJ cookbook), state kept across buffers. Only sums of squares leave this class;
 * the audio itself is never stored.
 */
final class Bands {
    private final double[][] low, high;       // biquad sections: {b0, b1, b2, a1, a2, z1, z2}
    double lowSs, highSs;                      // sums of squares since the last take()

    Bands(int fs) {
        low = new double[][]{section(fs, 40, true), section(fs, 250, false)};
        high = new double[][]{section(fs, 2000, true)};
    }

    private static double[] section(int fs, double f, boolean highPass) {
        double w = 2 * Math.PI * f / fs, cos = Math.cos(w), alpha = Math.sin(w) / (2 * Math.sqrt(0.5)), a0 = 1 + alpha;
        double b1 = highPass ? -(1 + cos) : 1 - cos, b0 = highPass ? (1 + cos) / 2 : (1 - cos) / 2;
        return new double[]{b0 / a0, b1 / a0, b0 / a0, -2 * cos / a0, (1 - alpha) / a0, 0, 0};
    }

    private static double run(double[] s, double x) {      // transposed direct form II
        double y = s[0] * x + s[5];
        s[5] = s[1] * x - s[3] * y + s[6];
        s[6] = s[2] * x - s[4] * y;
        return y;
    }

    void add(short[] buf, int n) {
        for (int i = 0; i < n; i++) {
            double x = buf[i], l = x, h = x;
            for (double[] s : low) l = run(s, l);
            for (double[] s : high) h = run(s, h);
            lowSs += l * l; highSs += h * h;
        }
    }
}
