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

/** Single-process, synchronized, durable alarm store. All timestamps are epoch milliseconds.
 * saveAlarm merges omitted public fields on edits. Unknown/internal input fields are ignored.
 * snoozeCount=0 means unlimited; otherwise it is the maximum snoozes per occurrence.
 * Public reads include nextTriggerAt and schedulingError. Scheduling failure never reports success.
 */
public final class AlarmStore {
    static final long RING_TIMEOUT = 10 * 60_000L;
    private static final long RETRY_DELAY = 5 * 60_000L;
    private static final int PHONE_DISMISSAL_LIMIT = 128;
    // Bounded per-alarm lineage; absence of an older transition never means closure.
    private static final int PHONE_SNOOZE_LINEAGE_LIMIT = 8;
    private static boolean occurrenceId(String value) {
        return value!=null&&value.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }
    private static String bootIdentity() {
        try (java.io.BufferedReader in=new java.io.BufferedReader(new java.io.FileReader("/proc/sys/kernel/random/boot_id"))) {
            String id=in.readLine(); return occurrenceId(id)?id:"";
        } catch(Exception e) { return ""; }
    }
    private static android.util.AtomicFile file(Context c) {
        return new android.util.AtomicFile(new java.io.File(c.createDeviceProtectedStorageContext().getNoBackupFilesDir(), "alarms-v1.json"));
    }
    static synchronized JSONObject state(Context c) {
        android.util.AtomicFile f=file(c);
        try {
            if(!f.getBaseFile().exists()&&!new java.io.File(f.getBaseFile()+".bak").exists())
                return new JSONObject("{\"alarms\":[],\"groups\":[],\"nextId\":1,\"_identityVersion\":2,\"_groupRevisionVersion\":1}");
            byte[] data=f.readFully();
            if(data.length>2_000_000) throw new java.io.IOException("Alarm storage is too large");
            JSONObject state=new JSONObject(new String(data,java.nio.charset.StandardCharsets.UTF_8));
            // Identity-only migration: no scheduler/recovery/occurrence changes.
            if(AlarmIdentity.migrate(state)) writeIdentityMigration(f,state);
            return state;
        } catch(Exception e) { throw new IllegalStateException("Alarm storage is unreadable; refusing to overwrite it",e); }
    }
    private static void writeIdentityMigration(android.util.AtomicFile f,JSONObject state) throws Exception {
        byte[] bytes=state.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if(bytes.length>2_000_000) throw new java.io.IOException("Identity migration exceeds storage capacity");
        java.io.FileOutputStream stream=null;
        try {
            stream=f.startWrite(); stream.write(bytes);
            stream.flush(); stream.getFD().sync(); f.finishWrite(stream);
            if(!java.util.Arrays.equals(f.readFully(),bytes))
                throw new java.io.IOException("Identity migration commit could not be verified");
        } catch(Exception failure) { if(stream!=null) f.failWrite(stream); throw failure; }
    }
    private static void commit(Context c, JSONObject state) throws Exception { commit(c,state,0,0); }
    private static void commit(Context c, JSONObject state,long expiresAt,long deadlineElapsed) throws Exception {
        // Install recovery BEFORE persistence: a committed active session must have a
        // platform-owned wakeup even if the process dies before service startup.
        JSONObject recoveryState=new JSONObject(state.toString()), priorState=AlarmStore.state(c);
        AlarmV2.beforeIdentityCommit(state);
        AlarmIdentity.groupRevisions(state,priorState);
        AlarmIdentity.revisions(state,priorState);
        AlarmV2.recordCommit(c,state);
        if(AlarmV2.pendingExpiry()!=0) {
            expiresAt=AlarmV2.pendingExpiry(); deadlineElapsed=AlarmV2.pendingDeadline();
        }
        JSONArray union=recoveryState.getJSONArray("alarms"), previous=priorState.getJSONArray("alarms");
        if(priorState.has("_phoneStaged")) recoveryState.put("_phoneStaged",priorState.getJSONArray("_phoneStaged"));
        for(int i=0;i<previous.length();i++) union.put(previous.getJSONObject(i));
        try { armRecovery(c,recoveryState); }
        catch(Exception unavailable) {
            boolean needsRecovery=false;
            JSONArray proposedStages=state.optJSONArray("_phoneStaged"), priorStages=priorState.optJSONArray("_phoneStaged");
            if(proposedStages!=null&&(priorStages==null||proposedStages.length()>priorStages.length())) needsRecovery=true;
            JSONArray requests=state.optJSONArray("_watchSnoozes"), priorRequests=priorState.optJSONArray("_watchSnoozes");
            if(requests!=null) for(int i=0;i<requests.length();i++) {
                JSONObject request=requests.getJSONObject(i); boolean existed=false;
                if(priorRequests!=null) for(int j=0;j<priorRequests.length();j++)
                    if(request.optString("requestId").equals(priorRequests.getJSONObject(j).optString("requestId"))) existed=true;
                if(!existed) needsRecovery=true;
            }
            JSONArray proposed=state.getJSONArray("alarms");
            for(int i=0;i<proposed.length();i++) {
                JSONObject a=proposed.getJSONObject(i), old=find(previous,a.optLong("id"));
                if(a.has("_token")&&(old==null||!a.optString("_token").equals(old.optString("_token")))) needsRecovery=true;
                JSONObject session=a.optJSONObject("_active"), prior=old==null?null:old.optJSONObject("_active");
                if(session!=null&&(prior==null||!session.optString("token").equals(prior.optString("token")))) needsRecovery=true;
            }
            if(needsRecovery) throw unavailable;
            // Metadata, deletion and dismissal must remain available when Android
            // refuses another registration. Previously installed recovery remains.
            AlarmNotifications.warning(c,message(unavailable));
        }
        // Register recovery before the durable mutation; watch's implementation is a no-op.
        if(expiresAt!=0&&(System.currentTimeMillis()>expiresAt||android.os.SystemClock.elapsedRealtime()>deadlineElapsed))
            throw new IllegalArgumentException("Request expired");
        // Only arm the platform dismissal job when this commit changes its
        // durable queue; ordinary alarm/snapshot commits must not churn jobs.
        if(!String.valueOf(state.opt("_genericDismissals")).equals(String.valueOf(priorState.opt("_genericDismissals"))))
            WearSync.beforeCommit(c);
        state.put("_wearRevision", Math.addExact(state.optLong("_wearRevision", 0), 1));
        if(state.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>2_000_000)
            throw new IllegalStateException("Alarm storage limit reached");
        android.util.AtomicFile f=file(c); java.io.FileOutputStream stream=null; boolean finishingV2=false;
        try {
            stream=f.startWrite(); stream.write(state.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            stream.flush(); stream.getFD().sync();
            AlarmV2.checkAbsoluteReady(c);
            AlarmV2.checkExpiry();
            if(expiresAt!=0&&(System.currentTimeMillis()>expiresAt||android.os.SystemClock.elapsedRealtime()>deadlineElapsed))
                throw new IllegalArgumentException("Request expired");
            finishingV2=AlarmV2.pendingExpiry()!=0;
            if(finishingV2) AlarmV2.finishingCommit();
            f.finishWrite(stream);
            if(finishingV2&&!java.util.Arrays.equals(f.readFully(),state.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                throw new java.io.IOException("Alarm commit could not be verified");
        } catch(Exception e) {
            // Once rename has begun an I/O failure is an uncertain outcome. Keep
            // registrations for both possible durable states; never undo a receipt.
            if(stream!=null&&!finishingV2) f.failWrite(stream);
            if(e instanceof AlarmV2.AbsoluteNotReady) throw e;
            throw new java.io.IOException("Could not persist alarm changes",e);
        }
        AlarmV2.didCommit();
        try { WearSync.afterCommit(c); }
        catch(RuntimeException ignored) { /* advisory sync cannot change alarm result */ }
    }
    static JSONObject find(JSONArray list, long id) {
        for (int i=0;i<list.length();i++) if (list.optJSONObject(i).optLong("id")==id) return list.optJSONObject(i);
        return null;
    }
    private static int index(JSONArray list, long id) {
        for (int i=0;i<list.length();i++) if(list.optJSONObject(i).optLong("id")==id) return i;
        return -1;
    }
    static JSONObject publicAlarm(JSONObject a) throws JSONException {
        JSONObject out = new JSONObject(a.toString());
        Iterator<String> keys = out.keys(); List<String> remove = new ArrayList<>();
        while(keys.hasNext()) { String k=keys.next(); if(k.startsWith("_")) remove.add(k); }
        for(String k:remove) out.remove(k);
        if(!out.has("vibrationPattern")) out.put("vibrationPattern","basic");
        if(a.has("_targetAt")) out.put("targetAt",a.getLong("_targetAt"));
        out.put("nextTriggerAt", a.optLong("_nextAt",0));
        if(a.optBoolean("_watchOnlySnooze")) out.put("watchOnlySnooze",true).put("ownershipWarning","Watch-only snooze; phone may still ring");
        // Expose pending snooze independently of the ordinary alarm time. Keep
        // due/queued snoozes visible until fire, disable, or recovery clears them.
        out.put("snoozedUntil", a.optBoolean("enabled") && !a.has("_active") ? a.optLong("_snoozeAt",0) : 0);
        out.put("schedulingError", a.opt("_error") == null ? JSONObject.NULL : a.opt("_error"));
        return out;
    }
    public static synchronized JSONArray alarms(Context c) {
        try {
            migrateLegacyWatchSnoozes(c);
            return publicAlarms(state(c).getJSONArray("alarms"),accessProblem(c));
        } catch(Exception e) { throw new IllegalStateException(e); }
    }
    private static JSONArray publicAlarms(JSONArray source,String problem) throws JSONException {
        JSONArray result=new JSONArray();
        for(int i=0;i<source.length();i++) {
            JSONObject stored=source.getJSONObject(i);
            if(stored.optBoolean("_phoneFallback")) continue;
            JSONObject a=publicAlarm(stored);
            if(a.optBoolean("enabled")&&problem!=null) a.put("schedulingError",problem).put("nextTriggerAt",0);
            result.put(a);
        }
        return result;
    }
    public static synchronized JSONArray groups(Context c) {
        try {
            JSONArray stored=state(c).getJSONArray("groups"), result=new JSONArray();
            for(int i=0;i<stored.length();i++) {
                JSONObject group=new JSONObject(stored.getJSONObject(i).toString());
                List<String> remove=new ArrayList<>(); Iterator<String> keys=group.keys();
                while(keys.hasNext()) { String key=keys.next(); if(key.startsWith("_")) remove.add(key); }
                for(String key:remove) group.remove(key);
                result.put(group);
            }
            return result;
        }
        catch(JSONException e) { throw new IllegalStateException(e); }
    }
    /** Read-only local UI details, deliberately separate from legacy serialization. */
    static synchronized JSONObject identityDetails(Context c,long id) throws Exception {
        JSONObject alarm=find(state(c).getJSONArray("alarms"),id);
        if(alarm==null||alarm.optBoolean("_phoneFallback")) throw new IllegalArgumentException("Alarm no longer exists");
        return new JSONObject().put("id",id).put("uuid",alarm.getString("_uuid"))
            .put("revision",alarm.getLong("_revision"))
            .put("origin",alarm.has("_origin")?new JSONObject(alarm.getJSONObject("_origin").toString()):JSONObject.NULL);
    }
    /** Watch caller: hidden phone rows share the device-protected alarm journal,
     * local ID namespace, generation tokens, recovery and registration protocol. */
    static synchronized void syncPhoneFallback(Context c, String node, JSONObject snapshot) throws Exception {
        cleanupPhoneStaged(c);
        migrateLegacyWatchSnoozes(c);
        String epoch=snapshot.getString("epoch"); long revision=snapshot.getLong("revision"), published=snapshot.getLong("updatedAt");
        if(node.isEmpty()||!epoch.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")||revision<0||published<=0)
            throw new IllegalArgumentException("Invalid phone snapshot identity");
        JSONObject s=state(c); JSONArray rows=s.getJSONArray("alarms"), input=snapshot.getJSONArray("alarms");
        if(input.length()>500) throw new IllegalArgumentException("Too many phone alarms");
        boolean same=node.equals(s.optString("_phoneNode"))&&epoch.equals(s.optString("_phoneEpoch"));
        if(!phoneSnapshotAllowed(s,node,epoch,revision,published)) throw new IllegalArgumentException("Stale or retired phone snapshot");
        if(same&&(revision<s.optLong("_phoneRevision",-1)||(revision==s.optLong("_phoneRevision",-1)
                &&published<s.optLong("_phonePublished",0)))) return;
        Set<Long> ids=new HashSet<>(); Set<String> sourceUuids=new HashSet<>(); List<JSONObject> source=new ArrayList<>();
        // Validate the entire input before changing registrations or state.
        for(int i=0;i<input.length();i++) {
            JSONObject row=input.getJSONObject(i); long id=integer(row,"id",0,1,Long.MAX_VALUE);
            if(!ids.add(id)||!(row.opt("enabled") instanceof Boolean)) throw new IllegalArgumentException("Invalid phone alarms");
            JSONObject clean=new JSONObject(row.toString()); clean.put("groupId",JSONObject.NULL);
            JSONObject validated=canonical(clean,null,1,new JSONArray());
            importFixedSchedule(row,validated);
            AlarmIdentity.fallback(validated,row);
            if(validated.has("_uuid")&&!sourceUuids.add(validated.getString("_uuid")))
                throw new IllegalArgumentException("Duplicate phone UUID");
            for(int j=0;j<rows.length();j++) {
                JSONObject prior=rows.getJSONObject(j);
                if(prior.optBoolean("_phoneFallback")&&node.equals(prior.optString("_phoneNode"))&&epoch.equals(prior.optString("_phoneEpoch"))
                        &&id==prior.optLong("_phoneId")&&prior.has("_uuid")&&validated.has("_uuid")
                        &&!prior.getString("_uuid").equals(validated.getString("_uuid")))
                    throw new IllegalArgumentException("Phone alarm identity changed");
            }
            long next=integer(row,"nextTriggerAt",0,0,Long.MAX_VALUE);
            long snooze=integer(row,"snoozedUntil",0,0,Long.MAX_VALUE);
            if(validated.has("_targetAt")&&next>0&&next!=(snooze>0?snooze:validated.getLong("_targetAt")))
                throw new IllegalArgumentException("Inconsistent fixed instant in phone snapshot");
            validated.put("_sourceId",id).put("_sourceNext",next).put("_sourceSnooze",snooze);
            String pendingId=row.optString("occurrenceId","");
            String dismissedId=row.optString("lastDismissedOccurrenceId","");
            if(occurrenceId(pendingId)) validated.put("_sourceOccurrenceId",pendingId);
            if(occurrenceId(dismissedId)) validated.put("_sourceDismissedId",dismissedId);
            if(row.has("snoozeLineage")) {
                JSONArray lineage=row.getJSONArray("snoozeLineage");
                if(lineage.length()>PHONE_SNOOZE_LINEAGE_LIMIT) throw new IllegalArgumentException("Invalid phone snooze lineage");
                Set<String> origins=new HashSet<>();
                for(int j=0;j<lineage.length();j++) {
                    JSONObject transition=lineage.getJSONObject(j);
                    if(integer(transition,"version",0,1,1)!=1||
                            !occurrenceId(transition.optString("occurrenceId"))||
                            !occurrenceId(transition.optString("sessionToken"))||
                            !occurrenceId(transition.optString("nextOccurrenceId"))||
                            transition.optString("occurrenceId").equals(transition.optString("nextOccurrenceId"))||
                            !origins.add(transition.optString("occurrenceId"))||
                            integer(transition,"snoozeAt",0,1,Long.MAX_VALUE)<=0||
                            integer(transition,"snoozeUsed",0,1,Integer.MAX_VALUE)<=0)
                        throw new IllegalArgumentException("Invalid phone snooze lineage");
                    if(transition.has("lastOccurrenceDate")) {
                        if(!(transition.get("lastOccurrenceDate") instanceof String)) throw new IllegalArgumentException("Invalid phone snooze date");
                        AlarmTimes.parseDate(transition.getString("lastOccurrenceDate"));
                    }
                }
                validated.put("_sourceSnoozes",new JSONArray(lineage.toString()));
            }
            source.add(validated);
        }
        // Persist intent and owner before staging; leave the old rows untouched.
        JSONObject previousDesired=s.optJSONObject("_phoneDesired");
        String desiredNode=s.optString("_phoneDesiredNode",s.optString("_phoneNode"));
        if(previousDesired!=null && (!node.equals(desiredNode)||!epoch.equals(previousDesired.optString("epoch"))))
            retirePhoneEpoch(s,desiredNode,previousDesired.optString("epoch"));
        if(!same) retirePhoneEpoch(s,s.optString("_phoneNode"),s.optString("_phoneEpoch"));
        long now=System.currentTimeMillis();
        s.put("_phoneDesired",new JSONObject(snapshot.toString())).put("_phoneDesiredNode",node)
            .put("_phoneRetryAt",now+30_000);
        commit(c,s);
        JSONArray active=snapshot.optJSONArray("active");
        JSONArray activeHistory=s.optJSONArray("_phoneActiveHistory");
        if(activeHistory==null) { activeHistory=new JSONArray(); s.put("_phoneActiveHistory",activeHistory); }
        List<JSONObject> installed=new ArrayList<>(), obsolete=new ArrayList<>();
        List<Long> closedNotifications=new ArrayList<>();
        int registrations=0, fallbackCount=0;
        for(int i=0;i<rows.length();i++) {
            JSONObject r=rows.getJSONObject(i);
            if(r.has("_token")) registrations++;
            if(r.optBoolean("_phoneFallback")) fallbackCount++;
        }
        boolean pending=false;
        try {
            for(int i=rows.length()-1;i>=0;i--) {
                JSONObject old=rows.getJSONObject(i); if(!old.optBoolean("_phoneFallback")) continue;
                boolean present=same&&node.equals(old.optString("_phoneNode"))&&epoch.equals(old.optString("_phoneEpoch"))&&ids.contains(old.optLong("_phoneId"));
                if(!present) {
                    if(protectRemovedPhoneOccurrence(old,now)) {
                        retirePhoneFuture(old,now,obsolete);
                        old.put("_phoneRetired",true); pending=true;
                    }
                    else { rows.remove(i); obsolete.add(old); fallbackCount--; }
                }
            }
            for(JSONObject src:source) {
                long phoneId=src.getLong("_sourceId"); JSONObject old=null;
                for(int i=0;i<rows.length();i++) { JSONObject r=rows.getJSONObject(i);
                    if(r.optBoolean("_phoneFallback")&&node.equals(r.optString("_phoneNode"))&&epoch.equals(r.optString("_phoneEpoch"))&&r.optLong("_phoneId")==phoneId) { old=r; break; }
                }
                if(old!=null) {
                    applyPhoneSnoozeCount(old,active,src.optJSONArray("_sourceSnoozes"));
                    // A watch-local snooze/dismiss wins over a concurrently received
                    // phone transition. Keep the durable desired snapshot pending.
                    JSONArray lineage=src.optJSONArray("_sourceSnoozes");
                    String consumed=old.optString("_phoneConsumedOccurrenceId","");
                    if(lineage!=null&&occurrenceId(consumed)) {
                        String descendant=consumed;
                        for(int j=0;j<lineage.length();j++) {
                            JSONObject item=lineage.getJSONObject(j);
                            if(descendant.equals(item.optString("occurrenceId"))) descendant=item.getString("nextOccurrenceId");
                        }
                        boolean conflict=!descendant.equals(consumed)&&src.optLong("_sourceSnooze")>0
                            &&descendant.equals(src.optString("_sourceOccurrenceId"));
                        if(!descendant.equals(consumed)&&active!=null) for(int j=0;j<active.length();j++) {
                            JSONObject session=active.optJSONObject(j);
                            if(session!=null&&session.optLong("id")==phoneId&&descendant.equals(session.optString("occurrenceId"))) conflict=true;
                        }
                        if(conflict) {
                            boolean confirmed=false; JSONArray requests=s.optJSONArray("_watchSnoozes");
                            JSONObject proof=old.optJSONObject("_phoneSnoozeReceipt");
                            if(proof!=null&&consumed.equals(proof.optString("occurrenceId")))
                                for(int k=0;k<lineage.length();k++)
                                    if(proof.optString("nextOccurrenceId").equals(lineage.getJSONObject(k).optString("nextOccurrenceId"))) confirmed=true;
                            if(requests!=null) for(int j=0;j<requests.length();j++) {
                                JSONObject request=requests.getJSONObject(j), receipt=request.optJSONObject("receipt");
                                if(receipt!=null&&node.equals(request.optString("node"))&&epoch.equals(request.optString("epoch"))
                                    &&phoneId==request.optLong("phoneId")&&consumed.equals(request.optString("occurrenceId"))) {
                                    for(int k=0;k<lineage.length();k++)
                                        if(receipt.optString("nextOccurrenceId").equals(lineage.getJSONObject(k).optString("nextOccurrenceId"))) confirmed=true;
                                }
                            }
                            if(!confirmed) { pending=true; continue; }
                            old.remove("_phoneConsumedOccurrenceId");
                        }
                    }
                    JSONObject replacement;
                    try { replacement=phoneSnoozeReplacement(c,src,old,active,now,registrations,activeHistory,node,epoch); }
                    catch(Exception failure) {
                        // Keep the old working occurrence and desired retry, but
                        // allow the independently accepted mirror snapshot to close.
                        old.put("_error",message(failure)); pending=true; continue;
                    }
                    if(replacement!=null) {
                        if(replacement.has("_active")) throw new IllegalStateException("Invalid fallback replacement");
                        if(replacement.has("_token")) { installed.add(replacement); registrations++; }
                        if(old.has("_active")) closedNotifications.add(old.getLong("id"));
                        rows.put(index(rows,old.getLong("id")),replacement); obsolete.add(old);
                        continue;
                    }
                }
                String dismissed=src.optString("_sourceDismissedId","");
                if(old!=null&&!localPhoneSnooze(old)&&occurrenceId(dismissed)) {
                    JSONObject live=old.optJSONObject("_active");
                    boolean activeMatch=live!=null&&dismissed.equals(live.optString("occurrenceId"));
                    boolean queuedMatch=old.has("_token")&&dismissed.equals(old.optString("_phoneOccurrenceId"));
                    if(activeMatch||queuedMatch) {
                        JSONObject before=new JSONObject(old.toString());
                        if(activeMatch) { old.remove("_active"); closedNotifications.add(old.getLong("id")); }
                        if(queuedMatch) {
                            old.remove("_token"); old.remove("_nextAt"); old.remove("_phoneOccurrenceId");
                            old.remove("_snoozeAt"); old.remove("_snoozeUsed"); old.remove("_phoneFirstAt");
                            old.remove("_phoneActiveExpiresAt");
                            if(old.getJSONArray("days").length()>0&&!old.optBoolean("_phoneRetired")) {
                                if(old.has("_scheduledDate")) old.put("_lastOccurrenceDate",old.getString("_scheduledDate"));
                                try { requireAccess(c); prepare(c,old,now,true); installed.add(new JSONObject(old.toString())); }
                                catch(Exception failure) { old.remove("_token"); old.remove("_nextAt"); old.put("_error",message(failure)).put("_retryAt",now+RETRY_DELAY); pending=true; }
                            } else old.put("enabled",false);
                            obsolete.add(before);
                        } else if(old.getJSONArray("days").length()==0||old.optBoolean("_phoneRetired")) old.put("enabled",false);
                    }
                }
                if(!src.getBoolean("enabled")) {
                    if(old!=null) {
                        if(protectRemovedPhoneOccurrence(old,now)) {
                            retirePhoneFuture(old,now,obsolete);
                            old.put("_phoneRetired",true); pending=true;
                        } else { rows.remove(index(rows,old.getLong("id"))); obsolete.add(old); fallbackCount--; }
                    }
                    continue;
                }
                long target=src.getLong("_sourceNext"), snooze=src.getLong("_sourceSnooze");
                if(target==0&&snooze>0&&snooze>now-RING_TIMEOUT) target=snooze;
                boolean oneShot=src.getJSONArray("days").length()==0;
                String activeToken="", sourceOccurrence=src.optString("_sourceOccurrenceId",""); long activeExpires=0;
                String consumed=old==null?legacyConsumed(rows,node,epoch,phoneId):old.optString("_phoneConsumedOccurrenceId","");
                boolean suppressPending=(occurrenceId(dismissed)&&dismissed.equals(sourceOccurrence))||
                        (occurrenceId(consumed)&&consumed.equals(sourceOccurrence));
                if(suppressPending) {
                    target=0; snooze=0; sourceOccurrence="";
                }
                if(snooze==0&&(!oneShot||target==0)&&active!=null) for(int j=0;j<active.length();j++) {
                    JSONObject session=active.optJSONObject(j);
                    if(session==null||session.optLong("id")!=phoneId) continue;
                    long started=session.optLong("startedAt",0), expires=session.optLong("expiresAt",0);
                    String token=session.optString("token");
                    if(token.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                            &&started>0&&started<=now&&now-started<RING_TIMEOUT&&expires>now
                            &&expires>=started&&expires-started<=RING_TIMEOUT+5_000) {
                        String imported=session.optString("occurrenceId","");
                        if((occurrenceId(dismissed)&&dismissed.equals(imported))||
                                (occurrenceId(consumed)&&consumed.equals(imported))) break;
                        target=started; activeToken=token; activeExpires=expires;
                        sourceOccurrence=occurrenceId(imported)?imported:"";
                    }
                    break;
                }
                if(oneShot&&suppressPending&&activeToken.isEmpty()) continue;
                String signature=src.getInt("hour")+":"+src.getInt("minute")+":"+src.optString("date")+":"+src.getJSONArray("days").toString();
                if(oneShot) signature+=":"+target;
                if(old!=null&&!old.has("_active")&&old.optBoolean("_phoneImportedSnooze")
                        &&old.has("_token")&&snooze>0&&snooze==old.optLong("_snoozeAt")
                        &&sourceOccurrence.equals(old.optString("_phoneOccurrenceId"))
                        &&signature.equals(old.optString("_phoneSignature"))&&!old.has("_error")) {
                    for(String k:new String[]{"label","sound","vibrate","vibrationPattern","snoozeEnabled","snoozeMinutes","snoozeCount"}) old.put(k,src.get(k));
                    continue;
                }
                if(old!=null&&protectPhoneOccurrence(old,now)) {
                    // The protected local occurrence represents this live phone
                    // occurrence too. Tombstone its token before a deferred retry,
                    // or dismissal would immediately replay the same occurrence.
                    JSONObject protectedSession=old.optJSONObject("_active");
                    String protectedId=protectedSession!=null?protectedSession.optString("occurrenceId",""):old.optString("_phoneOccurrenceId","");
                    if(!activeToken.isEmpty()&&occurrenceId(sourceOccurrence)&&sourceOccurrence.equals(protectedId)) {
                        boolean recorded=false;
                        for(int j=0;j<activeHistory.length();j++) {
                            JSONObject entry=activeHistory.optJSONObject(j);
                            if(entry!=null&&node.equals(entry.optString("node"))&&epoch.equals(entry.optString("epoch"))
                                    &&phoneId==entry.optLong("id")&&activeToken.equals(entry.optString("token"))) { recorded=true; break; }
                        }
                        if(!recorded) {
                            if(activeHistory.length()>=4096) throw new IllegalStateException("Phone occurrence history capacity reached");
                            activeHistory.put(new JSONObject().put("node",node).put("epoch",epoch).put("id",phoneId).put("token",activeToken));
                        }
                    }
                    // A later authoritative re-enable must not leave the live
                    // occurrence permanently retired after it is dismissed.
                    old.remove("_phoneRetired"); pending=true;
                    continue;
                }
                // An active phone one-shot may publish nextTriggerAt=0. It does not
                // identify a new occurrence and must not revive a local tombstone.
                if(old!=null&&oneShot&&target==0) continue;
                if(old!=null&&!old.has("_error")&&!activeToken.isEmpty()&&activeToken.equals(old.optString("_phoneActiveToken"))
                        &&(oneShot||(old.optBoolean("enabled")&&old.has("_token")))) continue;
                boolean seenActive=false;
                if(!activeToken.isEmpty()) for(int j=0;j<activeHistory.length();j++) {
                    JSONObject entry=activeHistory.optJSONObject(j);
                    if(entry!=null&&node.equals(entry.optString("node"))&&epoch.equals(entry.optString("epoch"))
                            &&phoneId==entry.optLong("id")&&activeToken.equals(entry.optString("token"))) { seenActive=true; break; }
                }
                if(seenActive) {
                    if(oneShot) continue;
                    // A consumed active token must not replay, but recurrence survives.
                    activeToken=""; activeExpires=0; target=src.getLong("_sourceNext");
                    sourceOccurrence=src.optString("_sourceOccurrenceId","");
                    if(occurrenceId(sourceOccurrence)&&(sourceOccurrence.equals(dismissed)||sourceOccurrence.equals(consumed))) {
                        target=0; snooze=0; sourceOccurrence="";
                    }
                }
                if(old!=null&&signature.equals(old.optString("_phoneSignature"))&&!old.has("_error")
                        &&(oneShot||(!old.optBoolean("_phoneRetired")&&old.optBoolean("enabled")&&old.has("_token")))
                        &&activeToken.isEmpty()&&sourceOccurrence.equals(old.optString("_phoneOccurrenceId",""))
                        &&!(snooze>0&&snooze!=old.optLong("_phoneSourceSnooze",0))) {
                    for(String k:new String[]{"label","sound","vibrate","vibrationPattern","snoozeEnabled","snoozeMinutes","snoozeCount"}) old.put(k,src.get(k));
                    old.put("_phoneSourceSnooze",snooze);
                    continue; // never replay a locally dismissed one-shot
                }
                if(old==null&&(fallbackCount>=350||rows.length()>=500)) { pending=true; continue; }
                long localId=old==null?s.getLong("nextId"):old.getLong("id");
                if(old==null) s.put("nextId",Math.addExact(localId,1));
                JSONObject a=new JSONObject(src.toString()); a.remove("_sourceId"); a.remove("_sourceNext"); a.remove("_sourceSnooze");
                a.remove("_sourceOccurrenceId"); a.remove("_sourceDismissedId"); a.remove("_sourceSnoozes");
                if(occurrenceId(consumed)) a.put("_phoneConsumedOccurrenceId",consumed);
                if(target>0&&occurrenceId(sourceOccurrence)) a.put("_phoneOccurrenceId",sourceOccurrence);
                a.put("id",localId).put("_phoneFallback",true).put("_phoneNode",node).put("_phoneEpoch",epoch)
                    .put("_phoneId",phoneId).put("_phoneSignature",signature).put("_phoneSourceSnooze",snooze).put("_phoneFirstAt",target);
                if(!activeToken.isEmpty()) a.put("_phoneActiveToken",activeToken).put("_phoneActiveExpiresAt",activeExpires);
                try {
                    if(oneShot&&a.isNull("date")) {
                        if(target<=0) throw new IllegalArgumentException("Phone one-shot has no known occurrence time");
                        a.put("_occurrenceDate",java.time.Instant.ofEpochMilli(target).atZone(ZoneId.systemDefault()).toLocalDate().toString());
                    }
                    requireAccess(c);
                    // Bound old plus staged new generations, not just the final rows.
                    if(registrations>=450) throw new IllegalStateException("Phone fallback scheduling capacity reached");
                    if(!activeToken.isEmpty()&&activeHistory.length()>=4096) throw new IllegalStateException("Phone occurrence history capacity reached");
                    if(snooze>0&&snooze>now-RING_TIMEOUT&&(target==0||target==snooze)) {
                        target=snooze; a.put("_snoozeAt",snooze).put("_phoneImportedSnooze",true);
                    }
                    // A first import can itself be a phone snooze/refire. Retain
                    // its committed count and distinguish it from a local snooze.
                    JSONArray sourceLineage=src.optJSONArray("_sourceSnoozes");
                    if(sourceLineage!=null&&occurrenceId(sourceOccurrence)) for(int j=0;j<sourceLineage.length();j++) {
                        JSONObject transition=sourceLineage.getJSONObject(j);
                        long at=transition.getLong("snoozeAt");
                        if(sourceOccurrence.equals(transition.getString("nextOccurrenceId"))&&
                                (snooze==at||(!activeToken.isEmpty()&&at>now-RING_TIMEOUT&&at<=now+60_000))) {
                            a.put("_snoozeAt",at).put("_snoozeUsed",transition.getInt("snoozeUsed"))
                                .put("_phoneImportedSnooze",true);
                            if(transition.has("lastOccurrenceDate")) a.put("_lastOccurrenceDate",transition.getString("lastOccurrenceDate"));
                        }
                    }
                    boolean countKnown=applyPhoneSnoozeCount(a,active,sourceLineage);
                    if(!countKnown&&!a.has("_snoozeUsed")&&(snooze>0||!activeToken.isEmpty())) a.put("_phoneSnoozeCountUnknown",true);
                    if(target>0&&(target>now||now-target<RING_TIMEOUT)) {
                        a.put("_token",UUID.randomUUID().toString()).put("_nextAt",target)
                            .put("_scheduledDate",java.time.Instant.ofEpochMilli(target).atZone(ZoneId.systemDefault()).toLocalDate().toString());
                        stagePhoneTrigger(c,a);
                        install(c,a);
                    } else if(oneShot) throw new IllegalArgumentException("Phone one-shot occurrence is unknown or expired");
                    else prepare(c,a,now,true);
                    installed.add(a); registrations++;
                    if(!activeToken.isEmpty()) activeHistory.put(new JSONObject().put("node",node).put("epoch",epoch).put("id",phoneId).put("token",activeToken));
                } catch(Exception failure) {
                    pending=true;
                    if(old!=null) { old.put("_error",message(failure)); continue; }
                    cancel(c,a); a.remove("_token"); a.remove("_nextAt");
                    if(oneShot&&a.isNull("date")&&!a.has("_occurrenceDate")) a.put("enabled",false);
                    a.put("_error",message(failure));
                    if(!oneShot) a.put("_retryAt",now+RETRY_DELAY);
                }
                if(old==null) { rows.put(a); fallbackCount++; } else { rows.put(index(rows,localId),a); obsolete.add(old); }
            }
            JSONArray acceptedRows=new JSONArray();
            for(JSONObject src:source) {
                JSONObject accepted=publicAlarm(src).put("id",src.getLong("_sourceId"))
                    .put("nextTriggerAt",src.getLong("_sourceNext"))
                    .put("snoozedUntil",src.getLong("_sourceSnooze"))
                    .put("occurrenceId",src.optString("_sourceOccurrenceId"));
                // The accepted snapshot is also used to recreate phone-owned
                // fallbacks after a snooze receipt. Preserve known source identity
                // there; an older peer with no UUID remains explicitly unknown.
                if(src.has("_uuid")) accepted.put("uuid",src.getString("_uuid"));
                acceptedRows.put(accepted);
            }
            s.put("_phoneNode",node).put("_phoneEpoch",epoch).put("_phoneRevision",revision).put("_phonePublished",published)
                .put("_phoneAccepted",new JSONObject().put("alarms",acceptedRows));
            if(pending) s.put("_phoneDesired",new JSONObject(snapshot.toString())).put("_phoneDesiredNode",node).put("_phoneRetryAt",now+RETRY_DELAY);
            else { s.remove("_phoneDesired"); s.remove("_phoneDesiredNode"); s.remove("_phoneRetryAt"); }
            JSONObject stagedState=state(c); JSONArray staged=stagedState.optJSONArray("_phoneStaged");
            if(staged==null) staged=new JSONArray();
            for(JSONObject old:obsolete) if(old.has("_token")) staged.put(new JSONObject().put("id",old.getLong("id")).put("_token",old.getString("_token")));
            if(staged.length()>0) s.put("_phoneStaged",staged);
            s.put("_wearRevision",stagedState.optLong("_wearRevision",0));
            commit(c,s);
        } catch(Exception failure) { for(JSONObject a:installed) cancel(c,a); throw failure; }
        for(JSONObject old:obsolete) cancel(c,old);
        try { cleanupPhoneStaged(c); } catch(Exception failure) { AlarmNotifications.warning(c,message(failure)); }
        for(long id:closedNotifications) {
            try {
                JSONObject current=find(state(c).getJSONArray("alarms"),id);
                if(current==null||!current.has("_active")) c.getSystemService(NotificationManager.class).cancel("alarm:"+id,11);
            } catch(RuntimeException failure) { android.util.Log.w("OpenClock","Could not clear closed fallback notification",failure); }
        }
        refreshService(c);
    }
    // Legacy locally snoozed generations lack an explicit marker, but their
    // persisted snooze count distinguishes them from an original local fire.
    private static boolean applyPhoneSnoozeCount(JSONObject a,JSONArray active,JSONArray lineage) throws Exception {
        if(localPhoneSnooze(a)) return false;
        if(active==null) active=new JSONArray();
        JSONObject live=a.optJSONObject("_active");
        String occurrence=live==null?a.optString("_phoneOccurrenceId"):live.optString("occurrenceId");
        if(!occurrenceId(occurrence)) return false;
        for(int i=0;i<active.length();i++) {
            JSONObject phone=active.getJSONObject(i);
            if(a.optLong("_phoneId")!=phone.optLong("id")||!occurrence.equals(phone.optString("occurrenceId"))||!phone.has("snoozeUsed")) continue;
            int used=(int)integer(phone,"snoozeUsed",0,0,Integer.MAX_VALUE);
            if(live==null) a.put("_snoozeUsed",used); else live.put("snoozeUsed",used);
            if(used>0) a.put("_phoneImportedSnooze",true);
            a.remove("_phoneSnoozeCountUnknown"); return true;
        }
        if(lineage!=null) for(int i=0;i<lineage.length();i++) {
            JSONObject transition=lineage.getJSONObject(i);
            if(!occurrence.equals(transition.optString("nextOccurrenceId"))) continue;
            int used=transition.getInt("snoozeUsed");
            if(live==null) a.put("_snoozeUsed",used); else live.put("snoozeUsed",used);
            if(used>0) a.put("_phoneImportedSnooze",true);
            a.remove("_phoneSnoozeCountUnknown"); return true;
        }
        return false;
    }
    private static boolean localPhoneSnooze(JSONObject old) {
        JSONObject live=old.optJSONObject("_active");
        return old.optBoolean("_phoneLocalSnooze")||(!old.optBoolean("_phoneImportedSnooze")&&
            (old.has("_snoozeAt")||(live!=null&&live.optInt("snoozeUsed",0)>0)));
    }
    /** A transition only overrides protection when the exact original generation
     * is still active/due and its chain ends at an identifiable current phone
     * snooze, active refire, or explicit dismissal. Stage first; the caller
     * commits the row replacement and journals the obsolete token together. */
    private static JSONObject phoneSnoozeReplacement(Context c,JSONObject src,JSONObject old,JSONArray active,
            long now,int registrations,JSONArray history,String node,String epoch) throws Exception {
        JSONArray lineage=src.optJSONArray("_sourceSnoozes");
        if(lineage==null||localPhoneSnooze(old)) return null;
        JSONObject live=old.optJSONObject("_active");
        String origin=live==null?old.optString("_phoneOccurrenceId",""):live.optString("occurrenceId","");
        if(!occurrenceId(origin)||origin.equals(old.optString("_phoneConsumedOccurrenceId"))) return null;
        if(live==null) {
            long due=old.optLong("_nextAt",0);
            if(!old.has("_token")||due<=0||due>now||now-due>=RING_TIMEOUT) return null;
        } else {
            // A distinct queued linked generation must not be retired with the live one.
            String queued=old.optString("_phoneOccurrenceId","");
            if(old.has("_token")&&occurrenceId(queued)&&!origin.equals(queued)) return null;
        }
        JSONObject last=null; String terminal=origin;
        for(int i=0;i<lineage.length();i++) {
            JSONObject item=lineage.getJSONObject(i);
            if(terminal.equals(item.getString("occurrenceId"))) {
                terminal=item.getString("nextOccurrenceId"); last=item;
            }
        }
        if(last==null) return null;
        long snoozeAt=last.getLong("snoozeAt"), phoneId=src.getLong("_sourceId");
        boolean pending=src.getBoolean("enabled")&&terminal.equals(src.optString("_sourceOccurrenceId"))
            &&src.optLong("_sourceSnooze")==snoozeAt
            &&(src.optLong("_sourceNext")==0||src.optLong("_sourceNext")==snoozeAt);
        JSONObject refire=null; boolean unrelatedActive=false;
        if(active!=null) for(int i=0;i<active.length();i++) {
            JSONObject item=active.optJSONObject(i);
            if(item==null||item.optLong("id")!=phoneId) continue;
            if(refire!=null||unrelatedActive) return null;
            if(terminal.equals(item.optString("occurrenceId"))&&occurrenceId(item.optString("token"))
                    &&item.optLong("startedAt")>0&&item.optLong("startedAt")<=now+60_000
                    &&item.optLong("expiresAt")>now&&item.optLong("expiresAt")>=item.optLong("startedAt")
                    &&item.optLong("expiresAt")-item.optLong("startedAt")<=RING_TIMEOUT+5_000) refire=item;
            else unrelatedActive=true;
        }
        boolean dismissed=terminal.equals(src.optString("_sourceDismissedId"));
        if(unrelatedActive||(!pending&&refire==null&&!dismissed)||
                (pending&&refire!=null)||terminal.equals(old.optString("_phoneConsumedOccurrenceId"))) return null;
        if((pending||refire!=null)&&(snoozeAt<=now-RING_TIMEOUT)) return null;

        JSONObject a=new JSONObject(src.toString());
        for(String key:new String[]{"_sourceId","_sourceNext","_sourceSnooze","_sourceOccurrenceId","_sourceDismissedId","_sourceSnoozes"}) a.remove(key);
        long target=(pending||refire!=null)?snoozeAt:src.optLong("_sourceNext",0);
        boolean oneShot=src.getJSONArray("days").length()==0;
        if(dismissed&&src.getBoolean("enabled")&&oneShot&&target<=0) return null;
        String signature=src.getInt("hour")+":"+src.getInt("minute")+":"+src.optString("date")+":"+src.getJSONArray("days").toString();
        if(oneShot) signature+=":"+target;
        a.put("id",old.getLong("id")).put("_phoneFallback",true).put("_phoneNode",node).put("_phoneEpoch",epoch)
            .put("_phoneId",phoneId).put("_phoneSignature",signature).put("_phoneFirstAt",target)
            .put("_phoneSourceSnooze",pending||refire!=null?snoozeAt:0);
        if(occurrenceId(old.optString("_phoneConsumedOccurrenceId")))
            a.put("_phoneConsumedOccurrenceId",old.getString("_phoneConsumedOccurrenceId"));
        if(old.has("_occurrenceDate")) a.put("_occurrenceDate",old.getString("_occurrenceDate"));
        if(old.has("_lastOccurrenceDate")) a.put("_lastOccurrenceDate",old.getString("_lastOccurrenceDate"));
        else if(live==null&&!oneShot&&old.has("_scheduledDate")) a.put("_lastOccurrenceDate",old.getString("_scheduledDate"));
        else if(last.has("lastOccurrenceDate")) a.put("_lastOccurrenceDate",last.getString("lastOccurrenceDate"));
        if(old.has("_scheduledDate")) a.put("_scheduledDate",old.getString("_scheduledDate"));
        if(pending||refire!=null) {
            a.put("_phoneOccurrenceId",terminal).put("_snoozeAt",snoozeAt)
                .put("_snoozeUsed",last.getInt("snoozeUsed")).put("_phoneImportedSnooze",true);
        } else if(occurrenceId(src.optString("_sourceOccurrenceId"))&&target>0)
            a.put("_phoneOccurrenceId",src.getString("_sourceOccurrenceId"));
        if(refire!=null) {
            String token=refire.getString("token");
            for(int i=0;i<history.length();i++) {
                JSONObject entry=history.optJSONObject(i);
                if(entry!=null&&node.equals(entry.optString("node"))&&epoch.equals(entry.optString("epoch"))
                        &&phoneId==entry.optLong("id")&&token.equals(entry.optString("token"))) return null;
            }
            if(history.length()>=4096) throw new IllegalStateException("Phone occurrence history capacity reached");
            a.put("_phoneActiveToken",token).put("_phoneActiveExpiresAt",refire.getLong("expiresAt"));
        }
        if(a.getBoolean("enabled")) {
            requireAccess(c);
            if(registrations>=450) throw new IllegalStateException("Phone fallback scheduling capacity reached");
            try {
                if(target>0&&(target>now||now-target<RING_TIMEOUT)) {
                    if(oneShot&&a.isNull("date")&&!a.has("_occurrenceDate"))
                        a.put("_occurrenceDate",java.time.Instant.ofEpochMilli(target).atZone(ZoneId.systemDefault()).toLocalDate().toString());
                    a.put("_token",UUID.randomUUID().toString()).put("_nextAt",target);
                    stagePhoneTrigger(c,a); install(c,a);
                } else if(oneShot) throw new IllegalArgumentException("Phone one-shot occurrence is unknown or expired");
                else prepare(c,a,now,true);
            } catch(Exception failure) { cancel(c,a); throw failure; }
            if(refire!=null) history.put(new JSONObject().put("node",node).put("epoch",epoch).put("id",phoneId).put("token",refire.getString("token")));
        }
        return a;
    }
    // Every in-flight PendingIntent is journaled before registration. The same
    // journal also retains obsolete generations until their cancellation, so a
    // killed process cannot leak an unbounded number of platform registrations.
    private static void stagePhoneTrigger(Context c,JSONObject a) throws Exception {
        JSONObject s=state(c); JSONArray staged=s.optJSONArray("_phoneStaged");
        if(staged==null) { staged=new JSONArray(); s.put("_phoneStaged",staged); }
        staged.put(new JSONObject().put("id",a.getLong("id")).put("_token",a.getString("_token")));
        commit(c,s);
    }
    private static void cleanupPhoneStaged(Context c) throws Exception {
        JSONObject s=state(c); JSONArray staged=s.optJSONArray("_phoneStaged");
        if(staged==null) return;
        JSONArray rows=s.getJSONArray("alarms");
        for(int i=0;i<staged.length();i++) {
            JSONObject item=staged.getJSONObject(i), current=find(rows,item.getLong("id"));
            if(current==null||!item.getString("_token").equals(current.optString("_token"))) cancel(c,item);
        }
        s.remove("_phoneStaged"); commit(c,s);
    }
    private static boolean phoneSnapshotAllowed(JSONObject s,String node,String epoch,long revision,long published) {
        JSONArray retired=s.optJSONArray("_phoneRetiredEpochs");
        if(retired!=null) for(int i=0;i<retired.length();i++) {
            JSONObject r=retired.optJSONObject(i);
            if(r!=null&&node.equals(r.optString("node"))&&epoch.equals(r.optString("epoch"))) return false;
        }
        JSONObject desired=s.optJSONObject("_phoneDesired");
        if(desired!=null&&node.equals(s.optString("_phoneDesiredNode",s.optString("_phoneNode")))
                &&epoch.equals(desired.optString("epoch"))
                &&(revision<desired.optLong("revision",-1)||(revision==desired.optLong("revision",-1)
                &&published<desired.optLong("updatedAt",0)))) return false;
        return !node.equals(s.optString("_phoneNode"))||!epoch.equals(s.optString("_phoneEpoch"))
                ||(revision>=s.optLong("_phoneRevision",-1)&&(revision!=s.optLong("_phoneRevision",-1)||published>=s.optLong("_phonePublished",0)));
    }
    private static void retirePhoneEpoch(JSONObject s,String node,String epoch) throws JSONException {
        if(node.isEmpty()||epoch.isEmpty()) return;
        JSONArray retired=s.optJSONArray("_phoneRetiredEpochs");
        if(retired==null) { retired=new JSONArray(); s.put("_phoneRetiredEpochs",retired); }
        for(int i=0;i<retired.length();i++) {
            JSONObject item=retired.optJSONObject(i);
            if(item!=null&&node.equals(item.optString("node"))&&epoch.equals(item.optString("epoch"))) return;
        }
        if(retired.length()>=4096) throw new IllegalStateException("Phone epoch history capacity reached");
        retired.put(new JSONObject().put("node",node).put("epoch",epoch));
    }
    static synchronized boolean phoneSnapshotAllowed(Context c,String node,JSONObject snapshot) {
        try { return phoneSnapshotAllowed(state(c),node,snapshot.getString("epoch"),snapshot.getLong("revision"),snapshot.getLong("updatedAt")); }
        catch(Exception e) { return false; }
    }
    static synchronized boolean phoneSnapshotAccepted(Context c,String node,JSONObject snapshot) {
        try {
            JSONObject s=state(c);
            return node.equals(s.optString("_phoneNode"))&&snapshot.getString("epoch").equals(s.optString("_phoneEpoch"))
                    &&snapshot.getLong("revision")==s.optLong("_phoneRevision",-1)&&snapshot.getLong("updatedAt")==s.optLong("_phonePublished",0);
        } catch(Exception e) { return false; }
    }
    private static void retryPhoneDesired(Context c) throws Exception {
        JSONObject s=state(c), desired=s.optJSONObject("_phoneDesired");
        if(desired!=null) {
            syncPhoneFallback(c,s.optString("_phoneDesiredNode",s.optString("_phoneNode")),desired);
            if(phoneFallbackProblem(c)==null) AlarmNotifications.clearPhoneFallbackWarning(c,true);
        }
    }
    private static void retirePhoneFuture(JSONObject a,long now,List<JSONObject> obsolete) throws Exception {
        if(!a.has("_token")||a.optLong("_nextAt")<=now||(localPhoneSnooze(a)&&a.has("_snoozeAt"))) return;
        obsolete.add(new JSONObject(a.toString()));
        for(String key:new String[]{"_token","_nextAt","_snoozeAt","_snoozeUsed","_phoneFirstAt","_phoneOccurrenceId","_phoneActiveExpiresAt"}) a.remove(key);
    }
    private static boolean protectRemovedPhoneOccurrence(JSONObject a,long now) {
        long due=a.optLong("_nextAt",0);
        return a.has("_active")||localPhoneSnooze(a)||(due>0&&due<=now&&now-due<RING_TIMEOUT);
    }
    private static boolean protectPhoneOccurrence(JSONObject a,long now) {
        long due=a.optLong("_nextAt",0);
        return a.has("_active")||a.has("_snoozeAt")||(due>0&&due<=now&&now-due<RING_TIMEOUT);
    }
    static synchronized String phoneFallbackProblem(Context c) {
        try {
            String access=accessProblem(c); if(access!=null) return access;
            return phoneFallbackProblem(state(c));
        } catch(Exception e) { return "Phone fallback state unavailable"; }
    }
    private static String phoneFallbackProblem(JSONObject state) throws JSONException {
        JSONArray rows=state.getJSONArray("alarms");
        for(int i=0;i<rows.length();i++) { JSONObject a=rows.getJSONObject(i);
            if(a.optBoolean("_phoneFallback")&&a.has("_error")) return a.optString("_error");
        }
        if(state.optJSONArray("_phoneStaged")!=null&&state.getJSONArray("_phoneStaged").length()>0) return "Phone fallback token cleanup pending";
        return state.has("_phoneDesired")?"Phone fallback changes pending; retry scheduled":null;
    }
    // A snapshot and its revision must come from the same synchronized store generation.
    static synchronized JSONObject wearSnapshot(Context c) throws Exception {
        migrateLegacyWatchSnoozes(c);
        JSONObject s=state(c); JSONArray published=alarms(c);
        long now=System.currentTimeMillis();
        JSONArray ringing=wearRows(c,s.getJSONArray("alarms"),published,now);
        return new JSONObject().put("snoozeProtocol",2).put("revision",s.optLong("_wearRevision",0))
            .put("updatedAt",now).put("alarms",published).put("groups",groups(c)).put("active",ringing)
            .put("phoneFallbacks",phoneFallbackAlarms(c)).put("watchSnoozeRequests",watchSnoozeRequests(c));
    }
    // Adds published occurrence/lineage fields and returns public active sessions.
    private static JSONArray wearRows(Context c,JSONArray rows,JSONArray published,long now) throws Exception {
        JSONArray ringing=new JSONArray();
        for(int i=0;i<published.length();i++) {
            JSONObject row=published.getJSONObject(i), stored=find(rows,row.getLong("id"));
            row.put("uuid",stored.getString("_uuid")).put("revision",stored.getLong("_revision"));
            String pending=stored.optString("_token","");
            String dismissed=stored.optString("_lastDismissedOccurrenceId","");
            if(occurrenceId(pending)) row.put("occurrenceId",pending);
            if(occurrenceId(dismissed)) row.put("lastDismissedOccurrenceId",dismissed);
            JSONArray lineage=stored.optJSONArray("_wearSnoozeLineage");
            if(lineage!=null) row.put("snoozeLineage",new JSONArray(lineage.toString()));
        }
        for(int i=0;i<rows.length();i++) {
            JSONObject alarm=rows.getJSONObject(i), session=alarm.optJSONObject("_active");
            if(alarm.optBoolean("_phoneFallback")) continue;
            if(session!=null&&validSession(c,session,now)) {
                JSONObject item=new JSONObject()
                    .put("id",alarm.getLong("id")).put("token",session.getString("token"))
                    .put("startedAt",session.getLong("startedAt"))
                    .put("expiresAt",now+remainingSessionMillis(session))
                    .put("hour",alarm.getInt("hour")).put("minute",alarm.getInt("minute"))
                    .put("label",alarm.optString("label","")).put("sound",requestsSound(alarm))
                    .put("vibrate",alarm.optBoolean("vibrate")).put("canSnooze",canSnooze(alarm));
                for(String k:new String[]{"snoozeEnabled","snoozeMinutes","snoozeCount","vibrationPattern"})
                    if(alarm.has(k)) item.put(k,alarm.get(k));
                if(alarm.has("_targetAt")) item.put("targetAt",alarm.getLong("_targetAt"));
                item.put("snoozeUsed",session.optInt("snoozeUsed",0));
                String occurrence=session.optString("occurrenceId","");
                if(occurrenceId(occurrence)) item.put("occurrenceId",occurrence);
                ringing.put(item);
            }
        }
        return ringing;
    }
    /** One detached watch UI generation. Call while holding AlarmStore.class. */
    static final class WatchUiSnapshot {
        JSONArray alarms, active, fallback, snoozes, selectionAlarms, selectionActive;
        String accessProblem, fallbackProblem, phoneNode, phoneEpoch;
        long phoneRevision, phonePublished;
        boolean accepted(JSONObject snapshot) {
            try {
                return !phoneNode.isEmpty() && phoneEpoch.equals(snapshot.getString("epoch"))
                    && phoneRevision==snapshot.getLong("revision") && phonePublished==snapshot.getLong("updatedAt");
            } catch(Exception e) { return false; }
        }
    }
    static WatchUiSnapshot watchUiSnapshot(Context c) throws Exception {
        if(!Thread.holdsLock(AlarmStore.class)) throw new IllegalStateException("AlarmStore lock required");
        JSONObject s=migrateLegacyWatchSnoozes(c);
        JSONArray rows=s.getJSONArray("alarms");
        // wearSnapshot also requires groups to be readable even though selection does not use them.
        s.getJSONArray("groups");
        WatchUiSnapshot out=new WatchUiSnapshot();
        out.phoneNode=s.optString("_phoneNode"); out.phoneEpoch=s.optString("_phoneEpoch");
        out.phoneRevision=s.optLong("_phoneRevision",-1); out.phonePublished=s.optLong("_phonePublished",0);
        out.accessProblem=accessProblem(c);
        out.alarms=publicAlarms(rows,out.accessProblem);
        long now=System.currentTimeMillis();
        out.active=activeRows(c,rows,now);
        out.fallback=phoneFallbackAlarms(rows);
        JSONArray snoozes=s.optJSONArray("_watchSnoozes");
        out.snoozes=snoozes==null?new JSONArray():new JSONArray(snoozes.toString());
        out.selectionAlarms=new JSONArray(out.alarms.toString());
        out.selectionActive=wearRows(c,rows,out.selectionAlarms,now);
        out.fallbackProblem=out.accessProblem!=null?out.accessProblem:phoneFallbackProblem(s);
        return out;
    }
    static synchronized void wearSetEnabled(Context c,long revision,long id,boolean enabled,long expiresAt) throws Exception {
        if(System.currentTimeMillis()>expiresAt) throw new IllegalArgumentException("Request expired; refresh on watch");
        JSONObject s=state(c);
        if(s.optLong("_wearRevision",0)!=revision) throw new IllegalArgumentException("Phone changed; refresh on watch");
        JSONObject a=find(s.getJSONArray("alarms"),id);
        if(a==null) throw new IllegalArgumentException("Alarm no longer exists; refresh on watch");
        if(a.optBoolean("enabled")!=enabled) saveAlarm(c,new JSONObject().put("id",id).put("enabled",enabled));
    }
    static synchronized JSONObject wearSnoozeReceipt(Context c,String node,JSONObject request) throws Exception {
        SnoozeProtocol.validate(request);
        JSONArray receipts=state(c).optJSONArray("_wearSnoozes");
        if(receipts!=null) for(int i=0;i<receipts.length();i++) {
            JSONObject r=receipts.getJSONObject(i);
            if(node.equals(r.optString("node"))&&request.getString("requestId").equals(r.optString("requestId"))) {
                if(!SnoozeProtocol.same(request,r)) throw new IllegalArgumentException("Request ID reused");
                return new JSONObject(r.toString());
            }
        }
        return null;
    }
    static final class WearSnoozeRejectedException extends IllegalArgumentException {
        WearSnoozeRejectedException(String reason) { super(reason); }
    }
    /** Reclaim expired admissions, never an in-flight write. Persist the replay floor
     * with the next mutation so wall-clock rollback cannot re-admit forgotten writes. */
    private static void compactWearSnoozes(JSONObject s,long now) throws Exception {
        JSONArray receipts=s.optJSONArray("_wearSnoozes"); if(receipts==null) return;
        long floor=s.optLong("_wearSnoozeClosedThrough",0);
        for(int i=receipts.length()-1;i>=0;i--) {
            long issued=receipts.getJSONObject(i).optLong("issuedAt",Long.MAX_VALUE);
            if(issued>0&&issued<=now-SnoozeProtocol.LOOKUP_RETENTION) {
                floor=Math.max(floor,issued); receipts.remove(i);
            }
        }
        while(receipts.length()>=SnoozeProtocol.CAPACITY) {
            int oldest=-1; long issued=Long.MAX_VALUE;
            for(int i=0;i<receipts.length();i++) {
                long candidate=receipts.getJSONObject(i).optLong("issuedAt",Long.MAX_VALUE);
                if(candidate>0&&candidate<=now-SnoozeProtocol.WINDOW&&candidate<issued) { oldest=i; issued=candidate; }
            }
            if(oldest<0) break; // Real concurrent/uncertain capacity still fails closed.
            floor=Math.max(floor,issued); receipts.remove(oldest);
        }
        if(floor>0) s.put("_wearSnoozeClosedThrough",floor);
    }
    static synchronized JSONObject wearSnooze(Context c,String node,JSONObject request) throws Exception {
        JSONObject prior=wearSnoozeReceipt(c,node,request); if(prior!=null) return prior;
        long now=System.currentTimeMillis(), issued=request.getLong("issuedAt");
        if(issued>now+5_000||now>=issued+SnoozeProtocol.WINDOW) throw new WearSnoozeRejectedException("Request expired");
        JSONObject s=state(c); compactWearSnoozes(s,now);
        if(issued<=s.optLong("_wearSnoozeClosedThrough",0)) throw new WearSnoozeRejectedException("Request retired");
        JSONArray receipts=s.optJSONArray("_wearSnoozes");
        if(receipts!=null&&receipts.length()>=SnoozeProtocol.CAPACITY) throw new WearReceiptCapacityException();
        JSONObject a=active(c,request.getLong("id"),request.getString("token"));
        if(a==null||!request.getString("occurrenceId").equals(a.getJSONObject("_active").optString("occurrenceId")))
            throw new WearSnoozeRejectedException("Exact phone session unavailable");
        if(!canSnooze(a)) throw new WearSnoozeRejectedException("Snooze limit reached");
        JSONObject receipt=new JSONObject(request.toString()).put("node",node);
        finish(c,request.getLong("id"),request.getString("token"),true,request.getInt("minutes"),true,receipt);
        return wearSnoozeReceipt(c,node,request);
    }
    static synchronized void wearFinish(Context c,long id,String token,boolean snooze,long expiresAt) throws Exception {
        if(System.currentTimeMillis()>expiresAt||token==null)
            throw new IllegalArgumentException("Alarm occurrence expired; refresh on watch");
        JSONObject a=find(state(c).getJSONArray("alarms"),id);
        // An acknowledgement may be lost after the atomic finish commit. A retry
        // must never finish or cancel the notification for a replacement session.
        if(!snooze&&a!=null&&token.equals(a.optString("_lastDismissedSessionToken"))) return;
        if(active(c,id,token)==null)
            throw new IllegalArgumentException("Alarm occurrence expired; refresh on watch");
        finish(c,id,token,snooze,null,true);
        try { c.getSystemService(NotificationManager.class).cancel("alarm:"+id,11); }
        finally { refreshService(c); }
    }
    private static long integer(JSONObject a,String key,long def,long min,long max) throws Exception {
        if(!a.has(key)) return def;
        Object v=a.get(key);
        if(!(v instanceof Number)) throw new IllegalArgumentException(key+" must be an integer");
        long n;
        try { n=new java.math.BigDecimal(v.toString()).longValueExact(); }
        catch(ArithmeticException|NumberFormatException e) { throw new IllegalArgumentException(key+" must be an integer"); }
        if(n<min||n>max) throw new IllegalArgumentException(key+" is out of range");
        return n;
    }
    private static boolean bool(JSONObject a,String key,boolean def) throws Exception {
        if(!a.has(key)) return def;
        if(!(a.get(key) instanceof Boolean)) throw new IllegalArgumentException(key+" must be boolean");
        return a.getBoolean(key);
    }
    private static String text(JSONObject a,String key,String def,int max) throws Exception {
        if(!a.has(key)) return def;
        if(!(a.get(key) instanceof String)) throw new IllegalArgumentException(key+" must be text");
        String s=a.getString(key).trim(); if(s.length()>max) throw new IllegalArgumentException(key+" is too long");
        return s;
    }
    private static JSONObject canonical(JSONObject input, JSONObject old, long id, JSONArray groups) throws Exception {
        JSONObject x = old==null ? new JSONObject() : publicAlarm(old);
        Iterator<String> keys=input.keys(); while(keys.hasNext()) { String k=keys.next(); if(!k.startsWith("_")) x.put(k,input.get(k)); }
        JSONObject a=new JSONObject(); a.put("id",id);
        if(!x.has("hour")||!x.has("minute")) throw new IllegalArgumentException("hour and minute are required");
        a.put("hour",integer(x,"hour",0,0,23)); a.put("minute",integer(x,"minute",0,0,59));
        a.put("label",text(x,"label","",200));
        for(String key:new String[]{"enabled","sound","vibrate","snoozeEnabled"})
            a.put(key,bool(x,key,!"sound".equals(key)));
        a.put("snoozeMinutes",integer(x,"snoozeMinutes",5,1,1440));
        a.put("snoozeCount",integer(x,"snoozeCount",3,0,1000));
        String date=null;
        if(x.has("date")&&!x.isNull("date")) { date=text(x,"date",null,10); AlarmTimes.parseDate(date); }
        a.put("date",date==null?JSONObject.NULL:date);
        Set<Integer> days=new TreeSet<>();
        if(x.has("days")) {
            if(!(x.get("days") instanceof JSONArray)) throw new IllegalArgumentException("days must be an array");
            JSONArray ds=x.getJSONArray("days"); if(ds.length()>7) throw new IllegalArgumentException("At most seven weekdays");
            for(int i=0;i<ds.length();i++) { JSONObject v=new JSONObject().put("day",ds.get(i)); days.add((int)integer(v,"day",0,1,7)); }
        }
        if(date!=null&&!days.isEmpty()) throw new IllegalArgumentException("A specific date cannot repeat by weekday");
        JSONArray ds=new JSONArray(); for(int day:days) ds.put(day); a.put("days",ds);
        Object group=JSONObject.NULL;
        if(x.has("groupId")&&!x.isNull("groupId")) {
            long g=integer(x,"groupId",0,1,Long.MAX_VALUE);
            if(find(groups,g)==null) throw new IllegalArgumentException("Group does not exist");
            group=g;
        }
        a.put("groupId",group);
        String pattern=text(x,"vibrationPattern","basic",16);
        if(!Arrays.asList("basic","pulse","heartbeat").contains(pattern)) throw new IllegalArgumentException("Unknown vibrationPattern");
        a.put("vibrationPattern",pattern);
        // Never accept private input, but preserve EVERY persisted runtime field on edits.
        if(old!=null) { Iterator<String> runtime=old.keys(); while(runtime.hasNext()) {
            String key=runtime.next(); if(key.startsWith("_")) a.put(key,old.get(key));
        }}
        return a;
    }
    /** The compatibility projection is constant UTC; the scheduler never reads it for fixed alarms. */
    static void validateFixedSchedule(JSONObject row) throws JSONException {
        if(!row.has("_targetAt")) return;
        Object value=row.get("_targetAt");
        if(!(value instanceof Integer||value instanceof Long)) throw new IllegalArgumentException("Invalid fixed instant");
        long at=((Number)value).longValue();
        if(at<=0||at>AlarmTimes.MAX_TARGET_AT) throw new IllegalArgumentException("Invalid fixed instant");
        java.time.ZonedDateTime utc=AlarmTimes.utc(at);
        if(utc.getHour()!=row.getInt("hour")||utc.getMinute()!=row.getInt("minute")
                ||!utc.toLocalDate().toString().equals(row.getString("date"))||row.getJSONArray("days").length()!=0)
            throw new IllegalArgumentException("Invalid fixed instant projection");
        if(!row.optBoolean("_phoneFallback")&&row.has("_token")
                &&row.getLong("_nextAt")!=row.optLong("_snoozeAt",at))
            throw new IllegalArgumentException("Invalid fixed instant generation");
    }
    private static void importFixedSchedule(JSONObject source,JSONObject row) throws JSONException {
        if(source.has("targetAt")) {
            row.put("_targetAt",source.get("targetAt"));
            validateFixedSchedule(row);
        }
    }
    public static synchronized JSONObject saveAlarm(Context c, JSONObject input) throws Exception {
        return saveAlarmInternal(c,input,null,null,0,0);
    }
    /** Only the opted-in Binder create calls this typed entry point; no private fields are mutable by JSON patch. */
    static synchronized void saveAbsoluteAlarm(Context c,JSONObject options,long targetAt) throws Exception {
        if(targetAt<=0||targetAt>AlarmTimes.MAX_TARGET_AT||options.has("id")) throw new IllegalArgumentException("Invalid fixed instant");
        java.time.ZonedDateTime utc=AlarmTimes.utc(targetAt);
        JSONObject input=new JSONObject(options.toString()).put("hour",utc.getHour()).put("minute",utc.getMinute())
            .put("date",utc.toLocalDate().toString()).put("days",new JSONArray()).put("enabled",true);
        saveAlarmInternal(c,input,null,null,0,0,null,-1,targetAt);
    }
    /** Create a one-shot occurrence due immediately, using the normal platform alarm path. */
    static synchronized JSONObject triggerNow(Context c, JSONObject input) throws Exception {
        JSONObject s=state(c); JSONArray as=s.getJSONArray("alarms");
        if(as.length()>=500) throw new IllegalArgumentException("Alarm limit reached");
        int enabled=0;
        for(int i=0;i<as.length();i++) if(as.getJSONObject(i).optBoolean("enabled")) enabled++;
        if(enabled>=450) throw new IllegalArgumentException("At most 450 enabled alarms (scheduling recovery headroom)");
        long id=s.getLong("nextId"), now=System.currentTimeMillis();
        JSONObject a=canonical(input,null,id,s.getJSONArray("groups"));
        requireAccess(c);
        // The minute fields are for display only: the exact generation is due now,
        // not at the next occurrence of that minute (which could be tomorrow).
        a.put("_immediate",true).put("_token",UUID.randomUUID().toString()).put("_nextAt",now+1000)
            .put("_scheduledDate",java.time.Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().toString());
        install(c,a);
        try {
            as.put(a); s.put("nextId",Math.addExact(id,1));
            commit(c,s);
        } catch(Exception e) { cancel(c,a); throw e; }
        refreshService(c);
        return publicAlarm(a);
    }
    // The receipt and alarm share one AtomicFile commit. Receipts are never evicted:
    // forgetting an ID would make replay unsafe, including after clock changes.
    static synchronized JSONObject wearCreate(Context c, JSONObject input, String node, String requestId, long expiresAt, long deadlineElapsed) throws Exception {
        JSONObject receipt=wearCreateReceipt(c,node,requestId);
        if(receipt!=null) return receipt;
        if(System.currentTimeMillis()>expiresAt) throw new IllegalArgumentException("Request expired");
        return saveAlarmInternal(c,input,node,requestId,expiresAt,deadlineElapsed);
    }
    static synchronized JSONObject wearCreateReceipt(Context c,String node,String requestId) throws Exception {
        JSONArray receipts=state(c).optJSONArray("_wearCreates");
        if(receipts!=null) for(int i=0;i<receipts.length();i++) {
            JSONObject r=receipts.getJSONObject(i);
            if(node.equals(r.optString("node"))&&requestId.equals(r.optString("requestId"))) return new JSONObject(r.toString());
        }
        return null;
    }
    static final class WearReceiptCapacityException extends IllegalStateException {
        WearReceiptCapacityException() { super("Wear receipt capacity reached"); }
    }
    private static JSONObject saveAlarmInternal(Context c, JSONObject input, String node, String requestId, long expiresAt,long deadlineElapsed) throws Exception {
        return saveAlarmInternal(c,input,node,requestId,expiresAt,deadlineElapsed,null,-1,0);
    }
    private static JSONObject saveAlarmInternal(Context c, JSONObject input, String node, String requestId, long expiresAt,long deadlineElapsed,String epoch,long expectedRevision,long targetAt) throws Exception {
        JSONObject s=state(c); JSONArray as=s.getJSONArray("alarms");
        boolean mutation=epoch!=null;
        if(mutation&&s.optLong("_wearRevision",0)!=expectedRevision) throw new IllegalArgumentException("Phone changed");
        JSONArray receipts=null;
        if(requestId!=null) {
            String key=mutation?"_wearMutations":"_wearCreates";
            receipts=s.optJSONArray(key);
            if(receipts==null) { receipts=new JSONArray(); s.put(key,receipts); }
            if(receipts.length()>=4096) {
                if(mutation) throw new WearReceiptCapacityException();
                throw new IllegalStateException("Wear receipt limit reached");
            }
        }
        boolean edit=input.has("id"); long id=edit?integer(input,"id",0,1,Long.MAX_VALUE):s.getLong("nextId");
        long followingId=edit?0:Math.addExact(id,1);
        JSONObject old=find(as,id); if(edit&&old==null) throw new IllegalArgumentException("Alarm does not exist");
        if(!edit&&as.length()>=500) throw new IllegalArgumentException("Alarm limit reached");
        JSONObject a=canonical(input,old,id,s.getJSONArray("groups"));
        boolean changed=old==null;
        if(old!=null) {
            for(String key:new String[]{"hour","minute","date","days"})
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
            if(old!=null&&occurrenceId(old.optString("_lastDismissedOccurrenceId","")))
                a.put("_lastDismissedOccurrenceId",old.getString("_lastDismissedOccurrenceId"));
            if(old!=null&&occurrenceId(old.optString("_lastDismissedSessionToken","")))
                a.put("_lastDismissedSessionToken",old.getString("_lastDismissedSessionToken"));
            if(old!=null&&old.optJSONArray("_wearSnoozeLineage")!=null)
                a.put("_wearSnoozeLineage",new JSONArray(old.getJSONArray("_wearSnoozeLineage").toString()));
            if(a.getBoolean("enabled")) {
                int enabled=0; for(int i=0;i<as.length();i++) if(as.getJSONObject(i).optBoolean("enabled")&&as.getJSONObject(i).optLong("id")!=id) enabled++;
                if(enabled>=450) throw new IllegalArgumentException("At most 450 enabled alarms (scheduling recovery headroom)");
                requireAccess(c);
                long now=System.currentTimeMillis();
                AlarmV2.checkAbsoluteTarget(now);
                prepare(c,a,now);
            }
        }
        if(edit) as.put(index(as,id),a); else { as.put(a); s.put("nextId",followingId); }
        JSONObject receipt=null;
        try {
            if(receipts!=null) {
                if(edit!=mutation||System.currentTimeMillis()>expiresAt) throw new IllegalArgumentException("Request expired");
                receipt=new JSONObject().put("node",node).put("requestId",requestId).put("alarmId",id)
                    .put("revision",Math.addExact(s.optLong("_wearRevision",0),1));
                if(mutation) {
                    JSONObject patch=new JSONObject(input.toString()); patch.remove("id");
                    receipt.put("epoch",epoch).put("op","edit").put("baseRevision",expectedRevision)
                        .put("fingerprint",wearMutationFingerprint("edit",id,expectedRevision,patch));
                }
                receipts.put(receipt);
                // Keep idempotency receipts from crowding out future alarm state,
                // including active sessions, snoozes and ordinary phone edits.
                // Never evict receipts: a delayed/replayed create could duplicate.
                if(receipts.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>256_000 ||
                        s.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>1_000_000) {
                    if(mutation) throw new WearReceiptCapacityException();
                    throw new IllegalStateException("Wear creation receipt capacity reached");
                }
            }
            commit(c,s,receipts==null?0:expiresAt,receipts==null?0:deadlineElapsed);
        } catch(Exception e) { if(changed) cancel(c,a); throw e; }
        if(changed&&old!=null) cancel(c,old);
        refreshService(c); return receipt==null?publicAlarm(a):receipt;
    }
    /** Strict public-field allowlist; never accept runtime fields from a peer. */
    static void validateWearPatch(JSONObject patch) throws Exception {
        if(patch==null||patch.length()==0||patch.length()>13) throw new IllegalArgumentException("Empty or invalid patch");
        Iterator<String> keys=patch.keys();
        while(keys.hasNext()) {
            String k=keys.next(); Object v=patch.get(k);
            switch(k) {
                case "hour": integer(patch,k,0,0,23); break;
                case "minute": integer(patch,k,0,0,59); break;
                case "snoozeMinutes": integer(patch,k,0,1,1440); break;
                case "snoozeCount": integer(patch,k,0,0,1000); break;
                case "groupId": if(v!=JSONObject.NULL) integer(patch,k,0,1,Long.MAX_VALUE); break;
                case "enabled": case "sound": case "vibrate": case "snoozeEnabled":
                    if(!(v instanceof Boolean)) throw new IllegalArgumentException("Invalid boolean"); break;
                case "label":
                    if(!(v instanceof String)||((String)v).length()>200||!v.equals(((String)v).trim())) throw new IllegalArgumentException("Invalid label");
                    String label=(String)v;
                    for(int i=0;i<label.length();i++) {
                        char ch=label.charAt(i);
                        if(Character.isHighSurrogate(ch)) {
                            if(++i>=label.length()||!Character.isLowSurrogate(label.charAt(i))) throw new IllegalArgumentException("Invalid label text");
                        } else if(Character.isLowSurrogate(ch)) throw new IllegalArgumentException("Invalid label text");
                    } break;
                case "date":
                    if(v!=JSONObject.NULL) { if(!(v instanceof String)) throw new IllegalArgumentException("Invalid date"); AlarmTimes.parseDate((String)v); } break;
                case "vibrationPattern":
                    if(!(v instanceof String)||!Arrays.asList("basic","pulse","heartbeat").contains(v)) throw new IllegalArgumentException("Invalid pattern"); break;
                case "days":
                    if(!(v instanceof JSONArray)||((JSONArray)v).length()>7) throw new IllegalArgumentException("Invalid days");
                    Set<Long> days=new HashSet<>(); JSONArray arr=(JSONArray)v;
                    for(int i=0;i<arr.length();i++) {
                        Object d=arr.get(i); if(!(d instanceof Integer||d instanceof Long)) throw new IllegalArgumentException("Invalid day");
                        long day=((Number)d).longValue(); if(day<1||day>7||!days.add(day)) throw new IllegalArgumentException("Invalid day");
                    } break;
                default: throw new IllegalArgumentException("Unknown field");
            }
            if(Arrays.asList("hour","minute","snoozeMinutes","snoozeCount","groupId").contains(k)&&v!=JSONObject.NULL&&!(v instanceof Integer||v instanceof Long))
                throw new IllegalArgumentException("Invalid integer");
        }
    }
    static String wearMutationFingerprint(String op,long id,long revision,JSONObject patch) throws Exception {
        java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream out=new java.io.DataOutputStream(bytes);
        out.writeUTF(op); out.writeLong(id); out.writeLong(revision);
        if(patch==null) out.writeInt(-1);
        else {
            List<String> keys=new ArrayList<>(); Iterator<String> it=patch.keys(); while(it.hasNext()) keys.add(it.next());
            Collections.sort(keys); out.writeInt(keys.size());
            for(String key:keys) {
                Object value=patch.get(key); out.writeUTF(key);
                if(value==JSONObject.NULL) out.writeByte(0);
                else if(value instanceof String) { out.writeByte(1); out.writeUTF((String)value); }
                else if(value instanceof Boolean) { out.writeByte(2); out.writeBoolean((Boolean)value); }
                else if(value instanceof Integer||value instanceof Long) { out.writeByte(3); out.writeLong(((Number)value).longValue()); }
                else if(value instanceof JSONArray) {
                    JSONArray arr=(JSONArray)value; out.writeByte(4); out.writeInt(arr.length());
                    for(int i=0;i<arr.length();i++) out.writeLong(((Number)arr.get(i)).longValue());
                } else throw new IllegalArgumentException("Invalid fingerprint field");
            }
        }
        out.flush(); byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray());
        StringBuilder hex=new StringBuilder(); for(byte b:digest) hex.append(String.format(Locale.ROOT,"%02x",b&255)); return hex.toString();
    }
    static synchronized JSONObject wearMutationReceipt(Context c,String node,String epoch,String requestId) throws Exception {
        JSONArray rows=state(c).optJSONArray("_wearMutations");
        if(rows!=null) for(int i=0;i<rows.length();i++) {
            JSONObject r=rows.getJSONObject(i);
            if(node.equals(r.optString("node"))&&epoch.equals(r.optString("epoch"))&&requestId.equals(r.optString("requestId"))) return new JSONObject(r.toString());
        }
        return null;
    }
    static synchronized JSONObject wearMutation(Context c,String node,String epoch,String requestId,String op,long id,long revision,JSONObject patch,long expiresAt,long deadlineElapsed) throws Exception {
        JSONObject prior=wearMutationReceipt(c,node,epoch,requestId);
        if(prior!=null) {
            if(!op.equals(prior.optString("op"))||id!=prior.optLong("alarmId")||
                revision!=prior.optLong("baseRevision",-1)||!wearMutationFingerprint(op,id,revision,patch).equals(prior.optString("fingerprint")))
                throw new IllegalArgumentException("Conflicting request");
            return prior;
        }
        if(id<1||revision<0||System.currentTimeMillis()>expiresAt||android.os.SystemClock.elapsedRealtime()>deadlineElapsed) throw new IllegalArgumentException("Expired");
        if("edit".equals(op)) {
            validateWearPatch(patch);
            JSONObject input=new JSONObject(patch.toString()).put("id",id);
            return saveAlarmInternal(c,input,node,requestId,expiresAt,deadlineElapsed,epoch,revision,0);
        }
        if(!"delete".equals(op)||patch!=null) throw new IllegalArgumentException("Invalid operation");
        JSONObject s=state(c); JSONArray as=s.getJSONArray("alarms");
        if(s.optLong("_wearRevision",0)!=revision) throw new IllegalArgumentException("Phone changed");
        JSONObject old=find(as,id); if(old==null) throw new IllegalArgumentException("Alarm no longer exists");
        JSONArray receipts=s.optJSONArray("_wearMutations");
        if(receipts==null) { receipts=new JSONArray(); s.put("_wearMutations",receipts); }
        if(receipts.length()>=4096) throw new WearReceiptCapacityException();
        as.remove(index(as,id));
        JSONObject receipt=new JSONObject().put("node",node).put("epoch",epoch).put("requestId",requestId)
            .put("op","delete").put("alarmId",id).put("baseRevision",revision)
            .put("fingerprint",wearMutationFingerprint("delete",id,revision,null)).put("revision",Math.addExact(revision,1));
        receipts.put(receipt);
        if(receipts.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>256_000||
            s.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>1_000_000) throw new WearReceiptCapacityException();
        commit(c,s,expiresAt,deadlineElapsed); cancel(c,old); refreshService(c); return receipt;
    }
    public static synchronized void deleteAlarm(Context c,long id) throws Exception {
        JSONObject s=state(c); JSONArray as=s.getJSONArray("alarms"); JSONObject old=find(as,id);
        if(old==null) throw new IllegalArgumentException("Alarm does not exist");
        as.remove(index(as,id)); commit(c,s); cancel(c,old); refreshService(c);
    }
    public static synchronized JSONObject saveGroup(Context c,JSONObject input) throws Exception {
        JSONObject s=state(c); JSONArray gs=s.getJSONArray("groups");
        boolean edit=input.has("id"); long id=edit?integer(input,"id",0,1,Long.MAX_VALUE):s.getLong("nextId");
        if(edit&&find(gs,id)==null) throw new IllegalArgumentException("Group does not exist");
        if(!edit&&gs.length()>=100) throw new IllegalArgumentException("Group limit reached");
        String name=text(input,"name","",100); if(name.isEmpty()) throw new IllegalArgumentException("Group name is required");
        JSONObject old=edit?find(gs,id):null;
        JSONObject g=old==null?new JSONObject():new JSONObject(old.toString());
        g.put("id",id).put("name",name);
        if(edit) gs.put(index(gs,id),g); else {gs.put(g);s.put("nextId",Math.addExact(id,1));}
        commit(c,s); return new JSONObject().put("id",id).put("name",name);
    }
    public static synchronized void deleteGroup(Context c,long id) throws Exception {
        JSONObject s=state(c); JSONArray gs=s.getJSONArray("groups"); int i=index(gs,id);
        if(i<0) throw new IllegalArgumentException("Group does not exist"); gs.remove(i);
        JSONArray as=s.getJSONArray("alarms");
        for(int j=0;j<as.length();j++) { JSONObject a=as.getJSONObject(j); if(a.optLong("groupId",-1)==id) a.put("groupId",JSONObject.NULL); }
        commit(c,s);
    }
    public static boolean canScheduleExactAlarms(Context c) {
        return Build.VERSION.SDK_INT<31||c.getSystemService(AlarmManager.class).canScheduleExactAlarms();
    }
    public static String accessProblem(Context c) {
        if(!canScheduleExactAlarms(c)) return "Allow Alarms & reminders in system Settings before enabling an alarm";
        if(Build.VERSION.SDK_INT>=33&&c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
            return "Allow notifications before enabling an alarm";
        NotificationManager nm=c.getSystemService(NotificationManager.class);
        if(!nm.areNotificationsEnabled()) return "Notifications are disabled for Open Clock";
        AlarmNotifications.channels(c);
        NotificationChannel ch=nm.getNotificationChannel(AlarmNotifications.RING_CHANNEL);
        if(ch!=null&&ch.getImportance()<NotificationManager.IMPORTANCE_HIGH) return "Set the Ringing alarms notification channel to High importance";
        return null;
    }
    private static void requireAccess(Context c) throws Exception {
        String problem=accessProblem(c); if(problem!=null) throw new SecurityException(problem);
    }
    private static Set<Integer> days(JSONObject a) throws JSONException {
        Set<Integer> ds=new HashSet<>(); JSONArray arr=a.getJSONArray("days"); for(int i=0;i<arr.length();i++) ds.add(arr.getInt(i)); return ds;
    }
    private static long next(JSONObject a,long now) throws Exception {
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
        ZoneId zone=ZoneId.systemDefault();
        long candidate=AlarmTimes.next(a.getInt("hour"),a.getInt("minute"),date,days(a),now,zone);
        if(a.getJSONArray("days").length()>0&&a.has("_lastOccurrenceDate")) {
            java.time.LocalDate day=java.time.Instant.ofEpochMilli(candidate).atZone(zone).toLocalDate();
            if(day.toString().equals(a.getString("_lastOccurrenceDate"))) {
                long end=day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()-1;
                candidate=AlarmTimes.next(a.getInt("hour"),a.getInt("minute"),null,days(a),end,zone);
            }
        }
        return candidate;
    }
    static Intent triggerIntent(Context c,JSONObject a) {
        return new Intent(c,AlarmReceiver.class).setAction("com.openclock.FIRE")
            .setData(Uri.parse("openclock://trigger/"+a.optLong("id")+"/"+a.optString("_token")))
            .putExtra("id",a.optLong("id")).putExtra("token",a.optString("_token"));
    }
    private static PendingIntent trigger(Context c,JSONObject a,int flags) {
        return PendingIntent.getBroadcast(c,0,triggerIntent(c,a),flags|PendingIntent.FLAG_IMMUTABLE);
    }
    private static void prepare(Context c,JSONObject a,long now) throws Exception {
        prepare(c,a,now,false);
    }
    private static void prepare(Context c,JSONObject a,long now,boolean stagePhone) throws Exception {
        long at=a.optLong("_snoozeAt",0); if(at<=0) at=next(a,now);
        if(at<=now&&!a.has("_targetAt")) at=now+1000;
        if(a.isNull("date")&&a.getJSONArray("days").length()==0&&!a.has("_occurrenceDate"))
            a.put("_occurrenceDate",java.time.Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate().toString());
        a.put("_token",UUID.randomUUID().toString()).put("_nextAt",at);
        if(!a.has("_snoozeAt")) a.put("_scheduledDate",java.time.Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate().toString());
        a.remove("_error");
        if(stagePhone) stagePhoneTrigger(c,a);
        install(c,a);
        a.remove("_retryAt");
    }
    private static void install(Context c,JSONObject a) throws Exception {
        long at=a.getLong("_nextAt"), now=System.currentTimeMillis();
        AlarmV2.checkAbsoluteTarget(now);
        // No app-imposed rounding or minimum delay for a future fixed instant.
        // Keep the existing prompt catch-up for due generations.
        if(!a.has("_targetAt")||at<=now) at=Math.max(at,now+1000);
        boolean existing=trigger(c,a,PendingIntent.FLAG_NO_CREATE)!=null;
        PendingIntent fire=trigger(c,a,PendingIntent.FLAG_UPDATE_CURRENT);
        Intent show=new Intent(c,MainActivity.class).setAction("com.openclock.SHOW_ALARM").setData(Uri.parse("openclock://alarm/"+a.getLong("id")));
        PendingIntent display=PendingIntent.getActivity(c,0,show,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
        try { c.getSystemService(AlarmManager.class).setAlarmClock(new AlarmManager.AlarmClockInfo(at,display),fire); }
        catch(Exception e) {
            if(!existing) fire.cancel();
            if(e instanceof SecurityException) throw e;
            throw new IllegalStateException("Android could not register the alarm",e);
        }
    }
    private static void cancel(Context c,JSONObject a) {
        if(AlarmV2.retainTentative()) return;
        if(!a.has("_token")) return;
        PendingIntent pi=trigger(c,a,PendingIntent.FLAG_NO_CREATE);
        if(pi!=null) { c.getSystemService(AlarmManager.class).cancel(pi); pi.cancel(); }
    }
    /** Permission/time/zone reconciliation: persist errors instead of claiming enabled means scheduled. */
    public static synchronized void rescheduleAll(Context c) {
        try {
            cleanupPhoneStaged(c);
            // Retry the durable phone intent before generic local-time restoration;
            // in particular an unregistered imported active token needs its replay tombstone.
            try { retryPhoneDesired(c); } catch(Exception failure) { AlarmNotifications.warning(c,message(failure)); }
            JSONObject s=state(c); JSONArray as=s.getJSONArray("alarms"); long now=System.currentTimeMillis();
            for(int i=0;i<as.length();i++) {
                JSONObject old=as.getJSONObject(i), a=new JSONObject(old.toString());
                if(a.optBoolean("_phoneFallback")&&a.has("_error")&&!a.has("_token")&&s.has("_phoneDesired")) continue;
                boolean installed=false, keepGeneration=false;
                try {
                    // A missed imported recurring session must not poison the next
                    // weekly generation with its expired phone-session deadline.
                    if(a.optBoolean("_phoneFallback")&&a.optLong("_phoneActiveExpiresAt",0)>0
                            &&a.optLong("_phoneActiveExpiresAt")<=now&&a.getJSONArray("days").length()>0) {
                        a.remove("_phoneActiveExpiresAt"); a.remove("_phoneFirstAt"); a.remove("_phoneOccurrenceId");
                    }
                    JSONObject active=a.optJSONObject("_active");
                    if(active!=null&&!validSession(c,active,now)) {
                        a.remove("_active");
                        if(a.getJSONArray("days").length()==0||a.optBoolean("_phoneRetired")) a.put("enabled",false);
                    }
                    if(!a.optBoolean("enabled")) { a.remove("_token"); a.remove("_nextAt"); }
                    else if(a.has("_active")&&a.getJSONArray("days").length()==0) { /* no next occurrence */ }
                    else {
                        requireAccess(c);
                        long due=a.optLong("_nextAt",0);
                        // A queued due trigger belongs to this occurrence, not tomorrow/next week.
                        if(a.has("_token")&&due>0&&((due<=now&&now-due<RING_TIMEOUT)
                                ||((a.optBoolean("_phoneFallback")||a.optBoolean("_immediate"))&&due>now))) {
                            install(c,a); a.remove("_error"); a.remove("_retryAt"); keepGeneration=true;
                        } else if(a.optBoolean("_phoneFallback")&&!a.has("_token")
                                &&a.optLong("_phoneFirstAt",0)>0&&a.optLong("_phoneFirstAt")>now-RING_TIMEOUT) {
                            long first=a.getLong("_phoneFirstAt");
                            a.put("_token",UUID.randomUUID().toString()).put("_nextAt",first)
                                .put("_scheduledDate",java.time.Instant.ofEpochMilli(first).atZone(ZoneId.systemDefault()).toLocalDate().toString());
                            install(c,a); installed=true; a.remove("_error"); a.remove("_retryAt");
                        } else {
                            if(a.optBoolean("_phoneFallback")&&a.getJSONArray("days").length()==0
                                    &&a.optLong("_phoneFirstAt",0)>0&&a.optLong("_phoneFirstAt")<=now-RING_TIMEOUT)
                                throw new IllegalArgumentException("Missed phone one-shot while the device was unavailable");
                            if(a.optLong("_snoozeAt",Long.MAX_VALUE)<=now-RING_TIMEOUT) {
                                a.remove("_snoozeAt"); a.remove("_snoozeUsed");
                                if(a.getJSONArray("days").length()==0) throw new IllegalArgumentException("Missed snoozed alarm while the device was unavailable");
                            }
                            long expected=a.optLong("_snoozeAt",0);
                            if(expected<=0) expected=next(a,now);
                            if(a.has("_token")&&due==expected) { install(c,a); a.remove("_error"); a.remove("_retryAt"); keepGeneration=true; }
                            else {
                                // A newly calculated local recurrence is independent of
                                // the phone generation, even if its wall time matches.
                                if(a.optBoolean("_phoneFallback")&&!a.has("_snoozeAt")) a.remove("_phoneOccurrenceId");
                                prepare(c,a,now); installed=true;
                            }
                        }
                    }
                } catch(Exception e) {
                    if(!(e instanceof SecurityException)&&!(e instanceof IllegalArgumentException)) {
                        // Quota/OS scheduling failure: retain the original valid generation.
                        old.put("_error",message(e));
                        if(old.optBoolean("enabled") && old.getJSONArray("days").length()>0)
                            old.put("_retryAt",now+RETRY_DELAY);
                        as.put(i,old);
                        commit(c,s); AlarmNotifications.warning(c,message(e)); continue;
                    }
                    a.remove("_token"); a.remove("_nextAt"); a.put("_error",message(e));
                    if(e instanceof IllegalArgumentException) { a.put("enabled",false); a.remove("_retryAt"); }
                    else if(a.getJSONArray("days").length()>0) a.put("_retryAt",now+RETRY_DELAY);
                }
                as.put(i,a);
                try { if(!a.toString().equals(old.toString())) commit(c,s); }
                catch(Exception e) { if(installed) cancel(c,a); throw e; }
                // Bound transient registrations to ONE, and never cancel an unchanged generation.
                if(!keepGeneration&&!old.optString("_token").equals(a.optString("_token"))) cancel(c,old);
                if(a.has("_error")) AlarmNotifications.warning(c,a.getString("_error"));
            }
            refreshService(c); recoverRinging(c);
        } catch(Exception e) { AlarmNotifications.warning(c,"Could not restore alarms: "+message(e)); }
    }
    static String message(Exception e) {
        if(e instanceof SecurityException||e instanceof IllegalArgumentException) return e.getMessage()==null?"Alarm access unavailable":e.getMessage();
        return "Alarm storage or scheduling failed ("+e.getClass().getSimpleName()+")";
    }
    /** Returns active state only after matching the exact persisted generation and trigger time. */
    static synchronized boolean fire(Context c,long id,String token) throws Exception {
        JSONObject s=state(c); JSONObject a=find(s.getJSONArray("alarms"),id); long now=System.currentTimeMillis();
        if(a==null||!a.optBoolean("enabled")||!token.equals(a.optString("_token"))
                ||a.optLong("_nextAt")>now+(a.has("_targetAt")?0:1500)) return false;
        long phoneExpiry=a.optLong("_phoneActiveExpiresAt",0);
        if(phoneExpiry>0&&phoneExpiry<=now) {
            JSONObject old=new JSONObject(a.toString());
            a.remove("_token"); a.remove("_nextAt"); a.remove("_phoneActiveExpiresAt"); a.remove("_phoneFirstAt"); a.remove("_phoneOccurrenceId");
            if(a.getJSONArray("days").length()>0&&!a.optBoolean("_phoneRetired")) {
                try { requireAccess(c); prepare(c,a,now); }
                catch(Exception e) { cancel(c,a); a.remove("_token"); a.remove("_nextAt"); a.put("_error",message(e)).put("_retryAt",now+RETRY_DELAY); }
            } else a.put("enabled",false);
            try { commit(c,s); } catch(Exception e) { cancel(c,a); throw e; }
            cancel(c,old); return false;
        }
        if(now-a.optLong("_nextAt")>=RING_TIMEOUT) { rescheduleAll(c); return false; }
        String problem=accessProblem(c);
        if(problem!=null) {
            a.remove("_token"); a.remove("_nextAt"); a.put("_error",problem); commit(c,s);
            AlarmNotifications.warning(c,problem); return false;
        }
        int count=a.optInt("_snoozeUsed",0);
        // A later ordinary weekly occurrence is independent of an earlier local
        // or imported snooze; do not carry its conflict marker forward.
        if(a.optBoolean("_phoneFallback")&&!a.has("_snoozeAt")&&!a.has("_phoneFirstAt")) {
            a.remove("_phoneLocalSnooze"); a.remove("_phoneImportedSnooze"); a.remove("_phoneSnoozeCountUnknown");
        }
        if(a.getJSONArray("days").length()>0&&!a.has("_snoozeAt"))
            a.put("_lastOccurrenceDate",a.optString("_scheduledDate",java.time.Instant.ofEpochMilli(a.optLong("_nextAt")).atZone(ZoneId.systemDefault()).toLocalDate().toString()));
        String occurrence=a.optBoolean("_phoneFallback")?a.optString("_phoneOccurrenceId",""):token;
        a.remove("_phoneOccurrenceId");
        a.remove("_immediate"); a.remove("_token"); a.remove("_nextAt"); a.remove("_snoozeAt"); a.remove("_snoozeUsed"); a.remove("_phoneFirstAt"); a.remove("_phoneActiveExpiresAt");
        if(a.has("_targetAt")&&!a.optBoolean("_phoneFallback")) a.put("_absoluteFired",true);
        JSONObject session=new JSONObject().put("token",UUID.randomUUID().toString()).put("startedAt",now)
            .put("bootCount",bootCount(c)).put("startedElapsed",android.os.SystemClock.elapsedRealtime()).put("snoozeUsed",count);
        if(occurrenceId(occurrence)) session.put("occurrenceId",occurrence);
        String boot=bootIdentity(); if(!boot.isEmpty()) session.put("bootId",boot);
        if(phoneExpiry>0) session.put("durationMillis",Math.min(RING_TIMEOUT,phoneExpiry-now));
        a.put("_active",session);
        if(a.getJSONArray("days").length()>0&&!a.optBoolean("_phoneRetired")) {
            try { requireAccess(c); prepare(c,a,now); }
            catch(Exception e) {
                cancel(c,a); a.remove("_token"); a.remove("_nextAt");
                a.put("_error",message(e)).put("_retryAt",now+RETRY_DELAY);
            }
        }
        try { commit(c,s); } catch(Exception e) { cancel(c,a); throw e; }
        if(a.has("_error")) AlarmNotifications.warning(c,a.getString("_error"));
        return true;
    }
    static synchronized JSONArray active(Context c) {
        try {
            return activeRows(c,state(c).getJSONArray("alarms"),System.currentTimeMillis());
        } catch(JSONException e) { throw new IllegalStateException(e); }
    }
    private static JSONArray activeRows(Context c,JSONArray as,long now) throws JSONException {
        JSONArray result=new JSONArray();
        for(int i=0;i<as.length();i++) {
            JSONObject a=as.getJSONObject(i);
            if(a.has("_active")&&validSession(c,a.getJSONObject("_active"),now)) result.put(a);
        }
        return result;
    }
    static synchronized JSONObject active(Context c,long id,String token) {
        JSONArray as=active(c); JSONObject a=find(as,id);
        return a!=null&&token.equals(a.optJSONObject("_active").optString("token"))?a:null;
    }
    /** A mute belongs to the active token, never to the alarm's saved sound setting. */
    static boolean requestsSound(JSONObject a) {
        JSONObject session=a.optJSONObject("_active");
        return session!=null&&a.optBoolean("sound")&&!session.optBoolean("soundMuted");
    }
    /** Validate the visible occurrence before atomically muting every currently ringing session.
     * Later fires (including snoozes) create fresh _active objects and remain audible.
     */
    static synchronized boolean muteCurrent(Context c,long id,String token) throws Exception {
        JSONObject s=state(c); JSONArray as=s.getJSONArray("alarms");
        JSONObject anchor=find(as,id), session=anchor==null?null:anchor.optJSONObject("_active");
        long now=System.currentTimeMillis();
        if(token==null||session==null||!token.equals(session.optString("token"))||!validSession(c,session,now)) return false;
        boolean dirty=false;
        for(int i=0;i<as.length();i++) {
            JSONObject current=as.getJSONObject(i).optJSONObject("_active");
            if(current!=null&&validSession(c,current,now)&&!current.optBoolean("soundMuted")) {
                current.put("soundMuted",true); dirty=true;
            }
        }
        if(dirty) commit(c,s);
        refreshService(c); return true;
    }
    static boolean canSnooze(JSONObject a) {
        JSONObject active=a.optJSONObject("_active");
        return active!=null&&!a.optBoolean("_phoneSnoozeCountUnknown")&&a.optBoolean("snoozeEnabled")&&(a.optInt("snoozeCount")==0||active.optInt("snoozeUsed")<a.optInt("snoozeCount"));
    }
    static synchronized void finish(Context c,long id,String token,boolean snooze) throws Exception {
        finish(c,id,token,snooze,null);
    }
    /** A UI-selected interval applies only to this snooze, not the saved alarm setting. */
    static synchronized void finish(Context c,long id,String token,boolean snooze,Integer minutesOverride) throws Exception {
        finish(c,id,token,snooze,minutesOverride,false);
    }
    private static void finish(Context c,long id,String token,boolean snooze,Integer minutesOverride,boolean validatedMirror) throws Exception {
        finish(c,id,token,snooze,minutesOverride,validatedMirror,null);
    }
    private static void finish(Context c,long id,String token,boolean snooze,Integer minutesOverride,boolean validatedMirror,JSONObject receipt) throws Exception {
        JSONObject s=state(c); JSONObject a=find(s.getJSONArray("alarms"),id);
        if(a==null||!a.has("_active")||!token.equals(a.getJSONObject("_active").optString("token"))) return;
        JSONObject old=new JSONObject(a.toString());
        JSONObject current=a.getJSONObject("_active");
        // A validated mirror session may expire in the few milliseconds between
        // wearFinish's check and this commit; it still needs its retry receipt.
        boolean explicit=!snooze&&(validatedMirror||validSession(c,current,System.currentTimeMillis()));
        boolean outboxFull=false;
        if(explicit) {
            outboxFull=!WearSync.enqueueGenericDismissal(s);
            // This receipt and the removal of this exact session commit together.
            a.put("_lastDismissedSessionToken",token);
            String occurrence=current.optString("occurrenceId","");
            if(occurrenceId(occurrence)) {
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
        if(snooze&&!canSnooze(a)) throw new IllegalArgumentException("Snooze limit reached");
        if(snooze) {
            int minutes=minutesOverride==null?a.getInt("snoozeMinutes"):minutesOverride;
            if(minutes<1||minutes>1440) throw new IllegalArgumentException("Snooze must be between 1 and 1440 minutes");
            requireAccess(c);
            a.put("_snoozeUsed",a.getJSONObject("_active").optInt("snoozeUsed")+1);
            a.put("_snoozeAt",System.currentTimeMillis()+minutes*60_000L);
            // The local snooze gets a fresh trigger token, but may still target
            // only the original phone generation, never a later phone snooze.
            String linked=current.optString("occurrenceId","");
            if(a.optBoolean("_phoneFallback")) {
                if(occurrenceId(linked)) a.put("_phoneOccurrenceId",linked);
                else a.remove("_phoneOccurrenceId");
                a.put("_phoneLocalSnooze",true); a.remove("_phoneImportedSnooze");
            }
            prepare(c,a,System.currentTimeMillis());
            try {
                if(!a.optBoolean("_phoneFallback")&&occurrenceId(linked)&&occurrenceId(token)) {
                    JSONArray lineage=a.optJSONArray("_wearSnoozeLineage");
                    if(lineage==null) { lineage=new JSONArray(); a.put("_wearSnoozeLineage",lineage); }
                    while(lineage.length()>=PHONE_SNOOZE_LINEAGE_LIMIT) lineage.remove(0);
                    JSONObject transition=new JSONObject().put("version",1).put("occurrenceId",linked)
                        .put("sessionToken",token).put("nextOccurrenceId",a.getString("_token"))
                        .put("snoozeAt",a.getLong("_snoozeAt")).put("snoozeUsed",a.getInt("_snoozeUsed"));
                    if(a.has("_lastOccurrenceDate")) transition.put("lastOccurrenceDate",a.getString("_lastOccurrenceDate"));
                    lineage.put(transition);
                }
            } catch(Exception failure) { cancel(c,a); throw failure; }
        } else if(a.getJSONArray("days").length()==0||a.optBoolean("_phoneRetired")) a.put("enabled",false);
        a.remove("_active");
        long expires=0, deadline=0;
        try {
            if(receipt!=null) {
                compactWearSnoozes(s,System.currentTimeMillis());
                if(receipt.getLong("issuedAt")<=s.optLong("_wearSnoozeClosedThrough",0))
                    throw new WearSnoozeRejectedException("Request retired");
                JSONArray receipts=s.optJSONArray("_wearSnoozes");
                if(receipts==null) { receipts=new JSONArray(); s.put("_wearSnoozes",receipts); }
                if(receipts.length()>=SnoozeProtocol.CAPACITY) throw new WearReceiptCapacityException();
                receipt.put("nextOccurrenceId",a.getString("_token")).put("snoozeAt",a.getLong("_snoozeAt"))
                    .put("snoozeUsed",a.getInt("_snoozeUsed")).put("revision",s.optLong("_wearRevision",0)+1);
                receipts.put(receipt);
                expires=receipt.getLong("issuedAt")+SnoozeProtocol.WINDOW;
                deadline=android.os.SystemClock.elapsedRealtime()+Math.max(0,expires-System.currentTimeMillis());
            }
            commit(c,s,expires,deadline);
        } catch(Exception e) { if(snooze) cancel(c,a); throw e; }
        if(outboxFull) {
            android.util.Log.w("OpenClock","Phone dismissal outbox full; dismissed locally only, phone sync failed");
            try { AlarmNotifications.warning(c,"Dismissed on watch only; phone dismissal could not be queued."); }
            catch(RuntimeException ignored) { }
        }
        if(snooze||!a.optBoolean("enabled")) cancel(c,old);
        if(a.optBoolean("_phoneFallback")) {
            try { retryPhoneDesired(c); } catch(Exception e) { AlarmNotifications.warning(c,message(e)); }
            WearSync.afterPhoneFallbackOccurrence(c);
        }
    }
    /** Atomically dismiss all currently active watch sessions and remember mirror
     * tokens, with one phone request. Future and snoozed generations are retained. */
    static synchronized boolean shakeDismissAll(Context c,JSONArray identities) throws Exception {
        JSONObject s=state(c); JSONArray rows=s.getJSONArray("alarms");
        long now=System.currentTimeMillis();
        JSONArray markers=s.optJSONArray("_mirrorDismissals");
        if(markers==null) { markers=new JSONArray(); s.put("_mirrorDismissals",markers); }
        for(int i=markers.length()-1;i>=0;i--)
            if(markers.getJSONObject(i).optLong("expiresAt",Long.MAX_VALUE)<now-24*60*60_000L) markers.remove(i);
        for(int i=0;i<identities.length();i++) {
            JSONObject identity=identities.getJSONObject(i);
            long id=identity.optLong("id"), expires=identity.optLong("expiresAt");
            String token=identity.optString("token"), node=identity.optString("node"), epoch=identity.optString("epoch");
            if(id<=0||expires<=0||node.isEmpty()||!occurrenceId(epoch)||!occurrenceId(token))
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
        boolean queued=addGenericDismissal(s);
        // A live mirror may race its linked fallback's due broadcast. Retire only
        // that exact due generation; never consume a future or snoozed trigger.
        for(int i=0;i<rows.length();i++) {
            JSONObject a=rows.getJSONObject(i);
            long due=a.optLong("_nextAt",0);
            if(!a.optBoolean("_phoneFallback")||a.has("_active")||!a.has("_token")
                    ||due<=0||due>now||now-due>=RING_TIMEOUT) continue;
            for(int j=0;j<identities.length();j++) {
                JSONObject mirror=identities.getJSONObject(j); String occurrence=mirror.optString("occurrenceId");
                if(!occurrenceId(occurrence)||!occurrence.equals(a.optString("_phoneOccurrenceId"))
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
        for(int i=0;i<rows.length();i++) {
            JSONObject a=rows.getJSONObject(i), active=a.optJSONObject("_active");
            if(active==null||!validSession(c,active,now)) continue;
            a.put("_lastDismissedSessionToken",active.optString("token"));
            String occurrence=active.optString("occurrenceId");
            if(occurrenceId(occurrence)) {
                if(a.optBoolean("_phoneFallback")) a.put("_phoneConsumedOccurrenceId",occurrence);
                else a.put("_lastDismissedOccurrenceId",occurrence);
            }
            a.remove("_active");
            if(a.getJSONArray("days").length()==0||a.optBoolean("_phoneRetired")) a.put("enabled",false);
        }
        commit(c,s);
        return queued;
    }

    /** Mirror admission pins the identity under PhoneSync. The durable marker,
     * generic request and exact linked fallback removal share one AtomicFile write.
     * The occurrence is optional: it never gates the generic phone request. */
    static synchronized JSONObject dismissMirror(Context c,JSONObject identity) throws Exception {
        String node=identity.optString("node"), epoch=identity.optString("epoch"),
            token=identity.optString("token"), occurrence=identity.optString("occurrenceId");
        long phoneId=identity.optLong("id"), expires=identity.optLong("expiresAt"), now=System.currentTimeMillis();
        // Admission already checked liveness while the sync lock was held; do
        // not lose an admitted gesture if the session expires during the commit.
        if(node.isEmpty()||!occurrenceId(epoch)||!occurrenceId(token)||phoneId<=0||expires<=0)
            throw new IllegalArgumentException("Invalid mirror identity");
        JSONObject s=state(c), match=null; JSONArray rows=s.getJSONArray("alarms");
        JSONArray markers=s.optJSONArray("_mirrorDismissals");
        if(markers==null) { markers=new JSONArray(); s.put("_mirrorDismissals",markers); }
        for(int i=markers.length()-1;i>=0;i--) {
            JSONObject marker=markers.getJSONObject(i);
            if(marker.optLong("id")==phoneId&&token.equals(marker.optString("token")))
                return new JSONObject().put("duplicate",true);
            if(marker.optLong("expiresAt",Long.MAX_VALUE)<now-24*60*60_000L) markers.remove(i);
        }
        if(markers.length()>=4096) throw new IllegalStateException("Mirror dismissal history full");
        boolean requestQueued=addGenericDismissal(s);
        boolean ambiguous=false;
        markers.put(new JSONObject().put("id",phoneId).put("token",token).put("expiresAt",expires));
        for(int i=0;i<rows.length();i++) {
            JSONObject a=rows.getJSONObject(i), active=a.optJSONObject("_active");
            if(!occurrenceId(occurrence)||!a.optBoolean("_phoneFallback")||!node.equals(a.optString("_phoneNode"))||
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
        journalOnly(c,s,0);
        return new JSONObject().put("duplicate",false).put("queued",requestQueued)
            .put("fallbackChanged",match!=null).put("activeChanged",activeMatch).put("localId",localId);
    }
    static synchronized Set<String> mirrorDismissalKeys(Context c) {
        Set<String> keys=new HashSet<>(); JSONArray markers=state(c).optJSONArray("_mirrorDismissals");
        if(markers!=null) for(int i=0;i<markers.length();i++) {
            JSONObject marker=markers.optJSONObject(i);
            if(marker!=null) keys.add(marker.optLong("id")+":"+marker.optString("token"));
        }
        JSONArray snoozes=state(c).optJSONArray("_watchSnoozes");
        if(snoozes!=null) for(int i=0;i<snoozes.length();i++) {
            JSONObject r=snoozes.optJSONObject(i);
            if(r!=null&&("branched".equals(r.optString("state"))||"confirmed".equals(r.optString("state"))))
                keys.add(r.optLong("phoneId")+":"+r.optString("phoneToken"));
        }
        return keys;
    }
    // A fallback dismissal can commit before its mirror preference tombstone.
    // Keep suppressing that exact phone generation even after the outbox is acked.
    static synchronized Set<String> consumedPhoneOccurrences(Context c,String node,String epoch) {
        Set<String> keys=new HashSet<>(); JSONArray rows=state(c).optJSONArray("alarms");
        if(rows!=null) for(int i=0;i<rows.length();i++) {
            JSONObject row=rows.optJSONObject(i);
            JSONObject legacy=row==null?null:row.optJSONObject("_watchLegacyOrigin");
            if(legacy!=null&&node.equals(legacy.optString("node"))&&epoch.equals(legacy.optString("epoch"))&&occurrenceId(legacy.optString("occurrenceId")))
                keys.add(legacy.optLong("id")+":"+legacy.optString("occurrenceId"));
            if(row==null||!row.optBoolean("_phoneFallback")||!node.equals(row.optString("_phoneNode"))||
                    !epoch.equals(row.optString("_phoneEpoch"))) continue;
            long id=row.optLong("_phoneId"); String occurrence=row.optString("_phoneConsumedOccurrenceId");
            if(id>0&&occurrenceId(occurrence)) keys.add(id+":"+occurrence);
        }
        return keys;
    }
    // Called after mirror/sync locks are released; recheck the active row before
    // canceling its per-alarm notification so a newer occurrence is not hidden.
    static synchronized void finishMirrorFallbackEffects(Context c,JSONObject result) throws Exception {
        if(!result.optBoolean("fallbackChanged")) return;
        cleanupPhoneStaged(c);
        if(result.optBoolean("activeChanged")) {
            long id=result.optLong("localId");
            JSONObject current=find(state(c).getJSONArray("alarms"),id);
            if(current==null||!current.has("_active"))
                c.getSystemService(NotificationManager.class).cancel("alarm:"+id,11);
        }
    }
    // A linked local dismissal and its delivery intent share the normal alarm commit.
    private static boolean enqueuePhoneDismissal(JSONObject s,JSONObject a,String occurrence) throws Exception {
        String node=a.optString("_phoneNode",""), epoch=a.optString("_phoneEpoch","");
        long id=a.optLong("_phoneId",0), now=System.currentTimeMillis();
        if(node.isEmpty()||!occurrenceId(epoch)||id<=0) return true; // independent legacy/local fallback
        JSONArray q=s.optJSONArray("_phoneDismissals");
        if(q==null) { q=new JSONArray(); s.put("_phoneDismissals",q); }
        boolean alreadyQueued=false;
        for(int i=q.length()-1;i>=0;i--) {
            JSONObject item=q.optJSONObject(i);
            if(item==null||item.optLong("expiresAt",0)<=now) q.remove(i);
            else if(node.equals(item.optString("node"))&&epoch.equals(item.optString("epoch"))&&
                    id==item.optLong("id")&&occurrence.equals(item.optString("occurrenceId"))) alreadyQueued=true;
        }
        if(alreadyQueued) return true;
        if(q.length()>=PHONE_DISMISSAL_LIMIT) return false;
        q.put(new JSONObject().put("requestId",UUID.randomUUID().toString()).put("node",node)
            .put("epoch",epoch).put("id",id).put("occurrenceId",occurrence)
            .put("expiresAt",Math.addExact(now,RING_TIMEOUT)).put("attempts",0));
        return true;
    }
    // Generic requests have their own journal. The old occurrence journal is never
    // dispatched by the new watch, including entries left by an earlier release.
    static boolean addGenericDismissal(JSONObject s) throws JSONException {
        long now=System.currentTimeMillis();
        JSONArray q=s.optJSONArray("_genericDismissals");
        if(q==null) { q=new JSONArray(); s.put("_genericDismissals",q); }
        for(int i=q.length()-1;i>=0;i--) if(q.optJSONObject(i)==null||q.optJSONObject(i).optLong("expiresAt")<=now) q.remove(i);
        if(q.length()>=PHONE_DISMISSAL_LIMIT) return false;
        q.put(new JSONObject().put("requestId",UUID.randomUUID().toString()).put("createdAt",now)
            .put("expiresAt",now+20_000).put("attempts",0).put("nextAt",now).put("node",""));
        return true;
    }
    static synchronized JSONArray genericDismissals(Context c) {
        JSONArray q=state(c).optJSONArray("_genericDismissals");
        try { return q==null?new JSONArray():new JSONArray(q.toString()); }
        catch(JSONException e) { throw new IllegalStateException(e); }
    }
    static long genericDismissalDelay(JSONObject item) {
        String boot=bootIdentity();
        if(!boot.isEmpty()&&boot.equals(item.optString("retryBoot"))&&item.has("retryElapsed"))
            return Math.max(0,item.optLong("retryElapsed")-android.os.SystemClock.elapsedRealtime());
        return Math.max(0,item.optLong("nextAt")-System.currentTimeMillis());
    }
    static synchronized JSONObject claimGenericDismissal(Context c,String requestId) throws Exception {
        JSONObject s=state(c); JSONArray q=s.optJSONArray("_genericDismissals");
        if(q==null) return null;
        for(int i=0;i<q.length();i++) {
            JSONObject item=q.getJSONObject(i); long now=System.currentTimeMillis();
            if(!requestId.equals(item.optString("requestId"))||item.optLong("expiresAt")<=now||
                    item.optInt("attempts")>=4||genericDismissalDelay(item)>0) continue;
            // Reserve enough time to cover the one-second discovery timeout even
            // if the process dies immediately after sending.
            item.put("attempts",item.getInt("attempts")+1).put("nextAt",now+3000)
                .put("retryBoot",bootIdentity()).put("attemptStartedAt",now)
                .put("attemptStartedElapsed",android.os.SystemClock.elapsedRealtime())
                .put("retryElapsed",android.os.SystemClock.elapsedRealtime()+3000);
            journalOnly(c,s,item.getLong("expiresAt")); return new JSONObject(item.toString());
        }
        return null;
    }
    static synchronized void finishGenericAttempt(Context c,String req,int attempt,boolean sent) throws Exception {
        JSONObject s=state(c); JSONArray q=s.optJSONArray("_genericDismissals");
        if(q==null) return;
        for(int i=0;i<q.length();i++) {
            JSONObject item=q.getJSONObject(i);
            if(req.equals(item.optString("requestId"))&&attempt==item.optInt("attempts")) {
                long baseWall=sent?System.currentTimeMillis():item.getLong("attemptStartedAt");
                long baseElapsed=sent?android.os.SystemClock.elapsedRealtime():item.getLong("attemptStartedElapsed");
                item.put("nextAt",baseWall+2000).put("retryBoot",bootIdentity())
                    .put("retryElapsed",baseElapsed+2000);
                journalOnly(c,s,0); return;
            }
        }
    }
    static synchronized boolean bindGenericNode(Context c,String req,String node) throws Exception {
        JSONObject s=state(c); JSONArray q=s.optJSONArray("_genericDismissals");
        if(q==null) return false;
        for(int i=0;i<q.length();i++) {
            JSONObject item=q.getJSONObject(i);
            if(!req.equals(item.optString("requestId"))) continue;
            if(item.optLong("expiresAt")<=System.currentTimeMillis()) return false;
            String previous=item.optString("node");
            if(!previous.isEmpty()) return previous.equals(node);
            item.put("node",node); journalOnly(c,s,item.getLong("expiresAt")); return true;
        }
        return false;
    }
    static synchronized void acknowledgeGenericDismissal(Context c,String node,String req,long created,long expires) throws Exception {
        JSONObject s=state(c); JSONArray q=s.optJSONArray("_genericDismissals");
        if(q==null) return;
        for(int i=0;i<q.length();i++) {
            JSONObject item=q.getJSONObject(i);
            if(req.equals(item.optString("requestId"))&&node.equals(item.optString("node"))&&
                    created==item.optLong("createdAt")&&expires==item.optLong("expiresAt")) {
                q.remove(i); journalOnly(c,s,0); return;
            }
        }
    }
    /** Repair stale ringing notifications after a committed or replayed remote dismissal. */
    static synchronized void reconcileDismissedNotifications(Context c) throws Exception {
        JSONArray rows=state(c).getJSONArray("alarms");
        NotificationManager manager=c.getSystemService(NotificationManager.class);
        for(android.service.notification.StatusBarNotification n:manager.getActiveNotifications()) {
            String tag=n.getTag();
            if(n.getId()!=11||tag==null||!tag.matches("alarm:[1-9][0-9]{0,18}")) continue;
            long id;
            try { id=Long.parseLong(tag.substring(6)); } catch(NumberFormatException invalid) { continue; }
            JSONObject current=find(rows,id);
            if(current==null||!current.has("_active")) manager.cancel(tag,11);
        }
    }
    /** Atomically record the receipt with the active-session removals. */
    static synchronized boolean wearDismissAll(Context c,String node,String req,long created,long expires) throws Exception {
        long now=System.currentTimeMillis();
        if(expires<=now) return false;
        JSONObject s=state(c); JSONArray receipts=s.optJSONArray("_genericDismissReceipts");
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
        for(int i=0;i<alarms.length();i++) {
            JSONObject a=alarms.getJSONObject(i), session=a.optJSONObject("_active");
            if(session==null||!validSession(c,session,now)) continue;
            removed.add(a.getLong("id"));
            a.put("_lastDismissedSessionToken",session.optString("token"));
            String occurrence=session.optString("occurrenceId");
            if(occurrenceId(occurrence)) a.put("_lastDismissedOccurrenceId",occurrence);
            a.remove("_active");
            if(a.getJSONArray("days").length()==0||a.optBoolean("_phoneRetired")) a.put("enabled",false);
        }
        receipts.put(new JSONObject().put("node",node).put("requestId",req).put("createdAt",created).put("expiresAt",expires));
        s.put("_wearRevision",Math.addExact(s.optLong("_wearRevision",0),1));
        journalOnly(c,s,expires);
        new Thread(()->{
            synchronized(AlarmStore.class) { /* wait for commit lock */ }
            for(long id:removed) try {
                synchronized(AlarmStore.class) {
                    JSONObject current=find(state(c).getJSONArray("alarms"),id);
                    if(current==null||!current.has("_active")) c.getSystemService(NotificationManager.class).cancel("alarm:"+id,11);
                }
            } catch(Exception failure) { android.util.Log.w("OpenClock","Could not clear dismissed notification",failure); }
            try { refreshService(c); } catch(RuntimeException ignored) { }
            try { WearSync.afterCommit(c); } catch(RuntimeException ignored) { }
        },"dismiss-all-notify").start();
        return true;
    }
    // These outbox operations change no registrations or active sessions. Do not
    // call commit(), which arms Android recovery via Binder while holding the lock.
    private static void journalOnly(Context c,JSONObject s,long expiresAt) throws Exception {
        AlarmIdentity.revisions(s,state(c));
        byte[] bytes=s.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if(bytes.length>2_000_000) throw new IllegalStateException("Alarm storage limit reached");
        android.util.AtomicFile f=file(c); java.io.FileOutputStream stream=null;
        try {
            stream=f.startWrite(); stream.write(bytes); stream.flush(); stream.getFD().sync();
            if(expiresAt>0&&System.currentTimeMillis()>expiresAt) throw new IllegalArgumentException("Request expired");
            f.finishWrite(stream);
        } catch(Exception e) { if(stream!=null) f.failWrite(stream); throw e; }
    }
    static synchronized JSONArray pendingPhoneDismissals(Context c) {
        try {
            JSONArray q=state(c).optJSONArray("_phoneDismissals");
            return q==null?new JSONArray():new JSONArray(q.toString());
        } catch(Exception e) { throw new IllegalStateException("Could not read dismissal outbox",e); }
    }
    static synchronized JSONObject claimPhoneDismissal(Context c,String requestId) {
        try {
            JSONObject s=state(c); JSONArray q=s.optJSONArray("_phoneDismissals");
            if(q==null||requestId==null) return null;
            for(int i=0;i<q.length();i++) {
                JSONObject item=q.getJSONObject(i);
                if(!requestId.equals(item.optString("requestId"))) continue;
                long expiry=item.optLong("expiresAt",0); int attempts=Math.max(0,item.optInt("attempts",0));
                if(expiry<=System.currentTimeMillis()) return null;
                item.put("attempts",attempts==Integer.MAX_VALUE?attempts:attempts+1); journalOnly(c,s,expiry);
                return new JSONObject(item.toString());
            }
            return null;
        } catch(Exception e) { throw new IllegalStateException("Could not claim dismissal outbox item",e); }
    }
    static synchronized void removePhoneDismissal(Context c,String requestId) {
        try {
            JSONObject s=state(c); JSONArray q=s.optJSONArray("_phoneDismissals");
            if(q==null||requestId==null) return;
            for(int i=0;i<q.length();i++) if(requestId.equals(q.getJSONObject(i).optString("requestId"))) {
                q.remove(i); journalOnly(c,s,0); return;
            }
        } catch(Exception e) { throw new IllegalStateException("Could not remove dismissal outbox item",e); }
    }
    /** Exact-occurrence command; never matches a prior session by alarm ID or time. */
    static synchronized boolean wearDismissOccurrence(Context c,long phoneId,String occurrence,long expiresAt) {
        if(phoneId<=0||!occurrenceId(occurrence)||expiresAt<=System.currentTimeMillis()) return false;
        try {
            JSONObject s=state(c), a=find(s.getJSONArray("alarms"),phoneId);
            if(a==null||a.optBoolean("_phoneFallback")) return false;
            if(occurrence.equals(a.optString("_lastDismissedOccurrenceId"))) return true;
            long now=System.currentTimeMillis(); JSONObject session=a.optJSONObject("_active");
            String boot=bootIdentity();
            boolean live=session!=null&&!boot.isEmpty()&&boot.equals(session.optString("bootId"))
                &&remainingSessionMillis(session)>0&&occurrence.equals(session.optString("occurrenceId"));
            long due=a.optLong("_nextAt",0);
            boolean queued=a.optBoolean("enabled")&&occurrence.equals(a.optString("_token"))
                &&due>0&&due<=now&&now-due<RING_TIMEOUT;
            if(!live&&!queued) return false;
            JSONObject cancelled=queued?new JSONObject(a.toString()):null;
            if(live) a.remove("_active");
            if(queued) {
                a.remove("_token"); a.remove("_nextAt"); a.remove("_snoozeAt"); a.remove("_snoozeUsed");
                a.remove("_immediate");
                if(a.getJSONArray("days").length()>0) {
                    if(a.has("_scheduledDate")) a.put("_lastOccurrenceDate",a.getString("_scheduledDate"));
                    // The old generation's recovery wakeup repairs this durably.
                    a.put("_retryAt",now+1000);
                }
            }
            if(a.getJSONArray("days").length()==0&&!a.has("_active")) a.put("enabled",false);
            a.put("_lastDismissedOccurrenceId",occurrence);
            s.put("_wearRevision",Math.addExact(s.optLong("_wearRevision",0),1));
            journalOnly(c,s,expiresAt);
            // Run Binder and publisher callbacks only after leaving the store lock.
            new Thread(() -> {
                synchronized(AlarmStore.class) { /* wait for durable mutation */ }
                try { if(cancelled!=null) cancel(c,cancelled); } catch(RuntimeException ignored) { }
                // Notification tags are per alarm, not per session. Check under
                // the store lock so a newly fired session cannot be canceled.
                if(live) try {
                    synchronized(AlarmStore.class) {
                        JSONObject current=find(state(c).getJSONArray("alarms"),phoneId);
                        if(current==null||!current.has("_active"))
                            c.getSystemService(NotificationManager.class).cancel("alarm:"+phoneId,11);
                    }
                } catch(Exception failure) { android.util.Log.w("OpenClock","Could not clear dismissed alarm notification",failure); }
                try { refreshService(c); } catch(RuntimeException ignored) { }
                try { WearSync.afterCommit(c); } catch(RuntimeException ignored) { }
            },"alarm-dismiss-notify").start();
            return true;
        } catch(Exception e) { throw new IllegalStateException("Could not dismiss phone occurrence",e); }
    }
    private static int bootCount(Context c) {
        return android.provider.Settings.Global.getInt(c.getContentResolver(),android.provider.Settings.Global.BOOT_COUNT,-1);
    }
    static long remainingSessionMillis(JSONObject session) {
        long age=session.has("startedElapsed")?android.os.SystemClock.elapsedRealtime()-session.optLong("startedElapsed")
            :System.currentTimeMillis()-session.optLong("startedAt");
        long duration=Math.max(0,Math.min(RING_TIMEOUT,session.optLong("durationMillis",RING_TIMEOUT)));
        return age<0?0:Math.max(0,duration-age);
    }
    static boolean validSession(Context c,JSONObject session,long now) {
        return session.optInt("bootCount",-2)==bootCount(c)&&remainingSessionMillis(session)>0;
    }
    private static PendingIntent recovery(Context c,int flags) {
        return PendingIntent.getBroadcast(c,0,new Intent(c,AlarmReceiver.class).setAction("com.openclock.RECOVER")
            .setData(Uri.parse("openclock://recovery")),flags|PendingIntent.FLAG_IMMUTABLE);
    }
    private static void armRecovery(Context c,JSONObject s) throws Exception {
        long now=System.currentTimeMillis(), at=Long.MAX_VALUE;
        if(s.has("_phoneStaged")&&!canScheduleExactAlarms(c))
            throw new SecurityException("Allow Alarms & reminders to recover phone fallback registrations");
        if(s.has("_phoneStaged")) at=now+30_000;
        long phoneRetry=s.optLong("_phoneRetryAt",0);
        if(s.has("_phoneDesired")&&phoneRetry>0)
            at=Math.min(at,phoneRetry<=now?now+RETRY_DELAY:Math.max(now+1000,phoneRetry));
        JSONArray requests=s.optJSONArray("_watchSnoozes");
        if(requests!=null) for(int i=0;i<requests.length();i++)
            if("pending".equals(requests.getJSONObject(i).optString("state"))) at=Math.min(at,now+30_000);
        JSONArray as=s.getJSONArray("alarms");
        for(int i=0;i<as.length();i++) {
            JSONObject a=as.getJSONObject(i), session=a.optJSONObject("_active");
            if(session!=null&&validSession(c,session,now)) at=Math.min(at,now+30_000);
            if(a.optBoolean("enabled")&&a.has("_token")&&a.optLong("_nextAt")>0)
                at=Math.min(at,Math.max(now+30_000,a.optLong("_nextAt")+30_000));
            long retryAt=a.optLong("_retryAt",0);
            if(a.optBoolean("enabled")&&retryAt>0) {
                // A failed retry commit leaves the old deadline overdue. Back off
                // even then: persistence failure must not create a one-second loop.
                at=Math.min(at,retryAt<=now?now+RETRY_DELAY:Math.max(now+1000,retryAt));
            }
        }
        // Never block disabling/deleting/dismissing when exact access was revoked.
        if(at==Long.MAX_VALUE||!canScheduleExactAlarms(c)) {
            PendingIntent pi=recovery(c,PendingIntent.FLAG_NO_CREATE);
            if(pi!=null) { c.getSystemService(AlarmManager.class).cancel(pi); pi.cancel(); }
            return;
        }
        PendingIntent show=PendingIntent.getActivity(c,0,new Intent(c,MainActivity.class),PendingIntent.FLAG_IMMUTABLE);
        c.getSystemService(AlarmManager.class).setAlarmClock(new AlarmManager.AlarmClockInfo(at,show),recovery(c,PendingIntent.FLAG_UPDATE_CURRENT));
    }
    static synchronized void expireSessions(Context c) throws Exception {
        JSONObject s=state(c); JSONArray as=s.getJSONArray("alarms"); boolean dirty=false;
        long now=System.currentTimeMillis();
        for(int i=0;i<as.length();i++) {
            JSONObject a=as.getJSONObject(i), session=a.optJSONObject("_active");
            if(session!=null&&!validSession(c,session,now)) {
                a.remove("_active"); dirty=true;
                if(a.getJSONArray("days").length()==0||a.optBoolean("_phoneRetired")) a.put("enabled",false);
            }
        }
        if(dirty) {
            commit(c,s);
            for(int i=0;i<as.length();i++) if(!as.getJSONObject(i).has("_active"))
                c.getSystemService(NotificationManager.class).cancel("alarm:"+as.getJSONObject(i).optLong("id"),11);
            WearSync.afterPhoneFallbackOccurrence(c);
            try { retryPhoneDesired(c); } catch(Exception e) { AlarmNotifications.warning(c,message(e)); }
        }
    }
    static synchronized void recoverPending(Context c) {
        try {
            cleanupPhoneStaged(c);
            // Do not churn all future generations every 30 seconds. Only consume
            // due persisted generations; the normal restore path handles time changes.
            JSONObject journal=state(c); JSONArray as=journal.getJSONArray("alarms"); long now=System.currentTimeMillis();
            boolean retry=false;
            for(int i=0;i<as.length();i++) {
                JSONObject a=as.getJSONObject(i);
                if(a.optBoolean("enabled")&&a.has("_token")&&a.optLong("_nextAt")<=now
                        &&fire(c,a.optLong("id"),a.optString("_token")))
                    AlarmPresentation.local(c,a.optLong("id"));
                if(a.optBoolean("enabled")&&a.optLong("_retryAt",Long.MAX_VALUE)<=now)
                    retry=true;
            }
            if(journal.has("_phoneDesired")&&journal.optLong("_phoneRetryAt",Long.MAX_VALUE)<=now)
                retryPhoneDesired(c);
            // A weekly alarm whose next registration failed must not depend on the
            // user opening the app. Retry no more often than RETRY_DELAY on failure.
            if(retry) rescheduleAll(c);
            recoverRinging(c);
        } catch(Exception e) { AlarmNotifications.warning(c,message(e)); }
    }
    static synchronized void recoverRinging(Context c) {
        WearSync.recoverSnoozes(c);
        try {
            expireSessions(c);
            try { armRecovery(c,state(c)); } catch(Exception unavailable) { AlarmNotifications.warning(c,message(unavailable)); }
            JSONArray sessions=active(c); if(sessions.length()==0) return;
            try { c.startForegroundService(new Intent(c,RingingService.class)); }
            catch(RuntimeException blocked) {
                for(int i=0;i<sessions.length();i++) {
                    JSONObject a=sessions.getJSONObject(i);
                    AlarmNotifications.audibleFallback(c,a);
                }
                AlarmNotifications.warning(c,"Android blocked continuous ringing. Open the alarm notification for controls.");
            }
        } catch(Exception e) { AlarmNotifications.warning(c,message(e)); }
    }
    static void refreshService(Context c) {
        // Only a running service receives this private, in-process invalidation.
        Intent i=new Intent("com.openclock.REFRESH").setPackage(c.getPackageName()); c.sendBroadcast(i);
    }
    /** Preserve legacy local pending snoozes as visible one-shots, retaining their token. */
    private static JSONObject migrateLegacyWatchSnoozes(Context c) throws Exception {
        JSONObject s=state(c); JSONArray rows=s.getJSONArray("alarms"); boolean changed=false;
        for(int i=0;i<rows.length();i++) {
            JSONObject a=rows.getJSONObject(i);
            if(!a.optBoolean("_phoneFallback")||a.has("_active")||!a.has("_token")||!a.has("_snoozeAt")||!localPhoneSnooze(a)) continue;
            long at=a.getLong("_snoozeAt");
            // Unknown old records with no marker/import provenance remain protected and visible.
            if(!a.optBoolean("_phoneLocalSnooze")) {
                if(!"Ambiguous legacy snooze ownership; retained".equals(a.optString("_error"))) { a.put("_error","Ambiguous legacy snooze ownership; retained"); changed=true; }
                continue;
            }
            if(occurrenceId(a.optString("_phoneOccurrenceId"))) a.put("_watchLegacyOrigin",new JSONObject()
                .put("node",a.optString("_phoneNode")).put("epoch",a.optString("_phoneEpoch")).put("id",a.optLong("_phoneId"))
                .put("occurrenceId",a.getString("_phoneOccurrenceId")));
            List<String> remove=new ArrayList<>(); Iterator<String> keys=a.keys();
            while(keys.hasNext()) { String k=keys.next(); if(k.startsWith("_phone")) remove.add(k); }
            for(String k:remove) a.remove(k);
            a.remove("_targetAt"); // A legacy watch-only branch is not the phone's original fixed schedule.
            java.time.ZonedDateTime date=java.time.Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault());
            a.put("days",new JSONArray()).put("date",date.toLocalDate().toString()).put("hour",date.getHour()).put("minute",date.getMinute())
                .put("_watchOnlySnooze",true); changed=true;
        }
        if(changed) commit(c,s);
        return s;
    }
    private static String legacyConsumed(JSONArray rows,String node,String epoch,long id) throws Exception {
        String found="";
        for(int i=0;i<rows.length();i++) {
            JSONObject origin=rows.getJSONObject(i).optJSONObject("_watchLegacyOrigin");
            if(origin==null||!node.equals(origin.optString("node"))||!epoch.equals(origin.optString("epoch"))||id!=origin.optLong("id")) continue;
            String occurrence=origin.optString("occurrenceId"); if(!occurrenceId(occurrence)) continue;
            if(!found.isEmpty()&&!found.equals(occurrence)) return "";
            found=occurrence;
        }
        return found;
    }
    static synchronized JSONObject mirrorSnoozeTemplate(Context c,JSONObject identity,JSONObject mirror) throws Exception {
        if(identity==null||!SnoozeProtocol.uuid(identity.optString("occurrenceId"))) return null;
        JSONArray rows=state(c).getJSONArray("alarms"); JSONObject found=null;
        for(int i=0;i<rows.length();i++) {
            JSONObject row=rows.getJSONObject(i), active=row.optJSONObject("_active");
            String occurrence=active==null?row.optString("_phoneOccurrenceId"):active.optString("occurrenceId");
            if(!row.optBoolean("_phoneFallback")||!identity.optString("node").equals(row.optString("_phoneNode"))
                ||!identity.optString("epoch").equals(row.optString("_phoneEpoch"))||identity.optLong("id")!=row.optLong("_phoneId")
                ||!identity.getString("occurrenceId").equals(occurrence)) continue;
            if(found!=null||row.optBoolean("_phoneSnoozeCountUnknown")) return null;
            if(active==null&&row.optBoolean("_phoneImportedSnooze")&&!row.has("_snoozeUsed")) return null;
            found=new JSONObject(mirror.toString());
            for(String key:new String[]{"label","sound","vibrate","vibrationPattern","snoozeEnabled","snoozeMinutes","snoozeCount"})
                if(row.has(key)) found.put(key,row.get(key));
            found.put("snoozeUsed",active==null?row.optInt("_snoozeUsed"):active.optInt("snoozeUsed"));
        }
        return found;
    }
    /** Retain uncertain intents and unapplied receipts. Resolved history is not a
     * lifetime quota; keep only the per-fallback proof still needed by lineage. */
    private static void compactWatchSnoozes(JSONObject s,long now) throws Exception {
        JSONArray requests=s.optJSONArray("_watchSnoozes"); if(requests==null) return;
        JSONArray rows=s.getJSONArray("alarms");
        long floor=s.optLong("_watchSnoozeClosedThrough",0);
        for(int i=requests.length()-1;i>=0;i--) {
            JSONObject r=requests.getJSONObject(i); String status=r.optString("state");
            if(!"confirmed".equals(status)&&!"superseded".equals(status)&&!"expired".equals(status)&&!"branched".equals(status)) continue;
            long created=r.optLong("createdAt",Long.MAX_VALUE);
            if(created<=0||created>now-RING_TIMEOUT-60_000) continue;
            JSONObject template=r.optJSONObject("template");
            long sourceEnd=Math.max(created+RING_TIMEOUT+60_000,template==null?0:template.optLong("expiresAt"));
            if(sourceEnd>now) continue;
            JSONObject source=find(rows,r.optLong("localId"));
            JSONObject active=source==null?null:source.optJSONObject("_active");
            if(active!=null&&r.optString("localToken").equals(active.optString("token"))) continue;
            if("branched".equals(status)&&r.has("request")&&!r.has("receipt")) {
                // Preserve status lookup/correlation throughout the uncertainty window,
                // and as long as an independent branch still has a live generation.
                JSONObject branch=find(rows,r.optLong("branchId"));
                if(created>now-SnoozeProtocol.LOOKUP_RETENTION||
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
    static synchronized JSONObject beginWatchSnooze(Context c,JSONObject template,long localId,String token,JSONObject identity,int minutes) throws Exception {
        if(minutes<1||minutes>1440) throw new IllegalArgumentException("Invalid snooze interval");
        JSONObject s=state(c); compactWatchSnoozes(s,System.currentTimeMillis());
        JSONArray requests=s.optJSONArray("_watchSnoozes");
        if(requests==null) { requests=new JSONArray(); s.put("_watchSnoozes",requests); }
        for(int i=0;i<requests.length();i++) {
            JSONObject r=requests.getJSONObject(i);
            if("superseded".equals(r.optString("state"))) continue;
            if(localId==r.optLong("localId")&&token.equals(r.optString("localToken"))) return new JSONObject(r.toString());
            if(identity!=null&&SnoozeProtocol.uuid(identity.optString("occurrenceId"))&&identity.optString("node").equals(r.optString("node"))&&identity.optString("epoch").equals(r.optString("epoch"))
                &&identity.optLong("id")==r.optLong("phoneId")&&identity.optString("occurrenceId").equals(r.optString("occurrenceId"))) return new JSONObject(r.toString());
        }
        if(requests.length()>=SnoozeProtocol.CAPACITY) throw new IllegalStateException("Watch snooze receipt capacity reached; original alarm retained");
        if(localId>0) {
            JSONObject live=active(c,localId,token);
            if(live==null||!canSnooze(live)) throw new IllegalArgumentException("Snooze unavailable");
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
            JSONObject request=new JSONObject().put("version",2).put("requestId",r.getString("requestId"))
                .put("owner",identity.getString("node")).put("epoch",identity.getString("epoch"))
                .put("id",identity.getLong("id")).put("token",identity.getString("token"))
                .put("occurrenceId",identity.getString("occurrenceId")).put("minutes",minutes).put("issuedAt",r.getLong("createdAt"));
            if(SnoozeProtocol.uuid(identity.optString("token"))&&SnoozeProtocol.uuid(identity.optString("occurrenceId"))) {
                SnoozeProtocol.validate(request); r.put("request",request);
            }
        }
        requests.put(r); commit(c,s); return new JSONObject(r.toString()).put("fresh",true);
    }
    static synchronized JSONArray watchSnoozeRequests(Context c) throws Exception {
        JSONArray a=state(c).optJSONArray("_watchSnoozes"); return a==null?new JSONArray():new JSONArray(a.toString());
    }
    private static JSONObject watchRequest(JSONObject s,String id) throws Exception {
        JSONArray a=s.optJSONArray("_watchSnoozes");
        if(a!=null) for(int i=0;i<a.length();i++) if(id.equals(a.getJSONObject(i).optString("requestId"))) return a.getJSONObject(i);
        throw new IllegalArgumentException("Unknown watch snooze");
    }
    /** Close only this exact local session/occurrence. No generic phone dismissal. */
    private static List<JSONObject> closeWatchSnoozeSource(JSONObject s,JSONObject r) throws Exception {
        List<JSONObject> obsolete=new ArrayList<>(); JSONArray rows=s.getJSONArray("alarms");
        for(int i=0;i<rows.length();i++) {
            JSONObject a=rows.getJSONObject(i), live=a.optJSONObject("_active");
            boolean anchor=a.optLong("id")==r.optLong("localId")&&live!=null&&r.getString("localToken").equals(live.optString("token"));
            boolean owner=a.optBoolean("_phoneFallback")&&r.optString("node").equals(a.optString("_phoneNode"))
                &&r.optString("epoch").equals(a.optString("_phoneEpoch"))&&r.optLong("phoneId")==a.optLong("_phoneId");
            String occurrence=r.optString("occurrenceId","");
            boolean linked=owner&&SnoozeProtocol.uuid(occurrence)&&live!=null&&occurrence.equals(live.optString("occurrenceId"));
            boolean queued=owner&&SnoozeProtocol.uuid(occurrence)&&occurrence.equals(a.optString("_phoneOccurrenceId"))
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
            if(a.optBoolean("_phoneFallback")&&SnoozeProtocol.uuid(occurrence)) a.put("_phoneConsumedOccurrenceId",occurrence);
            if(a.getJSONArray("days").length()==0||a.optBoolean("_phoneRetired")) a.put("enabled",false);
        }
        return obsolete;
    }
    static synchronized JSONObject completeWatchSnooze(Context c,String requestId,JSONObject receipt,boolean mirrorStillActive) throws Exception {
        JSONObject s=state(c), r=watchRequest(s,requestId); String prior=r.getString("state");
        if(receipt!=null) {
            JSONObject request=r.optJSONObject("request");
            if(request==null||!SnoozeProtocol.same(request,receipt)||!SnoozeProtocol.uuid(receipt.optString("nextOccurrenceId"))
                ||request.getString("occurrenceId").equals(receipt.optString("nextOccurrenceId"))
                ||SnoozeProtocol.integer(receipt,"snoozeAt")<=0||SnoozeProtocol.integer(receipt,"revision")<0
                ||SnoozeProtocol.integer(receipt,"snoozeUsed")<1||SnoozeProtocol.integer(receipt,"snoozeUsed")>Integer.MAX_VALUE)
                throw new IllegalArgumentException("Invalid snooze receipt");
            r.put("receipt",new JSONObject(receipt.toString()));
            // A late positive receipt never deletes or changes the independent watch branch.
            if("branched".equals(prior)||"confirmed".equals(prior)) { commit(c,s); return new JSONObject(r.toString()); }
            if(!r.optString("node").equals(s.optString("_phoneNode"))||!r.optString("epoch").equals(s.optString("_phoneEpoch"))) {
                // A retired publisher's receipt cannot restore its phone-owned schedule.
                // Preserve the user's pending snooze as an independent branch instead.
                commit(c,s); return completeWatchSnooze(c,requestId,null,mirrorStillActive);
            }
            JSONObject accepted=s.optJSONObject("_phoneAccepted");
            if(accepted!=null&&s.optLong("_phoneRevision",-1)>=receipt.getLong("revision")) {
                JSONObject authoritative=find(accepted.getJSONArray("alarms"),r.getLong("phoneId"));
                boolean current=authoritative!=null&&authoritative.optBoolean("enabled")
                    &&receipt.getString("nextOccurrenceId").equals(authoritative.optString("occurrenceId"))
                    &&receipt.getLong("snoozeAt")==authoritative.optLong("snoozedUntil");
                if(!current) {
                    // A later deletion/edit/active generation supersedes this old receipt.
                    r.put("state","superseded"); commit(c,s); return new JSONObject(r.toString());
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
                r.put("state","confirmed"); commit(c,s); return new JSONObject(r.toString());
            }
            boolean cancelled=old!=null&&r.getString("localToken").equals(old.optString("_lastDismissedSessionToken"));
            JSONArray dismissed=s.optJSONArray("_mirrorDismissals");
            if(dismissed!=null) for(int i=0;i<dismissed.length();i++) {
                JSONObject marker=dismissed.getJSONObject(i);
                if(r.optLong("phoneId")==marker.optLong("id")&&r.optString("phoneToken").equals(marker.optString("token"))) cancelled=true;
            }
            if(cancelled||(live!=null&&!r.optString("occurrenceId").equals(live.optString("occurrenceId")))) {
                r.put("state","superseded"); commit(c,s); return new JSONObject(r.toString());
            }
            if(receipt.getLong("snoozeAt")<=System.currentTimeMillis()-RING_TIMEOUT) {
                r.put("state","superseded"); commit(c,s); return new JSONObject(r.toString());
            }
            JSONObject replacement;
            if(old==null) {
                int fallbackCount=0; for(int i=0;i<rows.length();i++) if(rows.getJSONObject(i).optBoolean("_phoneFallback")) fallbackCount++;
                if(rows.length()>=500||fallbackCount>=350) {
                    r.put("fallbackError","Fallback capacity reached; original mirror retained"); commit(c,s); return new JSONObject(r.toString());
                }
                JSONObject phoneAlarm=accepted==null?null:find(accepted.getJSONArray("alarms"),r.getLong("phoneId"));
                JSONObject input=new JSONObject((phoneAlarm==null?r.getJSONObject("template"):phoneAlarm).toString()); input.remove("groupId");
                input.put("enabled",true);
                replacement=canonical(input,null,s.getLong("nextId"),s.getJSONArray("groups"));
                if(phoneAlarm!=null) importFixedSchedule(phoneAlarm,replacement);
                AlarmIdentity.fallback(replacement,phoneAlarm==null?new JSONObject():phoneAlarm);
                s.put("nextId",s.getLong("nextId")+1);
            } else replacement=new JSONObject(old.toString());
            // These describe the imported ORIGINAL ring, not the receipt's new generation.
            replacement.remove("_phoneActiveExpiresAt"); replacement.remove("_phoneActiveToken"); replacement.remove("_phoneFirstAt");
            replacement.put("_phoneSnoozeReceipt",new JSONObject(receipt.toString()));
            replacement.remove("_active"); replacement.remove("_phoneLocalSnooze"); replacement.remove("_phoneRetired"); replacement.remove("_phoneSnoozeCountUnknown");
            String signature=replacement.getInt("hour")+":"+replacement.getInt("minute")+":"+replacement.optString("date")+":"+replacement.getJSONArray("days").toString();
            if(replacement.getJSONArray("days").length()==0) signature+=":"+receipt.getLong("snoozeAt");
            replacement.put("_phoneSignature",signature);
            replacement.put("enabled",true).put("_phoneFallback",true).put("_phoneNode",r.getString("node"))
                .put("_phoneEpoch",r.getString("epoch")).put("_phoneId",r.getLong("phoneId"))
                .put("_phoneConsumedOccurrenceId",r.getString("occurrenceId")).put("_phoneImportedSnooze",true)
                .put("_phoneOccurrenceId",receipt.getString("nextOccurrenceId")).put("_snoozeAt",receipt.getLong("snoozeAt"))
                .put("_phoneSourceSnooze",receipt.getLong("snoozeAt")).put("_snoozeUsed",receipt.getInt("snoozeUsed"));
            try {
                requireAccess(c); prepare(c,replacement,System.currentTimeMillis(),true);
            } catch(Exception failure) {
                // The receipt is durable, but a failed registration must keep the original ring.
                JSONObject stagedState=state(c);
                if(stagedState.has("_phoneStaged")) s.put("_phoneStaged",stagedState.getJSONArray("_phoneStaged"));
                s.put("_wearRevision",stagedState.optLong("_wearRevision",0));
                r.put("fallbackError",message(failure)); commit(c,s); return new JSONObject(r.toString());
            }
            try {
                JSONObject stagedState=state(c); JSONArray staged=stagedState.optJSONArray("_phoneStaged");
                if(staged==null) staged=new JSONArray();
                if(old!=null&&old.has("_token")) staged.put(new JSONObject().put("id",old.getLong("id")).put("_token",old.getString("_token")));
                s.put("_phoneStaged",staged).put("_wearRevision",stagedState.optLong("_wearRevision",0));
                if(old==null) rows.put(replacement); else rows.put(index(rows,old.getLong("id")),replacement);
                r.put("state","confirmed"); r.remove("fallbackError"); commit(c,s);
            } catch(Exception failure) { cancel(c,replacement); throw failure; }
            if(old!=null) cancel(c,old);
            try { cleanupPhoneStaged(c); } catch(Exception failure) { AlarmNotifications.warning(c,"Snooze committed; obsolete token cleanup pending"); }
            return new JSONObject(r.toString());
        }
        if(!"pending".equals(prior)) return new JSONObject(r.toString());
        long localId=r.getLong("localId"); boolean mirrorDismissed=false;
        JSONArray markers=s.optJSONArray("_mirrorDismissals");
        if(markers!=null) for(int i=0;i<markers.length();i++) {
            JSONObject marker=markers.getJSONObject(i);
            if(r.optLong("phoneId")==marker.optLong("id")&&r.getString("localToken").equals(marker.optString("token"))) mirrorDismissed=true;
        }
        JSONObject source=find(s.getJSONArray("alarms"),localId);
        boolean explicitlyDismissed=source!=null&&r.getString("localToken").equals(source.optString("_lastDismissedSessionToken"));
        if(explicitlyDismissed||mirrorDismissed) {
            r.put("state","superseded"); commit(c,s); return new JSONObject(r.toString());
        }
        JSONArray rows=s.getJSONArray("alarms");
        int enabled=0; for(int i=0;i<rows.length();i++) if(rows.getJSONObject(i).optBoolean("enabled")) enabled++;
        if(rows.length()>=500||enabled>=450) throw new IllegalStateException("Alarm capacity reached; original alarm retained");
        JSONObject input=new JSONObject(r.getJSONObject("template").toString());
        input.remove("groupId"); input.remove("date"); input.put("days",new JSONArray()).put("enabled",true);
        long id=s.getLong("nextId"), at=r.getLong("createdAt")+r.getInt("minutes")*60_000L;
        if(at<=System.currentTimeMillis()-RING_TIMEOUT) {
            r.put("state","expired").put("error","Snooze missed while watch unavailable"); commit(c,s); return new JSONObject(r.toString());
        }
        java.time.ZonedDateTime date=java.time.Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault());
        input.put("hour",date.getHour()).put("minute",date.getMinute()).put("date",date.toLocalDate().toString());
        JSONObject branch=canonical(input,null,id,s.getJSONArray("groups"));
        branch.put("_watchOnlySnooze",true).put("_watchSnoozeRequest",requestId).put("_snoozeAt",at).put("_snoozeUsed",r.getInt("used")+1);
        requireAccess(c); prepare(c,branch,System.currentTimeMillis());
        try {
            rows.put(branch); s.put("nextId",id+1);
            closeWatchSnoozeSource(s,r);
            r.put("state","branched").put("branchId",id).put("branchAt",at);
            commit(c,s);
        } catch(Exception failure) { cancel(c,branch); throw failure; }
        try { cleanupPhoneStaged(c); } catch(Exception failure) { AlarmNotifications.warning(c,"Snooze committed; obsolete token cleanup pending"); }
        return new JSONObject(r.toString());
    }
    /** Scheduler-backed fallback presentation; never reconstruct schedules from the cache. */
    static synchronized JSONArray phoneFallbackAlarms(Context c) throws Exception {
        return phoneFallbackAlarms(state(c).getJSONArray("alarms"));
    }
    private static JSONArray phoneFallbackAlarms(JSONArray rows) throws Exception {
        JSONArray result=new JSONArray();
        for(int i=0;i<rows.length();i++) {
            JSONObject a=rows.getJSONObject(i);
            if(!a.optBoolean("_phoneFallback")) continue;
            if(!a.optBoolean("enabled")&&!a.has("_active")&&!a.has("_token")&&!a.has("_error")) continue;
            JSONObject view=publicAlarm(a).put("phoneId",a.optLong("_phoneId")).put("phoneNode",a.optString("_phoneNode"))
                .put("phoneEpoch",a.optString("_phoneEpoch")).put("occurrenceId",a.optString("_phoneOccurrenceId"))
                .put("ringing",a.has("_active")).put("uncertain",a.optBoolean("_phoneRetired")||a.optBoolean("_phoneSnoozeCountUnknown")||a.has("_error"));
            if(a.has("_active")) view.put("uncertain",true);
            result.put(view);
        }
        return result;
    }
    private AlarmStore() {}
}
