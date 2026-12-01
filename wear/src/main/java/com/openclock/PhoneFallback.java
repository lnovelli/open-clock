package com.openclock;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONObject;

/** Reconciliation uses only the accepted schema-3 companion cache.
 * Duplicate alerts remain possible. A linked explicit dismissal is sent through
 * the durable outbox; missing identity or an unknown outcome is not confirmation.
 * Alarm generations and recovery live in AlarmStore's device-protected journal. */
final class PhoneFallback {
    private static SharedPreferences status(Context c) {
        return c.createDeviceProtectedStorageContext().getSharedPreferences("phone-fallback-status", Context.MODE_PRIVATE);
    }
    static boolean reconcile(Context c, String node, JSONObject snapshot) {
      synchronized(AlarmStore.class) {
        try {
            AlarmStore.syncPhoneFallback(c,node,snapshot);
            String problem=AlarmStore.phoneFallbackProblem(c);
            if(!status(c).edit().putInt("schemaVersion",3).putBoolean("initialized",true).putBoolean("journalProblem",true)
                    .putString("problem",problem==null?"":problem).commit()) return false;
            if("Phone fallback changes pending; retry scheduled".equals(problem))
                AlarmNotifications.phoneFallbackPending(c,"Phone fallback: "+problem);
            else if(problem!=null) {
                AlarmNotifications.clearPhoneFallbackWarning(c,true);
                AlarmNotifications.warning(c,"Phone fallback: "+problem);
            } else AlarmNotifications.clearPhoneFallbackWarning(c,false);
            return problem==null;
        } catch(Exception e) {
            String problem="Phone fallback not synchronized: "+AlarmStore.message(e);
            status(c).edit().putInt("schemaVersion",3).putBoolean("journalProblem",false).putString("problem",problem).commit();
            AlarmNotifications.warning(c,problem);
            return false;
        }
      }
    }
    static String problem(Context c) {
        String access=AlarmStore.phoneFallbackProblem(c);
        if(access!=null) return access;
        SharedPreferences savedStatus=status(c);
        if(savedStatus.getInt("schemaVersion",0)!=3) return "No phone snapshot scheduled on watch yet";
        String saved=savedStatus.getString("problem","");
        // A journal-backed problem can be repaired by the device-protected
        // recovery alarm without another credential-protected snapshot read.
        if(!saved.isEmpty()&&!savedStatus.getBoolean("journalProblem",false)) return saved;
        if(!savedStatus.getBoolean("initialized",false)) return "No phone snapshot scheduled on watch yet";
        return "";
    }
    private PhoneFallback() { }
}
