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

final class AlarmSession {
    static boolean fire(Context c,long id,String token) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject s=AlarmStoreRepository.state(c); JSONObject a=AlarmStoreRepository.find(s.getJSONArray("alarms"),id); long now=System.currentTimeMillis();
            if(a==null||!a.optBoolean("enabled")||!token.equals(a.optString("_token"))
                    ||a.optLong("_nextAt")>now+1500) return false;
            long phoneExpiry=a.optLong("_phoneActiveExpiresAt",0);
            if(phoneExpiry>0&&phoneExpiry<=now) {
                JSONObject old=new JSONObject(a.toString());
                a.remove("_token"); a.remove("_nextAt"); a.remove("_phoneActiveExpiresAt"); a.remove("_phoneFirstAt"); a.remove("_phoneOccurrenceId");
                if(a.getJSONArray("days").length()>0&&!a.optBoolean("_phoneRetired")) {
                    try { AlarmSchedule.requireAccess(c); AlarmSchedule.prepare(c,a,now); }
                    catch(Exception e) { AlarmSchedule.cancel(c,a); a.remove("_token"); a.remove("_nextAt"); a.put("_error",AlarmSchedule.message(e)).put("_retryAt",now+AlarmStore.RETRY_DELAY); }
                } else a.put("enabled",false);
                try { AlarmStoreRepository.commit(c,s); } catch(Exception e) { AlarmSchedule.cancel(c,a); throw e; }
                AlarmSchedule.cancel(c,old); return false;
            }
            if(now-a.optLong("_nextAt")>=AlarmStore.RING_TIMEOUT) { AlarmSchedule.rescheduleAll(c); return false; }
            String problem=AlarmSchedule.accessProblem(c);
            if(problem!=null) {
                a.remove("_token"); a.remove("_nextAt"); a.put("_error",problem); AlarmStoreRepository.commit(c,s);
                AlarmNotifications.warning(c,problem); return false;
            }
            int count=a.optInt("_snoozeUsed",0);
            // A later ordinary weekly occurrence is independent of an earlier local
            // or imported snooze; do not carry its conflict marker forward.
            if(a.optBoolean("_phoneFallback")&&!a.has("_snoozeAt")&&!a.has("_phoneFirstAt")) {
                a.remove("_phoneLocalSnooze"); a.remove("_phoneImportedSnooze"); a.remove("_phoneSnoozeCountUnknown");
            }
            if(a.getJSONArray("days").length()>0&&!a.has("_snoozeAt"))
                a.put("_lastOccurrenceDate",a.optString("_scheduledDate",java.time.Instant.ofEpochMilli(a.optLong("_nextAt")).atZone(AlarmTimes.zone(a)).toLocalDate().toString()));
            String occurrence=a.optBoolean("_phoneFallback")?a.optString("_phoneOccurrenceId",""):token;
            a.remove("_phoneOccurrenceId");
            a.remove("_immediate"); a.remove("_token"); a.remove("_nextAt"); a.remove("_snoozeAt"); a.remove("_snoozeUsed"); a.remove("_phoneFirstAt"); a.remove("_phoneActiveExpiresAt");

