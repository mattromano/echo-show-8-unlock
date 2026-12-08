package com.livingroomtv;

import android.annotation.SuppressLint;
import android.service.dreams.DreamService;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

/**
 * The screensaver: a home dashboard (assets/dash.html) laid out like Kitchen Home on the Echo Show 8 - photo
 * background (a living sky that follows the time of day and the weather, or Bing photos with config "background":
 * "photos"), clock, quote of the day, weather and room temperatures, the Hue rooms, and LAX south-runway takeoffs.
 * The page asks for data through Native.load(kind) and gets it back in window.onNative(kind, json) (see Data); the
 * Hue key, any Home Assistant token and the home location stay on the Java side.
 * Set it with: adb shell settings put secure screensaver_components com.livingroomtv/.DashDream
 */
public class DashDream extends DreamService {
    private WebView web;

    @SuppressLint("SetJavaScriptEnabled")
    @Override public void onAttachedToWindow() {
        super.onAttachedToWindow();
        setInteractive(false);
        setFullscreen(true);
        setScreenBright(false);
        HubService.start(this);
        web = new WebView(this);
        web.setBackgroundColor(0xFF000000);
        web.getSettings().setJavaScriptEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Native");
        // config "layout": "home" (Kitchen Home look, default) or "ha" (the Home Assistant Home dashboard's tiles)
        web.loadUrl("file:///android_asset/" + ("ha".equals(Config.str(this, "layout", "home")) ? "ha.html" : "dash.html"));
        setContentView(web);
    }

    @Override public void onDetachedFromWindow() {
        if (web != null) { web.destroy(); web = null; }
        super.onDetachedFromWindow();
    }

    private void reply(final String kind, final String json) {
        final WebView w = web;
        if (w == null) return;
        w.post(() -> { if (web != null) web.evaluateJavascript("window.onNative && onNative(" + JSONObject.quote(kind) + "," + json + ")", null); });
    }

    final class Bridge {
        /** Home Assistant states for the given entity ids (JSON array), answered as onNative("ha", {...}). */
        @JavascriptInterface public void ha(final String idsJson) {
            new Thread(() -> {
                String out;
                try { out = Data.ha(DashDream.this, new org.json.JSONArray(idsJson)); } catch (Exception e) { out = "null"; }
                reply("ha", out);
            }).start();
        }

        @JavascriptInterface public void load(final String kind) {
            new Thread(() -> {
                String out;
                try {
                    switch (kind) {
                        case "rooms": out = Hue.rooms(DashDream.this).toString(); break;
                        case "weather": out = Data.weather(DashDream.this); break;
                        case "temps": out = Data.temps(DashDream.this).toString(); break;
                        case "quote": out = Data.quote(DashDream.this); break;
                        case "lax": out = Data.lax(DashDream.this); break;
                        case "photos": out = Data.photos().toString(); break;
                        case "calendar": out = Data.calendar(DashDream.this); break;
                        case "prefs": out = new JSONObject().put("background", Config.str(DashDream.this, "background", "sky")).toString(); break;
                        default: out = "null";
                    }
                } catch (Exception e) {
                    out = "null";
                }
                reply(kind, out);
            }).start();
        }
    }
}
