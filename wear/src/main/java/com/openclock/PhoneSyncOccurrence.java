package com.openclock;

import android.content.Context;
import com.openclock.companion.CompanionProtocol;
import com.google.android.gms.tasks.Tasks;
import java.util.concurrent.TimeUnit;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exact phone occurrence joins and snooze identity for watch presentation/sync. */
final class PhoneSyncOccurrence {
    static boolean canonicalUuid(String value) {
        try { return value != null && UUID.fromString(value).toString().equals(value); }
        catch (RuntimeException invalid) { return false; }
    }
    // Called only outside the store lock. A token alone is not a fallback link:
    // node, epoch, phone alarm and occurrence must all agree with the cache.
    static String linkedMirrorToken(Context context, String node, String epoch,
                                                  long alarm, String occurrence) {
        PhoneSync.load(context.getApplicationContext());
        if (node == null || node.isEmpty() || !node.equals(PhoneSync.owner) || !canonicalUuid(epoch)
                || !epoch.equals(PhoneSync.snapshot.optString("epoch")) || alarm <= 0 || !canonicalUuid(occurrence)) return null;
        JSONArray active = PhoneSync.snapshot.optJSONArray("active");
        if (active == null) return null;
        String result = null;
        for (int i = 0; i < active.length(); i++) {
            JSONObject row = active.optJSONObject(i);
            if (row == null || row.optLong("id") != alarm) continue;
            String token = row.optString("token", "");
            if (result != null || !canonicalUuid(token) || !occurrence.equals(row.optString("occurrenceId"))
                    || row.optLong("expiresAt") <= System.currentTimeMillis()) return null;
            result = token;
        }
        return result;
    }
    // A mirror first discovered after a local fallback dismissal must not ring
    // the same occurrence while its durable phone request is still in the outbox.
    static java.util.Set<String> mirrorDismissalsInOutbox(Context context, JSONObject expected) {
        java.util.Set<String> result = new java.util.HashSet<>();
        Context c = context.getApplicationContext();
        PhoneSync.load(c);
        if (PhoneSync.snapshot != expected || PhoneSync.owner.isEmpty()) return result;
        String epoch = PhoneSync.snapshot.optString("epoch", "");
        if (!canonicalUuid(epoch)) return result;
        try {
            result.addAll(AlarmStore.consumedPhoneOccurrences(c, PhoneSync.owner, epoch));
            JSONArray entries=AlarmStore.genericDismissals(c);
            for (int i = 0; i < entries.length(); i++) {
                JSONObject item=entries.optJSONObject(i);
                if(item==null) continue;
                long id=item.optLong("fallbackId");
                String occurrence=item.optString("fallbackOccurrence", "");
                if(id>0&&canonicalUuid(occurrence)&&PhoneSync.owner.equals(item.optString("fallbackNode"))&&
                        epoch.equals(item.optString("fallbackEpoch"))&&item.optLong("expiresAt")>System.currentTimeMillis())
                    result.add(id+":"+occurrence);
            }
        } catch (RuntimeException unavailable) { /* no guessed match */ }
        return result;
    }
    static JSONObject mirrorIdentity(Context context, long id, String token) {
        PhoneOccurrenceKey key = mirrorOccurrenceKey(context, id, token);
        if (key == null) return null;
        JSONArray active = PhoneSync.snapshot.optJSONArray("active");
        for (int i = 0; i < (active == null ? 0 : active.length()); i++) {
            JSONObject row = active.optJSONObject(i);
            if (row == null || row.optLong("id") != id || !token.equals(row.optString("token"))) continue;
            try { return key.journalIdentity(row.getLong("expiresAt")); }
            catch (Exception invalid) { return null; }
        }
        return null;
    }

    static PhoneOccurrenceKey mirrorOccurrenceKey(Context context, long id, String token) {
        if (context == null) return null;
        PhoneSync.load(context.getApplicationContext());
        if (PhoneSync.owner.isEmpty() || !canonicalUuid(PhoneSync.snapshot.optString("epoch")) || !canonicalUuid(token)) return null;
        JSONArray active = PhoneSync.snapshot.optJSONArray("active");
        if (active == null) return null;
        JSONObject found = null;
        for (int i = 0; i < active.length(); i++) {
            JSONObject row = active.optJSONObject(i);
            if (row == null || row.optLong("id") != id) continue;
            if (found != null || !token.equals(row.optString("token"))
                    || row.optLong("expiresAt") <= System.currentTimeMillis()) return null;
            found = row;
        }
        if (found == null) return null;
        return PhoneOccurrenceKey.of(PhoneSync.owner, PhoneSync.snapshot.optString("epoch", ""), id, token,
                found.optString("occurrenceId", ""));
    }

