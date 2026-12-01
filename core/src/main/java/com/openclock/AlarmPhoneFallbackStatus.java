package com.openclock;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Read-only fallback diagnostics independent of reconciliation transitions. */
final class AlarmPhoneFallbackStatus {
    static String problem(Context c) {
        synchronized(AlarmStore.class) {
            try {
                String access=AlarmSchedule.accessProblem(c); if(access!=null) return access;
                return problem(AlarmStoreRepository.state(c));
            } catch(Exception e) { return "Phone fallback state unavailable"; }

        }
    }
    static String problem(JSONObject state) throws JSONException {
        JSONArray rows=state.getJSONArray("alarms");
        for(int i=0;i<rows.length();i++) { JSONObject a=rows.getJSONObject(i);
            if(a.optBoolean("_phoneFallback")&&a.has("_error")) return a.optString("_error");
        }
        if(state.optJSONArray("_phoneStaged")!=null&&state.getJSONArray("_phoneStaged").length()>0) return "Phone fallback token cleanup pending";
        return state.has("_phoneDesired")?"Phone fallback changes pending; retry scheduled":null;
    }
    private AlarmPhoneFallbackStatus() { }
}
