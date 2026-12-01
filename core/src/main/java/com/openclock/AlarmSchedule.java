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

final class AlarmSchedule {
    static JSONObject saveAlarm(Context c, JSONObject input) throws Exception {
        synchronized(AlarmStore.class) {
            return AlarmSchedule.saveAlarmInternal(c,input,null,null,0,0);

        }
    }
    /** Only the opted-in Binder create calls this typed entry point; no private fields are mutable by JSON patch. */
    static void saveAbsoluteAlarm(Context c,JSONObject options,long targetAt) throws Exception {
        synchronized(AlarmStore.class) {
            targetAt=AlarmTimes.roundUpMinute(targetAt);
            if(targetAt<=0||targetAt>AlarmTimes.MAX_TARGET_AT||options.has("id")) throw new IllegalArgumentException("Invalid fixed instant");
            java.time.ZonedDateTime utc=AlarmTimes.utc(targetAt);
            JSONObject input=new JSONObject(options.toString()).put("hour",utc.getHour()).put("minute",utc.getMinute())
                .put("date",utc.toLocalDate().toString()).put("days",new JSONArray()).put("enabled",true);
            AlarmSchedule.saveAlarmInternal(c,input,null,null,0,0,null,-1,targetAt);

        }
    }
    /** Create a one-shot occurrence due immediately, using the normal platform alarm path. */
    static JSONObject triggerNow(Context c, JSONObject input) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject s=AlarmStoreRepository.state(c); JSONArray as=s.getJSONArray("alarms");
            if(as.length()>=500) throw new IllegalArgumentException("Alarm limit reached");
            int enabled=0;
            for(int i=0;i<as.length();i++) if(as.getJSONObject(i).optBoolean("enabled")) enabled++;
            if(enabled>=450) throw new IllegalArgumentException("At most 450 enabled alarms (scheduling recovery headroom)");
            long id=s.getLong("nextId"), now=System.currentTimeMillis();
            JSONObject a=AlarmStoreCodec.canonical(input,null,id,s.getJSONArray("groups"));
            AlarmSchedule.requireAccess(c);
            // The minute fields are for display only: the exact generation is due now,
            // not at the next occurrence of that minute (which could be tomorrow).
            a.put("_immediate",true).put("_token",UUID.randomUUID().toString()).put("_nextAt",now+1000)
                .put("_scheduledDate",java.time.Instant.ofEpochMilli(now).atZone(AlarmTimes.zone(a)).toLocalDate().toString());
            AlarmSchedule.install(c,a);
            try {
                as.put(a); s.put("nextId",Math.addExact(id,1));
                AlarmStoreRepository.commit(c,s);
            } catch(Exception e) { AlarmSchedule.cancel(c,a); throw e; }
            AlarmSession.refreshService(c);
            return AlarmStoreCodec.publicAlarm(a);

        }
    }
    // The receipt and alarm share one AtomicFile commit. Receipts are never evicted:
    // forgetting an ID would make replay unsafe, including after clock changes.
    static JSONObject wearCreate(Context c, JSONObject input, String node, String requestId, long expiresAt, long deadlineElapsed) throws Exception {
        synchronized(AlarmStore.class) {
            String fingerprint=wearCreateFingerprint(input);
            JSONObject receipt=AlarmSchedule.wearCreateReceipt(c,node,requestId);
            if(receipt!=null) {
                if(!fingerprint.equals(receipt.optString("fingerprint")))
                    throw new IllegalArgumentException("Request ID already used for different alarm");
                return receipt;
            }
            if(System.currentTimeMillis()>expiresAt) throw new IllegalArgumentException("Request expired");
            return AlarmSchedule.saveAlarmInternal(c,input,node,requestId,expiresAt,deadlineElapsed,fingerprint);

        }
    }
    static JSONObject wearCreateReceipt(Context c,String node,String requestId) throws Exception {
        synchronized(AlarmStore.class) {
            JSONArray receipts=AlarmStoreRepository.state(c).optJSONArray("_wearCreates");
            if(receipts!=null) for(int i=0;i<receipts.length();i++) {
                JSONObject r=receipts.getJSONObject(i);
                if(node.equals(r.optString("node"))&&requestId.equals(r.optString("requestId"))) return new JSONObject(r.toString());
            }
            return null;

        }
    }
    static JSONObject saveAlarmInternal(Context c, JSONObject input, String node, String requestId, long expiresAt,long deadlineElapsed) throws Exception {
        return AlarmSchedule.saveAlarmInternal(c,input,node,requestId,expiresAt,deadlineElapsed,null,-1,0);
    }
    static JSONObject saveAlarmInternal(Context c, JSONObject input, String node, String requestId, long expiresAt,long deadlineElapsed,String createFingerprint) throws Exception {
        return AlarmSchedule.saveAlarmInternal(c,input,node,requestId,expiresAt,deadlineElapsed,null,-1,0,createFingerprint);
    }
    static JSONObject saveAlarmInternal(Context c, JSONObject input, String node, String requestId, long expiresAt,long deadlineElapsed,String epoch,long expectedRevision,long targetAt) throws Exception {
        return AlarmSchedule.saveAlarmInternal(c,input,node,requestId,expiresAt,deadlineElapsed,epoch,expectedRevision,targetAt,null);
    }
    static JSONObject saveAlarmInternal(Context c, JSONObject input, String node, String requestId, long expiresAt,long deadlineElapsed,String epoch,long expectedRevision,long targetAt,String createFingerprint) throws Exception {
        JSONObject s=AlarmStoreRepository.state(c); JSONArray as=s.getJSONArray("alarms");
        boolean mutation=epoch!=null;
        if(mutation&&s.optLong("_wearRevision",0)!=expectedRevision) throw new IllegalArgumentException("Phone changed");
        JSONArray receipts=null;
        if(requestId!=null) {
            String key=mutation?"_wearMutations":"_wearCreates";
            receipts=s.optJSONArray(key);
            if(receipts==null) { receipts=new JSONArray(); s.put(key,receipts); }
            if(receipts.length()>=4096) {
                if(mutation) throw new AlarmStore.WearReceiptCapacityException();
                throw new IllegalStateException("Wear receipt limit reached");
            }
        }
        boolean edit=input.has("id"); long id=edit?AlarmStoreCodec.integer(input,"id",0,1,Long.MAX_VALUE):s.getLong("nextId");
        long followingId=edit?0:Math.addExact(id,1);
        JSONObject old=AlarmStoreRepository.find(as,id); if(edit&&old==null) throw new IllegalArgumentException("Alarm does not exist");
        if(!edit&&as.length()>=500) throw new IllegalArgumentException("Alarm limit reached");
        JSONObject a=AlarmStoreCodec.canonical(input,old,id,s.getJSONArray("groups"));
        boolean changed=old==null;
        if(old!=null) {
            for(String key:new String[]{"hour","minute","date","days","timeZone"})
                if(!String.valueOf(a.opt(key)).equals(String.valueOf(old.opt(key)))) {
                    if(old.has("_targetAt")) throw new IllegalArgumentException("This alarm has a fixed instant; its schedule cannot be edited");
                    changed=true;
                }
            changed|=a.optBoolean("enabled")!=old.optBoolean("enabled");
        }
        if(changed) {
            List<String> remove=new ArrayList<>(); Iterator<String> runtime=a.keys();
            while(runtime.hasNext()) { String key=runtime.next(); if(key.startsWith("_")) remove.add(key); }
            for(String key:remove) a.remove(key);
            if(old!=null) AlarmIdentity.preserve(old,a);
            if(targetAt>0) a.put("_targetAt",targetAt);
            if(old!=null&&old.has("_targetAt")) {
                a.put("_targetAt",old.getLong("_targetAt"));
                if(old.optBoolean("_absoluteFired")) a.put("_absoluteFired",true);
            }
            if(old!=null&&AlarmStoreRepository.occurrenceId(old.optString("_lastDismissedOccurrenceId","")))
                a.put("_lastDismissedOccurrenceId",old.getString("_lastDismissedOccurrenceId"));
            if(old!=null&&AlarmStoreRepository.occurrenceId(old.optString("_lastDismissedSessionToken","")))
                a.put("_lastDismissedSessionToken",old.getString("_lastDismissedSessionToken"));
            if(old!=null&&old.optJSONArray("_wearSnoozeLineage")!=null)
                a.put("_wearSnoozeLineage",new JSONArray(old.getJSONArray("_wearSnoozeLineage").toString()));
            if(a.getBoolean("enabled")) {
                int enabled=0; for(int i=0;i<as.length();i++) if(as.getJSONObject(i).optBoolean("enabled")&&as.getJSONObject(i).optLong("id")!=id) enabled++;
                if(enabled>=450) throw new IllegalArgumentException("At most 450 enabled alarms (scheduling recovery headroom)");
                AlarmSchedule.requireAccess(c);
                long now=System.currentTimeMillis();
                AlarmV2.checkAbsoluteTarget(now);
                AlarmSchedule.prepare(c,a,now);
            }
        }
        if(edit) as.put(AlarmStoreRepository.index(as,id),a); else { as.put(a); s.put("nextId",followingId); }
        JSONObject receipt=null;
        try {
            if(receipts!=null) {
                if(edit!=mutation||System.currentTimeMillis()>expiresAt) throw new IllegalArgumentException("Request expired");
                receipt=new JSONObject().put("node",node).put("requestId",requestId).put("alarmId",id)
                    .put("revision",Math.addExact(s.optLong("_wearRevision",0),1));
                if(!mutation&&createFingerprint!=null) receipt.put("fingerprint",createFingerprint);
                if(mutation) {
                    JSONObject patch=new JSONObject(input.toString()); patch.remove("id");
                    receipt.put("epoch",epoch).put("op","edit").put("baseRevision",expectedRevision)
                        .put("fingerprint",AlarmStoreCodec.wearMutationFingerprint("edit",id,expectedRevision,patch));
                }
                receipts.put(receipt);
                // Keep idempotency receipts from crowding out future alarm state,
                // including active sessions, snoozes and ordinary phone edits.
                // Never evict receipts: a delayed/replayed create could duplicate.
                if(receipts.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>256_000 ||
                        s.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>1_000_000) {
                    if(mutation) throw new AlarmStore.WearReceiptCapacityException();
                    throw new IllegalStateException("Wear creation receipt capacity reached");
                }
            }
            AlarmStoreRepository.commit(c,s,receipts==null?0:expiresAt,receipts==null?0:deadlineElapsed);
        } catch(Exception e) { if(changed) AlarmSchedule.cancel(c,a); throw e; }
        if(changed&&old!=null) AlarmSchedule.cancel(c,old);
        AlarmSession.refreshService(c); return receipt==null?AlarmStoreCodec.publicAlarm(a):receipt;
    }
    private static String wearCreateFingerprint(JSONObject input) throws Exception {
        byte[] bytes=input.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder out=new StringBuilder(64);
        for(byte b:digest) out.append(String.format(java.util.Locale.ROOT,"%02x",b&0xff));
        return out.toString();
    }
    static JSONObject wearMutationReceipt(Context c,String node,String epoch,String requestId) throws Exception {
        synchronized(AlarmStore.class) {
            JSONArray rows=AlarmStoreRepository.state(c).optJSONArray("_wearMutations");
            if(rows!=null) for(int i=0;i<rows.length();i++) {
                JSONObject r=rows.getJSONObject(i);
                if(node.equals(r.optString("node"))&&epoch.equals(r.optString("epoch"))&&requestId.equals(r.optString("requestId"))) return new JSONObject(r.toString());
            }
            return null;

        }
    }
    static JSONObject wearMutation(Context c,String node,String epoch,String requestId,String op,long id,long revision,JSONObject patch,long expiresAt,long deadlineElapsed) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject prior=AlarmSchedule.wearMutationReceipt(c,node,epoch,requestId);
            if(prior!=null) {
                if(!op.equals(prior.optString("op"))||id!=prior.optLong("alarmId")||
                    revision!=prior.optLong("baseRevision",-1)||!AlarmStoreCodec.wearMutationFingerprint(op,id,revision,patch).equals(prior.optString("fingerprint")))
                    throw new IllegalArgumentException("Conflicting request");
                return prior;
            }
            if(id<1||revision<0||System.currentTimeMillis()>expiresAt||android.os.SystemClock.elapsedRealtime()>deadlineElapsed) throw new IllegalArgumentException("Expired");
            if("edit".equals(op)) {
                AlarmStoreCodec.validateWearPatch(patch);
                JSONObject input=new JSONObject(patch.toString()).put("id",id);
                return AlarmSchedule.saveAlarmInternal(c,input,node,requestId,expiresAt,deadlineElapsed,epoch,revision,0);
            }
            if(!"delete".equals(op)||patch!=null) throw new IllegalArgumentException("Invalid operation");
            JSONObject s=AlarmStoreRepository.state(c); JSONArray as=s.getJSONArray("alarms");
            if(s.optLong("_wearRevision",0)!=revision) throw new IllegalArgumentException("Phone changed");
            JSONObject old=AlarmStoreRepository.find(as,id); if(old==null) throw new IllegalArgumentException("Alarm no longer exists");
            JSONArray receipts=s.optJSONArray("_wearMutations");
            if(receipts==null) { receipts=new JSONArray(); s.put("_wearMutations",receipts); }
            if(receipts.length()>=4096) throw new AlarmStore.WearReceiptCapacityException();
            as.remove(AlarmStoreRepository.index(as,id));
            JSONObject receipt=new JSONObject().put("node",node).put("epoch",epoch).put("requestId",requestId)
                .put("op","delete").put("alarmId",id).put("baseRevision",revision)
                .put("fingerprint",AlarmStoreCodec.wearMutationFingerprint("delete",id,revision,null)).put("revision",Math.addExact(revision,1));
            receipts.put(receipt);
            if(receipts.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>256_000||
                s.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>1_000_000) throw new AlarmStore.WearReceiptCapacityException();
            AlarmStoreRepository.commit(c,s,expiresAt,deadlineElapsed); AlarmSchedule.cancel(c,old); AlarmSession.refreshService(c); return receipt;

        }
    }
    static void deleteAlarm(Context c,long id) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject s=AlarmStoreRepository.state(c); JSONArray as=s.getJSONArray("alarms"); JSONObject old=AlarmStoreRepository.find(as,id);
            if(old==null) throw new IllegalArgumentException("Alarm does not exist");
            as.remove(AlarmStoreRepository.index(as,id)); AlarmStoreRepository.commit(c,s); AlarmSchedule.cancel(c,old); AlarmSession.refreshService(c);

        }
    }
    static JSONObject saveGroup(Context c,JSONObject input) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject s=AlarmStoreRepository.state(c); JSONArray gs=s.getJSONArray("groups");
            boolean edit=input.has("id"); long id=edit?AlarmStoreCodec.integer(input,"id",0,1,Long.MAX_VALUE):s.getLong("nextId");
            if(edit&&AlarmStoreRepository.find(gs,id)==null) throw new IllegalArgumentException("Group does not exist");
            if(!edit&&gs.length()>=100) throw new IllegalArgumentException("Group limit reached");
            String name=AlarmStoreCodec.text(input,"name","",100); if(name.isEmpty()) throw new IllegalArgumentException("Group name is required");
            JSONObject old=edit?AlarmStoreRepository.find(gs,id):null;
            JSONObject g=old==null?new JSONObject():new JSONObject(old.toString());
            g.put("id",id).put("name",name);
            if(edit) gs.put(AlarmStoreRepository.index(gs,id),g); else {gs.put(g);s.put("nextId",Math.addExact(id,1));}
            AlarmStoreRepository.commit(c,s); return new JSONObject().put("id",id).put("name",name);

        }
    }
    static void deleteGroup(Context c,long id) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject s=AlarmStoreRepository.state(c); JSONArray gs=s.getJSONArray("groups"); int i=AlarmStoreRepository.index(gs,id);
            if(i<0) throw new IllegalArgumentException("Group does not exist"); gs.remove(i);
            JSONArray as=s.getJSONArray("alarms");
            for(int j=0;j<as.length();j++) { JSONObject a=as.getJSONObject(j); if(a.optLong("groupId",-1)==id) a.put("groupId",JSONObject.NULL); }
            AlarmStoreRepository.commit(c,s);

        }
    }
    static boolean canScheduleExactAlarms(Context c) {
        return Build.VERSION.SDK_INT<31||c.getSystemService(AlarmManager.class).canScheduleExactAlarms();
    }
    static String accessProblem(Context c) {
        if(!AlarmSchedule.canScheduleExactAlarms(c)) return "Allow Alarms & reminders in system Settings before enabling an alarm";
        if(Build.VERSION.SDK_INT>=33&&c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
            return "Allow notifications before enabling an alarm";
        NotificationManager nm=c.getSystemService(NotificationManager.class);
        if(!nm.areNotificationsEnabled()) return "Notifications are disabled for Open Clock";
        AlarmNotifications.channels(c);
        NotificationChannel ch=nm.getNotificationChannel(AlarmNotifications.RING_CHANNEL);
        if(ch!=null&&ch.getImportance()<NotificationManager.IMPORTANCE_HIGH) return "Set the Ringing alarms notification channel to High importance";
        return null;
    }
    static void requireAccess(Context c) throws Exception {
        String problem=AlarmSchedule.accessProblem(c); if(problem!=null) throw new SecurityException(problem);
    }
    static Set<Integer> days(JSONObject a) throws JSONException {
        Set<Integer> ds=new HashSet<>(); JSONArray arr=a.getJSONArray("days"); for(int i=0;i<arr.length();i++) ds.add(arr.getInt(i)); return ds;
    }
    static long next(JSONObject a,long now) throws Exception {
        if(a.has("_targetAt")) {
            if(a.optBoolean("_phoneFallback")) throw new IllegalArgumentException("Phone one-shot occurrence is unknown or expired");
            long at=a.getLong("_targetAt");
            if(a.optBoolean("_absoluteFired")||at<=now) throw new IllegalArgumentException("Fixed alarm instant has passed or already rang");
            return at;
        }
        String date=a.isNull("date")?null:a.getString("date");
        // A date-less one-shot acquires a concrete occurrence on its first save;
        // restoration must never silently turn a missed one-shot into a daily alarm.
        if(date==null&&a.getJSONArray("days").length()==0&&a.has("_occurrenceDate")) date=a.getString("_occurrenceDate");
        ZoneId zone=AlarmTimes.zone(a);
        long candidate=AlarmTimes.next(a.getInt("hour"),a.getInt("minute"),date,AlarmSchedule.days(a),now,zone);
        if(a.getJSONArray("days").length()>0&&a.has("_lastOccurrenceDate")) {
            java.time.LocalDate day=java.time.Instant.ofEpochMilli(candidate).atZone(zone).toLocalDate();
            if(day.toString().equals(a.getString("_lastOccurrenceDate"))) {
                long end=day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()-1;
                candidate=AlarmTimes.next(a.getInt("hour"),a.getInt("minute"),null,AlarmSchedule.days(a),end,zone);
            }
        }
        return candidate;
    }
    static Intent triggerIntent(Context c,JSONObject a) {
        return new Intent(c,AlarmReceiver.class).setAction("com.openclock.FIRE")
            .setData(Uri.parse("openclock://trigger/"+a.optLong("id")+"/"+a.optString("_token")))
            .putExtra("id",a.optLong("id")).putExtra("token",a.optString("_token"));
    }
    static PendingIntent trigger(Context c,JSONObject a,int flags) {
        return PendingIntent.getBroadcast(c,0,AlarmSchedule.triggerIntent(c,a),flags|PendingIntent.FLAG_IMMUTABLE);
    }
    static void prepare(Context c,JSONObject a,long now) throws Exception {
        AlarmSchedule.prepare(c,a,now,false);
    }
    static void prepare(Context c,JSONObject a,long now,boolean stagePhone) throws Exception {
        long at=a.optLong("_snoozeAt",0); if(at<=0) at=AlarmSchedule.next(a,now);
        if(at<=now&&!a.has("_targetAt")) at=now+1000;
        if(a.isNull("date")&&a.getJSONArray("days").length()==0&&!a.has("_occurrenceDate"))
            a.put("_occurrenceDate",java.time.Instant.ofEpochMilli(at).atZone(AlarmTimes.zone(a)).toLocalDate().toString());
        a.put("_token",UUID.randomUUID().toString()).put("_nextAt",at);
        if(!a.has("_snoozeAt")) a.put("_scheduledDate",java.time.Instant.ofEpochMilli(at).atZone(AlarmTimes.zone(a)).toLocalDate().toString());
        a.remove("_error");
        if(stagePhone) AlarmPhoneFallback.stagePhoneTrigger(c,a);
        AlarmSchedule.install(c,a);
        a.remove("_retryAt");
    }
    static void install(Context c,JSONObject a) throws Exception {
        long at=a.getLong("_nextAt"), now=System.currentTimeMillis();
        AlarmV2.checkAbsoluteTarget(now);
        // No app-imposed rounding or minimum delay for a future fixed instant.
        // Keep the existing prompt catch-up for due generations.
        if(!a.has("_targetAt")||at<=now) at=Math.max(at,now+1000);
        boolean existing=AlarmSchedule.trigger(c,a,PendingIntent.FLAG_NO_CREATE)!=null;
        PendingIntent fire=AlarmSchedule.trigger(c,a,PendingIntent.FLAG_UPDATE_CURRENT);
        Intent show=new Intent(c,AlarmRole.get().mainActivity()).setAction("com.openclock.SHOW_ALARM").setData(Uri.parse("openclock://alarm/"+a.getLong("id")));
        PendingIntent display=PendingIntent.getActivity(c,0,show,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
        try { c.getSystemService(AlarmManager.class).setAlarmClock(new AlarmManager.AlarmClockInfo(at,display),fire); }
        catch(Exception e) {
            if(!existing) fire.cancel();
            if(e instanceof SecurityException) throw e;
            throw new IllegalStateException("Android could not register the alarm",e);
        }
    }
    static void cancel(Context c,JSONObject a) {
        if(AlarmV2.retainTentative()) return;
        if(!a.has("_token")) return;
        PendingIntent pi=AlarmSchedule.trigger(c,a,PendingIntent.FLAG_NO_CREATE);
        if(pi!=null) { c.getSystemService(AlarmManager.class).cancel(pi); pi.cancel(); }
    }
    /** Permission/time/zone reconciliation: persist errors instead of claiming enabled means scheduled. */
    static void rescheduleAll(Context c) {
        AlarmSchedule.rescheduleAll(c,false);
    }
    static void rescheduleAll(Context c,boolean zoneChanged) {
        synchronized(AlarmStore.class) {
            try {
                AlarmPhoneFallback.cleanupPhoneStaged(c);
                // Retry the durable phone intent before generic local-time restoration;
                // in particular an unregistered imported active token needs its replay tombstone.
                try { AlarmPhoneFallback.retryPhoneDesired(c); } catch(Exception failure) { AlarmNotifications.warning(c,AlarmSchedule.message(failure)); }
                JSONObject s=AlarmStoreRepository.state(c); JSONArray as=s.getJSONArray("alarms"); long now=System.currentTimeMillis();
                for(int i=0;i<as.length();i++) {
                    JSONObject old=as.getJSONObject(i), a=new JSONObject(old.toString());
                    if(a.optBoolean("_phoneFallback")&&a.has("_error")&&!a.has("_token")&&s.has("_phoneDesired")) continue;
                    boolean installed=false, keepGeneration=false, floatingReplacement=false;
                    try {
                        // A missed imported recurring session must not poison the next
                        // weekly generation with its expired phone-session deadline.
                        if(a.optBoolean("_phoneFallback")&&a.optLong("_phoneActiveExpiresAt",0)>0
                                &&a.optLong("_phoneActiveExpiresAt")<=now&&a.getJSONArray("days").length()>0) {
                            a.remove("_phoneActiveExpiresAt"); a.remove("_phoneFirstAt"); a.remove("_phoneOccurrenceId");
                        }
                        JSONObject active=a.optJSONObject("_active");
                        if(zoneChanged&&a.isNull("timeZone")&&!a.has("_targetAt")
                                &&a.isNull("date")&&active==null&&!a.has("_snoozeAt")
                                &&a.getJSONArray("days").length()==0&&a.optLong("_nextAt",0)>now) {
                            a.remove("_occurrenceDate");
                            floatingReplacement=true;
                        }
                        if(active!=null&&!AlarmSession.validSession(c,active,now)) {
                            a.remove("_active");
                            if(a.getJSONArray("days").length()==0||a.optBoolean("_phoneRetired")) a.put("enabled",false);
                        }
                        if(!a.optBoolean("enabled")) { a.remove("_token"); a.remove("_nextAt"); }
                        else if(a.has("_active")&&a.getJSONArray("days").length()==0) { /* no next occurrence */ }
                        else {
                            AlarmSchedule.requireAccess(c);
                            long due=a.optLong("_nextAt",0);
                            // A queued due trigger belongs to this occurrence, not tomorrow/next week.
                            if(a.has("_token")&&due>0&&((due<=now&&now-due<AlarmStore.RING_TIMEOUT)
                                    ||((a.optBoolean("_phoneFallback")||a.optBoolean("_immediate"))&&due>now))) {
                                AlarmSchedule.install(c,a); a.remove("_error"); a.remove("_retryAt"); keepGeneration=true;
                            } else if(a.optBoolean("_phoneFallback")&&!a.has("_token")
                                    &&a.optLong("_phoneFirstAt",0)>0&&a.optLong("_phoneFirstAt")>now-AlarmStore.RING_TIMEOUT) {
                                long first=a.getLong("_phoneFirstAt");
                                a.put("_token",UUID.randomUUID().toString()).put("_nextAt",first)
                                    .put("_scheduledDate",java.time.Instant.ofEpochMilli(first).atZone(AlarmTimes.zone(a)).toLocalDate().toString());
                                AlarmSchedule.install(c,a); installed=true; a.remove("_error"); a.remove("_retryAt");
                            } else {
                                if(a.optBoolean("_phoneFallback")&&a.getJSONArray("days").length()==0
                                        &&a.optLong("_phoneFirstAt",0)>0&&a.optLong("_phoneFirstAt")<=now-AlarmStore.RING_TIMEOUT)
                                    throw new IllegalArgumentException("Missed phone one-shot while the device was unavailable");
                                if(a.optLong("_snoozeAt",Long.MAX_VALUE)<=now-AlarmStore.RING_TIMEOUT) {
                                    a.remove("_snoozeAt"); a.remove("_snoozeUsed");
                                    if(a.getJSONArray("days").length()==0) throw new IllegalArgumentException("Missed snoozed alarm while the device was unavailable");
                                }
                                long expected=a.optLong("_snoozeAt",0);
                                if(expected<=0) expected=AlarmSchedule.next(a,now);
                                if(a.has("_token")&&due==expected) { AlarmSchedule.install(c,a); a.remove("_error"); a.remove("_retryAt"); keepGeneration=true; }
                                else {
                                    // A newly calculated local recurrence is independent of
                                    // the phone generation, even if its wall time matches.
                                    if(a.optBoolean("_phoneFallback")&&!a.has("_snoozeAt")) a.remove("_phoneOccurrenceId");
                                    AlarmSchedule.prepare(c,a,now); installed=true;
                                }
                            }
                        }
                    } catch(Exception e) {
                        if(floatingReplacement) {
                            // The committed occurrence date/generation remains the
                            // authority until a new-zone registration succeeds.
                            old.put("_error",AlarmSchedule.message(e)).put("_retryAt",now+AlarmStore.RETRY_DELAY);
                            as.put(i,old); AlarmStoreRepository.commit(c,s);
                            AlarmNotifications.warning(c,AlarmSchedule.message(e)); continue;
                        }
                        if(!(e instanceof SecurityException)&&!(e instanceof IllegalArgumentException)) {
                            // Quota/OS scheduling failure: retain the original valid generation.
                            old.put("_error",AlarmSchedule.message(e));
                            if(old.optBoolean("enabled") && old.getJSONArray("days").length()>0)
                                old.put("_retryAt",now+AlarmStore.RETRY_DELAY);
                            as.put(i,old);
                            AlarmStoreRepository.commit(c,s); AlarmNotifications.warning(c,AlarmSchedule.message(e)); continue;
                        }
                        a.remove("_token"); a.remove("_nextAt"); a.put("_error",AlarmSchedule.message(e));
                        if(e instanceof IllegalArgumentException) { a.put("enabled",false); a.remove("_retryAt"); }
                        else if(a.getJSONArray("days").length()>0) a.put("_retryAt",now+AlarmStore.RETRY_DELAY);
                    }
                    as.put(i,a);
                    try { if(!a.toString().equals(old.toString())) AlarmStoreRepository.commit(c,s); }
                    catch(Exception e) { if(installed) AlarmSchedule.cancel(c,a); throw e; }
                    // Bound transient registrations to ONE, and never cancel an unchanged generation.
                    if(!keepGeneration&&!old.optString("_token").equals(a.optString("_token"))) AlarmSchedule.cancel(c,old);
                    if(a.has("_error")) AlarmNotifications.warning(c,a.getString("_error"));
                }
                AlarmSession.refreshService(c); AlarmSession.recoverRinging(c);
            } catch(Exception e) { AlarmNotifications.warning(c,"Could not restore alarms: "+AlarmSchedule.message(e)); }

        }
    }
    static String message(Exception e) {
        if(e instanceof SecurityException||e instanceof IllegalArgumentException) return e.getMessage()==null?"Alarm access unavailable":e.getMessage();
        return "Alarm storage or scheduling failed ("+e.getClass().getSimpleName()+")";
    }
    /** Returns active state only after matching the exact persisted generation and trigger time. */
    private AlarmSchedule() {}
}
