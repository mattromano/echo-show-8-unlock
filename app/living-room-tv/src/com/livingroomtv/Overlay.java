package com.livingroomtv;

import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.text.DateFormat;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;

/**
 * Cards drawn over whatever is on screen (needs "display over other apps", granted with adb appops).
 * They never take focus or touch, so the remote keeps driving the app underneath; they go away by themselves, or
 * with the star or Back button (KeyService).
 *  - normal notification: bottom-right, 10 s
 *  - high priority: top-centre, larger, amber edge, 30 s
 *  - quake alert: centre, updated in place as desk-sense refines it; gone 2 min after the last update (withdrawn: 15 s)
 */
final class Overlay {
    private static Context ctx;
    private static WindowManager wm;
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static View normal, high, quake;
    private static final Runnable hideNormal = () -> normal = remove(normal),
            hideHigh = () -> high = remove(high), hideQuake = () -> quake = remove(quake);
    private static final String[] ROMAN = {"", "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X"};

    static void init(Context c) { ctx = c.getApplicationContext(); wm = ctx.getSystemService(WindowManager.class); }

    private static int dp(float v) { return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics())); }

    private static View remove(View v) {
        if (v != null) try { wm.removeView(v); } catch (Exception ignored) { }
        return null;
    }

    private static boolean allowed() {
        if (Settings.canDrawOverlays(ctx)) return true;
        Log.w(HubService.TAG, "no overlay permission: adb shell appops set com.livingroomtv SYSTEM_ALERT_WINDOW allow");
        return false;
    }

    private static LinearLayout card(int edge, int edgeDp) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(28), dp(20), dp(28), dp(22));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF20B0F14);
        bg.setCornerRadius(dp(18));
        bg.setStroke(dp(edgeDp), edge);
        l.setBackground(bg);
        return l;
    }

    private static TextView text(LinearLayout parent, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        parent.addView(t);
        return t;
    }

    private static WindowManager.LayoutParams params(int gravity, int widthDp, int x, int y) {
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(dp(widthDp), WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        p.gravity = gravity; p.x = dp(x); p.y = dp(y);
        return p;
    }

    static void notify(final String title, final String message, final boolean isHigh, final int seconds) {
        ui.post(() -> {
            if (!allowed()) return;
            LinearLayout c = card(isHigh ? 0xFFE69F00 : 0x66FFFFFF, isHigh ? 4 : 1);
            if (!title.isEmpty()) text(c, title, isHigh ? 30 : 22, 0xFFFFFFFF, true);
            if (!message.isEmpty()) text(c, message, isHigh ? 22 : 17, 0xDDFFFFFF, false).setPadding(0, dp(6), 0, 0);
            text(c, DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date()), 13, 0x99FFFFFF, false).setPadding(0, dp(8), 0, 0);
            if (isHigh) {
                high = remove(high); ui.removeCallbacks(hideHigh);
                wm.addView(c, params(Gravity.TOP | Gravity.CENTER_HORIZONTAL, 640, 0, 36)); high = c;
                ui.postDelayed(hideHigh, Math.max(5, seconds) * 1000L);
            } else {
                normal = remove(normal); ui.removeCallbacks(hideNormal);
                wm.addView(c, params(Gravity.BOTTOM | Gravity.END, 440, 36, 36)); normal = c;
                ui.postDelayed(hideNormal, Math.max(3, seconds) * 1000L);
            }
        });
    }

    /** Any card up? (KeyService: star / Back close them.) Main thread. */
    static boolean anyShowing() { return normal != null || high != null || quake != null; }

    /** Close every card now (star or Back on the remote). */
    static void dismissAll() {
        ui.removeCallbacks(hideNormal); ui.removeCallbacks(hideHigh); ui.removeCallbacks(hideQuake);
        normal = remove(normal); high = remove(high); quake = remove(quake);
    }

    /** desk-sense cleared the alert it was showing. */
    static void clearQuake() { ui.post(() -> { ui.removeCallbacks(hideQuake); quake = remove(quake); }); }

    /** desk-sense alert (see Kitchen Home's quake.js for the same fields). */
    static void quake(final JSONObject a, final boolean fresh) {
        ui.post(() -> {
            if (!allowed()) return;
            String status = a.optString("status");
            JSONObject e = a.optJSONObject("est"), m = a.optJSONObject("measured"), u = a.optJSONObject("usgs"), st = a.optJSONObject("stations");
            if (e == null) e = new JSONObject();
            if (m == null) m = new JSONObject();
            int edge = "confirmed".equals(status) ? 0xFF0072B2 : "withdrawn".equals(status) || "unconfirmed".equals(status) ? 0xFF5D6166 : 0xFFE69F00;
            LinearLayout c = card(edge, 6);
            String head = "withdrawn".equals(status) ? "Not an earthquake" : "unconfirmed".equals(status) ? "Shaking detected" : "Earthquake detected";
            text(c, (a.optBoolean("test") ? "Test: " : "") + head, 40, "withdrawn".equals(status) ? 0xFF9AA0A6 : 0xFFFFFFFF, true);
            String sub;
            if ("withdrawn".equals(status)) sub = a.optString("why", "The seismic stations didn't move.");
            else if (u != null && u.has("mag")) sub = String.format(Locale.US, "USGS: M%.2f · %s", u.optDouble("mag"), u.optString("place"));
            else if (st != null && st.length() > 0) {
                StringBuilder sb = new StringBuilder("Seismic stations shaking too (");
                for (Iterator<String> it = st.keys(); it.hasNext(); ) {
                    String k = it.next();
                    sb.append("lax-fire".equals(k) ? "LAX" : "playa-del-rey".equals(k) ? "Playa del Rey" : k)
                      .append(String.format(Locale.US, " %.1f mg", st.optDouble(k))).append(it.hasNext() ? ", " : "");
                }
                sub = sb.append(") · waiting for USGS…").toString();
            } else sub = "Kitchen and Office sensors both shaking · checking seismic stations…";
            text(c, sub, 22, 0xE6FFFFFF, false).setPadding(0, dp(8), 0, 0);
            StringBuilder stats = new StringBuilder();
            if (e.has("mmi")) stats.append("Intensity ").append(ROMAN[Math.max(1, Math.min(10, (int) Math.round(e.optDouble("mmi"))))])
                    .append(" (").append(e.optString("mmi_text")).append(")   ");
            if (e.has("mag")) stats.append(String.format(Locale.US, "Est. M%.2f   ", e.optDouble("mag")));
            if (m.has("peak_mg")) stats.append(m.optString("peak_mg")).append(" mg peak");
            if (u != null && u.has("dist_km")) stats.append(String.format(Locale.US, "   %s km away", u.optString("dist_km")));
            else if (e.has("lax_km")) stats.append(String.format(Locale.US, "   ~%d km from LAX station", Math.round(e.optDouble("lax_km"))));
            text(c, stats.toString(), 24, 0xFFFFFFFF, false).setPadding(0, dp(14), 0, 0);
            text(c, DateFormat.getTimeInstance(DateFormat.MEDIUM).format(new Date((long) (a.optDouble("time") * 1000))), 15, 0x99FFFFFF, false)
                    .setPadding(0, dp(10), 0, 0);
            quake = remove(quake); ui.removeCallbacks(hideQuake);
            wm.addView(c, params(Gravity.CENTER, 820, 0, 0)); quake = c;
            ui.postDelayed(hideQuake, "withdrawn".equals(status) ? 15_000 : 120_000);
        });
    }
}
