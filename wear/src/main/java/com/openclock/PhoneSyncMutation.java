package com.openclock;

import android.content.Context;
import android.content.SharedPreferences;
import com.openclock.companion.CompanionProtocol;
import android.os.SystemClock;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Durable create/edit request coordination for phone-owned watch actions. */
final class PhoneSyncMutation {
    private static final int CACHE_SCHEMA=3;
    private static PhoneSync.CreateCallback createCallback;
    private static String createActive="";
    private static String createNonce="";
    private static long createAttempt;
    private static SharedPreferences createPrefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("phone-create",Context.MODE_PRIVATE);
    }
    /** Durable last create receipt/uncertainty, or null. Treat unknown as potentially created. */
    static JSONObject pendingCreate(Context context) {
        try {
            SharedPreferences prefs=createPrefs(context);
            String raw=prefs.getString("request","");
            if(!raw.isEmpty()&&prefs.getInt("schemaVersion",0)!=CACHE_SCHEMA) throw new IllegalStateException("Incompatible create state");
            return raw.isEmpty()?null:new JSONObject(raw);
        } catch(Exception e) { throw new IllegalStateException("Unreadable create state",e); }
    }
    /** Explicitly discard the barrier only after the user understands an unknown may have created an alarm. */
    static boolean forgetCreate(Context context,String requestId) {
        JSONObject p=pendingCreate(context);
        if(p==null||!p.optString("requestId").equals(requestId)||!createActive.isEmpty()) return false;
        boolean removed=createPrefs(context).edit().remove("request").commit();
        if(removed) PhoneSync.broadcast(context.getApplicationContext());
        return removed;
    }
    /**
     * Create one phone-owned, enabled, non-repeating alarm. Fields: integer hour/minute;
     * optional exact yyyy-MM-dd date, trimmed label (<=200 UTF-16 units), boolean sound/vibrate.
     * Omitted options use store defaults. No retries; uncertainty is durable across process death.
     */
    static void createAlarm(Context context,JSONObject input,PhoneSync.CreateCallback callback) {
        if(callback==null) return;
        Context c=context.getApplicationContext(); String id="";
        try {
            if(input==null) throw new IllegalArgumentException();
            java.util.Iterator<String> keys=input.keys();
            while(keys.hasNext()) if(!java.util.Arrays.asList("hour","minute","date","timeZone","label","sound","vibrate").contains(keys.next())) throw new IllegalArgumentException();
            Object h=input.opt("hour"), m=input.opt("minute");
            if(!((h instanceof Integer)||(h instanceof Long))||!((m instanceof Integer)||(m instanceof Long))) throw new IllegalArgumentException();
            long hour=((Number)h).longValue(), minute=((Number)m).longValue();
            if(hour<0||hour>23||minute<0||minute>59) throw new IllegalArgumentException();
            String date="", label="";
            if(input.has("date")&&!input.isNull("date")) {
                if(!(input.get("date") instanceof String)) throw new IllegalArgumentException();
                date=input.getString("date"); AlarmTimes.parseDate(date);
            }
            if(input.has("label")) {
                if(!(input.get("label") instanceof String)) throw new IllegalArgumentException();
                label=input.getString("label"); if(label.length()>200||!label.equals(label.trim())) throw new IllegalArgumentException();
            }
            for(String key:new String[]{"sound","vibrate"}) if(input.has(key)&&!(input.get(key) instanceof Boolean)) throw new IllegalArgumentException();
            Object timeZone=input.opt("timeZone");
            if(timeZone!=JSONObject.NULL&&timeZone!=null) {
                if(!(timeZone instanceof String)||((String)timeZone).length()>64) throw new IllegalArgumentException();
                try { java.time.ZoneId.of((String)timeZone); } catch(Exception invalid) { throw new IllegalArgumentException(); }
            }
            boolean sound=input.optBoolean("sound",false), vibrate=input.optBoolean("vibrate",true);
            String node,epoch,nonce=UUID.randomUUID().toString(); long issued=System.currentTimeMillis();
            synchronized(PhoneSync.class) {
                PhoneSync.load(c); JSONObject previous=pendingCreate(c);
                if(!createActive.isEmpty()||(previous!=null&&!"created".equals(previous.optString("status")))||
                    PhoneSync.reachable.isEmpty()||!PhoneSync.reachable.equals(PhoneSync.owner)||SystemClock.elapsedRealtime()>=PhoneSync.connectedUntil) throw new IllegalStateException();
                node=PhoneSync.owner; epoch=PhoneSync.snapshot.getString("epoch"); id=UUID.randomUUID().toString();
                JSONObject details=new JSONObject().put("hour",hour).put("minute",minute).put("label",label)
                    .put("sound",sound).put("vibrate",vibrate).put("date",date.isEmpty()?JSONObject.NULL:date);
                if(timeZone instanceof String) details.put("timeZone",timeZone);
                JSONObject record=new JSONObject().put("requestId",id).put("node",node).put("epoch",epoch)
                    .put("status","unknown").put("alarm",details);
                if(!createPrefs(c).edit().putInt("schemaVersion",CACHE_SCHEMA).putString("request",record.toString()).commit()) throw new IllegalStateException();
                createActive=id; createNonce=nonce; createCallback=callback; createAttempt++;
            }
            PhoneSync.broadcast(c);
            JSONObject payload=new JSONObject().put("hour",hour).put("minute",minute).put("date",date)
                .put("label",label).put("sound",sound).put("vibrate",vibrate).put("nonce",nonce);
            if(timeZone instanceof String) payload.put("timeZone",timeZone);
            sendCreate(c,id,node,epoch,CompanionProtocol.CREATE,issued,payload);
        } catch(Exception e) {
            synchronized(PhoneSync.class) {
                if(!id.isEmpty()&&id.equals(createActive)) { completeCreate(c,id,"unknown",0,0); return; }
            }
            PhoneSync.MAIN.post(()->callback.onResult("not_sent","",0,0));
        }
    }
    /** Read-only reconciliation; never re-sends the create mutation. */
    static void reconcileCreate(Context context,PhoneSync.CreateCallback callback) {
        if(callback==null) return;
        Context c=context.getApplicationContext(); String id="";
        try {
            String node,epoch,nonce=UUID.randomUUID().toString();
            synchronized(PhoneSync.class) {
                PhoneSync.load(c); JSONObject p=pendingCreate(c);
                if(p==null||!createActive.isEmpty()) throw new IllegalStateException();
                id=p.getString("requestId"); node=p.getString("node"); epoch=p.getString("epoch");
                if(!node.equals(PhoneSync.owner)||!node.equals(PhoneSync.reachable)||!epoch.equals(PhoneSync.snapshot.optString("epoch"))||SystemClock.elapsedRealtime()>=PhoneSync.connectedUntil) throw new IllegalStateException();
                if("created".equals(p.optString("status"))) {
                    String done=id; long alarm=p.getLong("alarmId"), revision=p.getLong("revision");
                    PhoneSync.MAIN.post(()->callback.onResult("created",done,alarm,revision)); return;
                }
                createActive=id; createNonce=nonce; createCallback=callback; createAttempt++;
            }
            PhoneSync.broadcast(c);
            long issued=System.currentTimeMillis();
            sendCreate(c,id,node,epoch,CompanionProtocol.CREATE_STATUS,issued,
                new JSONObject().put("nonce",nonce));
        } catch(Exception e) {
            if(!id.isEmpty()) {
                synchronized(PhoneSync.class) { if(id.equals(createActive)) { completeCreate(c,id,"unknown",0,0); return; } }
                String request=id; PhoneSync.MAIN.post(()->callback.onResult("unknown",request,0,0));
            } else PhoneSync.MAIN.post(()->callback.onResult("not_sent","",0,0));
        }
    }
    private static void sendCreate(Context c,String id,String node,String epoch,String operation,
            long issued,JSONObject payload) {
        final long attempt; synchronized(PhoneSync.class) { attempt=createAttempt; }
        PhoneSync.EVENTS.schedule(()->finishCreateAttempt(c,id,attempt),25_000,TimeUnit.MILLISECONDS);
        PhoneSync.SEND.execute(()->{
            try {
                if(!node.equals(PhoneSync.onePhone(c))) { finishCreateAttempt(c,id,attempt); return; }
                synchronized(PhoneSync.class) {
                    if(!id.equals(createActive)||attempt!=createAttempt||!node.equals(PhoneSync.owner)||!node.equals(PhoneSync.reachable)||
                        !epoch.equals(PhoneSync.snapshot.optString("epoch"))||SystemClock.elapsedRealtime()>=PhoneSync.connectedUntil) {
                        finishCreateAttempt(c,id,attempt); return;
                    }
                    PhoneSync.send(c,node,operation,id,node,epoch,issued,issued+15_000,new JSONObject(),payload)
                        .addOnFailureListener(PhoneSync.EVENTS,e->finishCreateAttempt(c,id,attempt));
                }
            } catch(Exception e) { finishCreateAttempt(c,id,attempt); }
        });
    }
    private static void finishCreateAttempt(Context c,String id,long attempt) {
        synchronized(PhoneSync.class) {
            if(attempt!=createAttempt||!id.equals(createActive)) return;
            completeCreate(c,id,"unknown",0,0);
        }
    }
    private static void completeCreate(Context c,String id,String status,long alarm,long revision) {
        PhoneSync.CreateCallback callback=null;
        synchronized(PhoneSync.class) {
            if(id.equals(createActive)) { callback=createCallback; createCallback=null; createActive=""; createNonce=""; }
        }
        if(callback!=null) { PhoneSync.CreateCallback cb=callback; PhoneSync.MAIN.post(()->cb.onResult(status,id,alarm,revision)); }
        PhoneSync.broadcast(c);
        if("created".equals(status)) PhoneSync.startFetch(c,true);
    }
    static void createReply(Context c,String node,CompanionProtocol.Message message) {
        try {
            JSONObject r=message.result; String id=message.requestId, epoch=message.epoch;
            String nonce=r.getString("nonce"), status=r.getString("status");
            long alarm=0, revision=0;
            synchronized(PhoneSync.class) {
                PhoneSync.load(c); JSONObject p=pendingCreate(c);
                if(p==null||!id.equals(p.optString("requestId"))||!node.equals(p.optString("node"))||
                    !epoch.equals(p.optString("epoch"))||!node.equals(PhoneSync.owner)||!node.equals(PhoneSync.reachable)||
                    !epoch.equals(PhoneSync.snapshot.optString("epoch"))||SystemClock.elapsedRealtime()>=PhoneSync.connectedUntil) return;
                if("created".equals(status)) {
                    if(!(r.opt("alarmId") instanceof Number)||!(r.opt("revision") instanceof Number)) return;
                    alarm=r.getLong("alarmId"); revision=r.getLong("revision"); if(alarm<1||revision<1) return;
                    p.put("status","created").put("alarmId",alarm).put("revision",revision);
                    if(!createPrefs(c).edit().putInt("schemaVersion",CACHE_SCHEMA).putString("request",p.toString()).commit()) return;
                } else if(!"unknown".equals(status)) return;
                else if("created".equals(p.optString("status"))||!id.equals(createActive)||!nonce.equals(createNonce)) return;
                completeCreate(c,id,status,alarm,revision);
            }
        } catch(Exception ignored) { }
    }
        private static SharedPreferences mutationPrefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("phone-mutation",Context.MODE_PRIVATE);
    }
    private static PhoneSync.MutationCallback mutationCallback;
    private static String mutationActive="", mutationNonce="";
    private static long mutationAttempt;
    /** Capture once when opening an editor or delete confirmation; persist this token across recreation. */
    static JSONObject captureMutationTarget(Context context,long alarmId) {
        try {
            Context c=context.getApplicationContext(); PhoneSync.load(c);
            if(alarmId<1||PhoneSync.owner.isEmpty()||!PhoneSync.owner.equals(PhoneSync.reachable)||SystemClock.elapsedRealtime()>=PhoneSync.connectedUntil) return null;
            JSONArray rows=PhoneSync.snapshot.getJSONArray("alarms"); JSONObject row=null;
            for(int i=0;i<rows.length();i++) if(rows.getJSONObject(i).optLong("id")==alarmId) { row=rows.getJSONObject(i); break; }
            String epoch=PhoneSync.snapshot.getString("epoch"); long revision=PhoneSync.snapshot.getLong("revision");
            if(row==null||revision<0||!epoch.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) return null;
            return new JSONObject().put("node",PhoneSync.owner).put("epoch",epoch).put("revision",revision)
                .put("alarmId",alarmId).put("requestId",UUID.randomUUID().toString()).put("alarm",new JSONObject(row.toString()));
        } catch(Exception e) { return null; }
    }
    /** Durable barrier, including submitted patch; null means none. Never treat unknown as rejection. */
    static JSONObject pendingMutation(Context context) {
        try {
            SharedPreferences prefs=mutationPrefs(context); String s=prefs.getString("request","");
            if(!s.isEmpty()&&prefs.getInt("schemaVersion",0)!=CACHE_SCHEMA) throw new IllegalStateException("Incompatible mutation state");
            return s.isEmpty()?null:new JSONObject(s);
        } catch(Exception e) { throw new IllegalStateException("Unreadable mutation state",e); }
    }
    /** Explicit UI confirmation required for unknown: it may already have changed/deleted the phone alarm. */
    static boolean forgetMutation(Context context,String requestId) {
        JSONObject p=pendingMutation(context);
        if(p==null||!requestId.equals(p.optString("requestId"))||!mutationActive.isEmpty()) return false;
        boolean removed=mutationPrefs(context).edit().remove("request").commit();
        if(removed) PhoneSync.broadcast(context.getApplicationContext());
        return removed;
    }
    /** Patch only supplied fields; never retry the write after uncertain dispatch. */
    static void editAlarm(Context context,JSONObject target,JSONObject patch,PhoneSync.MutationCallback callback) {
        mutate(context,target,"edit",patch,callback);
    }
    static void deleteAlarm(Context context,JSONObject target,PhoneSync.MutationCallback callback) {
        mutate(context,target,"delete",null,callback);
    }
    private static void mutate(Context context,JSONObject target,String op,JSONObject input,PhoneSync.MutationCallback callback) {
        if(callback==null) return;
        Context c=context.getApplicationContext(); String id=""; boolean armed=false;
        try {
            if(target==null) throw new IllegalArgumentException();
            id=target.getString("requestId"); String node=target.getString("node"), epoch=target.getString("epoch");
            String uuid="[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
            if(!id.matches(uuid)||!epoch.matches(uuid)||node.isEmpty()||node.length()>256||
                !(target.opt("alarmId") instanceof Number)||!(target.opt("revision") instanceof Number)) throw new IllegalArgumentException();
            long alarm=new java.math.BigDecimal(target.get("alarmId").toString()).longValueExact();
            long revision=new java.math.BigDecimal(target.get("revision").toString()).longValueExact();
            if(alarm<1||revision<0) throw new IllegalArgumentException();
            JSONObject patch=null;
            if("edit".equals(op)) { AlarmStore.validateWearPatch(input); patch=new JSONObject(input.toString()); }
            else if(!"delete".equals(op)||input!=null) throw new IllegalArgumentException();
            String nonce=UUID.randomUUID().toString(); long issued=System.currentTimeMillis();
            JSONObject payload=new JSONObject().put("op",op).put("alarmId",alarm).put("revision",revision)
                .put("nonce",nonce);
            if(patch!=null) payload.put("patch",patch);
            if(payload.toString().getBytes(StandardCharsets.UTF_8).length>8192) throw new IllegalArgumentException();
            synchronized(PhoneSync.class) {
                PhoneSync.load(c);
                if(pendingMutation(c)!=null||!mutationActive.isEmpty()||!node.equals(PhoneSync.owner)||!node.equals(PhoneSync.reachable)||
                    !epoch.equals(PhoneSync.snapshot.optString("epoch"))||PhoneSync.snapshot.optLong("revision",-1)!=revision||SystemClock.elapsedRealtime()>=PhoneSync.connectedUntil)
                    throw new IllegalStateException();
                JSONObject record=new JSONObject().put("requestId",id).put("node",node).put("epoch",epoch)
                    .put("op",op).put("alarmId",alarm).put("baseRevision",revision).put("status","unknown");
                if(patch!=null) record.put("patch",patch);
                if(!mutationPrefs(c).edit().putInt("schemaVersion",CACHE_SCHEMA).putString("request",record.toString()).commit()) throw new IllegalStateException();
                mutationActive=id; mutationNonce=nonce; mutationCallback=callback; mutationAttempt++; armed=true;
            }
            PhoneSync.broadcast(c);
            sendMutation(c,id,node,epoch,CompanionProtocol.MUTATE,issued,payload);
        } catch(Exception e) {
            synchronized(PhoneSync.class) { if(armed&&id.equals(mutationActive)) { completeMutation(c,id,"unknown",0,0); return; } }
            String request=id; boolean exists;
            synchronized(PhoneSync.class) {
                JSONObject p=pendingMutation(c); exists=false;
                if(p!=null&&request.equals(p.optString("requestId"))&&target!=null) {
                    try {
                        long alarm=target.getLong("alarmId"), revision=target.getLong("revision");
                        String attempted=AlarmStore.wearMutationFingerprint(op,alarm,revision,"edit".equals(op)?input:null);
                        String recorded=AlarmStore.wearMutationFingerprint(p.getString("op"),p.getLong("alarmId"),
                            p.getLong("baseRevision"),p.optJSONObject("patch"));
                        exists=target.getString("node").equals(p.getString("node"))&&
                            target.getString("epoch").equals(p.getString("epoch"))&&attempted.equals(recorded);
                    } catch(Exception ignored) { exists=false; }
                }
            }
            String result=exists?"unknown":"not_sent"; PhoneSync.MAIN.post(()->callback.onResult(result,request,0,0));
        }
    }
    /** Read-only receipt lookup; absent is unknown, not a rejection. */
    static void reconcileMutation(Context context,PhoneSync.MutationCallback callback) {
        if(callback==null) return;
        Context c=context.getApplicationContext(); String id=""; boolean armed=false;
        try {
            String node,epoch,nonce=UUID.randomUUID().toString();
            synchronized(PhoneSync.class) {
                PhoneSync.load(c); JSONObject p=pendingMutation(c);
                if(p==null) throw new IllegalStateException();
                id=p.getString("requestId"); node=p.getString("node"); epoch=p.getString("epoch");
                if(!mutationActive.isEmpty()) throw new IllegalStateException();
                if("committed".equals(p.optString("status"))) {
                    String done=id; long alarm=p.getLong("alarmId"), revision=p.getLong("revision");
                    PhoneSync.MAIN.post(()->callback.onResult("committed",done,alarm,revision)); return;
                }

                if(!node.equals(PhoneSync.owner)||!node.equals(PhoneSync.reachable)||!epoch.equals(PhoneSync.snapshot.optString("epoch"))||SystemClock.elapsedRealtime()>=PhoneSync.connectedUntil) throw new IllegalStateException();
                mutationActive=id; mutationNonce=nonce; mutationCallback=callback; mutationAttempt++; armed=true;
            }
            PhoneSync.broadcast(c);
            long issued=System.currentTimeMillis();
            sendMutation(c,id,node,epoch,CompanionProtocol.MUTATE_STATUS,issued,
                new JSONObject().put("nonce",nonce));
        } catch(Exception e) {
            synchronized(PhoneSync.class) { if(armed&&id.equals(mutationActive)) { completeMutation(c,id,"unknown",0,0); return; } }
            String request=id; PhoneSync.MAIN.post(()->callback.onResult(request.isEmpty()?"not_sent":"unknown",request,0,0));
        }
    }
    private static void sendMutation(Context c,String id,String node,String epoch,String operation,
            long issued,JSONObject payload) {
        final long attempt; synchronized(PhoneSync.class) { attempt=mutationAttempt; }
        PhoneSync.EVENTS.schedule(()->finishMutationAttempt(c,id,attempt),25_000,TimeUnit.MILLISECONDS);
        PhoneSync.SEND.execute(()->{
            try {
                if(!node.equals(PhoneSync.onePhone(c))) { finishMutationAttempt(c,id,attempt); return; }
                synchronized(PhoneSync.class) {
                    if(!id.equals(mutationActive)||attempt!=mutationAttempt||!node.equals(PhoneSync.owner)||!node.equals(PhoneSync.reachable)||
                        !epoch.equals(PhoneSync.snapshot.optString("epoch"))||SystemClock.elapsedRealtime()>=PhoneSync.connectedUntil) {
                        finishMutationAttempt(c,id,attempt); return;
                    }
                    PhoneSync.send(c,node,operation,id,node,epoch,issued,issued+15_000,new JSONObject(),payload)
                        .addOnFailureListener(PhoneSync.EVENTS,e->finishMutationAttempt(c,id,attempt));
                }
            } catch(Exception e) { finishMutationAttempt(c,id,attempt); }
        });
    }
    private static void finishMutationAttempt(Context c,String id,long attempt) {
        synchronized(PhoneSync.class) {
            if(attempt==mutationAttempt&&id.equals(mutationActive)) completeMutation(c,id,"unknown",0,0);
        }
    }
    private static void completeMutation(Context c,String id,String status,long alarm,long revision) {
        PhoneSync.MutationCallback cb=null;
        synchronized(PhoneSync.class) {
            if(id.equals(mutationActive)) { cb=mutationCallback; mutationCallback=null; mutationActive=""; mutationNonce=""; }
        }
        if(cb!=null) { PhoneSync.MutationCallback result=cb; PhoneSync.MAIN.post(()->result.onResult(status,id,alarm,revision)); }
        PhoneSync.broadcast(c); if("committed".equals(status)) PhoneSync.startFetch(c,true);
    }
    static void mutationReply(Context c,String node,CompanionProtocol.Message message) {
        try {
            JSONObject r=message.result; String id=message.requestId, epoch=message.epoch;
            String nonce=r.getString("nonce"), status=r.getString("status");
            synchronized(PhoneSync.class) {
                PhoneSync.load(c); JSONObject p=pendingMutation(c);
                if(p==null||!id.equals(p.optString("requestId"))||!node.equals(p.optString("node"))||
                    !epoch.equals(p.optString("epoch"))||!node.equals(PhoneSync.owner)||!epoch.equals(PhoneSync.snapshot.optString("epoch"))) return;
                long alarm=0, revision=0;
                if("committed".equals(status)) {
                    if(!(r.opt("alarmId") instanceof Number)||!(r.opt("revision") instanceof Number)||!r.getString("op").equals(p.getString("op"))) return;
                    alarm=r.getLong("alarmId"); revision=r.getLong("revision");
                    if(alarm!=p.getLong("alarmId")||revision<=p.getLong("baseRevision")||
                        !r.getString("fingerprint").equals(AlarmStore.wearMutationFingerprint(p.getString("op"),alarm,p.getLong("baseRevision"),p.optJSONObject("patch")))) return;
                    p.put("status","committed").put("revision",revision);
                    if(!mutationPrefs(c).edit().putInt("schemaVersion",CACHE_SCHEMA).putString("request",p.toString()).commit()) return;
                } else if("capacity".equals(status)) {
                    if("committed".equals(p.optString("status"))||!id.equals(mutationActive)||!nonce.equals(mutationNonce)) return;
                    p.put("status","capacity");
                    if(!mutationPrefs(c).edit().putInt("schemaVersion",CACHE_SCHEMA).putString("request",p.toString()).commit()) return;
                } else if(!"unknown".equals(status)||"committed".equals(p.optString("status"))||
                        !id.equals(mutationActive)||!nonce.equals(mutationNonce)) return;
                completeMutation(c,id,status,alarm,revision);
            }
        } catch(Exception ignored) { }
    }
    static boolean actionsActive() { return !createActive.isEmpty() || !mutationActive.isEmpty(); }
    private PhoneSyncMutation() { }
}
