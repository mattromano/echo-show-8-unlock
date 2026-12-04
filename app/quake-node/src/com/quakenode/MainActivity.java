package com.quakenode;

import android.app.Activity;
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
                    + (NodeService.lastError.isEmpty() ? "" : "Error: " + NodeService.lastError + "\n")
                    + "\nKeep the phone flat, plugged in, and somewhere nobody bumps it.\nYou can turn the screen off.");
            h.postDelayed(this, 1000);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        text = new TextView(this);
        text.setTextSize(18);
        text.setPadding(48, 96, 48, 48);
        text.setGravity(Gravity.TOP);
        setContentView(text);
        NodeService.start(this);
    }

    @Override protected void onResume() { super.onResume(); h.post(tick); }
    @Override protected void onPause() { h.removeCallbacks(tick); super.onPause(); }
}
