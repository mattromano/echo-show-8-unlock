package com.livingroomtv;

import android.annotation.SuppressLint;
import android.service.dreams.DreamService;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

/**
 * The screensaver: a home dashboard (assets/dash.html) - clock, weather, the Hue rooms, the seismograph and the
 * latest quake. The page asks for data through Native.load(kind) and gets it back in window.onNative(kind, json);
 * the Hue key and home location stay on the Java side (only rounded lat/lon go to Open-Meteo).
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
        web.loadUrl("file:///android_asset/dash.html");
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
        @JavascriptInterface public void load(final String kind) {
            new Thread(() -> {
                String out;
                try {
                    switch (kind) {
                        case "rooms": out = Hue.rooms(DashDream.this).toString(); break;
                        case "status": out = Net.request("GET", Config.deskUrl(DashDream.this) + "/status", null, 4000); break;
                        case "quake": out = Net.request("GET", Config.deskUrl(DashDream.this) + "/quakes/latest", null, 4000); break;
                        case "weather": {
                            JSONObject c = Config.get(DashDream.this);
                            if (!c.has("lat")) { out = "null"; break; }
                            String ll = String.format(java.util.Locale.US, "latitude=%.2f&longitude=%.2f", c.optDouble("lat"), c.optDouble("lon"));
                            out = Net.request("GET", "https://api.open-meteo.com/v1/forecast?" + ll
                                    + "&current=temperature_2m,weather_code,is_day&daily=weather_code,temperature_2m_max,temperature_2m_min"
                                    + "&temperature_unit=fahrenheit&timezone=auto&forecast_days=1", null, 8000);
                            break;
                        }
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
