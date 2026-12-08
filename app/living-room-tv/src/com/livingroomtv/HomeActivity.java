package com.livingroomtv;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;

/**
 * The Home panel on the right of the screen: the star button on the remote (KeyService), the Home tile, or
 * POST /home. Lights: each Hue room in config "rooms" (On/Off, dimmer, brighter, Bright, Movie, Night, then the room's
 * saved Hue scenes, via the bridge directly). Earthquakes: the seismograph's state and the latest quake (desk-sense).
 * Up/Down picks a row, Left/Right an action, OK runs it, Back or star closes.
 */
public class HomeActivity extends Activity {
    static volatile HomeActivity current;            // while open, for KeyService (star toggles the panel)
    private LinearLayout list;
    private final Map<String, TextView> status = new HashMap<>();
    private final Map<String, Boolean> on = new HashMap<>();

    private int dp(float v) { return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics())); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        HubService.start(this);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0x66000000);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(32), dp(28), dp(24), dp(20));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF50B0F14);
        bg.setCornerRadii(new float[]{dp(24), dp(24), 0, 0, 0, 0, dp(24), dp(24)});
        panel.setBackground(bg);
        TextView title = new TextView(this);
        title.setText("Home");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        title.setTextColor(0xFFFFFFFF);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        panel.addView(title);
        ScrollView sv = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        sv.addView(list);
        panel.addView(sv);
        root.addView(panel, new FrameLayout.LayoutParams(dp(600), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END));
        setContentView(root);
        note("Loading…");
        new Thread(this::load).start();
    }

    private void note(String s) {
        list.removeAllViews();
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        t.setTextColor(0xCCFFFFFF);
        t.setPadding(0, dp(16), 0, 0);
        list.addView(t);
    }

    private void load() {
        try {
            JSONArray rooms = Hue.rooms(this);
            final Map<String, JSONArray> scenes = new HashMap<>();
            for (int i = 0; i < rooms.length(); i++) {
                String id = rooms.getJSONObject(i).getString("id");
                scenes.put(id, Hue.scenes(this, id));
            }
            String st = null, q = null;
            try { st = Net.request("GET", Config.deskUrl(this) + "/status", null, 3000); } catch (Exception ignored) { }
            try { q = Net.request("GET", Config.deskUrl(this) + "/quakes/latest", null, 3000); } catch (Exception ignored) { }
            final String status = st, quake = q;
            runOnUiThread(() -> { build(rooms, scenes); quakes(status, quake); });
        } catch (Exception e) {
            runOnUiThread(() -> note("Can't reach the Hue bridge (" + e.getMessage() + ")."));
        }
    }

    private void section(String s) {
        TextView t = new TextView(this);
        t.setText(s.toUpperCase());
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setLetterSpacing(0.12f);
        t.setTextColor(0x999AA0A6);
        t.setPadding(0, dp(22), 0, 0);
        list.addView(t);
    }

    /** The Earthquakes section: seismograph state and the latest checked quake. */
    private void quakes(String status, String quake) {
        section("Earthquakes");
        StringBuilder sb = new StringBuilder();
        try {
            JSONObject s = new JSONObject(status);
            double pk = s.optDouble("minute_peak_mg");
            sb.append(pk < 4 ? "Quiet" : "Shaking").append(String.format(java.util.Locale.US, " · %.1f mg peak this minute", pk));
        } catch (Exception e) { sb.append("Office Pi not answering"); }
        try {
            JSONObject q = new JSONObject(quake);
            if (q.has("mag")) {
                long ago = Math.round((System.currentTimeMillis() / 1000.0 - q.optDouble("time")) / 60);
                sb.append(String.format(java.util.Locale.US, "\nLatest: M%.2f · %s · %s", q.optDouble("mag"), q.optString("place"),
                        ago < 120 ? ago + " min ago" : ago < 2880 ? Math.round(ago / 60.0) + " h ago" : Math.round(ago / 1440.0) + " d ago"));
                if ("felt".equals(q.optString("verdict"))) sb.append(" · felt here");
            }
        } catch (Exception ignored) { }
        TextView t = new TextView(this);
        t.setText(sb.toString());
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        t.setTextColor(0xDDFFFFFF);
        t.setLineSpacing(0, 1.2f);
        t.setPadding(0, dp(8), 0, 0);
        list.addView(t);
    }

    @Override protected void onResume() { super.onResume(); current = this; }
    @Override protected void onPause() { if (current == this) current = null; super.onPause(); }

    private void build(JSONArray rooms, Map<String, JSONArray> scenes) {
        list.removeAllViews();
        section("Lights");
        View first = null;
        for (int i = 0; i < rooms.length(); i++) {
            JSONObject r = rooms.optJSONObject(i);
            String id = r.optString("id");
            TextView head = new TextView(this);
            head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
            head.setTextColor(0xFFFFFFFF);
            head.setPadding(0, dp(18), 0, dp(6));
            list.addView(head);
            status.put(id, head);
            show(id, r.optString("name"), r.optBoolean("on"), r.optInt("bri"), r.optBoolean("reachable", true));
            HorizontalScrollView hs = new HorizontalScrollView(this);
            hs.setHorizontalScrollBarEnabled(false);
            LinearLayout row = new LinearLayout(this);
            hs.addView(row);
            list.addView(hs);
            View b = button(row, "On / Off", () -> act(id, r.optString("name"), new JSONObject().put("on", !Boolean.TRUE.equals(on.get(id)))));
            if (first == null) first = b;
            button(row, "–", () -> act(id, r.optString("name"), new JSONObject().put("bri_inc", -50)));
            button(row, "+", () -> act(id, r.optString("name"), new JSONObject().put("on", true).put("bri_inc", 50)));
            button(row, "Bright", () -> act(id, r.optString("name"), new JSONObject().put("on", true).put("bri", 254).put("ct", 233)));
            button(row, "Movie", () -> act(id, r.optString("name"), new JSONObject().put("on", true).put("bri", 40).put("ct", 454)));
            button(row, "Night", () -> act(id, r.optString("name"), new JSONObject().put("on", true).put("bri", 3).put("ct", 454)));
            JSONArray sc = scenes.get(id);
            for (int k = 0; sc != null && k < sc.length(); k++) {
                JSONObject s = sc.optJSONObject(k);
                button(row, s.optString("name"), () -> act(id, r.optString("name"), new JSONObject().put("scene", s.optString("id"))));
            }
        }
        if (first != null) first.requestFocus();
        else note("No Hue rooms found.");
    }

    private void show(String id, String name, boolean isOn, int bri, boolean reachable) {
        on.put(id, isOn);
        TextView t = status.get(id);
        if (t != null) t.setText(name + (!reachable ? "  ·  not reachable (powered off?)" : isOn ? "  ·  on " + bri + "%" : "  ·  off"));
    }

    interface Action { void run() throws Exception; }

    private View button(LinearLayout row, String label, Action a) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        b.setTextColor(0xFFFFFFFF);
        b.setGravity(Gravity.CENTER);
        b.setMinWidth(dp(64));
        b.setPadding(dp(18), dp(10), dp(18), dp(10));
        b.setFocusable(true);
        b.setClickable(true);
        StateListDrawable sl = new StateListDrawable();
        GradientDrawable f = new GradientDrawable(); f.setColor(0xFFF2F2F2); f.setCornerRadius(dp(24));
        GradientDrawable n = new GradientDrawable(); n.setColor(0x33FFFFFF); n.setCornerRadius(dp(24));
        sl.addState(new int[]{android.R.attr.state_focused}, f);
        sl.addState(new int[]{}, n);
        b.setBackground(sl);
        b.setOnFocusChangeListener((v, has) -> b.setTextColor(has ? 0xFF0B0F14 : 0xFFFFFFFF));
        b.setOnClickListener(v -> new Thread(() -> { try { a.run(); } catch (Exception ignored) { } }).start());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), dp(10), dp(4));
        row.addView(b, lp);
        return b;
    }

    /** Send a group action, then show the room's new state. */
    private void act(String id, String name, JSONObject body) throws Exception {
        Hue.action(this, id, body);
        Thread.sleep(300);
        JSONArray rooms = Hue.rooms(this);
        for (int i = 0; i < rooms.length(); i++) {
            JSONObject r = rooms.getJSONObject(i);
            if (r.getString("id").equals(id)) runOnUiThread(() -> show(id, name, r.optBoolean("on"), r.optInt("bri"), r.optBoolean("reachable", true)));
        }
    }
}
