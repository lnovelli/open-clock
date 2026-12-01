package com.openclock;

import android.app.NotificationManager;
import android.content.Context;
import org.json.*;
import java.time.ZoneId;
import java.util.*;

final class AlarmPhoneFallback {
    /** Watch caller: hidden phone rows share the device-protected alarm journal,
     * local ID namespace, generation tokens, recovery and registration protocol. */
    static void syncPhoneFallback(Context c, String node, JSONObject snapshot) throws Exception {
        synchronized(AlarmStore.class) {
            AlarmPhoneFallback.cleanupPhoneStaged(c);
            String epoch=snapshot.getString("epoch"); long revision=snapshot.getLong("revision"), published=snapshot.getLong("updatedAt");
            if(node.isEmpty()||!epoch.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")||revision<0||published<=0)
                throw new IllegalArgumentException("Invalid phone snapshot identity");
            JSONObject s=AlarmStoreRepository.state(c); JSONArray rows=s.getJSONArray("alarms"), input=snapshot.getJSONArray("alarms");
            if(input.length()>500) throw new IllegalArgumentException("Too many phone alarms");
            boolean same=node.equals(s.optString("_phoneNode"))&&epoch.equals(s.optString("_phoneEpoch"));
            if(!AlarmPhoneFallback.phoneSnapshotAllowed(s,node,epoch,revision,published)) throw new IllegalArgumentException("Stale or retired phone snapshot");
            if(same&&(revision<s.optLong("_phoneRevision",-1)||(revision==s.optLong("_phoneRevision",-1)
                    &&published<s.optLong("_phonePublished",0)))) return;
            Set<Long> ids=new HashSet<>(); Set<String> sourceUuids=new HashSet<>(); List<JSONObject> source=new ArrayList<>();
            // Validate the entire input before changing registrations or state.
            for(int i=0;i<input.length();i++) {
                JSONObject row=input.getJSONObject(i); long id=AlarmStoreCodec.integer(row,"id",0,1,Long.MAX_VALUE);
                if(!ids.add(id)||!(row.opt("enabled") instanceof Boolean)||
                        !(row.opt("uuid") instanceof String)||!AlarmIdentity.uuid(row.getString("uuid")))
                    throw new IllegalArgumentException("Invalid phone alarms");
                JSONObject clean=new JSONObject(row.toString()); clean.put("groupId",JSONObject.NULL);
                JSONObject validated=AlarmStoreCodec.canonical(clean,null,1,new JSONArray());
                AlarmStoreCodec.importFixedSchedule(row,validated);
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
                long next=AlarmStoreCodec.integer(row,"nextTriggerAt",0,0,Long.MAX_VALUE);
                long snooze=AlarmStoreCodec.integer(row,"snoozedUntil",0,0,Long.MAX_VALUE);
                if(validated.has("_targetAt")&&next>0&&next!=(snooze>0?snooze:validated.getLong("_targetAt")))
                    throw new IllegalArgumentException("Inconsistent fixed instant in phone snapshot");
                validated.put("_sourceId",id).put("_sourceNext",next).put("_sourceSnooze",snooze);
                String pendingId=row.optString("occurrenceId","");
                String dismissedId=row.optString("lastDismissedOccurrenceId","");
                if(AlarmStoreRepository.occurrenceId(pendingId)) validated.put("_sourceOccurrenceId",pendingId);
                if(AlarmStoreRepository.occurrenceId(dismissedId)) validated.put("_sourceDismissedId",dismissedId);
                if(row.has("snoozeLineage")) {
                    JSONArray lineage=row.getJSONArray("snoozeLineage");
                    if(lineage.length()>AlarmStore.PHONE_SNOOZE_LINEAGE_LIMIT) throw new IllegalArgumentException("Invalid phone snooze lineage");
                    Set<String> origins=new HashSet<>();
                    for(int j=0;j<lineage.length();j++) {
                        JSONObject transition=lineage.getJSONObject(j);
                        if(AlarmStoreCodec.integer(transition,"version",0,1,1)!=1||
                                !AlarmStoreRepository.occurrenceId(transition.optString("occurrenceId"))||
                                !AlarmStoreRepository.occurrenceId(transition.optString("sessionToken"))||
                                !AlarmStoreRepository.occurrenceId(transition.optString("nextOccurrenceId"))||
                                transition.optString("occurrenceId").equals(transition.optString("nextOccurrenceId"))||
                                !origins.add(transition.optString("occurrenceId"))||
                                AlarmStoreCodec.integer(transition,"snoozeAt",0,1,Long.MAX_VALUE)<=0||
                                AlarmStoreCodec.integer(transition,"snoozeUsed",0,1,Integer.MAX_VALUE)<=0)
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
                AlarmPhoneFallback.retirePhoneEpoch(s,desiredNode,previousDesired.optString("epoch"));
            if(!same) AlarmPhoneFallback.retirePhoneEpoch(s,s.optString("_phoneNode"),s.optString("_phoneEpoch"));
            long now=System.currentTimeMillis();
            s.put("_phoneDesired",new JSONObject(snapshot.toString())).put("_phoneDesiredNode",node)
                .put("_phoneRetryAt",now+30_000);
            AlarmStoreRepository.commit(c,s);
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
                        if(AlarmPhoneFallback.protectRemovedPhoneOccurrence(old,now)) {
                            AlarmPhoneFallback.retirePhoneFuture(old,now,obsolete);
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
                        AlarmPhoneFallback.applyPhoneSnoozeCount(old,active,src.optJSONArray("_sourceSnoozes"));
                        // A watch-local snooze/dismiss wins over a concurrently received
                        // phone transition. Keep the durable desired snapshot pending.
                        JSONArray lineage=src.optJSONArray("_sourceSnoozes");
                        String consumed=old.optString("_phoneConsumedOccurrenceId","");
                        if(lineage!=null&&AlarmStoreRepository.occurrenceId(consumed)) {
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
                        try { replacement=AlarmPhoneFallback.phoneSnoozeReplacement(c,src,old,active,now,registrations,activeHistory,node,epoch); }
                        catch(Exception failure) {
                            // Keep the old working occurrence and desired retry, but
                            // allow the independently accepted mirror snapshot to close.
                            old.put("_error",AlarmSchedule.message(failure)); pending=true; continue;
                        }
                        if(replacement!=null) {
                            if(replacement.has("_active")) throw new IllegalStateException("Invalid fallback replacement");
                            if(replacement.has("_token")) { installed.add(replacement); registrations++; }
                            if(old.has("_active")) closedNotifications.add(old.getLong("id"));
                            rows.put(AlarmStoreRepository.index(rows,old.getLong("id")),replacement); obsolete.add(old);
                            continue;
                        }
                    }
                    String dismissed=src.optString("_sourceDismissedId","");
                    if(old!=null&&!AlarmPhoneFallback.localPhoneSnooze(old)&&AlarmStoreRepository.occurrenceId(dismissed)) {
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
                                    try { AlarmSchedule.requireAccess(c); AlarmSchedule.prepare(c,old,now,true); installed.add(new JSONObject(old.toString())); }
                                    catch(Exception failure) { old.remove("_token"); old.remove("_nextAt"); old.put("_error",AlarmSchedule.message(failure)).put("_retryAt",now+AlarmStore.RETRY_DELAY); pending=true; }
                                } else old.put("enabled",false);
                                obsolete.add(before);
                            } else if(old.getJSONArray("days").length()==0||old.optBoolean("_phoneRetired")) old.put("enabled",false);
                        }
                    }
                    if(!src.getBoolean("enabled")) {
                        if(old!=null) {
                            if(AlarmPhoneFallback.protectRemovedPhoneOccurrence(old,now)) {
                                AlarmPhoneFallback.retirePhoneFuture(old,now,obsolete);
                                old.put("_phoneRetired",true); pending=true;
                            } else { rows.remove(AlarmStoreRepository.index(rows,old.getLong("id"))); obsolete.add(old); fallbackCount--; }
                        }
                        continue;
                    }
                    long target=src.getLong("_sourceNext"), snooze=src.getLong("_sourceSnooze");
                    if(target==0&&snooze>0&&snooze>now-AlarmStore.RING_TIMEOUT) target=snooze;
                    boolean oneShot=src.getJSONArray("days").length()==0;
                    String activeToken="", sourceOccurrence=src.optString("_sourceOccurrenceId",""); long activeExpires=0;
                    String consumed=old==null?"":old.optString("_phoneConsumedOccurrenceId","");
                    boolean suppressPending=(AlarmStoreRepository.occurrenceId(dismissed)&&dismissed.equals(sourceOccurrence))||
                            (AlarmStoreRepository.occurrenceId(consumed)&&consumed.equals(sourceOccurrence));
                    if(suppressPending) {
                        target=0; snooze=0; sourceOccurrence="";
                    }
                    if(snooze==0&&(!oneShot||target==0)&&active!=null) for(int j=0;j<active.length();j++) {
                        JSONObject session=active.optJSONObject(j);
                        if(session==null||session.optLong("id")!=phoneId) continue;
                        long started=session.optLong("startedAt",0), expires=session.optLong("expiresAt",0);
                        String token=session.optString("token");
                        if(token.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                                &&started>0&&started<=now&&now-started<AlarmStore.RING_TIMEOUT&&expires>now
                                &&expires>=started&&expires-started<=AlarmStore.RING_TIMEOUT+5_000) {
                            String imported=session.optString("occurrenceId","");
                            if((AlarmStoreRepository.occurrenceId(dismissed)&&dismissed.equals(imported))||
                                    (AlarmStoreRepository.occurrenceId(consumed)&&consumed.equals(imported))) break;
                            target=started; activeToken=token; activeExpires=expires;
                            sourceOccurrence=AlarmStoreRepository.occurrenceId(imported)?imported:"";
                        }
                        break;
                    }
                    if(oneShot&&suppressPending&&activeToken.isEmpty()) continue;
                    String signature=src.getInt("hour")+":"+src.getInt("minute")+":"+src.optString("date")+":"+src.getJSONArray("days").toString()+":"+src.optString("timeZone");
                    if(oneShot) signature+=":"+target;
                    if(old!=null&&!old.has("_active")&&old.optBoolean("_phoneImportedSnooze")
                            &&old.has("_token")&&snooze>0&&snooze==old.optLong("_snoozeAt")
                            &&sourceOccurrence.equals(old.optString("_phoneOccurrenceId"))
                            &&signature.equals(old.optString("_phoneSignature"))&&!old.has("_error")) {
                        for(String k:new String[]{"label","sound","vibrate","vibrationPattern","snoozeEnabled","snoozeMinutes","snoozeCount"}) old.put(k,src.get(k));
                        continue;
                    }
                    // A newer phone snapshot that changed the schedule and no longer
                    // reports a snooze authoritatively retires the old watch copy.
                    // Do not let either imported or locally created fallback snoozes
                    // keep the obsolete snoozedUntil value alive in the UI.
                    boolean editedSnoozeAway=old!=null&&snooze==0
                            &&!signature.equals(old.optString("_phoneSignature"))
                            &&old.has("_snoozeAt")&&old.optLong("_snoozeAt",0)>now;
                    if(old!=null&&!editedSnoozeAway&&AlarmPhoneFallback.protectPhoneOccurrence(old,now)) {
                        // The protected local occurrence represents this live phone
                        // occurrence too. Tombstone its token before a deferred retry,
                        // or dismissal would immediately replay the same occurrence.
                        JSONObject protectedSession=old.optJSONObject("_active");
                        String protectedId=protectedSession!=null?protectedSession.optString("occurrenceId",""):old.optString("_phoneOccurrenceId","");
                        if(!activeToken.isEmpty()&&AlarmStoreRepository.occurrenceId(sourceOccurrence)&&sourceOccurrence.equals(protectedId)) {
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
                        if(AlarmStoreRepository.occurrenceId(sourceOccurrence)&&(sourceOccurrence.equals(dismissed)||sourceOccurrence.equals(consumed))) {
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
                    if(AlarmStoreRepository.occurrenceId(consumed)) a.put("_phoneConsumedOccurrenceId",consumed);
                    if(target>0&&AlarmStoreRepository.occurrenceId(sourceOccurrence)) a.put("_phoneOccurrenceId",sourceOccurrence);
                    a.put("id",localId).put("_phoneFallback",true).put("_phoneNode",node).put("_phoneEpoch",epoch)
                        .put("_phoneId",phoneId).put("_phoneSignature",signature).put("_phoneSourceSnooze",snooze).put("_phoneFirstAt",target);
                    if(!activeToken.isEmpty()) a.put("_phoneActiveToken",activeToken).put("_phoneActiveExpiresAt",activeExpires);
                    try {
                        if(oneShot&&a.isNull("date")) {
                            if(target<=0) throw new IllegalArgumentException("Phone one-shot has no known occurrence time");
                            a.put("_occurrenceDate",java.time.Instant.ofEpochMilli(target).atZone(AlarmTimes.zone(a)).toLocalDate().toString());
                        }
                        AlarmSchedule.requireAccess(c);
                        // Bound old plus staged new generations, not just the final rows.
                        if(registrations>=450) throw new IllegalStateException("Phone fallback scheduling capacity reached");
                        if(!activeToken.isEmpty()&&activeHistory.length()>=4096) throw new IllegalStateException("Phone occurrence history capacity reached");
                        if(snooze>0&&snooze>now-AlarmStore.RING_TIMEOUT&&(target==0||target==snooze)) {
                            target=snooze; a.put("_snoozeAt",snooze).put("_phoneImportedSnooze",true);
                        }
                        // A first import can itself be a phone snooze/refire. Retain
                        // its committed count and distinguish it from a local snooze.
                        JSONArray sourceLineage=src.optJSONArray("_sourceSnoozes");
                        if(sourceLineage!=null&&AlarmStoreRepository.occurrenceId(sourceOccurrence)) for(int j=0;j<sourceLineage.length();j++) {
                            JSONObject transition=sourceLineage.getJSONObject(j);
                            long at=transition.getLong("snoozeAt");
                            if(sourceOccurrence.equals(transition.getString("nextOccurrenceId"))&&
                                    (snooze==at||(!activeToken.isEmpty()&&at>now-AlarmStore.RING_TIMEOUT&&at<=now+60_000))) {
                                a.put("_snoozeAt",at).put("_snoozeUsed",transition.getInt("snoozeUsed"))
                                    .put("_phoneImportedSnooze",true);
                                if(transition.has("lastOccurrenceDate")) a.put("_lastOccurrenceDate",transition.getString("lastOccurrenceDate"));
                            }
                        }
                        boolean countKnown=AlarmPhoneFallback.applyPhoneSnoozeCount(a,active,sourceLineage);
                        if(!countKnown&&!a.has("_snoozeUsed")&&(snooze>0||!activeToken.isEmpty())) a.put("_phoneSnoozeCountUnknown",true);
                        if(target>0&&(target>now||now-target<AlarmStore.RING_TIMEOUT)) {
                            a.put("_token",UUID.randomUUID().toString()).put("_nextAt",target)
                                .put("_scheduledDate",java.time.Instant.ofEpochMilli(target).atZone(AlarmTimes.zone(a)).toLocalDate().toString());
                            AlarmPhoneFallback.stagePhoneTrigger(c,a);
                            AlarmSchedule.install(c,a);
                        } else if(oneShot) throw new IllegalArgumentException("Phone one-shot occurrence is unknown or expired");
                        else AlarmSchedule.prepare(c,a,now,true);
                        installed.add(a); registrations++;
                        if(!activeToken.isEmpty()) activeHistory.put(new JSONObject().put("node",node).put("epoch",epoch).put("id",phoneId).put("token",activeToken));
                    } catch(Exception failure) {
                        pending=true;
                        if(old!=null) { old.put("_error",AlarmSchedule.message(failure)); continue; }
                        AlarmSchedule.cancel(c,a); a.remove("_token"); a.remove("_nextAt");
                        if(oneShot&&a.isNull("date")&&!a.has("_occurrenceDate")) a.put("enabled",false);
                        a.put("_error",AlarmSchedule.message(failure));
                        if(!oneShot) a.put("_retryAt",now+AlarmStore.RETRY_DELAY);
                    }
                    if(old==null) { rows.put(a); fallbackCount++; } else { rows.put(AlarmStoreRepository.index(rows,localId),a); obsolete.add(old); }
                }
                JSONArray acceptedRows=new JSONArray();
                for(JSONObject src:source) {
                    JSONObject accepted=AlarmStoreCodec.publicAlarm(src).put("id",src.getLong("_sourceId"))
                        .put("nextTriggerAt",src.getLong("_sourceNext"))
                        .put("snoozedUntil",src.getLong("_sourceSnooze"))
                        .put("occurrenceId",src.optString("_sourceOccurrenceId"));
                    // Preserve the canonical source identity needed for exact receipt recovery.
                    accepted.put("uuid",src.getString("_uuid"));
                    acceptedRows.put(accepted);
                }
                s.put("_phoneNode",node).put("_phoneEpoch",epoch).put("_phoneRevision",revision).put("_phonePublished",published)
                    .put("_phoneAccepted",new JSONObject().put("alarms",acceptedRows));
                if(pending) s.put("_phoneDesired",new JSONObject(snapshot.toString())).put("_phoneDesiredNode",node).put("_phoneRetryAt",now+AlarmStore.RETRY_DELAY);
                else { s.remove("_phoneDesired"); s.remove("_phoneDesiredNode"); s.remove("_phoneRetryAt"); }
                JSONObject stagedState=AlarmStoreRepository.state(c); JSONArray staged=stagedState.optJSONArray("_phoneStaged");
                if(staged==null) staged=new JSONArray();
                for(JSONObject old:obsolete) if(old.has("_token")) staged.put(new JSONObject().put("id",old.getLong("id")).put("_token",old.getString("_token")));
                if(staged.length()>0) s.put("_phoneStaged",staged);
                s.put("_wearRevision",stagedState.optLong("_wearRevision",0));
                AlarmStoreRepository.commit(c,s);
            } catch(Exception failure) { for(JSONObject a:installed) AlarmSchedule.cancel(c,a); throw failure; }
            for(JSONObject old:obsolete) AlarmSchedule.cancel(c,old);
            try { AlarmPhoneFallback.cleanupPhoneStaged(c); } catch(Exception failure) { AlarmNotifications.warning(c,AlarmSchedule.message(failure)); }
            for(long id:closedNotifications) {
                try {
                    JSONObject current=AlarmStoreRepository.find(AlarmStoreRepository.state(c).getJSONArray("alarms"),id);
                    if(current==null||!current.has("_active")) c.getSystemService(NotificationManager.class).cancel("alarm:"+id,11);
                } catch(RuntimeException failure) { android.util.Log.w("OpenClock","Could not clear closed fallback notification",failure); }
            }
            AlarmSession.refreshService(c);

        }
    }
    // A locally snoozed phone fallback is explicitly marked when the watch creates it.
    static boolean applyPhoneSnoozeCount(JSONObject a,JSONArray active,JSONArray lineage) throws Exception {
        if(AlarmPhoneFallback.localPhoneSnooze(a)) return false;
        if(active==null) active=new JSONArray();
        JSONObject live=a.optJSONObject("_active");
        String occurrence=live==null?a.optString("_phoneOccurrenceId"):live.optString("occurrenceId");
        if(!AlarmStoreRepository.occurrenceId(occurrence)) return false;
        for(int i=0;i<active.length();i++) {
            JSONObject phone=active.getJSONObject(i);
            if(a.optLong("_phoneId")!=phone.optLong("id")||!occurrence.equals(phone.optString("occurrenceId"))||!phone.has("snoozeUsed")) continue;
            int used=(int)AlarmStoreCodec.integer(phone,"snoozeUsed",0,0,Integer.MAX_VALUE);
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
    static boolean localPhoneSnooze(JSONObject old) {
        return old.optBoolean("_phoneLocalSnooze");
    }
    /** A transition only overrides protection when the exact original generation
     * is still active/due and its chain ends at an identifiable current phone
     * snooze, active refire, or explicit dismissal. Stage first; the caller
     * commits the row replacement and journals the obsolete token together. */
    static JSONObject phoneSnoozeReplacement(Context c,JSONObject src,JSONObject old,JSONArray active, long now,int registrations,JSONArray history,String node,String epoch) throws Exception {
        JSONArray lineage=src.optJSONArray("_sourceSnoozes");
        if(lineage==null||AlarmPhoneFallback.localPhoneSnooze(old)) return null;
        JSONObject live=old.optJSONObject("_active");
        String origin=live==null?old.optString("_phoneOccurrenceId",""):live.optString("occurrenceId","");
        if(!AlarmStoreRepository.occurrenceId(origin)||origin.equals(old.optString("_phoneConsumedOccurrenceId"))) return null;
        if(live==null) {
            long due=old.optLong("_nextAt",0);
            if(!old.has("_token")||due<=0||due>now||now-due>=AlarmStore.RING_TIMEOUT) return null;
        } else {
            // A distinct queued linked generation must not be retired with the live one.
            String queued=old.optString("_phoneOccurrenceId","");
            if(old.has("_token")&&AlarmStoreRepository.occurrenceId(queued)&&!origin.equals(queued)) return null;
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
            if(terminal.equals(item.optString("occurrenceId"))&&AlarmStoreRepository.occurrenceId(item.optString("token"))
                    &&item.optLong("startedAt")>0&&item.optLong("startedAt")<=now+60_000
                    &&item.optLong("expiresAt")>now&&item.optLong("expiresAt")>=item.optLong("startedAt")
                    &&item.optLong("expiresAt")-item.optLong("startedAt")<=AlarmStore.RING_TIMEOUT+5_000) refire=item;
            else unrelatedActive=true;
        }
        boolean dismissed=terminal.equals(src.optString("_sourceDismissedId"));
        if(unrelatedActive||(!pending&&refire==null&&!dismissed)||
                (pending&&refire!=null)||terminal.equals(old.optString("_phoneConsumedOccurrenceId"))) return null;
        if((pending||refire!=null)&&(snoozeAt<=now-AlarmStore.RING_TIMEOUT)) return null;

        JSONObject a=new JSONObject(src.toString());
        for(String key:new String[]{"_sourceId","_sourceNext","_sourceSnooze","_sourceOccurrenceId","_sourceDismissedId","_sourceSnoozes"}) a.remove(key);
        long target=(pending||refire!=null)?snoozeAt:src.optLong("_sourceNext",0);
        boolean oneShot=src.getJSONArray("days").length()==0;
        if(dismissed&&src.getBoolean("enabled")&&oneShot&&target<=0) return null;
        String signature=src.getInt("hour")+":"+src.getInt("minute")+":"+src.optString("date")+":"+src.getJSONArray("days").toString()+":"+src.optString("timeZone");
        if(oneShot) signature+=":"+target;
        a.put("id",old.getLong("id")).put("_phoneFallback",true).put("_phoneNode",node).put("_phoneEpoch",epoch)
            .put("_phoneId",phoneId).put("_phoneSignature",signature).put("_phoneFirstAt",target)
            .put("_phoneSourceSnooze",pending||refire!=null?snoozeAt:0);
        if(AlarmStoreRepository.occurrenceId(old.optString("_phoneConsumedOccurrenceId")))
            a.put("_phoneConsumedOccurrenceId",old.getString("_phoneConsumedOccurrenceId"));
        if(old.has("_occurrenceDate")) a.put("_occurrenceDate",old.getString("_occurrenceDate"));
        if(old.has("_lastOccurrenceDate")) a.put("_lastOccurrenceDate",old.getString("_lastOccurrenceDate"));
        else if(live==null&&!oneShot&&old.has("_scheduledDate")) a.put("_lastOccurrenceDate",old.getString("_scheduledDate"));
        else if(last.has("lastOccurrenceDate")) a.put("_lastOccurrenceDate",last.getString("lastOccurrenceDate"));
        if(old.has("_scheduledDate")) a.put("_scheduledDate",old.getString("_scheduledDate"));
        if(pending||refire!=null) {
            a.put("_phoneOccurrenceId",terminal).put("_snoozeAt",snoozeAt)
                .put("_snoozeUsed",last.getInt("snoozeUsed")).put("_phoneImportedSnooze",true);
        } else if(AlarmStoreRepository.occurrenceId(src.optString("_sourceOccurrenceId"))&&target>0)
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
            AlarmSchedule.requireAccess(c);
            if(registrations>=450) throw new IllegalStateException("Phone fallback scheduling capacity reached");
            try {
                if(target>0&&(target>now||now-target<AlarmStore.RING_TIMEOUT)) {
                    if(oneShot&&a.isNull("date")&&!a.has("_occurrenceDate"))
                        a.put("_occurrenceDate",java.time.Instant.ofEpochMilli(target).atZone(AlarmTimes.zone(a)).toLocalDate().toString());
                    a.put("_token",UUID.randomUUID().toString()).put("_nextAt",target);
                    AlarmPhoneFallback.stagePhoneTrigger(c,a); AlarmSchedule.install(c,a);
                } else if(oneShot) throw new IllegalArgumentException("Phone one-shot occurrence is unknown or expired");
                else AlarmSchedule.prepare(c,a,now,true);
            } catch(Exception failure) { AlarmSchedule.cancel(c,a); throw failure; }
            if(refire!=null) history.put(new JSONObject().put("node",node).put("epoch",epoch).put("id",phoneId).put("token",refire.getString("token")));
        }
        return a;
    }
    // Every in-flight PendingIntent is journaled before registration. The same
    // journal also retains obsolete generations until their cancellation, so a
    // killed process cannot leak an unbounded number of platform registrations.
    static void stagePhoneTrigger(Context c,JSONObject a) throws Exception {
        JSONObject s=AlarmStoreRepository.state(c); JSONArray staged=s.optJSONArray("_phoneStaged");
        if(staged==null) { staged=new JSONArray(); s.put("_phoneStaged",staged); }
        staged.put(new JSONObject().put("id",a.getLong("id")).put("_token",a.getString("_token")));
        AlarmStoreRepository.commit(c,s);
    }
    static void cleanupPhoneStaged(Context c) throws Exception {
        JSONObject s=AlarmStoreRepository.state(c); JSONArray staged=s.optJSONArray("_phoneStaged");
        if(staged==null) return;
        JSONArray rows=s.getJSONArray("alarms");
        for(int i=0;i<staged.length();i++) {
            JSONObject item=staged.getJSONObject(i), current=AlarmStoreRepository.find(rows,item.getLong("id"));
            if(current==null||!item.getString("_token").equals(current.optString("_token"))) AlarmSchedule.cancel(c,item);
        }
        s.remove("_phoneStaged"); AlarmStoreRepository.commit(c,s);
    }
    static boolean phoneSnapshotAllowed(JSONObject s,String node,String epoch,long revision,long published) {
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
    static void retirePhoneEpoch(JSONObject s,String node,String epoch) throws JSONException {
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
    static boolean phoneSnapshotAllowed(Context c,String node,JSONObject snapshot) {
        synchronized(AlarmStore.class) {
            try { return AlarmPhoneFallback.phoneSnapshotAllowed(AlarmStoreRepository.state(c),node,snapshot.getString("epoch"),snapshot.getLong("revision"),snapshot.getLong("updatedAt")); }
            catch(Exception e) { return false; }

        }
    }
    static boolean phoneSnapshotAccepted(Context c,String node,JSONObject snapshot) {
        synchronized(AlarmStore.class) {
            try {
                JSONObject s=AlarmStoreRepository.state(c);
                return node.equals(s.optString("_phoneNode"))&&snapshot.getString("epoch").equals(s.optString("_phoneEpoch"))
                        &&snapshot.getLong("revision")==s.optLong("_phoneRevision",-1)&&snapshot.getLong("updatedAt")==s.optLong("_phonePublished",0);
            } catch(Exception e) { return false; }

        }
    }
    static void retryPhoneDesired(Context c) throws Exception {
        JSONObject s=AlarmStoreRepository.state(c), desired=s.optJSONObject("_phoneDesired");
        if(desired!=null) {
            AlarmPhoneFallback.syncPhoneFallback(c,s.optString("_phoneDesiredNode",s.optString("_phoneNode")),desired);
            if(AlarmPhoneFallback.phoneFallbackProblem(c)==null) AlarmNotifications.clearPhoneFallbackWarning(c,true);
        }
    }
    static void retirePhoneFuture(JSONObject a,long now,List<JSONObject> obsolete) throws Exception {
        if(!a.has("_token")||a.optLong("_nextAt")<=now||(AlarmPhoneFallback.localPhoneSnooze(a)&&a.has("_snoozeAt"))) return;
        obsolete.add(new JSONObject(a.toString()));
        for(String key:new String[]{"_token","_nextAt","_snoozeAt","_snoozeUsed","_phoneFirstAt","_phoneOccurrenceId","_phoneActiveExpiresAt"}) a.remove(key);
    }
    static boolean protectRemovedPhoneOccurrence(JSONObject a,long now) {
        long due=a.optLong("_nextAt",0);
        return a.has("_active")||AlarmPhoneFallback.localPhoneSnooze(a)||(due>0&&due<=now&&now-due<AlarmStore.RING_TIMEOUT);
    }
    static boolean protectPhoneOccurrence(JSONObject a,long now) {
        long due=a.optLong("_nextAt",0);
        return a.has("_active")||a.has("_snoozeAt")||(due>0&&due<=now&&now-due<AlarmStore.RING_TIMEOUT);
    }
    static String phoneFallbackProblem(Context c) { return AlarmPhoneFallbackStatus.problem(c); }
    static String phoneFallbackProblem(JSONObject state) throws JSONException { return AlarmPhoneFallbackStatus.problem(state); }
    // A snapshot and its revision must come from the same synchronized store generation.
    private AlarmPhoneFallback() {}
}
