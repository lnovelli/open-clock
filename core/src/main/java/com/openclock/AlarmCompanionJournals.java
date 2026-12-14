package com.openclock;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import org.json.*;
import java.time.ZoneId;
import java.util.*;

final class AlarmCompanionJournals {
    static boolean acceptPhoneDismissal(Context c,String node,String epoch,long phoneId,String occurrence) throws Exception {
        synchronized(AlarmStore.class) {
            if(node==null||node.isEmpty()||!AlarmStoreRepository.occurrenceId(epoch)||phoneId<1||!AlarmStoreRepository.occurrenceId(occurrence)) return false;
            JSONObject s=AlarmStoreRepository.state(c); JSONArray rows=s.getJSONArray("alarms");
            List<JSONObject> obsolete=new ArrayList<>(); boolean changed=false;
            for(int i=0;i<rows.length();i++) {
                JSONObject a=rows.optJSONObject(i); if(a==null||!a.optBoolean("_phoneFallback")||
                        a.optLong("_phoneId")!=phoneId||!node.equals(a.optString("_phoneNode"))||
                        !epoch.equals(a.optString("_phoneEpoch"))) continue;
                JSONObject active=a.optJSONObject("_active");
                boolean activeMatch=active!=null&&occurrence.equals(active.optString("occurrenceId"));
                boolean queuedMatch=a.has("_token")&&occurrence.equals(a.optString("_phoneOccurrenceId"));
                if(!activeMatch&&!queuedMatch) continue;
                JSONObject old=new JSONObject(a.toString()); changed=true;
                if(activeMatch) a.remove("_active");
                if(queuedMatch) {
                    // The fired active generation may share this row with a newly
                    // registered recurring trigger. Cancel only the queued token
                    // that actually represents this dismissed occurrence.
                    obsolete.add(old);
                    a.remove("_token"); a.remove("_nextAt"); a.remove("_phoneOccurrenceId");
                    a.remove("_phoneFirstAt"); a.remove("_phoneActiveExpiresAt");
                }
                a.put("_phoneConsumedOccurrenceId",occurrence);
                if(a.getJSONArray("days").length()==0) {
                    a.put("enabled",false); a.remove("_token"); a.remove("_nextAt");
                }
            }
            if(!changed) return false;
            AlarmStoreRepository.commit(c,s);
            for(JSONObject old:obsolete) AlarmSchedule.cancel(c,old);
            return true;

        }
    }
    /** Atomically dismiss the exact captured active sessions and mirror tokens,
     * with one phone request. Future and snoozed generations are retained. */
    static boolean shakeDismissAll(Context c,JSONArray identities,JSONArray localSessions) throws Exception {
        synchronized(AlarmStore.class) {
            Set<String> captured = null;
            if (localSessions != null) {
                captured = new HashSet<>();
                if (localSessions.length() > 500) throw new IllegalArgumentException("Too many dismissal anchors");
                for (int i = 0; i < localSessions.length(); i++) {
                    JSONObject session = localSessions.getJSONObject(i);
                    long id = session.getLong("id"); String token = session.getString("token");
                    if (id <= 0 || !AlarmStoreRepository.occurrenceId(token))
                        throw new IllegalArgumentException("Invalid dismissal anchor");
                    captured.add(id + ":" + token);
                }
            }
            JSONObject s=AlarmStoreRepository.state(c); JSONArray rows=s.getJSONArray("alarms");
            long now=System.currentTimeMillis();
            JSONArray markers=s.optJSONArray("_mirrorDismissals");
            if(markers==null) { markers=new JSONArray(); s.put("_mirrorDismissals",markers); }
            for(int i=markers.length()-1;i>=0;i--)
                if(markers.getJSONObject(i).optLong("expiresAt",Long.MAX_VALUE)<now-24*60*60_000L) markers.remove(i);
            for(int i=0;i<identities.length();i++) {
                JSONObject identity=identities.getJSONObject(i);
                long id=identity.optLong("id"), expires=identity.optLong("expiresAt");
                String token=identity.optString("token"), node=identity.optString("node"), epoch=identity.optString("epoch");
                if(id<=0||expires<=0||node.isEmpty()||!AlarmStoreRepository.occurrenceId(epoch)||!AlarmStoreRepository.occurrenceId(token))
                    throw new IllegalArgumentException("Invalid mirror identity");
                boolean found=false;
                for(int j=0;j<markers.length();j++) {
                    JSONObject m=markers.getJSONObject(j);
                    if(m.optLong("id")==id&&token.equals(m.optString("token"))) { found=true; break; }
                }
                if(!found) {
                    if(markers.length()>=4096) throw new IllegalStateException("Mirror dismissal history full");
                    markers.put(new JSONObject().put("id",id).put("token",token).put("expiresAt",expires));
                }
            }
            boolean queued=AlarmCompanionJournals.addGenericDismissal(s);
            // A live mirror may race its linked fallback's due broadcast. Retire only
            // that exact due generation; never consume a future or snoozed trigger.
            for(int i=0;i<rows.length();i++) {
                JSONObject a=rows.getJSONObject(i);
                long due=a.optLong("_nextAt",0);
                if(!a.optBoolean("_phoneFallback")||a.has("_active")||!a.has("_token")
                        ||due<=0||due>now||now-due>=AlarmStore.RING_TIMEOUT) continue;
                for(int j=0;j<identities.length();j++) {
                    JSONObject mirror=identities.getJSONObject(j); String occurrence=mirror.optString("occurrenceId");
                    if(!AlarmStoreRepository.occurrenceId(occurrence)||!occurrence.equals(a.optString("_phoneOccurrenceId"))
                        ||!mirror.optString("node").equals(a.optString("_phoneNode"))
                        ||!mirror.optString("epoch").equals(a.optString("_phoneEpoch"))
                        ||mirror.optLong("id")!=a.optLong("_phoneId")) continue;
                    JSONArray staged=s.optJSONArray("_phoneStaged");
                    if(staged==null) { staged=new JSONArray(); s.put("_phoneStaged",staged); }
                    staged.put(new JSONObject().put("id",a.getLong("id")).put("_token",a.getString("_token")));
                    a.put("_phoneConsumedOccurrenceId",occurrence);
                    a.remove("_token"); a.remove("_nextAt"); a.remove("_phoneOccurrenceId");
                    a.remove("_snoozeAt"); a.remove("_snoozeUsed");
                    a.remove("_phoneFirstAt"); a.remove("_phoneActiveExpiresAt");
                    if(a.getJSONArray("days").length()>0&&!a.optBoolean("_phoneRetired")) {
                        if(a.has("_scheduledDate")) a.put("_lastOccurrenceDate",a.getString("_scheduledDate"));
                        a.put("_retryAt",now+1000);
                    } else a.put("enabled",false);
                    break;
                }
            }
            for(int i=rows.length()-1;i>=0;i--) {
                JSONObject a=rows.getJSONObject(i), active=a.optJSONObject("_active");
                if(active==null||!AlarmSession.validSession(c,active,now)) continue;
                if(captured!=null&&!captured.contains(a.optLong("id")+":"+active.optString("token"))) continue;
                a.put("_lastDismissedSessionToken",active.optString("token"));
                String occurrence=active.optString("occurrenceId");
                if(AlarmStoreRepository.occurrenceId(occurrence)) {
                    if(a.optBoolean("_phoneFallback")) a.put("_phoneConsumedOccurrenceId",occurrence);
                    else a.put("_lastDismissedOccurrenceId",occurrence);
                }
                a.remove("_active");
                if(a.getJSONArray("days").length()==0||a.optBoolean("_phoneRetired")) a.put("enabled",false);
                if(AlarmSession.removeAfterDismissal(a)) rows.remove(i);
            }
            AlarmStoreRepository.commit(c,s);
            return queued;

        }
    }

