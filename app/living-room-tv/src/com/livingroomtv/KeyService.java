package com.livingroomtv;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/**
 * Remote buttons (an accessibility service with key filtering, enabled with adb next to AT4K's):
 *  - the star button (config "home_key", a KeyEvent keycode): closes the alert cards if any are up, otherwise opens the
 *    Home panel (and closes it if it is already open)
 *  - Back: closes the alert cards while one is up; otherwise it goes to the app as usual
 * Every other button is left alone.
 */
public class KeyService extends AccessibilityService {
    static final int DEFAULT_HOME_KEY = 313;  // KEYCODE_MACRO_1: the star button on the onn remote (83 / NOTIFICATION is the settings cog)

    @Override protected boolean onKeyEvent(KeyEvent e) {
        int home = Config.get(this).optInt("home_key", DEFAULT_HOME_KEY);
        int k = e.getKeyCode();
        if (e.getAction() == KeyEvent.ACTION_DOWN) Log.i("LRTV.key", "key " + k + " scan " + e.getScanCode());
        if (k == home) {
            if (e.getAction() == KeyEvent.ACTION_UP && e.getRepeatCount() == 0) {
                if (Overlay.anyShowing()) Overlay.dismissAll();
                else if (HomeActivity.current != null) HomeActivity.current.finish();
                else startActivity(new Intent(this, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
            return true;
        }
        if (k == KeyEvent.KEYCODE_BACK && Overlay.anyShowing() && HomeActivity.current == null) {
            if (e.getAction() == KeyEvent.ACTION_UP) Overlay.dismissAll();
            return true;
        }
        return false;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) { }
    @Override public void onInterrupt() { }
}
