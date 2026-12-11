package com.livingroomtv;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

/** The Hue bridge's local (v1) API: rooms, their scenes, and group actions. */
final class Hue {
    private static String base(Context c) throws IOException {
        String h = Config.str(c, "hue_host", ""), k = Config.str(c, "hue_key", "");
        if (h.isEmpty() || k.isEmpty()) throw new IOException("no Hue bridge in config.json");
        return "http://" + h + "/api/" + k;
    }

    /** [{id, name, on, bri (0-100)}] for the Hue rooms, in config "rooms" order if given. */
    static JSONArray rooms(Context c) throws Exception {
        JSONObject g = new JSONObject(Net.request("GET", base(c) + "/groups", null, 4000));
        JSONObject lights = new JSONObject(Net.request("GET", base(c) + "/lights", null, 4000));
        List<JSONObject> all = new ArrayList<>();
        for (Iterator<String> it = g.keys(); it.hasNext(); ) {
            String id = it.next();
            JSONObject v = g.getJSONObject(id);
            if (!"Room".equals(v.optString("type"))) continue;
            JSONObject s = v.optJSONObject("state");
            // brightness: the average of the room's lights that are on (the group's "action" is only its last command)
            JSONArray ids = v.optJSONArray("lights");
            int sum = 0, n = 0, reach = 0;
            for (int i = 0; ids != null && i < ids.length(); i++) {
                JSONObject l = lights.optJSONObject(ids.optString(i));
                JSONObject ls = l == null ? null : l.optJSONObject("state");
                if (ls != null && ls.optBoolean("reachable", true)) reach++;
                if (ls != null && ls.optBoolean("on") && ls.optBoolean("reachable", true)) { sum += ls.optInt("bri", 254); n++; }
            }
            all.add(new JSONObject().put("id", id).put("name", v.optString("name"))
                    .put("on", n > 0).put("reachable", reach > 0)
                    .put("bri", n == 0 ? 0 : Math.max(1, Math.round(sum / (float) n * 100 / 254f))));
        }
        JSONArray order = Config.rooms(c);
        JSONArray out = new JSONArray();
        if (order != null) {
            for (int i = 0; i < order.length(); i++)
                for (JSONObject r : all) if (r.optString("name").equalsIgnoreCase(order.optString(i))) out.put(r);
        } else {
            Collections.sort(all, (x, y) -> x.optString("name").compareTo(y.optString("name")));
            for (JSONObject r : all) out.put(r);
        }
        return out;
    }

    /** [{id, name}] Hue scenes saved for a room, by name. */
    static JSONArray scenes(Context c, String group) throws Exception {
        JSONObject s = new JSONObject(Net.request("GET", base(c) + "/scenes", null, 4000));
        List<JSONObject> l = new ArrayList<>();
        for (Iterator<String> it = s.keys(); it.hasNext(); ) {
            String id = it.next();
            JSONObject v = s.getJSONObject(id);
            if (group.equals(v.optString("group"))) l.add(new JSONObject().put("id", id).put("name", v.optString("name")));
        }
        Collections.sort(l, (x, y) -> x.optString("name").compareTo(y.optString("name")));
        JSONArray out = new JSONArray();
        for (JSONObject o : l) out.put(o);
        return out;
    }

    /** Light `name` in the room on at `bri` (warm), every other light in the room off. False if there's no such light. */
    static boolean only(Context c, String group, String name, int bri) throws Exception {
        JSONArray ids = new JSONObject(Net.request("GET", base(c) + "/groups/" + group, null, 4000)).optJSONArray("lights");
        JSONObject lights = new JSONObject(Net.request("GET", base(c) + "/lights", null, 4000));
        String keep = null;
        for (int i = 0; ids != null && i < ids.length(); i++) {
            JSONObject l = lights.optJSONObject(ids.optString(i));
            if (l != null && name.equalsIgnoreCase(l.optString("name"))) keep = ids.optString(i);
        }
        if (keep == null) return false;
        Net.request("PUT", base(c) + "/lights/" + keep + "/state", new JSONObject().put("on", true).put("bri", bri).put("ct", 454).toString(), 4000);
        for (int i = 0; i < ids.length(); i++)
            if (!keep.equals(ids.optString(i)))
                Net.request("PUT", base(c) + "/lights/" + ids.optString(i) + "/state", new JSONObject().put("on", false).toString(), 4000);
        return true;
    }

    static void action(Context c, String group, JSONObject body) throws Exception {
        Net.request("PUT", base(c) + "/groups/" + group + "/action", body.toString(), 4000);
    }
}
