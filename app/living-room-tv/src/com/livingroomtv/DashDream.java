package com.livingroomtv;

import android.service.dreams.DreamService;

/**
 * The screensaver: the dashboard page (DashView) - config "layout": "home" for the Kitchen Home look of the Echo
 * Show 8 (living sky or Bing photos, clock, quote, calendar, weather, rooms, lights, LAX south-runway takeoffs) or
 * "ha" for the Home Assistant Home dashboard drawn as one animated screen.
 * Set it with: adb shell settings put secure screensaver_components com.livingroomtv/.DashDream
 * When it starts: system screen_off_timeout (idle time); how long it runs: secure sleep_timeout minus that.
 */
public class DashDream extends DreamService {
    private DashView web;

    @Override public void onAttachedToWindow() {
        super.onAttachedToWindow();
        setInteractive(false);
        setFullscreen(true);
        setScreenBright(false);
        HubService.start(this);
        web = new DashView(this);
        setContentView(web);
    }

    @Override public void onDetachedFromWindow() {
        if (web != null) { web.destroy(); web = null; }
        super.onDetachedFromWindow();
    }
}