            JSONObject session=new JSONObject().put("token",UUID.randomUUID().toString()).put("startedAt",now)
                .put("bootCount",AlarmSession.bootCount(c)).put("startedElapsed",android.os.SystemClock.elapsedRealtime()).put("snoozeUsed",count);
            if(AlarmStoreRepository.occurrenceId(occurrence)) session.put("occurrenceId",occurrence);
            String boot=AlarmStoreRepository.bootIdentity(); if(!boot.isEmpty()) session.put("bootId",boot);
            if(phoneExpiry>0) session.put("durationMillis",Math.min(AlarmStore.RING_TIMEOUT,phoneExpiry-now));
            a.put("_active",session);
            if(a.getJSONArray("days").length()>0&&!a.optBoolean("_phoneRetired")) {
                try { AlarmSchedule.requireAccess(c); AlarmSchedule.prepare(c,a,now); }
                catch(Exception e) {
                    AlarmSchedule.cancel(c,a); a.remove("_token"); a.remove("_nextAt");
                    a.put("_error",AlarmSchedule.message(e)).put("_retryAt",now+AlarmStore.RETRY_DELAY);
                }
            }
            try { AlarmStoreRepository.commit(c,s); } catch(Exception e) { AlarmSchedule.cancel(c,a); throw e; }
            if(a.has("_error")) AlarmNotifications.warning(c,a.getString("_error"));
            return true;

        }
    }
    static JSONArray active(Context c) {
        synchronized(AlarmStore.class) {
            try {
                return AlarmSession.activeRows(c,AlarmStoreRepository.state(c).getJSONArray("alarms"),System.currentTimeMillis());
            } catch(JSONException e) { throw new IllegalStateException(e); }

        }
    }
    static JSONArray activeRows(Context c,JSONArray as,long now) throws JSONException {
        JSONArray result=new JSONArray();
        for(int i=0;i<as.length();i++) {
            JSONObject a=as.getJSONObject(i);
            if(a.has("_active")&&AlarmSession.validSession(c,a.getJSONObject("_active"),now)) result.put(a);
        }
        return result;
    }
    static JSONObject active(Context c,long id,String token) {
        synchronized(AlarmStore.class) {
            JSONArray as=AlarmSession.active(c); JSONObject a=AlarmStoreRepository.find(as,id);
            return a!=null&&token.equals(a.optJSONObject("_active").optString("token"))?a:null;

        }
    }
    /** A mute belongs to the active token, never to the alarm's saved sound setting. */
    static boolean requestsSound(JSONObject a) {
        JSONObject session=a.optJSONObject("_active");
        return session!=null&&a.optBoolean("sound")&&!session.optBoolean("soundMuted");
    }
    /** Validate the visible occurrence before atomically muting every currently ringing session.
     * Later fires (including snoozes) create fresh _active objects and remain audible.
     */
    static boolean muteCurrent(Context c,long id,String token) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject s=AlarmStoreRepository.state(c); JSONArray as=s.getJSONArray("alarms");
            JSONObject anchor=AlarmStoreRepository.find(as,id), session=anchor==null?null:anchor.optJSONObject("_active");
            long now=System.currentTimeMillis();
            if(token==null||session==null||!token.equals(session.optString("token"))||!AlarmSession.validSession(c,session,now)) return false;
            boolean dirty=false;
            for(int i=0;i<as.length();i++) {
                JSONObject current=as.getJSONObject(i).optJSONObject("_active");
                if(current!=null&&AlarmSession.validSession(c,current,now)&&!current.optBoolean("soundMuted")) {
                    current.put("soundMuted",true); dirty=true;
                }
            }
            if(dirty) AlarmStoreRepository.commit(c,s);
            AlarmSession.refreshService(c); return true;

        }
    }
    static boolean canSnooze(JSONObject a) {
        JSONObject active=a.optJSONObject("_active");
        return active!=null&&!a.optBoolean("_phoneSnoozeCountUnknown")&&a.optBoolean("snoozeEnabled")&&(a.optInt("snoozeCount")==0||active.optInt("snoozeUsed")<a.optInt("snoozeCount"));
    }
    // Imported phone fallbacks retain occurrence tombstones until phone reconciliation.
    static boolean removeAfterDismissal(JSONObject a) {
        return !a.optBoolean("_phoneFallback") && !a.isNull("date")
            && !a.optString("date", "").isEmpty() && a.optJSONArray("days") != null
            && a.optJSONArray("days").length() == 0;
    }
    static void finish(Context c,long id,String token,boolean snooze) throws Exception {
        synchronized(AlarmStore.class) {
            AlarmSession.finish(c,id,token,snooze,null);

        }
    }
    /** A UI-selected interval applies only to this snooze, not the saved alarm setting. */
    static void finish(Context c,long id,String token,boolean snooze,Integer minutesOverride) throws Exception {
        synchronized(AlarmStore.class) {
            AlarmSession.finish(c,id,token,snooze,minutesOverride,false);

        }
    }
    static void finish(Context c,long id,String token,boolean snooze,Integer minutesOverride,boolean validatedMirror) throws Exception {
        AlarmSession.finish(c,id,token,snooze,minutesOverride,validatedMirror,null);
    }
    static void finish(Context c,long id,String token,boolean snooze,Integer minutesOverride,boolean validatedMirror,JSONObject receipt) throws Exception {
        JSONObject s=AlarmStoreRepository.state(c); JSONObject a=AlarmStoreRepository.find(s.getJSONArray("alarms"),id);
        if(a==null||!a.has("_active")||!token.equals(a.getJSONObject("_active").optString("token"))) return;
        JSONObject old=new JSONObject(a.toString());
        JSONObject current=a.getJSONObject("_active");
        // A validated mirror session may expire in the few milliseconds between
        // wearFinish's check and this commit; it still needs its retry receipt.
        boolean explicit=!snooze&&(validatedMirror||AlarmSession.validSession(c,current,System.currentTimeMillis()));
        boolean outboxFull=false;
        if(explicit) {
            outboxFull=!AlarmRole.get().enqueueGenericDismissal(s);
            // This receipt and the removal of this exact session commit together.
            a.put("_lastDismissedSessionToken",token);
            String occurrence=current.optString("occurrenceId","");
            if(AlarmStoreRepository.occurrenceId(occurrence)) {
                if(a.optBoolean("_phoneFallback")) {
                    a.put("_phoneConsumedOccurrenceId",occurrence);
                    // Local-only mirror tombstone metadata; never sent to the phone.
                    JSONArray q=s.optJSONArray("_genericDismissals");
                    if(!outboxFull&&q!=null&&q.length()>0) {
                        JSONObject last=q.getJSONObject(q.length()-1);
                        last.put("fallbackNode",a.optString("_phoneNode"))
                            .put("fallbackEpoch",a.optString("_phoneEpoch"))
                            .put("fallbackId",a.optLong("_phoneId"))
                            .put("fallbackOccurrence",occurrence);
                    }
                } else a.put("_lastDismissedOccurrenceId",occurrence);
            }
        }
        if(snooze&&!AlarmSession.canSnooze(a)) throw new IllegalArgumentException("Snooze limit reached");
        if(snooze) {
            int minutes=minutesOverride==null?a.getInt("snoozeMinutes"):minutesOverride;
            if(minutes<1||minutes>1440) throw new IllegalArgumentException("Snooze must be between 1 and 1440 minutes");
            AlarmSchedule.requireAccess(c);
            a.put("_snoozeUsed",a.getJSONObject("_active").optInt("snoozeUsed")+1);
            a.put("_snoozeAt",System.currentTimeMillis()+minutes*60_000L);
            // The local snooze gets a fresh trigger token, but may still target
            // only the original phone generation, never a later phone snooze.
            String linked=current.optString("occurrenceId","");
            if(a.optBoolean("_phoneFallback")) {
                if(AlarmStoreRepository.occurrenceId(linked)) a.put("_phoneOccurrenceId",linked);
                else a.remove("_phoneOccurrenceId");
                a.put("_phoneLocalSnooze",true); a.remove("_phoneImportedSnooze");
            }
            AlarmSchedule.prepare(c,a,System.currentTimeMillis());
            try {
                if(!a.optBoolean("_phoneFallback")&&AlarmStoreRepository.occurrenceId(linked)&&AlarmStoreRepository.occurrenceId(token)) {
                    JSONArray lineage=a.optJSONArray("_wearSnoozeLineage");
                    if(lineage==null) { lineage=new JSONArray(); a.put("_wearSnoozeLineage",lineage); }
                    while(lineage.length()>=AlarmStore.PHONE_SNOOZE_LINEAGE_LIMIT) lineage.remove(0);
                    JSONObject transition=new JSONObject().put("version",1).put("occurrenceId",linked)
                        .put("sessionToken",token).put("nextOccurrenceId",a.getString("_token"))
                        .put("snoozeAt",a.getLong("_snoozeAt")).put("snoozeUsed",a.getInt("_snoozeUsed"));
                    if(a.has("_lastOccurrenceDate")) transition.put("lastOccurrenceDate",a.getString("_lastOccurrenceDate"));
                    lineage.put(transition);
                }
            } catch(Exception failure) { AlarmSchedule.cancel(c,a); throw failure; }
        } else if(a.getJSONArray("days").length()==0||a.optBoolean("_phoneRetired")) a.put("enabled",false);
        a.remove("_active");
        if(explicit&&removeAfterDismissal(a)) {
            JSONArray rows=s.getJSONArray("alarms");
            rows.remove(AlarmStoreRepository.index(rows,id));
        }
        long expires=0, deadline=0;
        try {
            if(receipt!=null) {
                AlarmCompanionStore.compactWearSnoozes(s,System.currentTimeMillis());
                if(receipt.getLong("issuedAt")<=s.optLong("_wearSnoozeClosedThrough",0))
                    throw new AlarmStore.WearSnoozeRejectedException("Request retired");
                JSONArray receipts=s.optJSONArray("_wearSnoozes");
                if(receipts==null) { receipts=new JSONArray(); s.put("_wearSnoozes",receipts); }
                if(receipts.length()>=CompanionProtocol.RECEIPT_CAPACITY) throw new AlarmStore.WearReceiptCapacityException();
                receipt.put("nextOccurrenceId",a.getString("_token")).put("snoozeAt",a.getLong("_snoozeAt"))
                    .put("snoozeUsed",a.getInt("_snoozeUsed")).put("revision",s.optLong("_wearRevision",0)+1);
                receipts.put(receipt);
                expires=receipt.getLong("issuedAt")+CompanionProtocol.WRITE_WINDOW;
                deadline=android.os.SystemClock.elapsedRealtime()+Math.max(0,expires-System.currentTimeMillis());
            }
            AlarmStoreRepository.commit(c,s,expires,deadline);
        } catch(Exception e) { if(snooze) AlarmSchedule.cancel(c,a); throw e; }
        if(outboxFull) {
            android.util.Log.w("OpenClock","Phone dismissal outbox full; dismissed locally only, phone sync failed");
        }
        if(snooze||!a.optBoolean("enabled")) AlarmSchedule.cancel(c,old);
        if(a.optBoolean("_phoneFallback")) {
            try { AlarmPhoneFallback.retryPhoneDesired(c); } catch(Exception e) {
                if(snooze) AlarmNotifications.warning(c,AlarmSchedule.message(e));
                else android.util.Log.w("OpenClock","Dismissed; fallback reconciliation failed",e);
            }
            AlarmRole.get().afterPhoneFallbackOccurrence(c);
        }
    }
    /** Fast-path tombstone for a verified phone dismissal; the snapshot remains authoritative. */
    static int bootCount(Context c) {
        return android.provider.Settings.Global.getInt(c.getContentResolver(),android.provider.Settings.Global.BOOT_COUNT,-1);
    }
    static long remainingSessionMillis(JSONObject session) {
        long age=session.has("startedElapsed")?android.os.SystemClock.elapsedRealtime()-session.optLong("startedElapsed")
            :System.currentTimeMillis()-session.optLong("startedAt");
        long duration=Math.max(0,Math.min(AlarmStore.RING_TIMEOUT,session.optLong("durationMillis",AlarmStore.RING_TIMEOUT)));
        return age<0?0:Math.max(0,duration-age);
    }
    static boolean validSession(Context c,JSONObject session,long now) {
        return session.optInt("bootCount",-2)==AlarmSession.bootCount(c)&&AlarmSession.remainingSessionMillis(session)>0;
    }
    static PendingIntent recovery(Context c,int flags) {
        return PendingIntent.getBroadcast(c,0,new Intent(c,AlarmReceiver.class).setAction("com.openclock.RECOVER")
            .setData(Uri.parse("openclock://recovery")),flags|PendingIntent.FLAG_IMMUTABLE);
    }
    static void armRecovery(Context c,JSONObject s) throws Exception {
        long now=System.currentTimeMillis(), at=Long.MAX_VALUE;
        if(s.has("_phoneStaged")&&!AlarmSchedule.canScheduleExactAlarms(c))
            throw new SecurityException("Allow Alarms & reminders to recover phone fallback registrations");
        if(s.has("_phoneStaged")) at=now+30_000;
        long phoneRetry=s.optLong("_phoneRetryAt",0);
        if(s.has("_phoneDesired")&&phoneRetry>0)
            at=Math.min(at,phoneRetry<=now?now+AlarmStore.RETRY_DELAY:Math.max(now+1000,phoneRetry));
        JSONArray requests=s.optJSONArray("_watchSnoozes");
        if(requests!=null) for(int i=0;i<requests.length();i++)
            if("pending".equals(requests.getJSONObject(i).optString("state"))) at=Math.min(at,now+30_000);
        JSONArray as=s.getJSONArray("alarms");
        for(int i=0;i<as.length();i++) {
            JSONObject a=as.getJSONObject(i), session=a.optJSONObject("_active");
            if(session!=null&&AlarmSession.validSession(c,session,now)) at=Math.min(at,now+30_000);
            if(a.optBoolean("enabled")&&a.has("_token")&&a.optLong("_nextAt")>0)
                at=Math.min(at,Math.max(now+30_000,a.optLong("_nextAt")+30_000));
            long retryAt=a.optLong("_retryAt",0);
            if(a.optBoolean("enabled")&&retryAt>0) {
                // A failed retry commit leaves the old deadline overdue. Back off
                // even then: persistence failure must not create a one-second loop.
                at=Math.min(at,retryAt<=now?now+AlarmStore.RETRY_DELAY:Math.max(now+1000,retryAt));
            }
        }
        // Never block disabling/deleting/dismissing when exact access was revoked.
        if(at==Long.MAX_VALUE||!AlarmSchedule.canScheduleExactAlarms(c)) {
            PendingIntent pi=AlarmSession.recovery(c,PendingIntent.FLAG_NO_CREATE);
            if(pi!=null) { c.getSystemService(AlarmManager.class).cancel(pi); pi.cancel(); }
            return;
        }
        PendingIntent show=PendingIntent.getActivity(c,0,new Intent(c,AlarmRole.get().mainActivity()),PendingIntent.FLAG_IMMUTABLE);
        c.getSystemService(AlarmManager.class).setAlarmClock(new AlarmManager.AlarmClockInfo(at,show),AlarmSession.recovery(c,PendingIntent.FLAG_UPDATE_CURRENT));
    }
    static void expireSessions(Context c) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject s=AlarmStoreRepository.state(c); JSONArray as=s.getJSONArray("alarms"); boolean dirty=false;
            long now=System.currentTimeMillis();
            for(int i=0;i<as.length();i++) {
                JSONObject a=as.getJSONObject(i), session=a.optJSONObject("_active");
                if(session!=null&&!AlarmSession.validSession(c,session,now)) {
                    a.remove("_active"); dirty=true;
                    if(a.getJSONArray("days").length()==0||a.optBoolean("_phoneRetired")) a.put("enabled",false);
                }
            }
            if(dirty) {
                AlarmStoreRepository.commit(c,s);
                for(int i=0;i<as.length();i++) if(!as.getJSONObject(i).has("_active"))
                    c.getSystemService(NotificationManager.class).cancel("alarm:"+as.getJSONObject(i).optLong("id"),11);
                AlarmRole.get().afterPhoneFallbackOccurrence(c);
                try { AlarmPhoneFallback.retryPhoneDesired(c); } catch(Exception e) { AlarmNotifications.warning(c,AlarmSchedule.message(e)); }
            }

        }
    }
    static void recoverPending(Context c) {
        synchronized(AlarmStore.class) {
            try {
                AlarmPhoneFallback.cleanupPhoneStaged(c);
                // Do not churn all future generations every 30 seconds. Only consume
                // due persisted generations; the normal restore path handles time changes.
                JSONObject journal=AlarmStoreRepository.state(c); JSONArray as=journal.getJSONArray("alarms"); long now=System.currentTimeMillis();
                boolean retry=false;
                for(int i=0;i<as.length();i++) {
                    JSONObject a=as.getJSONObject(i);
                    if(a.optBoolean("enabled")&&a.has("_token")&&a.optLong("_nextAt")<=now
                            &&AlarmSession.fire(c,a.optLong("id"),a.optString("_token")))
                        AlarmRole.get().presentLocalAlarm(c,a.optLong("id"));
                    if(a.optBoolean("enabled")&&a.optLong("_retryAt",Long.MAX_VALUE)<=now)
                        retry=true;
                }
                if(journal.has("_phoneDesired")&&journal.optLong("_phoneRetryAt",Long.MAX_VALUE)<=now)
                    AlarmPhoneFallback.retryPhoneDesired(c);
                // A weekly alarm whose next registration failed must not depend on the
                // user opening the app. Retry no more often than RETRY_DELAY on failure.
                if(retry) AlarmSchedule.rescheduleAll(c);
                AlarmSession.recoverRinging(c);
            } catch(Exception e) { AlarmNotifications.warning(c,AlarmSchedule.message(e)); }

        }
    }
    static void recoverRinging(Context c) {
        synchronized(AlarmStore.class) {
            AlarmRole.get().recoverSnoozes(c);
            try {
                AlarmSession.expireSessions(c);
                try { AlarmSession.armRecovery(c,AlarmStoreRepository.state(c)); } catch(Exception unavailable) { AlarmNotifications.warning(c,AlarmSchedule.message(unavailable)); }
                JSONArray sessions=AlarmSession.active(c); if(sessions.length()==0) return;
                try { c.startForegroundService(new Intent(c,RingingService.class)); }
                catch(RuntimeException blocked) {
                    for(int i=0;i<sessions.length();i++) {
                        JSONObject a=sessions.getJSONObject(i);
                        AlarmNotifications.audibleFallback(c,a);
                    }
                    AlarmNotifications.warning(c,"Android blocked continuous ringing. Open the alarm notification for controls.");
                }
            } catch(Exception e) { AlarmNotifications.warning(c,AlarmSchedule.message(e)); }

        }
    }
    static void refreshService(Context c) {
        // Only a running service receives this private, in-process invalidation.
        Intent i=new Intent("com.openclock.REFRESH").setPackage(c.getPackageName()); c.sendBroadcast(i);
    }
    /** Schema 3 starts with no in-memory compatibility state. */
    private AlarmSession() {}
}
