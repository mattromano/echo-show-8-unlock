package com.livingroomtv;

import android.app.Activity;
import android.content.Intent;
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
 * saved Hue scenes, via the bridge directly). Dashboard (top right) shows the screensaver page full screen. Weather (Open-Meteo) and each room's temperature (Data.temps).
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
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        // The screensaver dashboard, full screen, in place of the panel. In the header, so it works while the rest loads.
        button(top, "Dashboard", () -> runOnUiThread(() -> {
            startActivity(new Intent(this, DashActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            finish();
        }));
        panel.addView(top);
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
        final JSONArray plugs = plugStates();
        final JSONObject sleep = sleepState();
        try {
            JSONArray rooms = Hue.rooms(this);
            final Map<String, JSONArray> scenes = new HashMap<>();
            for (int i = 0; i < rooms.length(); i++) {
                String id = rooms.getJSONObject(i).getString("id");
                scenes.put(id, Hue.scenes(this, id));
            }
            runOnUiThread(() -> { build(rooms, scenes); plugs(plugs); sleepTimer(sleep); });
            String w = null;
            try { w = Data.weather(this); } catch (Exception ignored) { }
            final String wx = w;
            final JSONArray temps = Data.temps(this);
            runOnUiThread(() -> weather(wx, temps));
        } catch (Exception e) {
            runOnUiThread(() -> { note("Can't reach the Hue bridge (" + e.getMessage() + ")."); plugs(plugs); sleepTimer(sleep); });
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

    private static final String[] WMO = new String[100];
    static {
        WMO[0] = "Clear"; WMO[1] = "Mostly clear"; WMO[2] = "Partly cloudy"; WMO[3] = "Overcast"; WMO[45] = WMO[48] = "Fog";
        for (int i = 51; i <= 57; i++) WMO[i] = "Drizzle";
        for (int i = 61; i <= 67; i++) WMO[i] = "Rain";
        for (int i = 71; i <= 77; i++) WMO[i] = "Snow";
        for (int i = 80; i <= 82; i++) WMO[i] = "Showers";
        WMO[85] = WMO[86] = "Snow showers"; WMO[95] = WMO[96] = WMO[99] = "Thunderstorm";
    }

    /** The Weather section: now, today's high/low, the next days, then each room's temperature. */
    private void weather(String wx, JSONArray temps) {
        section("Weather");
        TextView now = text(26, 0xFFFFFFFF), more = text(17, 0xCCFFFFFF);
        try {
            JSONObject w = new JSONObject(wx), c = w.getJSONObject("current"), d = w.getJSONObject("daily");
            int code = c.optInt("weather_code");
            now.setText(String.format(java.util.Locale.US, "%d°  %s", Math.round(c.optDouble("temperature_2m")), code < 100 && WMO[code] != null ? WMO[code] : ""));
            StringBuilder sb = new StringBuilder(String.format(java.util.Locale.US, "H %d°  L %d°  ·  feels %d°  ·  wind %d mph",
                    Math.round(d.getJSONArray("temperature_2m_max").optDouble(0)), Math.round(d.getJSONArray("temperature_2m_min").optDouble(0)),
                    Math.round(c.optDouble("apparent_temperature")), Math.round(c.optDouble("wind_speed_10m"))));
            JSONArray t = d.getJSONArray("time");
            sb.append('\n');
            for (int i = 1; i < t.length(); i++) {
                String day = new java.text.SimpleDateFormat("EEE", java.util.Locale.US).format(new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).parse(t.getString(i)));
                int dc = d.getJSONArray("weather_code").optInt(i);
                sb.append(i > 1 ? "   ·   " : "").append(day).append(' ').append(Math.round(d.getJSONArray("temperature_2m_max").optDouble(i))).append('°')
                        .append(dc == 61 || dc == 63 || dc == 65 || dc == 80 || dc == 81 || dc == 82 ? " rain" : "");
            }
            more.setText(sb.toString());
        } catch (Exception e) { now.setText("Weather unavailable"); }
        list.addView(now);
        list.addView(more);
        section("Rooms");
        LinearLayout row = new LinearLayout(this);
        for (int i = 0; i < temps.length(); i++) {
            JSONObject r = temps.optJSONObject(i);
            TextView p = text(18, 0xFFFFFFFF);
            p.setText(r.optString("room") + "  " + String.format(java.util.Locale.US, "%.1f°", r.optDouble("temp_f"))
                    + (r.has("humidity") && !r.isNull("humidity") ? String.format(java.util.Locale.US, "  %d%%", Math.round(r.optDouble("humidity"))) : ""));
            p.setPadding(dp(18), dp(10), dp(18), dp(10));
            GradientDrawable g = new GradientDrawable(); g.setColor(0x26FFFFFF); g.setCornerRadius(dp(24));
            p.setBackground(g);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, dp(8), dp(10), 0);
            row.addView(p, lp);
        }
        if (temps.length() == 0) { TextView t = text(17, 0x99FFFFFF); t.setText("No room sensors answering"); list.addView(t); }
        else list.addView(row);
    }

    private TextView text(int sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setLineSpacing(0, 1.25f);
        t.setPadding(0, dp(6), 0, 0);
        return t;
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
            // Movie: every light in the room on at 1%, warm
            button(row, "Movie", () -> act(id, r.optString("name"), new JSONObject().put("on", true).put("bri", 3).put("ct", 454)));
            // Super min (config "super_min_room" / "super_min_light"): one lamp at 1%, the rest of the room off
            if (r.optString("name").equalsIgnoreCase(Config.str(this, "super_min_room", "Living room")))
                button(row, "Super min", () -> {
                    Hue.only(this, id, Config.str(this, "super_min_light", "Living Room 2"), 3);
                    refresh(id, r.optString("name"));
                });
            JSONArray sc = scenes.get(id);
            for (int k = 0; sc != null && k < sc.length(); k++) {
                JSONObject s = sc.optJSONObject(k);
                button(row, s.optString("name"), () -> act(id, r.optString("name"), new JSONObject().put("scene", s.optString("id"))));
            }
        }
        if (first != null) first.requestFocus();
        else note("No Hue rooms found.");
    }

    /** Config "plugs": [{"name", "entity"}]: Home Assistant switches (e.g. the Christmas tree plug), with their current state. */
    private JSONArray plugStates() {
        JSONArray out = new JSONArray(), p = Config.get(this).optJSONArray("plugs");
        for (int i = 0; p != null && i < p.length(); i++) {
            JSONObject o = p.optJSONObject(i);
            if (o == null) continue;
            String st = "unknown";
            try { st = haState(o.optString("entity")); } catch (Exception ignored) { }
            try { out.put(new JSONObject().put("name", o.optString("name")).put("entity", o.optString("entity")).put("state", st)); } catch (Exception ignored) { }
        }
        return out;
    }

    private String haState(String entity) throws Exception {
        return new JSONObject(Net.get(Config.str(this, "ha_url", "http://192.168.4.98:8123") + "/api/states/" + entity, Config.str(this, "ha_token", ""))).optString("state");
    }

    /** The Plugs section: one row per plug with On / Off, On and Off. */
    private void plugs(JSONArray p) {
        if (p.length() == 0) return;
        section("Plugs");
        for (int i = 0; i < p.length(); i++) {
            JSONObject o = p.optJSONObject(i);
            final String e = o.optString("entity"), name = o.optString("name");
            TextView head = new TextView(this);
            head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
            head.setTextColor(0xFFFFFFFF);
            head.setPadding(0, dp(18), 0, dp(6));
            list.addView(head);
            status.put("plug:" + e, head);
            showPlug(e, name, o.optString("state"));
            HorizontalScrollView hs = new HorizontalScrollView(this);
            hs.setHorizontalScrollBarEnabled(false);
            LinearLayout row = new LinearLayout(this);
            hs.addView(row);
            list.addView(hs);
            button(row, "On / Off", () -> plug(e, name, "toggle"));
            button(row, "On", () -> plug(e, name, "turn_on"));
            button(row, "Off", () -> plug(e, name, "turn_off"));
        }
    }

    private void plug(String e, String name, String service) throws Exception {
        Net.request("POST", Config.str(this, "ha_url", "http://192.168.4.98:8123") + "/api/services/" + e.substring(0, e.indexOf('.')) + "/" + service,
                new JSONObject().put("entity_id", e).toString(), 5000, Config.str(this, "ha_token", ""));
        Thread.sleep(500);
        final String st = haState(e);
        runOnUiThread(() -> showPlug(e, name, st));
    }

    /** Config "sleep_timer": an HA timer (timer.house_sleep); when it runs out HA turns off everything but the bedroom. */
    private JSONObject sleepState() {
        String e = Config.str(this, "sleep_timer", "");
        if (e.isEmpty()) return null;
        try { return new JSONObject(Net.get(Config.str(this, "ha_url", "http://192.168.4.98:8123") + "/api/states/" + e, Config.str(this, "ha_token", ""))); }
        catch (Exception ex) { return new JSONObject(); }
    }

    private void sleepTimer(JSONObject st) {
        if (st == null) return;
        final String e = Config.str(this, "sleep_timer", "");
        section("Sleep timer");
        TextView head = new TextView(this);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        head.setTextColor(0xFFFFFFFF);
        head.setPadding(0, dp(18), 0, dp(6));
        list.addView(head);
        status.put("sleep", head);
        showSleep(st);
        LinearLayout row = new LinearLayout(this);
        list.addView(row);
        button(row, "30 min", () -> sleepCall(e, "start", "00:30:00"));
        button(row, "1 hour", () -> sleepCall(e, "start", "01:00:00"));
        button(row, "Cancel", () -> sleepCall(e, "cancel", null));
    }

    private void sleepCall(String e, String service, String duration) throws Exception {
        JSONObject body = new JSONObject().put("entity_id", e);
        if (duration != null) body.put("duration", duration);
        Net.request("POST", Config.str(this, "ha_url", "http://192.168.4.98:8123") + "/api/services/timer/" + service, body.toString(), 5000, Config.str(this, "ha_token", ""));
        Thread.sleep(300);
        final JSONObject st = sleepState();
        runOnUiThread(() -> showSleep(st));
    }

    private void showSleep(JSONObject st) {
        TextView t = status.get("sleep");
        if (t == null) return;
        String s = st == null ? "" : st.optString("state");
        if ("active".equals(s)) {
            try {
                java.time.ZonedDateTime end = java.time.OffsetDateTime.parse(st.getJSONObject("attributes").getString("finishes_at"))
                        .atZoneSameInstant(java.time.ZoneId.systemDefault());
                long min = Math.max(0, (end.toEpochSecond() - System.currentTimeMillis() / 1000 + 59) / 60);
                t.setText("Everything but the bedroom off at " + end.format(java.time.format.DateTimeFormatter.ofPattern("h:mm a", java.util.Locale.US))
                        + "  ·  " + min + " min");
            } catch (Exception ex) { t.setText("Sleep timer running"); }
        } else if ("paused".equals(s)) t.setText("Sleep timer paused");
        else if ("idle".equals(s)) t.setText("Off  ·  turns off everything but the bedroom");
        else t.setText("Home Assistant not answering");
    }

    private void showPlug(String e, String name, String state) {
        TextView t = status.get("plug:" + e);
        if (t != null) t.setText(name + ("on".equals(state) ? "  ·  on" : "off".equals(state) ? "  ·  off" : "  ·  not reachable"));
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
        refresh(id, name);
    }

    /** Show the room's state as the bridge has it now. */
    private void refresh(String id, String name) throws Exception {
        Thread.sleep(300);
        JSONArray rooms = Hue.rooms(this);
        for (int i = 0; i < rooms.length(); i++) {
            JSONObject r = rooms.getJSONObject(i);
            if (r.getString("id").equals(id)) runOnUiThread(() -> show(id, name, r.optBoolean("on"), r.optInt("bri"), r.optBoolean("reachable", true)));
        }
    }
}
