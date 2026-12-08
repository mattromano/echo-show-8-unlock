package com.livingroomtv;

import android.annotation.SuppressLint;
import android.content.Context;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The dashboard page and its data bridge, shared by the screensaver (DashDream) and DashActivity. Loads
 * assets/ha.html for config "layout": "ha", else assets/dash.html. The page asks for data with Native.load(kind) or
 * Native.ha(idsJson) and gets it back in window.onNative(kind, json) (see Data); the Hue key, the Home Assistant
 * token and the home location stay on the Java side. While it's raining (Data.raining, checked every 2 minutes) it
 * shows assets/rain.html instead.
 */
@SuppressLint({"SetJavaScriptEnabled", "ViewConstructor"})
public class DashView extends WebView {
    private boolean gone;
    private String page;

    public DashView(Context ctx) {
        super(ctx);
        setBackgroundColor(0xFF000000);
        getSettings().setJavaScriptEnabled(true);
        addJavascriptInterface(new Bridge(), "Native");
        show(normalPage());
        check();
    }

    private String normalPage() { return "ha".equals(Config.str(getContext(), "layout", "home")) ? "ha.html" : "dash.html"; }

    private void show(String p) {
        if (gone || p.equals(page)) return;
        page = p;
        loadUrl("file:///android_asset/" + p);
    }

    /** Config "rain_screen": "auto" (default: rain.html while it's raining), "always" or "off". */
    private void check() {
        new Thread(() -> {
            String mode = Config.str(getContext(), "rain_screen", "auto");
            boolean rain = "always".equals(mode) || (!"off".equals(mode) && Data.raining(getContext()));
            post(() -> {
                if (gone) return;
                show(rain ? "rain.html" : normalPage());
                postDelayed(this::check, 120_000);
            });
        }).start();
    }

    @Override public void destroy() { gone = true; super.destroy(); }

    private void reply(final String kind, final String json) {
        if (gone) return;
        post(() -> { if (!gone) evaluateJavascript("window.onNative && onNative(" + JSONObject.quote(kind) + "," + json + ")", null); });
    }

    final class Bridge {
        /** Home Assistant states for the given entity ids (JSON array), answered as onNative("ha", {...}). */
        @JavascriptInterface public void ha(final String idsJson) {
            new Thread(() -> {
                String out;
                try { out = Data.ha(getContext(), new JSONArray(idsJson)); } catch (Exception e) { out = "null"; }
                reply("ha", out);
            }).start();
        }

        @JavascriptInterface public void load(final String kind) {
            new Thread(() -> {
                Context c = getContext();
                String out;
                try {
                    switch (kind) {
                        case "rooms": out = Hue.rooms(c).toString(); break;
                        case "weather": out = Data.weather(c); break;
                        case "temps": out = Data.temps(c).toString(); break;
                        case "quote": out = Data.quote(c); break;
                        case "lax": out = Data.lax(c); break;
                        case "photos": out = Data.photos().toString(); break;
                        case "calendar": out = Data.calendar(c); break;
                        case "laxraw": out = Data.laxRaw(c); break;
                        case "rain": out = Data.rain(c); break;
                        case "history": out = Data.history(c, new JSONArray()
                                .put("sensor.living_room_temperature").put("sensor.office_temperature").put("sensor.bedroom_temperature"), 24); break;
                        case "prefs": out = new JSONObject().put("background", Config.str(c, "background", "sky")).toString(); break;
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
