package com.openclock;

import java.util.HashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** Strict v3 fixed-instant snapshot validation. Rows stay in their canonical arrays. */
final class FixedInstantSnapshot {
    static JSONObject validate(JSONObject snapshot) throws Exception {
        JSONArray alarms=snapshot.getJSONArray("alarms"), active=snapshot.getJSONArray("active");
        if(alarms.length()>500||active.length()>500) throw new IllegalArgumentException("Too many phone alarms");
        Map<Long,Long> targets=new HashMap<>();
        for(int i=0;i<alarms.length();i++) {
            JSONObject row=alarms.getJSONObject(i);
            if(row.has("targetAt")) {
                Object value=row.get("targetAt");
                if(!(value instanceof Long||value instanceof Integer)) throw new IllegalArgumentException("Invalid fixed instant");
                long id=row.getLong("id"), at=row.getLong("targetAt"); validateTarget(at);
                if(targets.put(id,at)!=null) throw new IllegalArgumentException("Duplicate alarm identity");
            }
        }
        for(int i=0;i<active.length();i++) {
            JSONObject row=active.getJSONObject(i);
            if(row.has("targetAt")) {
                Object value=row.get("targetAt");
                if(!(value instanceof Long||value instanceof Integer)) throw new IllegalArgumentException("Invalid fixed instant");
                long id=row.getLong("id"), at=row.getLong("targetAt"); validateTarget(at);
                if(!Long.valueOf(at).equals(targets.get(id)))
                    throw new IllegalArgumentException("Unmatched fixed instant session");
            }
        }
        return snapshot;
    }
    private static void validateTarget(long at) {
        if(at<=0||at>AlarmTimes.MAX_TARGET_AT) throw new IllegalArgumentException("Invalid fixed instant");
    }
    private FixedInstantSnapshot() { }
}
