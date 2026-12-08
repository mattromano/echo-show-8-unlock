package com.livingroomtv;

import android.app.Activity;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;

/**
 * The screensaver dashboard as an ordinary full-screen activity, for showing it on demand: Home Assistant opens it
 * when someone gets home (adb: am start -n com.livingroomtv/.DashActivity), or POST /dash on the hub. Apps can't
 * start the real screensaver without root, but this one doesn't hold the screen on, so after the idle time the
 * screensaver takes over with the same page. Any remote key except volume closes it.
 */
public class DashActivity extends Activity {
    private DashView web;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        HubService.start(this);
        web = new DashView(this);
        web.setFocusable(false);
        setContentView(web);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN || k == KeyEvent.KEYCODE_VOLUME_MUTE) return super.dispatchKeyEvent(e);
        if (e.getAction() == KeyEvent.ACTION_UP) finish();
        return true;
    }

    @Override protected void onDestroy() {
        if (web != null) { web.destroy(); web = null; }
        super.onDestroy();
    }
}