    static PhoneOccurrenceKey fallbackOccurrenceKey(Context context, JSONObject fallback) {
        if (context == null || fallback == null || !fallback.optBoolean("_phoneFallback")
                || AlarmStore.localPhoneSnooze(fallback)) return null;
        JSONObject active = fallback.optJSONObject("_active");
        if (active == null) return null;
        String node = fallback.optString("_phoneNode", ""), epoch = fallback.optString("_phoneEpoch", "");
        long id = fallback.optLong("_phoneId", -1);
        String occurrence = active.optString("occurrenceId", "");
        String token = linkedMirrorToken(context, node, epoch, id, occurrence);
        return PhoneOccurrenceKey.of(node, epoch, id, token, occurrence);
    }

    // Presentation arbitration only: never dismiss either occurrence here.
    // Keep the established PhoneSync -> AlarmStore lock order.
    static boolean hasActiveFallback(Context context, PhoneOccurrenceKey mirror) {
        if (mirror == null) return false;
        JSONArray local = AlarmStore.active(context);
        for (int i = 0; i < local.length(); i++)
            if (mirror.equals(fallbackOccurrenceKey(context, local.optJSONObject(i)))) return true;
        return false;
    }

    static boolean sameMirrorIdentity(Context c, JSONObject identity) {
        if (identity == null) return false;
        JSONObject current = mirrorIdentity(c, identity.optLong("id"), identity.optString("token"));
        return current != null && identity.optString("node").equals(current.optString("node"))
                && identity.optString("epoch").equals(current.optString("epoch"))
                && identity.optString("occurrenceId").equals(current.optString("occurrenceId"));
    }
    static void commandMirrorDismiss(Context c, JSONObject identity) {
        if (!sameMirrorIdentity(c, identity)) return;
        try {
            JSONObject cmd = new JSONObject().put("op", "finish").put("id", identity.getLong("id"))
                    .put("token", identity.getString("token")).put("snooze", false);
            PhoneSync.command(c, cmd, (ok, message) -> PhoneSync.requestSnapshot(c));
        } catch (Exception invalid) { PhoneSync.requestSnapshot(c); }
    }
    static boolean noNewerSession(JSONObject snap,long alarm,String token) {
        JSONArray active=snap.optJSONArray("active");
        if(active==null) return false;
        for(int i=0;i<active.length();i++) {
            JSONObject row=active.optJSONObject(i);
            if(row!=null&&row.optLong("id")==alarm&&!token.equals(row.optString("token"))) return false;
        }
        return true;
    }
    static boolean hasActiveSession(JSONObject snap,long alarm,String token) {
        JSONArray active=snap.optJSONArray("active");
        if(active==null) return false;
        for(int i=0;i<active.length();i++) {
            JSONObject row=active.optJSONObject(i);
            if(row!=null&&row.optLong("id")==alarm&&token.equals(row.optString("token"))&&
                    row.optLong("expiresAt")>System.currentTimeMillis()) return true;
        }
        return false;
    }
    static boolean dismissalOwner(Context c,String node,String epoch,long alarm,String occurrence) {
        PhoneSync.load(c);
        if(!node.equals(PhoneSync.owner)||!epoch.equals(PhoneSync.snapshot.optString("epoch"))) return false;
        JSONArray active=PhoneSync.snapshot.optJSONArray("active");
        if(active==null) return false;
        for(int i=0;i<active.length();i++) {
            JSONObject row=active.optJSONObject(i);
            if(row!=null&&row.optLong("id")==alarm) {
                String current=row.optString("occurrenceId","");
                if(!occurrence.equals(current)) return false;
            }
        }
        return true;
    }
    static JSONObject snoozeTemplate(Context c,JSONObject mirror) throws Exception {
        PhoneSync.load(c); JSONObject template=new JSONObject(mirror.toString());
        JSONObject saved=AlarmStore.find(PhoneSync.snapshot.getJSONArray("alarms"),mirror.getLong("id"));
        if(saved!=null) for(String k:new String[]{"label","sound","vibrate","vibrationPattern","snoozeEnabled","snoozeMinutes","snoozeCount"})
            if(saved.has(k)) template.put(k,saved.get(k));
        if(!template.has("snoozeUsed")) throw new IllegalArgumentException("Phone snooze count unavailable");
        return template;
    }
    /** Exact accepted PhoneSync.owner/epoch/occurrence join, never an ID/time guess. */
    static JSONObject snoozeIdentity(Context c,JSONObject local,boolean mirror) throws Exception {
        PhoneSync.load(c);
        JSONObject origin;
        if(mirror) {
            origin=mirrorIdentity(c,local.getLong("id"),local.getString("token"));
            if(origin==null) return null;
            origin.put("mirrorToken",origin.getString("token"));
        } else {
            JSONObject live=local.getJSONObject("_active");
            origin=new JSONObject().put("node",local.getString("_phoneNode")).put("epoch",local.getString("_phoneEpoch"))
                .put("id",local.getLong("_phoneId")).put("occurrenceId",live.optString("occurrenceId")).put("token","");
        }
        if(!origin.optString("node").equals(PhoneSync.owner)||!origin.optString("epoch").equals(PhoneSync.snapshot.optString("epoch"))) { origin.put("token",""); return origin; }
        JSONArray active=PhoneSync.snapshot.optJSONArray("active"); JSONObject match=null;
        if(active!=null) for(int i=0;i<active.length();i++) {
            JSONObject a=active.getJSONObject(i);
            if(a.optLong("id")==origin.optLong("id")&&CompanionProtocol.uuid(origin.optString("occurrenceId"))
                &&origin.getString("occurrenceId").equals(a.optString("occurrenceId"))&&a.optLong("expiresAt")>System.currentTimeMillis()) {
                if(match!=null) { origin.put("token",""); return origin; } match=a;
            }
        }
        if(match!=null) origin.put("mirrorToken",match.getString("token"));
        origin.put("token",match==null||PhoneSync.snapshot.optInt("protocol")!=CompanionProtocol.VERSION?"":match.getString("token")); return origin;
    }
    /** Background-only; no store/UI/identity lock held across transport. No write retries. */
    static void sendSnooze(Context c,JSONObject record,boolean status) throws Exception {
        JSONObject request=record.getJSONObject("request"); String node=record.getString("node");
        CompanionProtocol.validateSnooze(request);
        synchronized(PhoneSync.class) {
            PhoneSync.load(c);
            if(!node.equals(PhoneSync.owner)||!request.getString("epoch").equals(PhoneSync.snapshot.optString("epoch"))
                ||PhoneSync.snapshot.optInt("protocol")!=CompanionProtocol.VERSION) throw new IllegalStateException("Phone ownership unverified");
        }
        if(!node.equals(PhoneSync.onePhone(c))) throw new IllegalStateException("Phone unavailable");
        synchronized(PhoneSync.class) {
            if(!node.equals(PhoneSync.owner)||!request.getString("epoch").equals(PhoneSync.snapshot.optString("epoch"))) throw new IllegalStateException("Phone changed");
        }
        if(!status) {
            boolean pending=false; JSONArray requests=AlarmStore.watchSnoozeRequests(c);
            for(int i=0;i<requests.length();i++) {
                JSONObject current=requests.getJSONObject(i);
                if(record.getString("requestId").equals(current.optString("requestId"))&&"pending".equals(current.optString("state"))&&!current.has("receipt")) pending=true;
            }
            if(!pending) throw new IllegalStateException("Snooze already resolved locally");
            if(record.optLong("localId")>0&&AlarmStore.active(c,record.optLong("localId"),record.optString("localToken"))==null)
                throw new IllegalStateException("Watch occurrence changed");
            if(record.optLong("localId")==0&&PhoneMirror.current(c,record.optLong("phoneId"),record.optString("localToken"))==null)
                throw new IllegalStateException("Mirror occurrence changed");
        }
        JSONObject identity=new JSONObject().put("alarmId",request.getLong("id"))
            .put("sessionToken",request.getString("token")).put("occurrenceId",request.getString("occurrenceId"));
        JSONObject payload=new JSONObject().put("minutes",request.getInt("minutes"));
        long sentAt=status?System.currentTimeMillis():request.getLong("issuedAt");
        if(status) payload.put("requestIssuedAt",request.getLong("issuedAt"));
        Tasks.await(PhoneSync.send(c,node,status?CompanionProtocol.SNOOZE_STATUS:CompanionProtocol.SNOOZE,
            request.getString("requestId"),node,request.getString("epoch"),sentAt,
            sentAt+CompanionProtocol.WRITE_WINDOW,identity,payload),3,TimeUnit.SECONDS);
    }
    static String acceptedEpoch(Context context,String node) {
        PhoneSync.load(context.getApplicationContext()); return node.equals(PhoneSync.owner)?PhoneSync.snapshot.optString("epoch",""):"";
    }
    static boolean fallbackOwner(Context c,String node,String epoch) {
        PhoneSync.load(c); return node.equals(PhoneSync.owner)&&epoch.equals(PhoneSync.snapshot.optString("epoch"));
    }
    private PhoneSyncOccurrence() { }
}
