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

final class AlarmWatchSnooze {
    /** Retain uncertain intents and unapplied receipts. Resolved history is not a
     * lifetime quota; keep only the per-fallback proof still needed by lineage. */
    static void compactWatchSnoozes(JSONObject s,long now) throws Exception {
        JSONArray requests=s.optJSONArray("_watchSnoozes"); if(requests==null) return;
        JSONArray rows=s.getJSONArray("alarms");
        long floor=s.optLong("_watchSnoozeClosedThrough",0);
        for(int i=requests.length()-1;i>=0;i--) {
            JSONObject r=requests.getJSONObject(i); String status=r.optString("state");
            if(!"confirmed".equals(status)&&!"superseded".equals(status)&&!"expired".equals(status)&&!"branched".equals(status)) continue;
            long created=r.optLong("createdAt",Long.MAX_VALUE);
            if(created<=0||created>now-AlarmStore.RING_TIMEOUT-60_000) continue;
            JSONObject template=r.optJSONObject("template");
            long sourceEnd=Math.max(created+AlarmStore.RING_TIMEOUT+60_000,template==null?0:template.optLong("expiresAt"));
            if(sourceEnd>now) continue;
            JSONObject source=AlarmStoreRepository.find(rows,r.optLong("localId"));
            JSONObject active=source==null?null:source.optJSONObject("_active");
            if(active!=null&&r.optString("localToken").equals(active.optString("token"))) continue;
            if("branched".equals(status)&&r.has("request")&&!r.has("receipt")) {
                // Preserve status lookup/correlation throughout the uncertainty window,
                // and as long as an independent branch still has a live generation.
                JSONObject branch=AlarmStoreRepository.find(rows,r.optLong("branchId"));
                if(created>now-CompanionProtocol.LOOKUP_RETENTION||
                    (branch!=null&&(branch.has("_active")||branch.has("_token")||branch.has("_retryAt")))) continue;
            }
            JSONObject receipt=r.optJSONObject("receipt");
            if(receipt!=null) for(int j=0;j<rows.length();j++) {
                JSONObject row=rows.getJSONObject(j);
                if(row.optBoolean("_phoneFallback")&&r.optString("node").equals(row.optString("_phoneNode"))
                    &&r.optString("epoch").equals(row.optString("_phoneEpoch"))&&r.optLong("phoneId")==row.optLong("_phoneId")
                    &&r.optString("occurrenceId").equals(row.optString("_phoneConsumedOccurrenceId")))
                    row.put("_phoneSnoozeReceipt",new JSONObject(receipt.toString()));
            }
            floor=Math.max(floor,sourceEnd); requests.remove(i);
        }
        if(floor>0) s.put("_watchSnoozeClosedThrough",floor);
    }
    /** Durable intent BEFORE any network dispatch; requests are never replayed as writes. */
    static JSONObject beginWatchSnooze(Context c,JSONObject template,long localId,String token,JSONObject identity,int minutes) throws Exception {
        synchronized(AlarmStore.class) {
            if(minutes<1||minutes>1440) throw new IllegalArgumentException("Invalid snooze interval");
            JSONObject s=AlarmStoreRepository.state(c); AlarmWatchSnooze.compactWatchSnoozes(s,System.currentTimeMillis());
            JSONArray requests=s.optJSONArray("_watchSnoozes");
            if(requests==null) { requests=new JSONArray(); s.put("_watchSnoozes",requests); }
            for(int i=0;i<requests.length();i++) {
                JSONObject r=requests.getJSONObject(i);
                if("superseded".equals(r.optString("state"))) continue;
                if(localId==r.optLong("localId")&&token.equals(r.optString("localToken"))) return new JSONObject(r.toString());
                if(identity!=null&&CompanionProtocol.uuid(identity.optString("occurrenceId"))&&identity.optString("node").equals(r.optString("node"))&&identity.optString("epoch").equals(r.optString("epoch"))
                    &&identity.optLong("id")==r.optLong("phoneId")&&identity.optString("occurrenceId").equals(r.optString("occurrenceId"))) return new JSONObject(r.toString());
            }
            if(requests.length()>=CompanionProtocol.RECEIPT_CAPACITY) throw new IllegalStateException("Watch snooze receipt capacity reached; original alarm retained");
            if(localId>0) {
                JSONObject live=AlarmSession.active(c,localId,token);
                if(live==null||!AlarmSession.canSnooze(live)) throw new IllegalArgumentException("Snooze unavailable");
                template=live;
            } else if(template.optLong("expiresAt",0)<=Math.max(System.currentTimeMillis(),s.optLong("_watchSnoozeClosedThrough",0)))
                throw new IllegalArgumentException("Phone occurrence expired");
            else if(!template.optBoolean("canSnooze")||!template.has("snoozeUsed")||!template.has("snoozeCount"))
                throw new IllegalArgumentException("Phone snooze limits unavailable; original alarm retained");
            JSONObject session=template.optJSONObject("_active");
            int used=session==null?template.getInt("snoozeUsed"):session.optInt("snoozeUsed");
            int limit=template.getInt("snoozeCount");
            if(!template.optBoolean("snoozeEnabled")||used<0||(limit>0&&used>=limit)) throw new IllegalArgumentException("Snooze limit reached");
            JSONObject r=new JSONObject().put("requestId",UUID.randomUUID().toString()).put("localId",localId).put("localToken",token)
                .put("template",new JSONObject(template.toString())).put("minutes",minutes).put("used",used)
                .put("createdAt",System.currentTimeMillis()).put("state","pending");
            if(identity!=null) {
                for(String k:new String[]{"node","epoch","occurrenceId"}) r.put(k,identity.get(k));
                r.put("phoneId",identity.getLong("id")).put("phoneToken",identity.optString("mirrorToken",identity.optString("token")));
                JSONObject request=new JSONObject().put("version",CompanionProtocol.VERSION).put("requestId",r.getString("requestId"))
                    .put("owner",identity.getString("node")).put("epoch",identity.getString("epoch"))
                    .put("id",identity.getLong("id")).put("token",identity.getString("token"))
                    .put("occurrenceId",identity.getString("occurrenceId")).put("minutes",minutes).put("issuedAt",r.getLong("createdAt"));
                if(CompanionProtocol.uuid(identity.optString("token"))&&CompanionProtocol.uuid(identity.optString("occurrenceId"))) {
                    CompanionProtocol.validateSnooze(request); r.put("request",request);
                }
            }
            requests.put(r); AlarmStoreRepository.commit(c,s); return new JSONObject(r.toString()).put("fresh",true);

        }
    }
    static JSONArray watchSnoozeRequests(Context c) throws Exception {
        synchronized(AlarmStore.class) {
            JSONArray a=AlarmStoreRepository.state(c).optJSONArray("_watchSnoozes"); return a==null?new JSONArray():new JSONArray(a.toString());

        }
    }
    static JSONObject watchRequest(JSONObject s,String id) throws Exception {
        JSONArray a=s.optJSONArray("_watchSnoozes");
        if(a!=null) for(int i=0;i<a.length();i++) if(id.equals(a.getJSONObject(i).optString("requestId"))) return a.getJSONObject(i);
        throw new IllegalArgumentException("Unknown watch snooze");
    }
    /** Close only this exact local session/occurrence. No generic phone dismissal. */
    static List<JSONObject> closeWatchSnoozeSource(JSONObject s,JSONObject r) throws Exception {
        List<JSONObject> obsolete=new ArrayList<>(); JSONArray rows=s.getJSONArray("alarms");
        for(int i=0;i<rows.length();i++) {
            JSONObject a=rows.getJSONObject(i), live=a.optJSONObject("_active");
            boolean anchor=a.optLong("id")==r.optLong("localId")&&live!=null&&r.getString("localToken").equals(live.optString("token"));
            boolean owner=a.optBoolean("_phoneFallback")&&r.optString("node").equals(a.optString("_phoneNode"))
                &&r.optString("epoch").equals(a.optString("_phoneEpoch"))&&r.optLong("phoneId")==a.optLong("_phoneId");
            String occurrence=r.optString("occurrenceId","");
            boolean linked=owner&&CompanionProtocol.uuid(occurrence)&&live!=null&&occurrence.equals(live.optString("occurrenceId"));
            boolean queued=owner&&CompanionProtocol.uuid(occurrence)&&occurrence.equals(a.optString("_phoneOccurrenceId"))
                &&a.has("_token")&&a.optLong("_nextAt")<=System.currentTimeMillis();
            if(!anchor&&!linked&&!queued) continue;
            if(anchor||linked) a.remove("_active");
            if(queued) {
                obsolete.add(new JSONObject(a.toString()));
                JSONArray staged=s.optJSONArray("_phoneStaged");
                if(staged==null) { staged=new JSONArray(); s.put("_phoneStaged",staged); }
                staged.put(new JSONObject().put("id",a.getLong("id")).put("_token",a.getString("_token")));
                for(String k:new String[]{"_token","_nextAt","_snoozeAt","_snoozeUsed","_phoneFirstAt","_phoneOccurrenceId","_phoneActiveExpiresAt"}) a.remove(k);
                if(a.getJSONArray("days").length()>0&&!a.optBoolean("_phoneRetired")) {
                    if(a.has("_scheduledDate")) a.put("_lastOccurrenceDate",a.getString("_scheduledDate"));
                    a.put("_retryAt",System.currentTimeMillis()+1000);
                }
            }
            if(a.optBoolean("_phoneFallback")&&CompanionProtocol.uuid(occurrence)) a.put("_phoneConsumedOccurrenceId",occurrence);
            if(a.getJSONArray("days").length()==0||a.optBoolean("_phoneRetired")) a.put("enabled",false);
        }
        return obsolete;
    }
    static JSONObject completeWatchSnooze(Context c,String requestId,JSONObject receipt,boolean mirrorStillActive) throws Exception {
        synchronized(AlarmStore.class) {
            JSONObject s=AlarmStoreRepository.state(c), r=AlarmWatchSnooze.watchRequest(s,requestId); String prior=r.getString("state");
            if(receipt!=null) {
                JSONObject request=r.optJSONObject("request");
                if(request==null||!CompanionProtocol.sameSnooze(request,receipt)||!CompanionProtocol.uuid(receipt.optString("nextOccurrenceId"))
                    ||request.getString("occurrenceId").equals(receipt.optString("nextOccurrenceId"))
                    ||CompanionProtocol.integer(receipt,"snoozeAt")<=0||CompanionProtocol.integer(receipt,"revision")<0
                    ||CompanionProtocol.integer(receipt,"snoozeUsed")<1||CompanionProtocol.integer(receipt,"snoozeUsed")>Integer.MAX_VALUE)
                    throw new IllegalArgumentException("Invalid snooze receipt");
                r.put("receipt",new JSONObject(receipt.toString()));
                // A late positive receipt never deletes or changes the independent watch branch.
                if("branched".equals(prior)||"confirmed".equals(prior)) { AlarmStoreRepository.commit(c,s); return new JSONObject(r.toString()); }
                if(!r.optString("node").equals(s.optString("_phoneNode"))||!r.optString("epoch").equals(s.optString("_phoneEpoch"))) {
                    // A retired publisher's receipt cannot restore its phone-owned schedule.
                    // Preserve the user's pending snooze as an independent branch instead.
                    AlarmStoreRepository.commit(c,s); return AlarmWatchSnooze.completeWatchSnooze(c,requestId,null,mirrorStillActive);
                }
                JSONObject accepted=s.optJSONObject("_phoneAccepted");
                if(accepted!=null&&s.optLong("_phoneRevision",-1)>=receipt.getLong("revision")) {
                    JSONObject authoritative=AlarmStoreRepository.find(accepted.getJSONArray("alarms"),r.getLong("phoneId"));
                    boolean current=authoritative!=null&&authoritative.optBoolean("enabled")
                        &&receipt.getString("nextOccurrenceId").equals(authoritative.optString("occurrenceId"))
                        &&receipt.getLong("snoozeAt")==authoritative.optLong("snoozedUntil");
                    if(!current) {
                        // A later deletion/edit/active generation supersedes this old receipt.
                        r.put("state","superseded"); AlarmStoreRepository.commit(c,s); return new JSONObject(r.toString());
                    }
                }
                JSONArray rows=s.getJSONArray("alarms"); JSONObject old=null;
                for(int i=0;i<rows.length();i++) {
                    JSONObject candidate=rows.getJSONObject(i);
                    if(candidate.optBoolean("_phoneFallback")&&r.optString("node").equals(candidate.optString("_phoneNode"))
                        &&r.optString("epoch").equals(candidate.optString("_phoneEpoch"))&&r.optLong("phoneId")==candidate.optLong("_phoneId")) {
                        if(old!=null) throw new IllegalStateException("Ambiguous fallback identity"); old=candidate;
                    }
                }
                JSONObject live=old==null?null:old.optJSONObject("_active");
                if(old!=null&&old.optBoolean("_phoneImportedSnooze")&&receipt.getString("nextOccurrenceId").equals(old.optString("_phoneOccurrenceId"))
                    &&old.has("_token")&&old.optLong("_snoozeAt")==receipt.getLong("snoozeAt")) {
                    r.put("state","confirmed"); AlarmStoreRepository.commit(c,s); return new JSONObject(r.toString());
                }
                boolean cancelled=old!=null&&r.getString("localToken").equals(old.optString("_lastDismissedSessionToken"));
                JSONArray dismissed=s.optJSONArray("_mirrorDismissals");
                if(dismissed!=null) for(int i=0;i<dismissed.length();i++) {
                    JSONObject marker=dismissed.getJSONObject(i);
                    if(r.optLong("phoneId")==marker.optLong("id")&&r.optString("phoneToken").equals(marker.optString("token"))) cancelled=true;
                }
                if(cancelled||(live!=null&&!r.optString("occurrenceId").equals(live.optString("occurrenceId")))) {
                    r.put("state","superseded"); AlarmStoreRepository.commit(c,s); return new JSONObject(r.toString());
                }
                if(receipt.getLong("snoozeAt")<=System.currentTimeMillis()-AlarmStore.RING_TIMEOUT) {
                    r.put("state","superseded"); AlarmStoreRepository.commit(c,s); return new JSONObject(r.toString());
                }
                JSONObject replacement;
                if(old==null) {
                    int fallbackCount=0; for(int i=0;i<rows.length();i++) if(rows.getJSONObject(i).optBoolean("_phoneFallback")) fallbackCount++;
                    if(rows.length()>=500||fallbackCount>=350) {
                        r.put("fallbackError","Fallback capacity reached; original mirror retained"); AlarmStoreRepository.commit(c,s); return new JSONObject(r.toString());
                    }
                    JSONObject phoneAlarm=accepted==null?null:AlarmStoreRepository.find(accepted.getJSONArray("alarms"),r.getLong("phoneId"));
                    if(phoneAlarm==null) {
                        r.put("fallbackError","Phone alarm identity unavailable; original ring retained");
                        AlarmStoreRepository.commit(c,s); return new JSONObject(r.toString());
                    }
                    JSONObject input=new JSONObject(phoneAlarm.toString()); input.remove("groupId");
                    input.put("enabled",true);
                    replacement=AlarmStoreCodec.canonical(input,null,s.getLong("nextId"),s.getJSONArray("groups"));
                    AlarmStoreCodec.importFixedSchedule(phoneAlarm,replacement);
                    AlarmIdentity.fallback(replacement,phoneAlarm);
                    s.put("nextId",s.getLong("nextId")+1);
                } else replacement=new JSONObject(old.toString());
                // These describe the imported ORIGINAL ring, not the receipt's new generation.
                replacement.remove("_phoneActiveExpiresAt"); replacement.remove("_phoneActiveToken"); replacement.remove("_phoneFirstAt");
                replacement.put("_phoneSnoozeReceipt",new JSONObject(receipt.toString()));
                replacement.remove("_active"); replacement.remove("_phoneLocalSnooze"); replacement.remove("_phoneRetired"); replacement.remove("_phoneSnoozeCountUnknown");
                String signature=replacement.getInt("hour")+":"+replacement.getInt("minute")+":"+replacement.optString("date")+":"+replacement.getJSONArray("days").toString()+":"+replacement.optString("timeZone");
                if(replacement.getJSONArray("days").length()==0) signature+=":"+receipt.getLong("snoozeAt");
                replacement.put("_phoneSignature",signature);
                replacement.put("enabled",true).put("_phoneFallback",true).put("_phoneNode",r.getString("node"))
                    .put("_phoneEpoch",r.getString("epoch")).put("_phoneId",r.getLong("phoneId"))
                    .put("_phoneConsumedOccurrenceId",r.getString("occurrenceId")).put("_phoneImportedSnooze",true)
                    .put("_phoneOccurrenceId",receipt.getString("nextOccurrenceId")).put("_snoozeAt",receipt.getLong("snoozeAt"))
                    .put("_phoneSourceSnooze",receipt.getLong("snoozeAt")).put("_snoozeUsed",receipt.getInt("snoozeUsed"));
                try {
                    AlarmSchedule.requireAccess(c); AlarmSchedule.prepare(c,replacement,System.currentTimeMillis(),true);
                } catch(Exception failure) {
                    // The receipt is durable, but a failed registration must keep the original ring.
                    JSONObject stagedState=AlarmStoreRepository.state(c);
                    if(stagedState.has("_phoneStaged")) s.put("_phoneStaged",stagedState.getJSONArray("_phoneStaged"));
                    s.put("_wearRevision",stagedState.optLong("_wearRevision",0));
                    r.put("fallbackError",AlarmSchedule.message(failure)); AlarmStoreRepository.commit(c,s); return new JSONObject(r.toString());
                }
                try {
                    JSONObject stagedState=AlarmStoreRepository.state(c); JSONArray staged=stagedState.optJSONArray("_phoneStaged");
                    if(staged==null) staged=new JSONArray();
                    if(old!=null&&old.has("_token")) staged.put(new JSONObject().put("id",old.getLong("id")).put("_token",old.getString("_token")));
                    s.put("_phoneStaged",staged).put("_wearRevision",stagedState.optLong("_wearRevision",0));
                    if(old==null) rows.put(replacement); else rows.put(AlarmStoreRepository.index(rows,old.getLong("id")),replacement);
                    r.put("state","confirmed"); r.remove("fallbackError"); AlarmStoreRepository.commit(c,s);
                } catch(Exception failure) { AlarmSchedule.cancel(c,replacement); throw failure; }
                if(old!=null) AlarmSchedule.cancel(c,old);
                try { AlarmPhoneFallback.cleanupPhoneStaged(c); } catch(Exception failure) { AlarmNotifications.warning(c,"Snooze committed; obsolete token cleanup pending"); }
                return new JSONObject(r.toString());
            }
            if(!"pending".equals(prior)) return new JSONObject(r.toString());
            long localId=r.getLong("localId"); boolean mirrorDismissed=false;
            JSONArray markers=s.optJSONArray("_mirrorDismissals");
            if(markers!=null) for(int i=0;i<markers.length();i++) {
                JSONObject marker=markers.getJSONObject(i);
                if(r.optLong("phoneId")==marker.optLong("id")&&r.getString("localToken").equals(marker.optString("token"))) mirrorDismissed=true;
            }
            JSONObject source=AlarmStoreRepository.find(s.getJSONArray("alarms"),localId);
            boolean explicitlyDismissed=source!=null&&r.getString("localToken").equals(source.optString("_lastDismissedSessionToken"));
            if(explicitlyDismissed||mirrorDismissed) {
                r.put("state","superseded"); AlarmStoreRepository.commit(c,s); return new JSONObject(r.toString());
            }
            JSONArray rows=s.getJSONArray("alarms");
            int enabled=0; for(int i=0;i<rows.length();i++) if(rows.getJSONObject(i).optBoolean("enabled")) enabled++;
            if(rows.length()>=500||enabled>=450) throw new IllegalStateException("Alarm capacity reached; original alarm retained");
            JSONObject input=new JSONObject(r.getJSONObject("template").toString());
            input.remove("groupId"); input.remove("date"); input.put("days",new JSONArray()).put("enabled",true);
            long id=s.getLong("nextId"), at=r.getLong("createdAt")+r.getInt("minutes")*60_000L;
            if(at<=System.currentTimeMillis()-AlarmStore.RING_TIMEOUT) {
                r.put("state","expired").put("error","Snooze missed while watch unavailable"); AlarmStoreRepository.commit(c,s); return new JSONObject(r.toString());
            }
            java.time.ZonedDateTime date=java.time.Instant.ofEpochMilli(at).atZone(AlarmTimes.zone(input));
            input.put("hour",date.getHour()).put("minute",date.getMinute()).put("date",date.toLocalDate().toString());
            JSONObject branch=AlarmStoreCodec.canonical(input,null,id,s.getJSONArray("groups"));
            branch.put("_watchOnlySnooze",true).put("_watchSnoozeRequest",requestId).put("_snoozeAt",at).put("_snoozeUsed",r.getInt("used")+1);
            AlarmSchedule.requireAccess(c); AlarmSchedule.prepare(c,branch,System.currentTimeMillis());
            try {
                rows.put(branch); s.put("nextId",id+1);
                AlarmWatchSnooze.closeWatchSnoozeSource(s,r);
                r.put("state","branched").put("branchId",id).put("branchAt",at);
                AlarmStoreRepository.commit(c,s);
            } catch(Exception failure) { AlarmSchedule.cancel(c,branch); throw failure; }
            try { AlarmPhoneFallback.cleanupPhoneStaged(c); } catch(Exception failure) { AlarmNotifications.warning(c,"Snooze committed; obsolete token cleanup pending"); }
            return new JSONObject(r.toString());

        }
    }
    /** Scheduler-backed fallback presentation; never reconstruct schedules from the cache. */
    static JSONArray phoneFallbackAlarms(Context c) throws Exception {
        synchronized(AlarmStore.class) {
            return AlarmWatchSnooze.phoneFallbackAlarms(AlarmStoreRepository.state(c).getJSONArray("alarms"));

        }
    }
    static JSONArray phoneFallbackAlarms(JSONArray rows) throws Exception {
        JSONArray result=new JSONArray();
        for(int i=0;i<rows.length();i++) {
            JSONObject a=rows.getJSONObject(i);
            if(!a.optBoolean("_phoneFallback")) continue;
            if(!a.optBoolean("enabled")&&!a.has("_active")&&!a.has("_token")&&!a.has("_error")) continue;
            JSONObject view=AlarmStoreCodec.publicAlarm(a).put("phoneId",a.optLong("_phoneId")).put("phoneNode",a.optString("_phoneNode"))
                .put("phoneEpoch",a.optString("_phoneEpoch")).put("occurrenceId",a.optString("_phoneOccurrenceId"))
                .put("ringing",a.has("_active")).put("uncertain",a.optBoolean("_phoneRetired")||a.optBoolean("_phoneSnoozeCountUnknown")||a.has("_error"));
            if(a.has("_active")) view.put("uncertain",true);
            result.put(view);
        }
        return result;
    }
    private AlarmWatchSnooze() {}
}
