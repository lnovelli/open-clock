package com.openclock;

import com.openclock.companion.CompanionProtocol;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import org.json.*;
import java.time.ZoneId;
import java.util.*;

final class AlarmCompanionStore {
    static JSONObject wearSnapshot(Context c) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject s=AlarmStoreRepository.state(c); JSONArray published=AlarmStoreCodec.alarms(c);
            long now=System.currentTimeMillis();
            JSONArray ringing=AlarmCompanionStore.wearRows(c,s.getJSONArray("alarms"),published,now);
            return new JSONObject().put("protocol",CompanionProtocol.VERSION).put("revision",s.optLong("_wearRevision",0))
                .put("updatedAt",now).put("alarms",published).put("groups",AlarmStoreCodec.groups(c)).put("active",ringing)
                .put("phoneFallbacks",AlarmWatchSnooze.phoneFallbackAlarms(c)).put("watchSnoozeRequests",AlarmWatchSnooze.watchSnoozeRequests(c));

        }
    }
    // Adds published occurrence/lineage fields and returns public active sessions.
    static JSONArray wearRows(Context c,JSONArray rows,JSONArray published,long now) throws Exception {
        JSONArray ringing=new JSONArray();
        for(int i=0;i<published.length();i++) {
            JSONObject row=published.getJSONObject(i), stored=AlarmStoreRepository.find(rows,row.getLong("id"));
            row.put("uuid",stored.getString("_uuid")).put("revision",stored.getLong("_revision"));
            String pending=stored.optString("_token","");
            String dismissed=stored.optString("_lastDismissedOccurrenceId","");
            if(AlarmStoreRepository.occurrenceId(pending)) row.put("occurrenceId",pending);
            if(AlarmStoreRepository.occurrenceId(dismissed)) row.put("lastDismissedOccurrenceId",dismissed);
            JSONArray lineage=stored.optJSONArray("_wearSnoozeLineage");
            if(lineage!=null) row.put("snoozeLineage",new JSONArray(lineage.toString()));
        }
        for(int i=0;i<rows.length();i++) {
            JSONObject alarm=rows.getJSONObject(i), session=alarm.optJSONObject("_active");
            if(alarm.optBoolean("_phoneFallback")) continue;
            if(session!=null&&AlarmSession.validSession(c,session,now)) {
                JSONObject item=new JSONObject()
                    .put("id",alarm.getLong("id")).put("token",session.getString("token"))
                    .put("startedAt",session.getLong("startedAt"))
                    .put("expiresAt",now+AlarmSession.remainingSessionMillis(session))
                    .put("hour",alarm.getInt("hour")).put("minute",alarm.getInt("minute"))
                    .put("label",alarm.optString("label","")).put("sound",AlarmSession.requestsSound(alarm))
                    .put("vibrate",alarm.optBoolean("vibrate")).put("canSnooze",AlarmSession.canSnooze(alarm));
                for(String k:new String[]{"snoozeEnabled","snoozeMinutes","snoozeCount","vibrationPattern"})
                    if(alarm.has(k)) item.put(k,alarm.get(k));
                if(alarm.has("_targetAt")) item.put("targetAt",alarm.getLong("_targetAt"));
                item.put("snoozeUsed",session.optInt("snoozeUsed",0));
                String occurrence=session.optString("occurrenceId","");
                if(AlarmStoreRepository.occurrenceId(occurrence)) item.put("occurrenceId",occurrence);
                ringing.put(item);
            }
        }
        return ringing;
    }
    static AlarmStore.WatchUiSnapshot watchUiSnapshot(Context c) throws Exception {
        if(!Thread.holdsLock(AlarmStore.class)) throw new IllegalStateException("AlarmStore lock required");
        JSONObject s=AlarmStoreRepository.state(c);
        JSONArray rows=s.getJSONArray("alarms");
        // wearSnapshot also requires groups to be readable even though selection does not use them.
        s.getJSONArray("groups");
        AlarmStore.WatchUiSnapshot out=new AlarmStore.WatchUiSnapshot();
        out.phoneNode=s.optString("_phoneNode"); out.phoneEpoch=s.optString("_phoneEpoch");
        out.phoneRevision=s.optLong("_phoneRevision",-1); out.phonePublished=s.optLong("_phonePublished",0);
        out.accessProblem=AlarmSchedule.accessProblem(c);
        out.alarms=AlarmStoreCodec.publicAlarms(rows,out.accessProblem);
        long now=System.currentTimeMillis();
        out.active=AlarmSession.activeRows(c,rows,now);
        out.fallback=AlarmWatchSnooze.phoneFallbackAlarms(rows);
        JSONArray snoozes=s.optJSONArray("_watchSnoozes");
        out.snoozes=snoozes==null?new JSONArray():new JSONArray(snoozes.toString());
        out.selectionAlarms=new JSONArray(out.alarms.toString());
        out.selectionActive=AlarmCompanionStore.wearRows(c,rows,out.selectionAlarms,now);
        out.fallbackProblem=out.accessProblem!=null?out.accessProblem:AlarmPhoneFallback.phoneFallbackProblem(s);
        return out;
    }
    static void wearSetEnabled(Context c,long revision,long id,boolean enabled,long expiresAt) throws Exception {
        synchronized(AlarmStore.class) {
            if(System.currentTimeMillis()>expiresAt) throw new IllegalArgumentException("Request expired; refresh on watch");
            JSONObject s=AlarmStoreRepository.state(c);
            if(s.optLong("_wearRevision",0)!=revision) throw new IllegalArgumentException("Phone changed; refresh on watch");
            JSONObject a=AlarmStoreRepository.find(s.getJSONArray("alarms"),id);
            if(a==null) throw new IllegalArgumentException("Alarm no longer exists; refresh on watch");
            if(a.optBoolean("enabled")!=enabled) AlarmSchedule.saveAlarm(c,new JSONObject().put("id",id).put("enabled",enabled));

        }
    }
    static JSONObject wearSnoozeReceipt(Context c,String node,JSONObject request) throws Exception {
        synchronized(AlarmStore.class) {
            CompanionProtocol.validateSnooze(request);
            JSONArray receipts=AlarmStoreRepository.state(c).optJSONArray("_wearSnoozes");
            if(receipts!=null) for(int i=0;i<receipts.length();i++) {
                JSONObject r=receipts.getJSONObject(i);
                if(node.equals(r.optString("node"))&&request.getString("requestId").equals(r.optString("requestId"))) {
                    if(!CompanionProtocol.sameSnooze(request,r)) throw new IllegalArgumentException("Request ID reused");
                    return new JSONObject(r.toString());
                }
            }
            return null;

        }
    }
    /** Reclaim expired admissions, never an in-flight write. Persist the replay floor
     * with the next mutation so wall-clock rollback cannot re-admit forgotten writes. */
    static void compactWearSnoozes(JSONObject s,long now) throws Exception {
        JSONArray receipts=s.optJSONArray("_wearSnoozes"); if(receipts==null) return;
        long floor=s.optLong("_wearSnoozeClosedThrough",0);
        for(int i=receipts.length()-1;i>=0;i--) {
            long issued=receipts.getJSONObject(i).optLong("issuedAt",Long.MAX_VALUE);
            if(issued>0&&issued<=now-CompanionProtocol.LOOKUP_RETENTION) {
                floor=Math.max(floor,issued); receipts.remove(i);
            }
        }
        while(receipts.length()>=CompanionProtocol.RECEIPT_CAPACITY) {
            int oldest=-1; long issued=Long.MAX_VALUE;
            for(int i=0;i<receipts.length();i++) {
                long candidate=receipts.getJSONObject(i).optLong("issuedAt",Long.MAX_VALUE);
                if(candidate>0&&candidate<=now-CompanionProtocol.WRITE_WINDOW&&candidate<issued) { oldest=i; issued=candidate; }
            }
            if(oldest<0) break; // Real concurrent/uncertain capacity still fails closed.
            floor=Math.max(floor,issued); receipts.remove(oldest);
        }
        if(floor>0) s.put("_wearSnoozeClosedThrough",floor);
    }
    static JSONObject wearSnooze(Context c,String node,JSONObject request) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject prior=AlarmCompanionStore.wearSnoozeReceipt(c,node,request); if(prior!=null) return prior;
            long now=System.currentTimeMillis(), issued=request.getLong("issuedAt");
            if(issued>now+5_000||now>=issued+CompanionProtocol.WRITE_WINDOW) throw new AlarmStore.WearSnoozeRejectedException("Request expired");
            JSONObject s=AlarmStoreRepository.state(c); AlarmCompanionStore.compactWearSnoozes(s,now);
            if(issued<=s.optLong("_wearSnoozeClosedThrough",0)) throw new AlarmStore.WearSnoozeRejectedException("Request retired");
            JSONArray receipts=s.optJSONArray("_wearSnoozes");
            if(receipts!=null&&receipts.length()>=CompanionProtocol.RECEIPT_CAPACITY) throw new AlarmStore.WearReceiptCapacityException();
            JSONObject a=AlarmSession.active(c,request.getLong("id"),request.getString("token"));
            if(a==null||!request.getString("occurrenceId").equals(a.getJSONObject("_active").optString("occurrenceId")))
                throw new AlarmStore.WearSnoozeRejectedException("Exact phone session unavailable");
            if(!AlarmSession.canSnooze(a)) throw new AlarmStore.WearSnoozeRejectedException("Snooze limit reached");
            JSONObject receipt=new JSONObject(request.toString()).put("node",node);
            AlarmSession.finish(c,request.getLong("id"),request.getString("token"),true,request.getInt("minutes"),true,receipt);
            return AlarmCompanionStore.wearSnoozeReceipt(c,node,request);

        }
    }
    static void wearFinish(Context c,long id,String token,String occurrence,boolean snooze,long expiresAt) throws Exception {
        synchronized(AlarmStore.class) {
            if(System.currentTimeMillis()>expiresAt||!CompanionProtocol.uuid(token)||
                    !CompanionProtocol.uuid(occurrence))
                throw new IllegalArgumentException("Alarm occurrence expired; refresh on watch");
            JSONObject a=AlarmStoreRepository.find(AlarmStoreRepository.state(c).getJSONArray("alarms"),id);
            // An acknowledgement may be lost after the atomic finish commit. A retry
            // must never finish or cancel the notification for a replacement session.
            if(!snooze&&a!=null&&token.equals(a.optString("_lastDismissedSessionToken"))&&
                    occurrence.equals(a.optString("_lastDismissedOccurrenceId"))) return;
            JSONObject live=AlarmSession.active(c,id,token);
            if(live==null||!occurrence.equals(live.getJSONObject("_active").optString("occurrenceId")))
                throw new IllegalArgumentException("Alarm occurrence expired; refresh on watch");
            AlarmSession.finish(c,id,token,snooze,null,true);
            try { c.getSystemService(NotificationManager.class).cancel("alarm:"+id,11); }
            finally { AlarmSession.refreshService(c); }

        }
    }
    private AlarmCompanionStore() {}
}
