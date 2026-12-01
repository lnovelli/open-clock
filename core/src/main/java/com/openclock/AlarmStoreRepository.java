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

final class AlarmStoreRepository {
    static final int SCHEMA_VERSION = 3;
    private static final String CURRENT_FILE = "alarms.json";
    static boolean occurrenceId(String value) {
        return value!=null&&value.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }
    static String bootIdentity() {
        try (java.io.BufferedReader in=new java.io.BufferedReader(new java.io.FileReader("/proc/sys/kernel/random/boot_id"))) {
            String id=in.readLine(); return AlarmStoreRepository.occurrenceId(id)?id:"";
        } catch(Exception e) { return ""; }
    }
    static android.util.AtomicFile file(Context c) {
        return new android.util.AtomicFile(new java.io.File(c.createDeviceProtectedStorageContext().getNoBackupFilesDir(), CURRENT_FILE));
    }
    static boolean incompatibleStorageExists(Context c) {
        java.io.File dir=c.createDeviceProtectedStorageContext().getNoBackupFilesDir();
        java.io.File old=new java.io.File(dir,"alarms-v1.json");
        java.io.File current=new java.io.File(dir,CURRENT_FILE);
        return (old.exists()||new java.io.File(old+".bak").exists())
                && !current.exists()&&!new java.io.File(current+".bak").exists();
    }
    static String storageProblem(Context c) {
        java.io.File f=file(c).getBaseFile();
        if(!f.exists()&&!new java.io.File(f+".bak").exists()) return null;
        try { state(c); return null; }
        catch(IllegalStateException failure) { return "Current alarm storage is unreadable or has an incompatible schema. Open Clock will not overwrite it. Restore a compatible app/data set or resolve the file problem before changing alarms."; }
    }
    static JSONObject state(Context c) {
        synchronized(AlarmStore.class) {
            android.util.AtomicFile f=AlarmStoreRepository.file(c);
            try {
                if(!f.getBaseFile().exists()&&!new java.io.File(f.getBaseFile()+".bak").exists())
                    return new JSONObject().put("schemaVersion",SCHEMA_VERSION).put("alarms",new JSONArray())
                            .put("groups",new JSONArray()).put("nextId",1);
                byte[] data=f.readFully();
                if(data.length>2_000_000) throw new java.io.IOException("Alarm storage is too large");
                JSONObject state=new JSONObject(new String(data,java.nio.charset.StandardCharsets.UTF_8));
                AlarmIdentity.validateState(state);
                return state;
            } catch(Exception e) { throw new IllegalStateException("Alarm storage is unreadable or incompatible; refusing to overwrite it",e); }
        }
    }
    static void commit(Context c, JSONObject state) throws Exception { AlarmStoreRepository.commit(c,state,0,0); }
    static void commit(Context c, JSONObject state,long expiresAt,long deadlineElapsed) throws Exception {
        // Install recovery BEFORE persistence: a committed active session must have a
        // platform-owned wakeup even if the process dies before service startup.
        JSONObject recoveryState=new JSONObject(state.toString()), priorState=AlarmStore.state(c);
        AlarmV2.beforeIdentityCommit(state);
        AlarmIdentity.groupRevisions(state,priorState);
        AlarmIdentity.revisions(state,priorState);
        AlarmIdentity.validateState(state);
        AlarmV2.recordCommit(c,state);
        if(AlarmV2.pendingExpiry()!=0) {
            expiresAt=AlarmV2.pendingExpiry(); deadlineElapsed=AlarmV2.pendingDeadline();
        }
        JSONArray union=recoveryState.getJSONArray("alarms"), previous=priorState.getJSONArray("alarms");
        if(priorState.has("_phoneStaged")) recoveryState.put("_phoneStaged",priorState.getJSONArray("_phoneStaged"));
        for(int i=0;i<previous.length();i++) union.put(previous.getJSONObject(i));
        try { AlarmSession.armRecovery(c,recoveryState); }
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
                JSONObject a=proposed.getJSONObject(i), old=AlarmStoreRepository.find(previous,a.optLong("id"));
                if(a.has("_token")&&(old==null||!a.optString("_token").equals(old.optString("_token")))) needsRecovery=true;
                JSONObject session=a.optJSONObject("_active"), prior=old==null?null:old.optJSONObject("_active");
                if(session!=null&&(prior==null||!session.optString("token").equals(prior.optString("token")))) needsRecovery=true;
            }
            if(needsRecovery) throw unavailable;
            // Metadata, deletion and dismissal must remain available when Android
            // refuses another registration. Previously installed recovery remains.
            AlarmNotifications.warning(c,AlarmSchedule.message(unavailable));
        }
        // Register recovery before the durable mutation; watch's implementation is a no-op.
        if(expiresAt!=0&&(System.currentTimeMillis()>expiresAt||android.os.SystemClock.elapsedRealtime()>deadlineElapsed))
            throw new IllegalArgumentException("Request expired");
        // Only arm the platform dismissal job when this commit changes its
        // durable queue; ordinary alarm/snapshot commits must not churn jobs.
        if(!String.valueOf(state.opt("_genericDismissals")).equals(String.valueOf(priorState.opt("_genericDismissals"))))
            AlarmRole.get().beforeCommit(c);
        state.put("_wearRevision", Math.addExact(state.optLong("_wearRevision", 0), 1));
        if(state.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>2_000_000)
            throw new IllegalStateException("Alarm storage limit reached");
        android.util.AtomicFile f=AlarmStoreRepository.file(c); java.io.FileOutputStream stream=null; boolean finishingV2=false;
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
        try { AlarmRole.get().afterCommit(c); }
        catch(RuntimeException ignored) { /* advisory sync cannot change alarm result */ }
    }
    static JSONObject find(JSONArray list, long id) {
        for (int i=0;i<list.length();i++) if (list.optJSONObject(i).optLong("id")==id) return list.optJSONObject(i);
        return null;
    }
    static int index(JSONArray list, long id) {
        for (int i=0;i<list.length();i++) if(list.optJSONObject(i).optLong("id")==id) return i;
        return -1;
    }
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
    private AlarmStoreRepository() {}
}
