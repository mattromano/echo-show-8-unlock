package com.quakenode;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.widget.TextView;

/** Starts the sensor service and shows what it is doing. */
public class MainActivity extends Activity {
    private TextView text;
    private final Handler h = new Handler();
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            text.setText("Quake sensor\n\n"
                    + "Sensor: " + NodeService.sensorName + "\n"
                    + "Sample rate: " + Math.round(NodeService.rate) + " Hz\n"
                    + "Last second: " + String.format("%.2f", NodeService.lastPeak) + " mg peak\n"
                    + "Seconds sent: " + NodeService.rowsSent + "\n"
                    + "Other sensors: " + (NodeService.extras.isEmpty() ? "none" : NodeService.extras) + "\n"
                    + "Raw waveform kept: " + WaveLog.records + " s this run (" + WaveLog.bytes / 1_000_000 + " MB)"
                    + (WaveLog.error.isEmpty() ? "" : ", error: " + WaveLog.error) + "\n"
                    + aux()
                    + (NodeService.lastError.isEmpty() ? "" : "Error: " + NodeService.lastError + "\n")
                    + "\nKeep the phone flat, plugged in, and somewhere nobody bumps it.\nYou can turn the screen off.");
            h.postDelayed(this, 1000);
        }
    };

    private static String aux() {
        double[] r = NodeService.lastRow;
        if (r == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < NodeService.AUX.length; i++) {
            double v = r[5 + i];
            if (!Double.isNaN(v)) b.append("  ").append(NodeService.AUX[i]).append(": ").append(v).append("\n");
        }
        return b.toString();
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        text = new TextView(this);
        text.setTextSize(18);
        text.setPadding(48, 96, 48, 48);
        text.setGravity(Gravity.TOP);
        setContentView(text);
        NodeService.start(this);
        // Loudness only (never the audio itself); the service picks the permission up within 10 s.
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
    }

    @Override protected void onResume() { super.onResume(); h.post(tick); }
    @Override protected void onPause() { h.removeCallbacks(tick); super.onPause(); }
}