    /** Mirror admission pins the identity under PhoneSync. The durable marker,
     * generic request and exact linked fallback removal share one AtomicFile write.
     * The occurrence is optional: it never gates the generic phone request. */
    static JSONObject dismissMirror(Context c,JSONObject identity) throws Exception {
        synchronized(AlarmStore.class) {
            String node=identity.optString("node"), epoch=identity.optString("epoch"),
                token=identity.optString("token"), occurrence=identity.optString("occurrenceId");
            long phoneId=identity.optLong("id"), expires=identity.optLong("expiresAt"), now=System.currentTimeMillis();
            // Admission already checked liveness while the sync lock was held; do
            // not lose an admitted gesture if the session expires during the commit.
            if(node.isEmpty()||!AlarmStoreRepository.occurrenceId(epoch)||!AlarmStoreRepository.occurrenceId(token)||phoneId<=0||expires<=0)
                throw new IllegalArgumentException("Invalid mirror identity");
            JSONObject s=AlarmStoreRepository.state(c), match=null; JSONArray rows=s.getJSONArray("alarms");
            JSONArray markers=s.optJSONArray("_mirrorDismissals");
            if(markers==null) { markers=new JSONArray(); s.put("_mirrorDismissals",markers); }
            for(int i=markers.length()-1;i>=0;i--) {
                JSONObject marker=markers.getJSONObject(i);
                if(marker.optLong("id")==phoneId&&token.equals(marker.optString("token")))
                    return new JSONObject().put("duplicate",true);
                if(marker.optLong("expiresAt",Long.MAX_VALUE)<now-24*60*60_000L) markers.remove(i);
            }
            if(markers.length()>=4096) throw new IllegalStateException("Mirror dismissal history full");
            boolean requestQueued=AlarmCompanionJournals.addGenericDismissal(s);
            boolean ambiguous=false;
            markers.put(new JSONObject().put("id",phoneId).put("token",token).put("expiresAt",expires));
            for(int i=0;i<rows.length();i++) {
                JSONObject a=rows.getJSONObject(i), active=a.optJSONObject("_active");
                if(!AlarmStoreRepository.occurrenceId(occurrence)||!a.optBoolean("_phoneFallback")||!node.equals(a.optString("_phoneNode"))||
                        !epoch.equals(a.optString("_phoneEpoch"))||phoneId!=a.optLong("_phoneId")) continue;
                boolean live=active!=null&&occurrence.equals(active.optString("occurrenceId"));
                boolean queued=a.has("_token")&&occurrence.equals(a.optString("_phoneOccurrenceId"));
                if(!live&&!queued) continue;
                if(match!=null) { ambiguous=true; break; }
                match=a;
            }
            if(ambiguous) match=null; // still send the generic request, but touch neither fallback
            boolean activeMatch=false; long localId=0;
            if(match!=null) {
                localId=match.getLong("id");
                JSONObject active=match.optJSONObject("_active");
                activeMatch=active!=null&&occurrence.equals(active.optString("occurrenceId"));
                boolean queuedMatch=match.has("_token")&&occurrence.equals(match.optString("_phoneOccurrenceId"));
                match.put("_phoneConsumedOccurrenceId",occurrence);
                if(activeMatch) {
                    match.put("_lastDismissedSessionToken",active.optString("token"));
                    match.remove("_active");
                }
                if(queuedMatch) {
                    // Journal the obsolete PendingIntent with the removal. Recovery
                    // cleans it even if the process dies before platform cancellation.
                    JSONArray staged=s.optJSONArray("_phoneStaged");
                    if(staged==null) { staged=new JSONArray(); s.put("_phoneStaged",staged); }
                    staged.put(new JSONObject().put("id",localId).put("_token",match.getString("_token")));
                    match.remove("_token"); match.remove("_nextAt"); match.remove("_phoneOccurrenceId");
                    match.remove("_snoozeAt"); match.remove("_snoozeUsed"); match.remove("_phoneFirstAt");
                    match.remove("_phoneActiveExpiresAt");
                    if(match.getJSONArray("days").length()>0&&!match.optBoolean("_phoneRetired")) {
                        if(match.has("_scheduledDate")) match.put("_lastOccurrenceDate",match.getString("_scheduledDate"));
                        match.put("_retryAt",System.currentTimeMillis()+1000);
                    }
                }
                if(!match.has("_active")&&!match.has("_token")&&
                        (match.getJSONArray("days").length()==0||match.optBoolean("_phoneRetired"))) match.put("enabled",false);
            }
            s.put("_wearRevision",Math.addExact(s.optLong("_wearRevision",0),1));
            // The preexisting alarm/trigger recovery and staged obsolete token survive
            // process death. No callbacks or worker dispatch under mirror/sync locks.
            AlarmStoreRepository.journalOnly(c,s,0);
            return new JSONObject().put("duplicate",false).put("queued",requestQueued)
                .put("fallbackChanged",match!=null).put("activeChanged",activeMatch).put("localId",localId);

        }
    }
    static Set<String> mirrorDismissalKeys(Context c) {
        synchronized(AlarmStore.class) {
            Set<String> keys=new HashSet<>(); JSONArray markers=AlarmStoreRepository.state(c).optJSONArray("_mirrorDismissals");
            if(markers!=null) for(int i=0;i<markers.length();i++) {
                JSONObject marker=markers.optJSONObject(i);
                if(marker!=null) keys.add(marker.optLong("id")+":"+marker.optString("token"));
            }
            JSONArray snoozes=AlarmStoreRepository.state(c).optJSONArray("_watchSnoozes");
            if(snoozes!=null) for(int i=0;i<snoozes.length();i++) {
                JSONObject r=snoozes.optJSONObject(i);
                if(r!=null&&("branched".equals(r.optString("state"))||"confirmed".equals(r.optString("state"))))
                    keys.add(r.optLong("phoneId")+":"+r.optString("phoneToken"));
            }
            return keys;

        }
    }
    // A fallback dismissal can commit before its mirror preference tombstone.
    // Keep suppressing that exact phone generation even after the outbox is acked.
    static Set<String> consumedPhoneOccurrences(Context c,String node,String epoch) {
        synchronized(AlarmStore.class) {
            Set<String> keys=new HashSet<>(); JSONArray rows=AlarmStoreRepository.state(c).optJSONArray("alarms");
            if(rows!=null) for(int i=0;i<rows.length();i++) {
                JSONObject row=rows.optJSONObject(i);
                if(row==null||!row.optBoolean("_phoneFallback")||!node.equals(row.optString("_phoneNode"))||
                        !epoch.equals(row.optString("_phoneEpoch"))) continue;
                long id=row.optLong("_phoneId"); String occurrence=row.optString("_phoneConsumedOccurrenceId");
                if(id>0&&AlarmStoreRepository.occurrenceId(occurrence)) keys.add(id+":"+occurrence);
            }
            return keys;

        }
    }
    // Called after mirror/sync locks are released; recheck the active row before
    // canceling its per-alarm notification so a newer occurrence is not hidden.
    static void finishMirrorFallbackEffects(Context c,JSONObject result) throws Exception {
        synchronized(AlarmStore.class) {
            if(!result.optBoolean("fallbackChanged")) return;
            AlarmPhoneFallback.cleanupPhoneStaged(c);
            if(result.optBoolean("activeChanged")) {
                long id=result.optLong("localId");
                JSONObject current=AlarmStoreRepository.find(AlarmStoreRepository.state(c).getJSONArray("alarms"),id);
                if(current==null||!current.has("_active"))
                    c.getSystemService(NotificationManager.class).cancel("alarm:"+id,11);
            }

        }
    }
    // Broad explicit dismissals use one bounded journal and never infer occurrence identity.
    static boolean addGenericDismissal(JSONObject s) throws JSONException {
        long now=System.currentTimeMillis();
        JSONArray q=s.optJSONArray("_genericDismissals");
        if(q==null) { q=new JSONArray(); s.put("_genericDismissals",q); }
        for(int i=q.length()-1;i>=0;i--) if(q.optJSONObject(i)==null||q.optJSONObject(i).optLong("expiresAt")<=now) q.remove(i);
        if(q.length()>=AlarmStore.PHONE_DISMISSAL_LIMIT) return false;
        q.put(new JSONObject().put("requestId",UUID.randomUUID().toString()).put("createdAt",now)
            .put("expiresAt",now+20_000).put("attempts",0).put("nextAt",now).put("node",""));
        return true;
    }
    static JSONArray genericDismissals(Context c) {
        synchronized(AlarmStore.class) {
            JSONArray q=AlarmStoreRepository.state(c).optJSONArray("_genericDismissals");
            try { return q==null?new JSONArray():new JSONArray(q.toString()); }
            catch(JSONException e) { throw new IllegalStateException(e); }

        }
    }
    static long genericDismissalDelay(JSONObject item) {
        String boot=AlarmStoreRepository.bootIdentity();
        if(!boot.isEmpty()&&boot.equals(item.optString("retryBoot"))&&item.has("retryElapsed"))
            return Math.max(0,item.optLong("retryElapsed")-android.os.SystemClock.elapsedRealtime());
        return Math.max(0,item.optLong("nextAt")-System.currentTimeMillis());
    }
    static JSONObject claimGenericDismissal(Context c,String requestId) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject s=AlarmStoreRepository.state(c); JSONArray q=s.optJSONArray("_genericDismissals");
            if(q==null) return null;
            for(int i=0;i<q.length();i++) {
                JSONObject item=q.getJSONObject(i); long now=System.currentTimeMillis();
                if(!requestId.equals(item.optString("requestId"))||item.optLong("expiresAt")<=now||
                        item.optInt("attempts")>=4||AlarmCompanionJournals.genericDismissalDelay(item)>0) continue;
                // Reserve enough time to cover the one-second discovery timeout even
                // if the process dies immediately after sending.
                item.put("attempts",item.getInt("attempts")+1).put("nextAt",now+3000)
                    .put("retryBoot",AlarmStoreRepository.bootIdentity()).put("attemptStartedAt",now)
                    .put("attemptStartedElapsed",android.os.SystemClock.elapsedRealtime())
                    .put("retryElapsed",android.os.SystemClock.elapsedRealtime()+3000);
                AlarmStoreRepository.journalOnly(c,s,item.getLong("expiresAt")); return new JSONObject(item.toString());
            }
            return null;

        }
    }
    static void finishGenericAttempt(Context c,String req,int attempt,boolean sent) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject s=AlarmStoreRepository.state(c); JSONArray q=s.optJSONArray("_genericDismissals");
            if(q==null) return;
            for(int i=0;i<q.length();i++) {
                JSONObject item=q.getJSONObject(i);
                if(req.equals(item.optString("requestId"))&&attempt==item.optInt("attempts")) {
                    long baseWall=sent?System.currentTimeMillis():item.getLong("attemptStartedAt");
                    long baseElapsed=sent?android.os.SystemClock.elapsedRealtime():item.getLong("attemptStartedElapsed");
                    item.put("nextAt",baseWall+2000).put("retryBoot",AlarmStoreRepository.bootIdentity())
                        .put("retryElapsed",baseElapsed+2000);
                    AlarmStoreRepository.journalOnly(c,s,0); return;
                }
            }

        }
    }
    static boolean bindGenericNode(Context c,String req,String node) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject s=AlarmStoreRepository.state(c); JSONArray q=s.optJSONArray("_genericDismissals");
            if(q==null) return false;
            for(int i=0;i<q.length();i++) {
                JSONObject item=q.getJSONObject(i);
                if(!req.equals(item.optString("requestId"))) continue;
                if(item.optLong("expiresAt")<=System.currentTimeMillis()) return false;
                String previous=item.optString("node");
                if(!previous.isEmpty()) return previous.equals(node);
                item.put("node",node); AlarmStoreRepository.journalOnly(c,s,item.getLong("expiresAt")); return true;
            }
            return false;

        }
    }
    static void acknowledgeGenericDismissal(Context c,String node,String req,long created,long expires) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject s=AlarmStoreRepository.state(c); JSONArray q=s.optJSONArray("_genericDismissals");
            if(q==null) return;
            for(int i=0;i<q.length();i++) {
                JSONObject item=q.getJSONObject(i);
                if(req.equals(item.optString("requestId"))&&node.equals(item.optString("node"))&&
                        created==item.optLong("createdAt")&&expires==item.optLong("expiresAt")) {
                    q.remove(i); AlarmStoreRepository.journalOnly(c,s,0); return;
                }
            }

        }
    }
    /** Repair stale ringing notifications after a committed or replayed remote dismissal. */
    static void reconcileDismissedNotifications(Context c) throws Exception {
        synchronized(AlarmStore.class) {
            JSONArray rows=AlarmStoreRepository.state(c).getJSONArray("alarms");
            NotificationManager manager=c.getSystemService(NotificationManager.class);
            for(android.service.notification.StatusBarNotification n:manager.getActiveNotifications()) {
                String tag=n.getTag();
                if(n.getId()!=11||tag==null||!tag.matches("alarm:[1-9][0-9]{0,18}")) continue;
                long id;
                try { id=Long.parseLong(tag.substring(6)); } catch(NumberFormatException invalid) { continue; }
                JSONObject current=AlarmStoreRepository.find(rows,id);
                if(current==null||!current.has("_active")) manager.cancel(tag,11);
            }

        }
    }
    /** Atomically record the receipt with the active-session removals. */
    static boolean wearDismissAll(Context c,String node,String req,long created,long expires) throws Exception {
        synchronized(AlarmStore.class) {
            long now=System.currentTimeMillis();
            if(expires<=now) return false;
            JSONObject s=AlarmStoreRepository.state(c); JSONArray receipts=s.optJSONArray("_genericDismissReceipts");
            if(receipts==null) { receipts=new JSONArray(); s.put("_genericDismissReceipts",receipts); }
            for(int i=receipts.length()-1;i>=0;i--) {
                JSONObject r=receipts.getJSONObject(i);
                if(node.equals(r.optString("node"))&&req.equals(r.optString("requestId")))
                    return created==r.optLong("createdAt")&&expires==r.optLong("expiresAt");
            }
            // Never evict receipts: a backward wall-clock correction must not make an
            // old, formerly expired request valid again against a later alarm.
            if(receipts.length()>=4096) return false;
            JSONArray alarms=s.getJSONArray("alarms"); ArrayList<Long> removed=new ArrayList<>();
            for(int i=alarms.length()-1;i>=0;i--) {
                JSONObject a=alarms.getJSONObject(i), session=a.optJSONObject("_active");
                if(session==null||!AlarmSession.validSession(c,session,now)) continue;
                removed.add(a.getLong("id"));
                a.put("_lastDismissedSessionToken",session.optString("token"));
                String occurrence=session.optString("occurrenceId");
                if(AlarmStoreRepository.occurrenceId(occurrence)) a.put("_lastDismissedOccurrenceId",occurrence);
                a.remove("_active");
                if(a.getJSONArray("days").length()==0||a.optBoolean("_phoneRetired")) a.put("enabled",false);
                if(AlarmSession.removeAfterDismissal(a)) alarms.remove(i);
            }
            receipts.put(new JSONObject().put("node",node).put("requestId",req).put("createdAt",created).put("expiresAt",expires));
            s.put("_wearRevision",Math.addExact(s.optLong("_wearRevision",0),1));
            AlarmStoreRepository.journalOnly(c,s,expires);
            new Thread(()->{
                synchronized(AlarmStore.class) { /* wait for commit lock */ }
                for(long id:removed) try {
                    synchronized(AlarmStore.class) {
                        JSONObject current=AlarmStoreRepository.find(AlarmStoreRepository.state(c).getJSONArray("alarms"),id);
                        if(current==null||!current.has("_active")) c.getSystemService(NotificationManager.class).cancel("alarm:"+id,11);
                    }
                } catch(Exception failure) { android.util.Log.w("OpenClock","Could not clear dismissed notification",failure); }
                try { AlarmSession.refreshService(c); } catch(RuntimeException ignored) { }
                try { AlarmRole.get().afterCommit(c); } catch(RuntimeException ignored) { }
            },"dismiss-all-notify").start();
            return true;

        }
    }
    // These outbox operations change no registrations or active sessions. Do not
    // call commit(), which arms Android recovery via Binder while holding the lock.
    static void journalOnly(Context c,JSONObject s,long expiresAt) throws Exception {
        AlarmIdentity.revisions(s,AlarmStoreRepository.state(c));
        AlarmIdentity.validateState(s);
        byte[] bytes=s.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if(bytes.length>2_000_000) throw new IllegalStateException("Alarm storage limit reached");
        android.util.AtomicFile f=AlarmStoreRepository.file(c); java.io.FileOutputStream stream=null;
        try {
            stream=f.startWrite(); stream.write(bytes); stream.flush(); stream.getFD().sync();
            if(expiresAt>0&&System.currentTimeMillis()>expiresAt) throw new IllegalArgumentException("Request expired");
            f.finishWrite(stream);
        } catch(Exception e) { if(stream!=null) f.failWrite(stream); throw e; }
    }
    private AlarmCompanionJournals() {}
}
