package com.openclock;

import com.openclock.companion.CompanionProtocol;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.CapabilityClient;
import com.google.android.gms.wearable.CapabilityInfo;
import com.google.android.gms.wearable.DataItem;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.Wearable;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/** Phone snapshot and commands. The watch also schedules independent fallback alarms. */
public final class PhoneSync {
    public static final String ACTION_CHANGED="com.openclock.PHONE_SYNC_CHANGED";
    public interface Callback {
        void onResult(boolean ok,String safeMessage);
        default void onResult(boolean ok,String safeMessage,long revision) { onResult(ok,safeMessage); }
    }
    public interface RevisionCallback { void onResult(boolean ok,String safeMessage,long revision); }
    /** status: created, unknown, or not_sent. A created result has positive alarmId and revision. */
    public interface CreateCallback { void onResult(String status,String requestId,long alarmId,long revision); }
    public interface MutationCallback { void onResult(String status,String requestId,long alarmId,long revision); }
    private static final int CACHE_SCHEMA = 3;
    private static final String META=CompanionProtocol.SNAPSHOT_PATH,
        CHUNK=CompanionProtocol.SNAPSHOT_CHUNK_PREFIX;
    private static final int CHUNK_SIZE=60_000, MAX_CHUNKS=64, MAX_RAW=4_000_000;
    static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static final java.util.concurrent.ExecutorService FETCH=java.util.concurrent.Executors.newSingleThreadExecutor();
    static final java.util.concurrent.ExecutorService SEND=java.util.concurrent.Executors.newSingleThreadExecutor();
    // Deadlines/failure callbacks must not wait for fallback/store locks on MAIN.
    static final java.util.concurrent.ScheduledExecutorService EVENTS=java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    private static final AtomicBoolean fetching=new AtomicBoolean(), dirty=new AtomicBoolean(), wantsRequest=new AtomicBoolean();
    private static volatile boolean lastReadComplete;
    static JSONObject snapshot;
    static String owner="", reachable="";
    private static long identityGeneration;
    static long connectedUntil, complicationConfirmedUntil, lastDiscovery;
    // Failure to record advisory complication state must never block alarm controls.
    static boolean complicationBarrierFailed;
    private static Pending pending;
    private static final class Pending {
        final String id,node,epoch,token,occurrence; final long alarm,baseRevision; final boolean dismiss; final Callback callback;
        Pending(String id,String node,String epoch,long alarm,String token,String occurrence,boolean dismiss,long baseRevision,Callback callback) {
            this.id=id; this.node=node; this.epoch=epoch; this.alarm=alarm; this.token=token; this.occurrence=occurrence; this.dismiss=dismiss; this.baseRevision=baseRevision; this.callback=callback;
        }
    }
    private static SharedPreferences prefs(Context c) { return c.getApplicationContext().getSharedPreferences("phone-snapshot",Context.MODE_PRIVATE); }
    static synchronized void load(Context c) {
        if(snapshot!=null) return;
        try {
            SharedPreferences p=prefs(c); owner=p.getString("owner","");
            if(p.getInt("schemaVersion",0)!=CACHE_SCHEMA) { owner=""; snapshot=empty(); return; }
            String raw=p.getString("snapshot","");
            if(raw.length()<=MAX_RAW&&!raw.isEmpty()) {
                JSONObject stored=FixedInstantSnapshot.validate(new JSONObject(raw));
                if(CompanionProtocol.integer(stored,"protocol")!=CompanionProtocol.VERSION)
                    throw new IllegalArgumentException("Unsupported snapshot protocol");
                snapshot=stored;
            } else snapshot=empty();
            if(!owner.isEmpty()&&!raw.isEmpty()) {
                if(!AlarmStore.phoneSnapshotAllowed(c,owner,snapshot)) { owner=""; snapshot=empty(); }
                else PhoneFallback.reconcile(c,owner,snapshot);
            }
        } catch(Exception e) { owner=""; snapshot=empty(); }
    }
    private static JSONObject empty() {
        try { return new JSONObject().put("alarms",new JSONArray()).put("groups",new JSONArray()).put("updatedAt",0); }
        catch(Exception impossible) { throw new IllegalStateException(impossible); }
    }
    static synchronized void reconcileCached(Context context) {
        Context c=context.getApplicationContext(); load(c);
        if(!owner.isEmpty()&&snapshot.optLong("updatedAt",0)>0) PhoneFallback.reconcile(c,owner,snapshot);
    }
    public static synchronized JSONObject cached(Context context) {
        Context c=context.getApplicationContext(); load(c);
        long now=SystemClock.elapsedRealtime();
        boolean connected=!reachable.isEmpty()&&reachable.equals(owner)&&now<connectedUntil;
        try { snapshot.put("connected",connected); } catch(Exception ignored) { }
        // A cache read is not an explicit refresh: keep discovery bounded and do
        // not ask the phone to republish on every redraw or ringing-screen tick.
        if(lastDiscovery==0||now-lastDiscovery>20_000) { lastDiscovery=Math.max(1,now); startFetch(c,false); }
        return snapshot;
    }
    // A provider read must never trigger discovery or a publication feedback loop.
    static synchronized JSONObject complicationSnapshot(Context context) {
        load(context.getApplicationContext());
        try {
            JSONObject copy = new JSONObject(snapshot.toString());
            long left = !owner.isEmpty() && owner.equals(reachable)
                    ? Math.max(0, complicationConfirmedUntil - SystemClock.elapsedRealtime()) : 0;
            JSONObject creation = pendingCreate(context), mutation = pendingMutation(context);
            boolean unresolved = complicationBarrierFailed || pending != null ||
                    (commandPrefs(context).getInt("schemaVersion",0)==CACHE_SCHEMA && commandPrefs(context).contains("barrier"))
                    || PhoneSyncMutation.actionsActive()
                    || !receiptCovered(creation, "created", copy) || !receiptCovered(mutation, "committed", copy);
            copy.put("connectedForMillis", unresolved ? 0 : left);
            copy.put("complicationUnresolved", unresolved);
            return copy;
        } catch (Exception e) { return null; }
    }
    private static boolean receiptCovered(JSONObject receipt, String status, JSONObject copy) {
        return receipt == null || (status.equals(receipt.optString("status"))
                && !owner.isEmpty() && owner.equals(receipt.optString("node"))
                && copy.optString("epoch").equals(receipt.optString("epoch"))
                && receipt.optLong("revision", -1) >= 0
                && copy.optLong("revision", -1) >= receipt.optLong("revision"));
    }
    static SharedPreferences commandPrefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("complication-command", Context.MODE_PRIVATE);
    }
    // Unknown outcomes require a phone snapshot after the bounded command window;
    // a merely newer revision is not sufficient.
    private static void coverCommand(Context c, JSONObject copy) {
        try {
            if(pending!=null) return;
            SharedPreferences p=commandPrefs(c); String raw=p.getString("barrier", "");
            if(p.getInt("schemaVersion",0)!=CACHE_SCHEMA || raw.isEmpty()) return;
            JSONObject b=new JSONObject(raw);
            if(ComplicationPolicy.commandCovered(b,owner,copy))
                p.edit().remove("barrier").commit();
        } catch(Exception ignored) { }
    }
    public static void requestSnapshot(Context context) { startFetch(context.getApplicationContext(),true); }
    // A user refresh has its own queued pass, rather than borrowing a result
    // from a coalesced discovery that may have started before the request.
    // This is read-only presentation state, not a mutation receipt.
    static final class RefreshAttempt {
        final String owner, epoch, baseline;
        final long identityGeneration;
        volatile RefreshRead result;
        volatile boolean sendFailed;
        // Written only by the FETCH worker before publishing result.
        String readNode="", readEpoch="", readJson="";
        boolean localComplete;
        RefreshAttempt(String owner,String epoch,String baseline,long identityGeneration) {
            this.owner=owner; this.epoch=epoch; this.baseline=baseline; this.identityGeneration=identityGeneration;
        }
    }
    static final class RefreshRead {
        final String node, epoch, json;
        final boolean localComplete;
        RefreshRead(String node,String epoch,String json,boolean localComplete) {
            this.node=node; this.epoch=epoch; this.json=json; this.localComplete=localComplete;
        }
    }
    static String snapshotContent(JSONObject value) throws Exception {
        JSONObject copy=new JSONObject(value.toString()); copy.remove("connected"); return copy.toString();
    }
    static RefreshAttempt requestExplicitRefresh(Context context) throws Exception {
        Context c=context.getApplicationContext(); RefreshAttempt attempt;
        synchronized(PhoneSync.class) {
            load(c);
            attempt=new RefreshAttempt(owner,snapshot.optString("epoch"),snapshotContent(snapshot),identityGeneration);
        }
        FETCH.execute(()->{
            try { discoverAndRead(c,true,attempt); }
            finally {
                attempt.result=new RefreshRead(attempt.readNode,attempt.readEpoch,attempt.readJson,attempt.localComplete);
            }
        });
        return attempt;
    }
    // Must run off MAIN. A result from a different owner/epoch is never this
    // refresh's successful read, even if a background pass accepted it.
    static synchronized String explicitRefreshStatus(RefreshAttempt attempt) {
        if(attempt.sendFailed) return "send_failed";
        RefreshRead read=attempt.result;
        if(read==null) return "pending";
        if(read.json.isEmpty()) return "read_failed";
        if(attempt.owner.isEmpty()) {
            // First successful discovery may legitimately establish an owner.
            if(identityGeneration!=attempt.identityGeneration+1 || !read.node.equals(owner)
                    || !read.epoch.equals(snapshot.optString("epoch"))) return "owner_changed";
        } else if(attempt.identityGeneration!=identityGeneration || !attempt.owner.equals(owner)
                || !attempt.epoch.equals(snapshot.optString("epoch")) || !attempt.owner.equals(read.node)
                || !attempt.epoch.equals(read.epoch)) return "owner_changed";
        if(!read.localComplete) return "local_incomplete";
        try {
            JSONObject baseline = new JSONObject(attempt.baseline);
            // A newer accepted publication is useful even though it is not an
            // acknowledgement of this particular refresh request.
            if(snapshot.optLong("updatedAt",0)>baseline.optLong("updatedAt",0)) return "newer";
            return attempt.baseline.equals(snapshotContent(new JSONObject(read.json))) ? "unchanged" : "read";
        } catch(Exception invalid) { return "read_failed"; }
    }
    static void changed(Context c) { startFetch(c.getApplicationContext(),false); }
    static void capabilityChanged(Context c) {
        synchronized (PhoneSync.class) { complicationConfirmedUntil=0; }
        broadcast(c.getApplicationContext());
    }
    // Called on the WearableListenerService background thread. Keep its binding
    // alive for a bounded fetch rather than returning immediately after enqueue.
    static boolean fromListener(Context context, boolean request) {
        startFetch(context.getApplicationContext(),request);
        long deadline=SystemClock.elapsedRealtime()+25_000;
        try {
            do {
                long left=deadline-SystemClock.elapsedRealtime();
                if(left<=0) return false;
                FETCH.submit(() -> {}).get(left, TimeUnit.MILLISECONDS);
                // A drain can enqueue its coalesced successor after this barrier.
            } while(fetching.get()||dirty.get()||wantsRequest.get());
            return lastReadComplete;
        } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return false; }
        catch (Exception ignored) { return false; /* A later event or job retries. */ }
    }
    static void broadcast(Context c) {
        WatchSnooze.recover(c);
        MAIN.post(() -> c.sendBroadcast(new Intent(ACTION_CHANGED).setPackage(c.getPackageName())));
        EVENTS.execute(() -> ComplicationUpdateJob.changed(c, false));
    }
    static void startFetch(Context c,boolean request) {
        if(request) wantsRequest.set(true);
        if(!fetching.compareAndSet(false,true)) { dirty.set(true); return; }
        FETCH.execute(()->{
            try {
                // Repeat once if events arrived while reading; later data events retry too.
                for(int pass=0;pass<2;pass++) {
                    dirty.set(false); discoverAndRead(c,wantsRequest.getAndSet(false));
                    if(!dirty.get()&&!wantsRequest.get()) break;
                }
            } finally { fetching.set(false); if(dirty.getAndSet(false)||wantsRequest.get()) startFetch(c,false); }
        });
    }
    static String onePhone(Context c) throws Exception {
        CapabilityInfo info=Tasks.await(Wearable.getCapabilityClient(c).getCapability(CompanionProtocol.PHONE_CAPABILITY,CapabilityClient.FILTER_REACHABLE),5,TimeUnit.SECONDS);
        if(info.getNodes().size()!=1) return "";
        Node node=info.getNodes().iterator().next(); return node.getId();
    }
    private static void discoverAndRead(Context c,boolean request) { discoverAndRead(c,request,null); }
    private static void discoverAndRead(Context c,boolean request,RefreshAttempt attempt) {
        String node="";
        if(attempt==null) lastReadComplete=false;
        boolean discoverySucceeded=false;
        try { node=onePhone(c); discoverySucceeded=true; } catch(Exception ignored) { }
        synchronized(PhoneSync.class) {
            load(c); reachable=node; connectedUntil=SystemClock.elapsedRealtime()+30_000;
            complicationConfirmedUntil=0;
            // Discovery is not authority to delete the last accepted snapshot.
        }
        broadcast(c);
        if(node.isEmpty()) { if(attempt==null) lastReadComplete=discoverySucceeded; return; }
        if(request) {
            long issued=System.currentTimeMillis();
            String requestEpoch;
            synchronized(PhoneSync.class) {
                load(c); String known=snapshot.optString("epoch","");
                requestEpoch=CompanionProtocol.uuid(known)?known:"00000000-0000-0000-0000-000000000000";
            }
            try {
                com.google.android.gms.tasks.Task<Integer> sent=send(c,node,CompanionProtocol.REQUEST_SNAPSHOT,
                    UUID.randomUUID().toString(),node,requestEpoch,issued,issued+20_000,new JSONObject(),new JSONObject());
                if(attempt!=null) sent.addOnFailureListener(EVENTS,e->attempt.sendFailed=true);
            } catch(Exception failure) { if(attempt!=null) attempt.sendFailed=true; }
        }
        try {
            byte[] metaBytes=get(c,node,META); if(metaBytes==null||metaBytes.length>2048) return;
            JSONObject meta=new JSONObject(new String(metaBytes,StandardCharsets.UTF_8));
            if(CompanionProtocol.integer(meta,"version")!=CompanionProtocol.VERSION) return;
            long rev=meta.getLong("revision"); int count=meta.getInt("count"), size=meta.getInt("size");
            String hash=meta.getString("sha256");
            if(rev<0||count<1||count>MAX_CHUNKS||size<1||size>MAX_CHUNKS*CHUNK_SIZE||
                count!=(size+CHUNK_SIZE-1)/CHUNK_SIZE||!hash.matches("[0-9a-f]{64}")) return;
            ByteArrayOutputStream packed=new ByteArrayOutputStream(size);
            for(int i=0;i<count;i++) {
                byte[] chunk=get(c,node,CHUNK+i);
                int expected=Math.min(CHUNK_SIZE,size-i*CHUNK_SIZE);
                if(chunk==null||chunk.length!=12+expected) return;
                ByteBuffer b=ByteBuffer.wrap(chunk); if(b.getLong()!=rev||b.getInt()!=i) return;
                packed.write(chunk,12,expected);
            }
            byte[] compressed=packed.toByteArray();
            if(!hex(MessageDigest.getInstance("SHA-256").digest(compressed)).equals(hash)) return;
            ByteArrayOutputStream raw=new ByteArrayOutputStream();
            try(GZIPInputStream in=new GZIPInputStream(new ByteArrayInputStream(compressed))) {
                byte[] buf=new byte[8192]; int n;
                while((n=in.read(buf))!=-1) { if(raw.size()+n>MAX_RAW) return; raw.write(buf,0,n); }
            }
            String json=new String(raw.toByteArray(),StandardCharsets.UTF_8);
            JSONObject next=FixedInstantSnapshot.validate(new JSONObject(json));
            JSONArray alarms=next.getJSONArray("alarms"), groups=next.getJSONArray("groups"), active=next.getJSONArray("active");
            String epoch=next.getString("epoch");
            if(CompanionProtocol.integer(next,"protocol")!=CompanionProtocol.VERSION||
                next.getLong("revision")!=rev||next.getLong("updatedAt")!=meta.getLong("updatedAt")||
                !CompanionProtocol.uuid(epoch)||alarms.length()>500||groups.length()>100||active.length()>500) return;
            synchronized(PhoneSync.class) {
                // A repair reading the identical data must not continuously enqueue itself.
                if(!node.equals(owner)||!epoch.equals(snapshot.optString("epoch"))||rev!=snapshot.optLong("revision",-1)||
                        next.optLong("updatedAt")!=snapshot.optLong("updatedAt")) PhoneSyncRepair.schedule(c,false);
            }
            synchronized(PhoneSync.class) {
                if(!node.equals(reachable)) return;
                if(node.equals(owner)&&epoch.equals(snapshot.optString("epoch"))&&rev<snapshot.optLong("revision",-1)) return;
                if(node.equals(owner)&&epoch.equals(snapshot.optString("epoch"))&&rev==snapshot.optLong("revision",-1)
                        &&next.optLong("updatedAt")<snapshot.optLong("updatedAt")) return;
                // The device-protected scheduler is the epoch authority. Persist its
                // desired state first so a crash cannot accept an unrecoverable edit.
                if(!AlarmStore.phoneSnapshotAllowed(c,node,next)) return;
                PhoneFallback.reconcile(c,node,next);
                if(!AlarmStore.phoneSnapshotAccepted(c,node,next)) return;
                if(!prefs(c).edit().putInt("schemaVersion",CACHE_SCHEMA).putString("owner",node).putString("snapshot",json).commit()) return;
                if(!node.equals(owner)||!epoch.equals(snapshot.optString("epoch"))) identityGeneration++;
                owner=node; snapshot=next; next.put("connected",true);
                if(attempt!=null) { attempt.readNode=node; attempt.readEpoch=epoch; attempt.readJson=json; }
            }
            boolean fallbackOk=AlarmStore.phoneFallbackProblem(c)==null;
            synchronized(PhoneSync.class) {
                if(snapshot!=next||reachable.isEmpty()||!reachable.equals(owner)||SystemClock.elapsedRealtime()>=connectedUntil) return;
            }
            // Finish mirror persistence and notification admission while the listener
            // or repair job still owns its background execution lifetime.
            boolean readComplete=PhoneMirror.onSnapshot(c,next) && fallbackOk;
            if(attempt==null) lastReadComplete=readComplete; else attempt.localComplete=readComplete;
            PhoneDismissalJob.schedule(c);
            synchronized(PhoneSync.class) {
                if (readComplete && snapshot == next && node.equals(reachable) && node.equals(owner)) {
                    complicationConfirmedUntil = SystemClock.elapsedRealtime() + ComplicationPolicy.FRESH_MS;
                    coverCommand(c,next);
                }
            }
            broadcast(c);
        } catch(Exception ignored) { }
    }
    static com.google.android.gms.tasks.Task<Integer> send(Context c,String node,String operation,
            String requestId,String owner,String epoch,long issued,long expires,JSONObject identity,
            JSONObject payload) throws Exception {
        CompanionProtocol.Message message=CompanionProtocol.request(operation,requestId,owner,epoch,
            issued,expires,identity,payload);
        return Wearable.getMessageClient(c).sendMessage(node,CompanionProtocol.COMMAND_PATH,
            CompanionProtocol.encode(message));
    }
    static byte[] get(Context c,String node,String path) throws Exception {
        Uri uri=new Uri.Builder().scheme("wear").authority(node).path(path).build();
        DataItem item=Tasks.await(Wearable.getDataClient(c).getDataItem(uri),5,TimeUnit.SECONDS);
        return item==null?null:item.getData();
    }
    private static String hex(byte[] bytes) {
        StringBuilder s=new StringBuilder(bytes.length*2);
        for(byte b:bytes) s.append(String.format(java.util.Locale.ROOT,"%02x",b&255)); return s.toString();
    }
    /** Like command, but supplies the validated acknowledged revision, or -1 if unavailable. */
    public static void commandWithRevision(Context context,JSONObject input,RevisionCallback callback) {
        if(callback==null) return;
        command(context,input,new Callback() {
            @Override public void onResult(boolean ok,String message) { callback.onResult(ok,message,-1); }
            @Override public void onResult(boolean ok,String message,long revision) { callback.onResult(ok,message,revision); }
        });
    }
    public static void command(Context context,JSONObject input,Callback callback) {
        final Context c=context.getApplicationContext();
        if(callback==null) return;
        final String node,id,epoch,op,token,occurrence; final long rev,alarm; final boolean value;
        try {
            if(input==null||!(input.opt("id") instanceof Number)) throw new IllegalArgumentException();
            op=input.optString("op"); alarm=new java.math.BigDecimal(input.get("id").toString()).longValueExact();
            if(alarm<1) throw new IllegalArgumentException();
            if("setEnabled".equals(op)) {
                if(input.length()!=3||!(input.opt("enabled") instanceof Boolean)) throw new IllegalArgumentException();
                value=input.getBoolean("enabled"); token="";
            } else if("finish".equals(op)) {
                if(input.length()!=4||!(input.opt("snooze") instanceof Boolean)||!(input.opt("token") instanceof String)) throw new IllegalArgumentException();
                value=input.getBoolean("snooze"); token=input.getString("token");
                if(value) throw new IllegalArgumentException("Use ownership-aware snooze");
                if(!token.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) throw new IllegalArgumentException();
            } else throw new IllegalArgumentException();
            synchronized(PhoneSync.class) {
                load(c); if(pending!=null||reachable.isEmpty()||!reachable.equals(owner)||SystemClock.elapsedRealtime()>=connectedUntil) throw new IllegalStateException();
                node=owner; rev=snapshot.getLong("revision"); epoch=snapshot.getString("epoch"); id=UUID.randomUUID().toString();
                String exact="";
                if("finish".equals(op)) {
                    JSONArray active=snapshot.optJSONArray("active");
                    if(active==null) throw new IllegalStateException();
                    for(int i=0;i<active.length();i++) {
                        JSONObject row=active.optJSONObject(i);
                        if(row!=null&&row.optLong("id")==alarm&&token.equals(row.optString("token"))&&
                                CompanionProtocol.uuid(row.optString("occurrenceId"))) {
                            if(!exact.isEmpty()) throw new IllegalStateException();
                            exact=row.getString("occurrenceId");
                        }
                    }
                    if(exact.isEmpty()) throw new IllegalStateException();
                }
                occurrence=exact;
                try {
                    SharedPreferences cp=commandPrefs(c);
                    JSONObject previous=cp.getInt("schemaVersion",0)==CACHE_SCHEMA && cp.contains("barrier") ? new JSONObject(cp.getString("barrier","{}")) : null;
                    JSONObject barrier=new JSONObject().put("id",id).put("node",node).put("epoch",epoch)
                            .put("revision",rev).put("ack",false).put("safeAfter",System.currentTimeMillis()+60_000L);
                    if(previous!=null) {
                        barrier.put("overlap",true);
                        if(node.equals(previous.optString("node")) && epoch.equals(previous.optString("epoch")))
                            barrier.put("safeAfter",Math.max(barrier.getLong("safeAfter"),previous.optLong("safeAfter",Long.MAX_VALUE)));
                        else barrier.put("safeAfter",Long.MAX_VALUE);
                    }
                    if(!cp.edit().putInt("schemaVersion",CACHE_SCHEMA).putString("barrier",barrier.toString()).commit()) complicationBarrierFailed=true;
                } catch(Exception failure) { complicationBarrierFailed=true; }
                pending=new Pending(id,node,epoch,alarm,token,occurrence,"finish".equals(op)&&!value,rev,callback);
            }
        } catch(Exception e) { MAIN.post(()->callback.onResult(false,"Phone unavailable or snapshot not ready; refresh")); return; }
        broadcast(c);
        EVENTS.schedule(()->finish(c,id,false,"Result unknown; refresh on watch"),25_000,TimeUnit.MILLISECONDS);
        sendCommand(c,id,node,epoch,op,alarm,token,occurrence,value,rev);
        if("finish".equals(op)&&!value) {
            EVENTS.schedule(()->sendCommand(c,id,node,epoch,op,alarm,token,occurrence,value,rev),7_000,TimeUnit.MILLISECONDS);
            EVENTS.schedule(()->sendCommand(c,id,node,epoch,op,alarm,token,occurrence,value,rev),14_000,TimeUnit.MILLISECONDS);
        }
    }
    private static boolean canonicalUuid(String value) { return PhoneSyncOccurrence.canonicalUuid(value); }
    static synchronized String linkedMirrorToken(Context c,String node,String epoch,long alarm,String occurrence) { return PhoneSyncOccurrence.linkedMirrorToken(c,node,epoch,alarm,occurrence); }
    static synchronized java.util.Set<String> mirrorDismissalsInOutbox(Context c,JSONObject expected) { return PhoneSyncOccurrence.mirrorDismissalsInOutbox(c,expected); }
    static synchronized JSONObject mirrorIdentity(Context c,long id,String token) { return PhoneSyncOccurrence.mirrorIdentity(c,id,token); }
    static synchronized PhoneOccurrenceKey mirrorOccurrenceKey(Context c,long id,String token) { return PhoneSyncOccurrence.mirrorOccurrenceKey(c,id,token); }
    static synchronized PhoneOccurrenceKey fallbackOccurrenceKey(Context c,JSONObject fallback) { return PhoneSyncOccurrence.fallbackOccurrenceKey(c,fallback); }
    static synchronized boolean hasActiveFallback(Context c,PhoneOccurrenceKey mirror) { return PhoneSyncOccurrence.hasActiveFallback(c,mirror); }
    static synchronized void commandMirrorDismiss(Context c,JSONObject identity) { PhoneSyncOccurrence.commandMirrorDismiss(c,identity); }
    static synchronized boolean dismissalOwner(Context c,String node,String epoch,long alarm,String occurrence) { return PhoneSyncOccurrence.dismissalOwner(c,node,epoch,alarm,occurrence); }
    static synchronized JSONObject snoozeTemplate(Context c,JSONObject mirror) throws Exception { return PhoneSyncOccurrence.snoozeTemplate(c,mirror); }
    static synchronized JSONObject snoozeIdentity(Context c,JSONObject local,boolean mirror) throws Exception { return PhoneSyncOccurrence.snoozeIdentity(c,local,mirror); }
    static void sendSnooze(Context c,JSONObject record,boolean status) throws Exception { PhoneSyncOccurrence.sendSnooze(c,record,status); }
    static synchronized String acceptedEpoch(Context c,String node) { return PhoneSyncOccurrence.acceptedEpoch(c,node); }
    static synchronized boolean fallbackOwner(Context c,String node,String epoch) { return PhoneSyncOccurrence.fallbackOwner(c,node,epoch); }
    private static void sendCommand(Context c,String id,String node,String epoch,String op,long alarm,
            String token,String occurrence,boolean value,long rev) {
        SEND.execute(()->{
            try {
                if(!node.equals(onePhone(c))) {
                    synchronized(PhoneSync.class) { if(pending!=null&&id.equals(pending.id)&&pending.dismiss) { startFetch(c,true); return; } }
                    finish(c,id,false,"Phone unavailable; refresh on watch"); return;
                }
                long issued;
                synchronized(PhoneSync.class) {
                    if(pending==null||!id.equals(pending.id)||!node.equals(owner)||!node.equals(reachable)||
                            !epoch.equals(snapshot.optString("epoch"))||SystemClock.elapsedRealtime()>=connectedUntil||
                            (pending.dismiss&&!PhoneSyncOccurrence.hasActiveSession(snapshot,alarm,token))) return;
                    issued=System.currentTimeMillis();
                    try {
                        SharedPreferences cp=commandPrefs(c); JSONObject b=new JSONObject(cp.getString("barrier","{}"));
                        if(id.equals(b.optString("id"))) {
                            b.put("safeAfter",Math.max(b.optLong("safeAfter",Long.MAX_VALUE),issued+60_000L));
                            if(!cp.edit().putInt("schemaVersion",CACHE_SCHEMA).putString("barrier",b.toString()).commit()) complicationBarrierFailed=true;
                        }
                    } catch(Exception failure) { complicationBarrierFailed=true; }
                }
                JSONObject payload=new JSONObject().put("op",op), identity=new JSONObject();
                if("setEnabled".equals(op)) payload.put("alarmId",alarm).put("enabled",value).put("revision",rev);
                else {
                    payload.put("snooze",value);
                    identity.put("alarmId",alarm).put("sessionToken",token).put("occurrenceId",occurrence);
                }
                send(c,node,CompanionProtocol.COMMAND,id,node,epoch,issued,issued+15_000,identity,payload)
                    .addOnFailureListener(EVENTS,e->commandFailure(c,id));
            } catch(Exception e) { commandFailure(c,id); }
        });
    }
    private static void commandFailure(Context c,String id) {
        synchronized(PhoneSync.class) {
            if(pending!=null&&id.equals(pending.id)&&pending.dismiss) { startFetch(c,true); return; }
        }
        finish(c,id,false,"Result unknown; refresh on watch");
    }
    public static synchronized JSONObject pendingCreate(Context context) { return PhoneSyncMutation.pendingCreate(context); }
    public static synchronized boolean forgetCreate(Context context, String requestId) { return PhoneSyncMutation.forgetCreate(context, requestId); }
    public static void createAlarm(Context context, JSONObject input, CreateCallback callback) { PhoneSyncMutation.createAlarm(context, input, callback); }
    public static void reconcileCreate(Context context, CreateCallback callback) { PhoneSyncMutation.reconcileCreate(context, callback); }
    public static synchronized JSONObject captureMutationTarget(Context context,long alarmId) { return PhoneSyncMutation.captureMutationTarget(context, alarmId); }
    public static synchronized JSONObject pendingMutation(Context context) { return PhoneSyncMutation.pendingMutation(context); }
    public static synchronized boolean forgetMutation(Context context, String requestId) { return PhoneSyncMutation.forgetMutation(context, requestId); }
    public static void editAlarm(Context context, JSONObject target, JSONObject patch, MutationCallback callback) { PhoneSyncMutation.editAlarm(context, target, patch, callback); }
    public static void deleteAlarm(Context context, JSONObject target, MutationCallback callback) { PhoneSyncMutation.deleteAlarm(context, target, callback); }
    public static void reconcileMutation(Context context, MutationCallback callback) { PhoneSyncMutation.reconcileMutation(context, callback); }
    static void reply(Context context,String node,String path,byte[] body) {
        if(!CompanionProtocol.COMMAND_PATH.equals(path)||node==null||node.isEmpty()) return;
        try {
            CompanionProtocol.Message message=CompanionProtocol.decode(body);
            if(CompanionProtocol.PHONE_DISMISSED.equals(message.operation)) {
                if(!message.reply()) phoneDismissed(context.getApplicationContext(),node,message);
                return;
            }
            if(!message.reply()) return;
            switch(message.operation) {
                case CompanionProtocol.SNOOZE, CompanionProtocol.SNOOZE_STATUS ->
                    WatchSnooze.reply(context.getApplicationContext(),node,message);
                case CompanionProtocol.DISMISS_ALL ->
                    PhoneDismissalJob.reply(context.getApplicationContext(),node,message);
                case CompanionProtocol.CREATE, CompanionProtocol.CREATE_STATUS ->
                    PhoneSyncMutation.createReply(context.getApplicationContext(),node,message);
                case CompanionProtocol.MUTATE, CompanionProtocol.MUTATE_STATUS ->
                    PhoneSyncMutation.mutationReply(context.getApplicationContext(),node,message);
                case CompanionProtocol.COMMAND -> commandReply(context.getApplicationContext(),node,message);
                default -> { }
            }
        } catch(Exception ignored) { }
    }
    private static void commandReply(Context c,String node,CompanionProtocol.Message message) {
        try {
            JSONObject result=message.result; String id=message.requestId; boolean ok=result.getBoolean("ok");
            synchronized(PhoneSync.class) {
                if(pending==null||!pending.node.equals(node)||!pending.id.equals(id)) return;
                if(!pending.epoch.equals(message.epoch)||!node.equals(owner)||!node.equals(reachable)||
                        !pending.epoch.equals(snapshot.optString("epoch"))||SystemClock.elapsedRealtime()>=connectedUntil||
                        (pending.dismiss&&(!message.identity.has("sessionToken")||
                            !pending.token.equals(message.sessionToken())||!pending.occurrence.equals(message.occurrenceId())||
                            pending.alarm!=message.alarmId()||!PhoneSyncOccurrence.noNewerSession(snapshot,pending.alarm,pending.token)))) ok=false;
                if(!ok&&pending.dismiss) { startFetch(c,true); return; }
                long committedRevision=ok?commandRevision(result,pending.baseRevision):-1;
                finish(c,id,ok,ok?"Phone alarm updated":"Phone change not confirmed; refresh on watch",committedRevision);
            }
        } catch(Exception ignored) { }
    }
    private static void phoneDismissed(Context c,String node,CompanionProtocol.Message message) {
        try {
            long now=System.currentTimeMillis();
            long dismissedAt=CompanionProtocol.integer(message.payload,"dismissedAt");
            String epoch=message.epoch, token=message.sessionToken(), occurrence=message.occurrenceId();
            long id=message.alarmId();
            if(message.payload.length()!=1||!node.equals(message.owner)||dismissedAt<now-30_000||dismissedAt>now+5_000||message.identity.length()!=3) return;
            synchronized(PhoneSync.class) {
                load(c);
                if(!node.equals(owner)||!epoch.equals(snapshot.optString("epoch"))) return;
            }
            boolean fallbackChanged=false, mirrorChanged=false;
            try { fallbackChanged=AlarmStore.acceptPhoneDismissal(c,node,epoch,id,occurrence); }
            catch(Exception failure) { android.util.Log.w("PhoneSync","Dismissal fallback cleanup failed",failure); }
            try { mirrorChanged=PhoneMirror.phoneDismissed(c,id,token,occurrence); }
            catch(RuntimeException failure) { android.util.Log.w("PhoneSync","Dismissal mirror cleanup failed",failure); }
            if(fallbackChanged) {
                try { AlarmStore.refreshService(c); }
                catch(RuntimeException failure) { android.util.Log.w("PhoneSync","Dismissal service refresh failed",failure); }
            }
            if(fallbackChanged||mirrorChanged) {
                PhoneMirror.refresh(c); ComplicationUpdateJob.changed(c,false);
            }
            requestSnapshot(c);
        } catch(Exception ignored) { }
    }
    static long commandRevision(JSONObject result,long baseRevision) {
        try {
            Object value=result.opt("revision");
            if(!(value instanceof Number) || baseRevision<0) return -1;
            long revision=new java.math.BigDecimal(value.toString()).longValueExact();
            return revision>=baseRevision ? revision : -1;
        } catch(Exception invalid) { return -1; }
    }
    private static void finish(Context c,String id,boolean ok,String message) {
        finish(c,id,ok,message,-1);
    }
    private static void finish(Context c,String id,boolean ok,String message,long committedRevision) {
        Callback callback;
        synchronized(PhoneSync.class) {
            if(pending==null||!pending.id.equals(id)) return;
            callback=pending.callback; pending=null;
            if(ok && committedRevision>=0) try {
                SharedPreferences cp=commandPrefs(c); JSONObject b=new JSONObject(cp.getString("barrier","{}"));
                if(id.equals(b.optString("id")) && committedRevision>=b.optLong("revision",Long.MAX_VALUE)) {
                    b.put("ack",true).put("committedRevision",committedRevision);
                    if(cp.edit().putInt("schemaVersion",CACHE_SCHEMA).putString("barrier",b.toString()).commit()) coverCommand(c,snapshot);
                }
            } catch(Exception ignored) { }
        }
        MAIN.post(()->callback.onResult(ok,message,committedRevision));
        broadcast(c);
        startFetch(c,true);
    }
    private PhoneSync() { }
}
