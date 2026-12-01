package com.openclock;

import java.util.HashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** Old watch builds must never see a fixed instant as an ordinary wall-clock schedule. */
final class FixedInstantSnapshot {
    private static final String EXTENSION = "fixedInstantsV1";
    private static final String[] ARRAYS = {"alarms", "active"};

    static void encode(JSONObject snapshot) throws Exception {
        JSONObject fixed = new JSONObject();
        for (String key : ARRAYS) {
            JSONArray rows = snapshot.getJSONArray(key), wall = new JSONArray(), exact = new JSONArray();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                (row.has("targetAt") ? exact : wall).put(row);
            }
            snapshot.put(key, wall);
            fixed.put(key, exact);
        }
        if (fixed.getJSONArray("alarms").length() > 0 || fixed.getJSONArray("active").length() > 0)
            snapshot.put(EXTENSION, fixed);
    }

    /** Decode only for this reader; keep the wire representation in the watch cache. */
    static JSONObject decode(JSONObject snapshot) throws Exception {
        JSONObject fixed = snapshot.has(EXTENSION) ? snapshot.getJSONObject(EXTENSION) : null;
        Map<Long, Long> targets = new HashMap<>();
        for (String key : ARRAYS) {
            JSONArray wall = snapshot.getJSONArray(key), exact = fixed == null ? new JSONArray() : fixed.getJSONArray(key);
            if (wall.length() + exact.length() > 500) throw new IllegalArgumentException("Too many phone alarms");
            for (int i = 0; i < wall.length(); i++)
                if (wall.getJSONObject(i).has("targetAt")) throw new IllegalArgumentException("Invalid wall-clock snapshot row");
            for (int i = 0; i < exact.length(); i++) {
                JSONObject row = exact.getJSONObject(i);
                Object value = row.get("targetAt");
                if (!(value instanceof Long || value instanceof Integer) || row.getLong("targetAt") <= 0
                        || row.getLong("targetAt") > AlarmTimes.MAX_TARGET_AT)
                    throw new IllegalArgumentException("Invalid fixed instant snapshot row");
                long id = row.getLong("id"), at = row.getLong("targetAt");
                if ("alarms".equals(key) && targets.put(id, at) != null)
                    throw new IllegalArgumentException("Duplicate fixed instant alarm");
                if ("active".equals(key) && !Long.valueOf(at).equals(targets.get(id)))
                    throw new IllegalArgumentException("Unmatched fixed instant session");
                wall.put(row);
            }
        }
        snapshot.remove(EXTENSION);
        return snapshot;
    }

    private FixedInstantSnapshot() { }
}