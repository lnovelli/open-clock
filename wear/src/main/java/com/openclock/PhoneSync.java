package com.openclock;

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
    private static final String PREFIX="/openclock/v1/", META=PREFIX+"snapshot", CHUNK=PREFIX+"chunk/",
        REQUEST=PREFIX+"request", COMMAND=PREFIX+"command", REPLY=PREFIX+"reply",
        CREATE=PREFIX+"create", CREATE_STATUS=PREFIX+"create-status", CREATE_REPLY=PREFIX+"create-reply",
        MUTATE=PREFIX+"mutate", MUTATE_STATUS=PREFIX+"mutate-status", MUTATE_REPLY=PREFIX+"mutate-reply",
        DISMISS_REPLY=PREFIX+"dismiss-occurrence-reply";
    private static final int CHUNK_SIZE=60_000, MAX_CHUNKS=64, MAX_RAW=4_000_000;
    private static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static final java.util.concurrent.ExecutorService FETCH=java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final java.util.concurrent.ExecutorService SEND=java.util.concurrent.Executors.newSingleThreadExecutor();
    // Deadlines/failure callbacks must not wait for fallback/store locks on MAIN.
    private static final java.util.concurrent.ScheduledExecutorService EVENTS=java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    private static final AtomicBoolean fetching=new AtomicBoolean(), dirty=new AtomicBoolean(), wantsRequest=new AtomicBoolean();
    private static volatile boolean lastReadComplete;
    private static JSONObject snapshot;
    private static String owner="", reachable="";
    private static long identityGeneration;
    private static long connectedUntil, complicationConfirmedUntil, lastDiscovery;
    // Failure to record advisory complication state must never block alarm controls.
    private static boolean complicationBarrierFailed;
    private static Pending pending;
    private static final class Pending {
        final String id,node,epoch,token; final long alarm,baseRevision; final boolean dismiss; final Callback callback;
        Pending(String id,String node,String epoch,long alarm,String token,boolean dismiss,long baseRevision,Callback callback) {
            this.id=id; this.node=node; this.epoch=epoch; this.alarm=alarm; this.token=token; this.dismiss=dismiss; this.baseRevision=baseRevision; this.callback=callback;
        }
    }
    private static SharedPreferences prefs(Context c) { return c.getApplicationContext().getSharedPreferences("phone-snapshot-v1",Context.MODE_PRIVATE); }
    private static synchronized void load(Context c) {
        if(snapshot!=null) return;
        try {
            SharedPreferences p=prefs(c); owner=p.getString("owner","");
            String raw=p.getString("snapshot","");
            snapshot=raw.length()<=MAX_RAW&&!raw.isEmpty()?FixedInstantSnapshot.decode(new JSONObject(raw)):empty();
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
            boolean unresolved = complicationBarrierFailed || pending != null || commandPrefs(context).contains("barrier")
                    || !createActive.isEmpty() || !mutationActive.isEmpty()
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
    private static SharedPreferences commandPrefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("complication-command-v1", Context.MODE_PRIVATE);
    }
    // Unknown outcomes require a phone snapshot after the bounded command window;
    // a merely newer revision is not sufficient.
    private static void coverCommand(Context c, JSONObject copy) {
        try {
            if(pending!=null) return;
            SharedPreferences p=commandPrefs(c); String raw=p.getString("barrier", "");
            if(raw.isEmpty()) return;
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
    private static String snapshotContent(JSONObject value) throws Exception {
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
    private static void broadcast(Context c) {
        WatchSnooze.recover(c);
        MAIN.post(() -> c.sendBroadcast(new Intent(ACTION_CHANGED).setPackage(c.getPackageName())));
        EVENTS.execute(() -> ComplicationUpdateJob.changed(c, false));
    }
    private static void startFetch(Context c,boolean request) {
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
        CapabilityInfo info=Tasks.await(Wearable.getCapabilityClient(c).getCapability("openclock_phone_v1",CapabilityClient.FILTER_REACHABLE),5,TimeUnit.SECONDS);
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
            if(attempt==null) Wearable.getMessageClient(c).sendMessage(node,REQUEST,new byte[0]);
            else try {
                Wearable.getMessageClient(c).sendMessage(node,REQUEST,new byte[0])
                        .addOnFailureListener(EVENTS,e->attempt.sendFailed=true);
            } catch(Exception failure) { attempt.sendFailed=true; }
        }
        try {
            byte[] metaBytes=get(c,node,META); if(metaBytes==null||metaBytes.length>2048) return;
            JSONObject meta=new JSONObject(new String(metaBytes,StandardCharsets.UTF_8));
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
            JSONObject next=FixedInstantSnapshot.decode(new JSONObject(json));
            JSONArray alarms=next.getJSONArray("alarms"), groups=next.getJSONArray("groups"), active=next.getJSONArray("active");
            String epoch=next.getString("epoch");
            if(next.getLong("revision")!=rev||next.getLong("updatedAt")!=meta.getLong("updatedAt")||
                !epoch.matches("[0-9a-f-]{36}")||alarms.length()>500||groups.length()>100||active.length()>500) return;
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
                if(!prefs(c).edit().putString("owner",node).putString("snapshot",json).commit()) return;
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
    private static byte[] get(Context c,String node,String path) throws Exception {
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
        final String node,id,epoch,op,token; final long rev,alarm; final boolean value;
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
                try {
                    SharedPreferences cp=commandPrefs(c);
                    JSONObject previous=cp.contains("barrier") ? new JSONObject(cp.getString("barrier","{}")) : null;
                    JSONObject barrier=new JSONObject().put("id",id).put("node",node).put("epoch",epoch)
                            .put("revision",rev).put("ack",false).put("safeAfter",System.currentTimeMillis()+60_000L);
                    if(previous!=null) {
                        barrier.put("overlap",true);
                        if(node.equals(previous.optString("node")) && epoch.equals(previous.optString("epoch")))
                            barrier.put("safeAfter",Math.max(barrier.getLong("safeAfter"),previous.optLong("safeAfter",Long.MAX_VALUE)));
                        else barrier.put("safeAfter",Long.MAX_VALUE);
                    }
                    if(!cp.edit().putString("barrier",barrier.toString()).commit()) complicationBarrierFailed=true;
                } catch(Exception failure) { complicationBarrierFailed=true; }
                pending=new Pending(id,node,epoch,alarm,token,"finish".equals(op)&&!value,rev,callback);
            }
        } catch(Exception e) { MAIN.post(()->callback.onResult(false,"Phone unavailable or snapshot not ready; refresh")); return; }
        broadcast(c);
        EVENTS.schedule(()->finish(c,id,false,"Result unknown; refresh on watch"),25_000,TimeUnit.MILLISECONDS);
        sendCommand(c,id,node,epoch,op,alarm,token,value,rev);
        if("finish".equals(op)&&!value) {
            EVENTS.schedule(()->sendCommand(c,id,node,epoch,op,alarm,token,value,rev),7_000,TimeUnit.MILLISECONDS);
            EVENTS.schedule(()->sendCommand(c,id,node,epoch,op,alarm,token,value,rev),14_000,TimeUnit.MILLISECONDS);
        }
    }
    private static boolean canonicalUuid(String value) {
        try { return value != null && UUID.fromString(value).toString().equals(value); }
        catch (RuntimeException invalid) { return false; }
    }
    // Called only outside the store lock. A token alone is not a fallback link:
    // node, epoch, phone alarm and occurrence must all agree with the cache.
    static synchronized String linkedMirrorToken(Context context, String node, String epoch,
                                                  long alarm, String occurrence) {
        load(context.getApplicationContext());
        if (node == null || node.isEmpty() || !node.equals(owner) || !canonicalUuid(epoch)
                || !epoch.equals(snapshot.optString("epoch")) || alarm <= 0 || !canonicalUuid(occurrence)) return null;
        JSONArray active = snapshot.optJSONArray("active");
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
    static synchronized java.util.Set<String> mirrorDismissalsInOutbox(Context context, JSONObject expected) {
        java.util.Set<String> result = new java.util.HashSet<>();
        Context c = context.getApplicationContext();
        load(c);
        if (snapshot != expected || owner.isEmpty()) return result;
        String epoch = snapshot.optString("epoch", "");
        if (!canonicalUuid(epoch)) return result;
        try {
            result.addAll(AlarmStore.consumedPhoneOccurrences(c, owner, epoch));
            JSONArray entries = AlarmStore.pendingPhoneDismissals(c);
            for (int i = 0; i < entries.length(); i++) {
                JSONObject item = entries.optJSONObject(i);
                if (item == null) continue;
                long id = item.optLong("id");
                String occurrence = item.optString("occurrenceId", "");
                if (id > 0 && canonicalUuid(occurrence) && owner.equals(item.optString("node"))
                        && epoch.equals(item.optString("epoch")) && item.optLong("expiresAt") > System.currentTimeMillis())
                    result.add(id + ":" + occurrence);
            }
            entries = AlarmStore.genericDismissals(c);
            for (int i = 0; i < entries.length(); i++) {
                JSONObject item=entries.optJSONObject(i);
                if(item==null) continue;
                long id=item.optLong("fallbackId");
                String occurrence=item.optString("fallbackOccurrence", "");
                if(id>0&&canonicalUuid(occurrence)&&owner.equals(item.optString("fallbackNode"))&&
                        epoch.equals(item.optString("fallbackEpoch"))&&item.optLong("expiresAt")>System.currentTimeMillis())
                    result.add(id+":"+occurrence);
            }
        } catch (RuntimeException unavailable) { /* no guessed match */ }
        return result;
    }
    static synchronized JSONObject mirrorIdentity(Context context, long id, String token) {
        load(context.getApplicationContext());
        if (owner.isEmpty() || !canonicalUuid(snapshot.optString("epoch")) || !canonicalUuid(token)) return null;
        JSONArray active = snapshot.optJSONArray("active");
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
        try { return new JSONObject().put("node", owner).put("epoch", snapshot.getString("epoch"))
                .put("id", id).put("token", token).put("occurrenceId", found.optString("occurrenceId", ""))
                .put("expiresAt", found.getLong("expiresAt")); }
        catch (Exception invalid) { return null; }
    }
    // Presentation arbitration only: never dismiss either occurrence here.
    // Keep the established PhoneSync -> AlarmStore lock order.
    static synchronized boolean hasActiveFallback(Context context, long id, String token) {
        JSONObject identity = mirrorIdentity(context, id, token);
        if (identity == null) return false;
        String occurrence = identity.optString("occurrenceId", "");
        if (!canonicalUuid(occurrence)) return false;
        JSONArray local = AlarmStore.active(context);
        for (int i = 0; i < local.length(); i++) {
            JSONObject row = local.optJSONObject(i);
            JSONObject active = row == null ? null : row.optJSONObject("_active");
            if (active != null && row.optBoolean("_phoneFallback") && !AlarmStore.localPhoneSnooze(row) && PhoneOccurrence.same(
                    identity.optString("node"), identity.optString("epoch"), id, occurrence,
                    row.optString("_phoneNode"), row.optString("_phoneEpoch"), row.optLong("_phoneId", -1),
                    active.optString("occurrenceId"))) return true;
        }
        return false;
    }
    private static boolean sameMirrorIdentity(Context c, JSONObject identity) {
        if (identity == null) return false;
        JSONObject current = mirrorIdentity(c, identity.optLong("id"), identity.optString("token"));
        return current != null && identity.optString("node").equals(current.optString("node"))
                && identity.optString("epoch").equals(current.optString("epoch"))
                && identity.optString("occurrenceId").equals(current.optString("occurrenceId"));
    }
    static synchronized void commandMirrorDismiss(Context c, JSONObject identity) {
        if (!sameMirrorIdentity(c, identity)) return;
        try {
            JSONObject cmd = new JSONObject().put("op", "finish").put("id", identity.getLong("id"))
                    .put("token", identity.getString("token")).put("snooze", false);
            command(c, cmd, (ok, message) -> requestSnapshot(c));
        } catch (Exception invalid) { requestSnapshot(c); }
    }
    private static boolean noNewerSession(JSONObject snap,long alarm,String token) {
        JSONArray active=snap.optJSONArray("active");
        if(active==null) return false;
        for(int i=0;i<active.length();i++) {
            JSONObject row=active.optJSONObject(i);
            if(row!=null&&row.optLong("id")==alarm&&!token.equals(row.optString("token"))) return false;
        }
        return true;
    }
    private static boolean hasActiveSession(JSONObject snap,long alarm,String token) {
        JSONArray active=snap.optJSONArray("active");
        if(active==null) return false;
        for(int i=0;i<active.length();i++) {
            JSONObject row=active.optJSONObject(i);
            if(row!=null&&row.optLong("id")==alarm&&token.equals(row.optString("token"))&&
                    row.optLong("expiresAt")>System.currentTimeMillis()) return true;
        }
        return false;
    }
    static synchronized boolean dismissalOwner(Context c,String node,String epoch,long alarm,String occurrence) {
        load(c);
        if(!node.equals(owner)||!epoch.equals(snapshot.optString("epoch"))) return false;
        JSONArray active=snapshot.optJSONArray("active");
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
    private static void sendCommand(Context c,String id,String node,String epoch,String op,long alarm,String token,boolean value,long rev) {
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
                            (pending.dismiss&&!hasActiveSession(snapshot,alarm,token))) return;
                    issued=System.currentTimeMillis();
                    try {
                        SharedPreferences cp=commandPrefs(c); JSONObject b=new JSONObject(cp.getString("barrier","{}"));
                        if(id.equals(b.optString("id"))) {
                            b.put("safeAfter",Math.max(b.optLong("safeAfter",Long.MAX_VALUE),issued+60_000L));
                            if(!cp.edit().putString("barrier",b.toString()).commit()) complicationBarrierFailed=true;
                        }
                    } catch(Exception failure) { complicationBarrierFailed=true; }
                }
                JSONObject cmd=new JSONObject().put("op",op).put("id",alarm)
                    .put("epoch",epoch).put("requestId",id).put("issuedAt",issued);
                if("setEnabled".equals(op)) cmd.put("enabled",value).put("revision",rev);
                else cmd.put("token",token).put("snooze",value);
                Wearable.getMessageClient(c).sendMessage(node,COMMAND,cmd.toString().getBytes(StandardCharsets.UTF_8))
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
    private static CreateCallback createCallback;
    private static String createActive="";
    private static String createNonce="";
    private static long createAttempt;
    private static SharedPreferences createPrefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("phone-create-v1",Context.MODE_PRIVATE);
    }
    /** Durable last create receipt/uncertainty, or null. Treat unknown as potentially created. */
    public static synchronized JSONObject pendingCreate(Context context) {
        try {
            String raw=createPrefs(context).getString("request","");
            return raw.isEmpty()?null:new JSONObject(raw);
        } catch(Exception e) { throw new IllegalStateException("Unreadable create state",e); }
    }
    /** Explicitly discard the barrier only after the user understands an unknown may have created an alarm. */
    public static synchronized boolean forgetCreate(Context context,String requestId) {
        JSONObject p=pendingCreate(context);
        if(p==null||!p.optString("requestId").equals(requestId)||!createActive.isEmpty()) return false;
        boolean removed=createPrefs(context).edit().remove("request").commit();
        if(removed) broadcast(context.getApplicationContext());
        return removed;
    }
    /**
     * Create one phone-owned, enabled, non-repeating alarm. Fields: integer hour/minute;
     * optional exact yyyy-MM-dd date, trimmed label (<=200 UTF-16 units), boolean sound/vibrate.
     * Omitted options use store defaults. No retries; uncertainty is durable across process death.
     */
    public static void createAlarm(Context context,JSONObject input,CreateCallback callback) {
        if(callback==null) return;
        Context c=context.getApplicationContext(); String id="";
        try {
            if(input==null) throw new IllegalArgumentException();
            java.util.Iterator<String> keys=input.keys();
            while(keys.hasNext()) if(!java.util.Arrays.asList("hour","minute","date","label","sound","vibrate").contains(keys.next())) throw new IllegalArgumentException();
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
            boolean sound=input.optBoolean("sound",false), vibrate=input.optBoolean("vibrate",true);
            String node,epoch,nonce=UUID.randomUUID().toString(); long issued=System.currentTimeMillis();
            synchronized(PhoneSync.class) {
                load(c); JSONObject previous=pendingCreate(c);
                if(!createActive.isEmpty()||(previous!=null&&!"created".equals(previous.optString("status")))||
                    reachable.isEmpty()||!reachable.equals(owner)||SystemClock.elapsedRealtime()>=connectedUntil) throw new IllegalStateException();
                node=owner; epoch=snapshot.getString("epoch"); id=UUID.randomUUID().toString();
                JSONObject details=new JSONObject().put("hour",hour).put("minute",minute).put("label",label)
                    .put("sound",sound).put("vibrate",vibrate).put("date",date.isEmpty()?JSONObject.NULL:date);
                JSONObject record=new JSONObject().put("requestId",id).put("node",node).put("epoch",epoch)
                    .put("status","unknown").put("alarm",details);
                if(!createPrefs(c).edit().putString("request",record.toString()).commit()) throw new IllegalStateException();
                createActive=id; createNonce=nonce; createCallback=callback; createAttempt++;
            }
            broadcast(c);
            java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream out=new java.io.DataOutputStream(bytes);
            out.writeByte(1); out.writeUTF(id); out.writeUTF(epoch); out.writeUTF(nonce); out.writeLong(issued);
            out.writeByte((int)hour); out.writeByte((int)minute); out.writeUTF(date); out.writeUTF(label);
            out.writeByte((sound?1:0)|(vibrate?2:0)); out.flush();
            sendCreate(c,id,node,epoch,CREATE,bytes.toByteArray());
        } catch(Exception e) {
            synchronized(PhoneSync.class) {
                if(!id.isEmpty()&&id.equals(createActive)) { completeCreate(c,id,"unknown",0,0); return; }
            }
            MAIN.post(()->callback.onResult("not_sent","",0,0));
        }
    }
    /** Read-only reconciliation; never re-sends the create mutation. */
    public static void reconcileCreate(Context context,CreateCallback callback) {
        if(callback==null) return;
        Context c=context.getApplicationContext(); String id="";
        try {
            String node,epoch,nonce=UUID.randomUUID().toString();
            synchronized(PhoneSync.class) {
                load(c); JSONObject p=pendingCreate(c);
                if(p==null||!createActive.isEmpty()) throw new IllegalStateException();
                id=p.getString("requestId"); node=p.getString("node"); epoch=p.getString("epoch");
                if(!node.equals(owner)||!node.equals(reachable)||!epoch.equals(snapshot.optString("epoch"))||SystemClock.elapsedRealtime()>=connectedUntil) throw new IllegalStateException();
                if("created".equals(p.optString("status"))) {
                    String done=id; long alarm=p.getLong("alarmId"), revision=p.getLong("revision");
                    MAIN.post(()->callback.onResult("created",done,alarm,revision)); return;
                }
                createActive=id; createNonce=nonce; createCallback=callback; createAttempt++;
            }
            broadcast(c);
            java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream out=new java.io.DataOutputStream(bytes);
            out.writeByte(1); out.writeUTF(id); out.writeUTF(epoch); out.writeUTF(nonce); out.writeLong(System.currentTimeMillis()); out.flush();
            sendCreate(c,id,node,epoch,CREATE_STATUS,bytes.toByteArray());
        } catch(Exception e) {
            if(!id.isEmpty()) {
                synchronized(PhoneSync.class) { if(id.equals(createActive)) { completeCreate(c,id,"unknown",0,0); return; } }
                String request=id; MAIN.post(()->callback.onResult("unknown",request,0,0));
            } else MAIN.post(()->callback.onResult("not_sent","",0,0));
        }
    }
    private static void sendCreate(Context c,String id,String node,String epoch,String path,byte[] body) {
        final long attempt; synchronized(PhoneSync.class) { attempt=createAttempt; }
        EVENTS.schedule(()->finishCreateAttempt(c,id,attempt),25_000,TimeUnit.MILLISECONDS);
        SEND.execute(()->{
            try {
                if(!node.equals(onePhone(c))) { finishCreateAttempt(c,id,attempt); return; }
                synchronized(PhoneSync.class) {
                    if(!id.equals(createActive)||attempt!=createAttempt||!node.equals(owner)||!node.equals(reachable)||
                        !epoch.equals(snapshot.optString("epoch"))||SystemClock.elapsedRealtime()>=connectedUntil) {
                        finishCreateAttempt(c,id,attempt); return;
                    }
                    Wearable.getMessageClient(c).sendMessage(node,path,body)
                        .addOnFailureListener(EVENTS,e->finishCreateAttempt(c,id,attempt));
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
        CreateCallback callback=null;
        synchronized(PhoneSync.class) {
            if(id.equals(createActive)) { callback=createCallback; createCallback=null; createActive=""; createNonce=""; }
        }
        if(callback!=null) { CreateCallback cb=callback; MAIN.post(()->cb.onResult(status,id,alarm,revision)); }
        broadcast(c);
        if("created".equals(status)) startFetch(c,true);
    }
    private static void createReply(Context c,String node,byte[] body) {
        if(body==null||body.length>1024) return;
        try {
            JSONObject r=new JSONObject(new String(body,StandardCharsets.UTF_8));
            String id=r.getString("requestId"), epoch=r.getString("epoch"), nonce=r.getString("nonce"), status=r.getString("status");
            long alarm=0, revision=0;
            synchronized(PhoneSync.class) {
                load(c); JSONObject p=pendingCreate(c);
                if(p==null||!id.equals(p.optString("requestId"))||!node.equals(p.optString("node"))||
                    !epoch.equals(p.optString("epoch"))||!node.equals(owner)||!node.equals(reachable)||
                    !epoch.equals(snapshot.optString("epoch"))||SystemClock.elapsedRealtime()>=connectedUntil) return;
                if("created".equals(status)) {
                    if(!(r.opt("alarmId") instanceof Number)||!(r.opt("revision") instanceof Number)) return;
                    alarm=r.getLong("alarmId"); revision=r.getLong("revision"); if(alarm<1||revision<1) return;
                    p.put("status","created").put("alarmId",alarm).put("revision",revision);
                    if(!createPrefs(c).edit().putString("request",p.toString()).commit()) return;
                } else if(!"unknown".equals(status)) return;
                else if("created".equals(p.optString("status"))||!id.equals(createActive)||!nonce.equals(createNonce)) return;
                completeCreate(c,id,status,alarm,revision);
            }
        } catch(Exception ignored) { }
    }
    /** committed is a durable receipt; capacity/unknown may have applied; not_sent was not dispatched. */
    public interface MutationCallback { void onResult(String status,String requestId,long alarmId,long revision); }
    private static SharedPreferences mutationPrefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("phone-mutation-v1",Context.MODE_PRIVATE);
    }
    private static MutationCallback mutationCallback;
    private static String mutationActive="", mutationNonce="";
    private static long mutationAttempt;
    /** Capture once when opening an editor or delete confirmation; persist this token across recreation. */
    public static synchronized JSONObject captureMutationTarget(Context context,long alarmId) {
        try {
            Context c=context.getApplicationContext(); load(c);
            if(alarmId<1||owner.isEmpty()||!owner.equals(reachable)||SystemClock.elapsedRealtime()>=connectedUntil) return null;
            JSONArray rows=snapshot.getJSONArray("alarms"); JSONObject row=null;
            for(int i=0;i<rows.length();i++) if(rows.getJSONObject(i).optLong("id")==alarmId) { row=rows.getJSONObject(i); break; }
            String epoch=snapshot.getString("epoch"); long revision=snapshot.getLong("revision");
            if(row==null||revision<0||!epoch.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) return null;
            return new JSONObject().put("node",owner).put("epoch",epoch).put("revision",revision)
                .put("alarmId",alarmId).put("requestId",UUID.randomUUID().toString()).put("alarm",new JSONObject(row.toString()));
        } catch(Exception e) { return null; }
    }
    /** Durable barrier, including submitted patch; null means none. Never treat unknown as rejection. */
    public static synchronized JSONObject pendingMutation(Context context) {
        try { String s=mutationPrefs(context).getString("request",""); return s.isEmpty()?null:new JSONObject(s); }
        catch(Exception e) { throw new IllegalStateException("Unreadable mutation state",e); }
    }
    /** Explicit UI confirmation required for unknown: it may already have changed/deleted the phone alarm. */
    public static synchronized boolean forgetMutation(Context context,String requestId) {
        JSONObject p=pendingMutation(context);
        if(p==null||!requestId.equals(p.optString("requestId"))||!mutationActive.isEmpty()) return false;
        boolean removed=mutationPrefs(context).edit().remove("request").commit();
        if(removed) broadcast(context.getApplicationContext());
        return removed;
    }
    /** Patch only supplied fields; never retry the write after uncertain dispatch. */
    public static void editAlarm(Context context,JSONObject target,JSONObject patch,MutationCallback callback) {
        mutate(context,target,"edit",patch,callback);
    }
    public static void deleteAlarm(Context context,JSONObject target,MutationCallback callback) {
        mutate(context,target,"delete",null,callback);
    }
    private static void mutate(Context context,JSONObject target,String op,JSONObject input,MutationCallback callback) {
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
            java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream out=new java.io.DataOutputStream(bytes);
            out.writeByte(1); out.writeUTF(id); out.writeUTF(epoch); out.writeUTF(nonce); out.writeLong(issued);
            out.writeByte("edit".equals(op)?1:2); out.writeLong(alarm); out.writeLong(revision);
            if(patch!=null) out.writeUTF(patch.toString()); out.flush();
            byte[] body=bytes.toByteArray(); if(body.length>8192) throw new IllegalArgumentException();
            synchronized(PhoneSync.class) {
                load(c);
                if(pendingMutation(c)!=null||!mutationActive.isEmpty()||!node.equals(owner)||!node.equals(reachable)||
                    !epoch.equals(snapshot.optString("epoch"))||snapshot.optLong("revision",-1)!=revision||SystemClock.elapsedRealtime()>=connectedUntil)
                    throw new IllegalStateException();
                JSONObject record=new JSONObject().put("requestId",id).put("node",node).put("epoch",epoch)
                    .put("op",op).put("alarmId",alarm).put("baseRevision",revision).put("status","unknown");
                if(patch!=null) record.put("patch",patch);
                if(!mutationPrefs(c).edit().putString("request",record.toString()).commit()) throw new IllegalStateException();
                mutationActive=id; mutationNonce=nonce; mutationCallback=callback; mutationAttempt++; armed=true;
            }
            broadcast(c);
            sendMutation(c,id,node,epoch,MUTATE,body);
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
            String result=exists?"unknown":"not_sent"; MAIN.post(()->callback.onResult(result,request,0,0));
        }
    }
    /** Read-only receipt lookup; absent is unknown, not a rejection. */
    public static void reconcileMutation(Context context,MutationCallback callback) {
        if(callback==null) return;
        Context c=context.getApplicationContext(); String id=""; boolean armed=false;
        try {
            String node,epoch,nonce=UUID.randomUUID().toString();
            synchronized(PhoneSync.class) {
                load(c); JSONObject p=pendingMutation(c);
                if(p==null) throw new IllegalStateException();
                id=p.getString("requestId"); node=p.getString("node"); epoch=p.getString("epoch");
                if(!mutationActive.isEmpty()) throw new IllegalStateException();
                if("committed".equals(p.optString("status"))) {
                    String done=id; long alarm=p.getLong("alarmId"), revision=p.getLong("revision");
                    MAIN.post(()->callback.onResult("committed",done,alarm,revision)); return;
                }

                if(!node.equals(owner)||!node.equals(reachable)||!epoch.equals(snapshot.optString("epoch"))||SystemClock.elapsedRealtime()>=connectedUntil) throw new IllegalStateException();
                mutationActive=id; mutationNonce=nonce; mutationCallback=callback; mutationAttempt++; armed=true;
            }
            broadcast(c);
            java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream out=new java.io.DataOutputStream(bytes);
            out.writeByte(1); out.writeUTF(id); out.writeUTF(epoch); out.writeUTF(nonce); out.writeLong(System.currentTimeMillis()); out.flush();
            sendMutation(c,id,node,epoch,MUTATE_STATUS,bytes.toByteArray());
        } catch(Exception e) {
            synchronized(PhoneSync.class) { if(armed&&id.equals(mutationActive)) { completeMutation(c,id,"unknown",0,0); return; } }
            String request=id; MAIN.post(()->callback.onResult(request.isEmpty()?"not_sent":"unknown",request,0,0));
        }
    }
    private static void sendMutation(Context c,String id,String node,String epoch,String path,byte[] body) {
        final long attempt; synchronized(PhoneSync.class) { attempt=mutationAttempt; }
        EVENTS.schedule(()->finishMutationAttempt(c,id,attempt),25_000,TimeUnit.MILLISECONDS);
        SEND.execute(()->{
            try {
                if(!node.equals(onePhone(c))) { finishMutationAttempt(c,id,attempt); return; }
                synchronized(PhoneSync.class) {
                    if(!id.equals(mutationActive)||attempt!=mutationAttempt||!node.equals(owner)||!node.equals(reachable)||
                        !epoch.equals(snapshot.optString("epoch"))||SystemClock.elapsedRealtime()>=connectedUntil) {
                        finishMutationAttempt(c,id,attempt); return;
                    }
                    Wearable.getMessageClient(c).sendMessage(node,path,body).addOnFailureListener(EVENTS,e->finishMutationAttempt(c,id,attempt));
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
        MutationCallback cb=null;
        synchronized(PhoneSync.class) {
            if(id.equals(mutationActive)) { cb=mutationCallback; mutationCallback=null; mutationActive=""; mutationNonce=""; }
        }
        if(cb!=null) { MutationCallback result=cb; MAIN.post(()->result.onResult(status,id,alarm,revision)); }
        broadcast(c); if("committed".equals(status)) startFetch(c,true);
    }
    private static void mutationReply(Context c,String node,byte[] body) {
        if(body==null||body.length>1024) return;
        try {
            JSONObject r=new JSONObject(new String(body,StandardCharsets.UTF_8));
            String id=r.getString("requestId"), epoch=r.getString("epoch"), nonce=r.getString("nonce"), status=r.getString("status");
            synchronized(PhoneSync.class) {
                load(c); JSONObject p=pendingMutation(c);
                if(p==null||!id.equals(p.optString("requestId"))||!node.equals(p.optString("node"))||
                    !epoch.equals(p.optString("epoch"))||!node.equals(owner)||!epoch.equals(snapshot.optString("epoch"))) return;
                long alarm=0, revision=0;
                if("committed".equals(status)) {
                    if(!(r.opt("alarmId") instanceof Number)||!(r.opt("revision") instanceof Number)||!r.getString("op").equals(p.getString("op"))) return;
                    alarm=r.getLong("alarmId"); revision=r.getLong("revision");
                    if(alarm!=p.getLong("alarmId")||revision<=p.getLong("baseRevision")||
                        !r.getString("fingerprint").equals(AlarmStore.wearMutationFingerprint(p.getString("op"),alarm,p.getLong("baseRevision"),p.optJSONObject("patch")))) return;
                    p.put("status","committed").put("revision",revision);
                    if(!mutationPrefs(c).edit().putString("request",p.toString()).commit()) return;
                } else if("capacity".equals(status)) {
                    if("committed".equals(p.optString("status"))||!id.equals(mutationActive)||!nonce.equals(mutationNonce)) return;
                    // This delivery did not commit, but a delayed replay could still
                    // commit if space changes; retain the uncertainty barrier.
                    p.put("status","capacity");
                    if(!mutationPrefs(c).edit().putString("request",p.toString()).commit()) return;
                } else if(!"unknown".equals(status)||"committed".equals(p.optString("status"))||
                        !id.equals(mutationActive)||!nonce.equals(mutationNonce)) return;
                completeMutation(c,id,status,alarm,revision);
            }
        } catch(Exception ignored) { }
    }
    static void reply(Context context,String node,String path,byte[] body) {
        if(SnoozeProtocol.REPLY.equals(path)) { WatchSnooze.reply(context.getApplicationContext(),node,body); return; }
        if(GenericDismissProtocol.REPLY.equals(path)) { PhoneDismissalJob.reply(context.getApplicationContext(),node,body); return; }
        if(CREATE_REPLY.equals(path)) { createReply(context.getApplicationContext(),node,body); return; }
        if(MUTATE_REPLY.equals(path)) { mutationReply(context.getApplicationContext(),node,body); return; }
        if(!REPLY.equals(path)||body==null||body.length>1024) return;
        try {
            JSONObject result=new JSONObject(new String(body,StandardCharsets.UTF_8));
            String id=result.getString("requestId"); boolean ok=result.getBoolean("ok");
            synchronized(PhoneSync.class) {
                if(pending==null||!pending.node.equals(node)||!pending.id.equals(id)) return;
                if(!pending.epoch.equals(result.optString("epoch"))||!node.equals(owner)||!node.equals(reachable)||!pending.epoch.equals(snapshot.optString("epoch"))||
                        SystemClock.elapsedRealtime()>=connectedUntil||
                        (pending.dismiss&&!noNewerSession(snapshot,pending.alarm,pending.token))) ok=false;
                if(!ok&&pending.dismiss) { startFetch(context.getApplicationContext(),true); return; }
                long committedRevision = ok ? commandRevision(result,pending.baseRevision) : -1;
                finish(context.getApplicationContext(),id,ok,ok?"Phone alarm updated":"Phone change not confirmed; refresh on watch",committedRevision);
            }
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
                    if(cp.edit().putString("barrier",b.toString()).commit()) coverCommand(c,snapshot);
                }
            } catch(Exception ignored) { }
        }
        MAIN.post(()->callback.onResult(ok,message,committedRevision));
        broadcast(c);
        startFetch(c,true);
    }
    static synchronized JSONObject snoozeTemplate(Context c,JSONObject mirror) throws Exception {
        load(c); JSONObject template=new JSONObject(mirror.toString());
        JSONObject saved=AlarmStore.find(snapshot.getJSONArray("alarms"),mirror.getLong("id"));
        if(saved!=null) for(String k:new String[]{"label","sound","vibrate","vibrationPattern","snoozeEnabled","snoozeMinutes","snoozeCount"})
            if(saved.has(k)) template.put(k,saved.get(k));
        // Older mirrors may omit the count, but an exact published lineage can establish it.
        if(!template.has("snoozeUsed")&&saved!=null) {
            JSONArray lineage=saved.optJSONArray("snoozeLineage");
            if(lineage!=null) for(int i=0;i<lineage.length();i++) {
                JSONObject transition=lineage.getJSONObject(i);
                if(mirror.optString("occurrenceId").equals(transition.optString("nextOccurrenceId"))) template.put("snoozeUsed",transition.getInt("snoozeUsed"));
            }
        }
        if(!template.has("snoozeUsed")) {
            JSONObject known=AlarmStore.mirrorSnoozeTemplate(c,mirrorIdentity(c,mirror.getLong("id"),mirror.getString("token")),template);
            if(known!=null) template=known;
        }
        return template;
    }
    /** Exact accepted owner/epoch/occurrence join, never an ID/time guess. */
    static synchronized JSONObject snoozeIdentity(Context c,JSONObject local,boolean mirror) throws Exception {
        load(c);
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
        if(!origin.optString("node").equals(owner)||!origin.optString("epoch").equals(snapshot.optString("epoch"))) { origin.put("token",""); return origin; }
        JSONArray active=snapshot.optJSONArray("active"); JSONObject match=null;
        if(active!=null) for(int i=0;i<active.length();i++) {
            JSONObject a=active.getJSONObject(i);
            if(a.optLong("id")==origin.optLong("id")&&SnoozeProtocol.uuid(origin.optString("occurrenceId"))
                &&origin.getString("occurrenceId").equals(a.optString("occurrenceId"))&&a.optLong("expiresAt")>System.currentTimeMillis()) {
                if(match!=null) { origin.put("token",""); return origin; } match=a;
            }
        }
        if(match!=null) origin.put("mirrorToken",match.getString("token"));
        origin.put("token",match==null||snapshot.optInt("snoozeProtocol")!=2?"":match.getString("token")); return origin;
    }
    /** Background-only; no store/UI/identity lock held across transport. No write retries. */
    static void sendSnooze(Context c,JSONObject record,boolean status) throws Exception {
        JSONObject request=record.getJSONObject("request"); String node=record.getString("node");
        synchronized(PhoneSync.class) {
            load(c);
            if(!node.equals(owner)||!request.getString("epoch").equals(snapshot.optString("epoch"))
                ||snapshot.optInt("snoozeProtocol")!=2) throw new IllegalStateException("Phone ownership unverified");
        }
        if(!node.equals(onePhone(c))) throw new IllegalStateException("Phone unavailable");
        synchronized(PhoneSync.class) {
            if(!node.equals(owner)||!request.getString("epoch").equals(snapshot.optString("epoch"))) throw new IllegalStateException("Phone changed");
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
        Tasks.await(Wearable.getMessageClient(c).sendMessage(node,status?SnoozeProtocol.STATUS:SnoozeProtocol.REQUEST,
            request.toString().getBytes(StandardCharsets.UTF_8)),3,TimeUnit.SECONDS);
    }
    static synchronized boolean fallbackOwner(Context c,String node,String epoch) {
        load(c); return node.equals(owner)&&epoch.equals(snapshot.optString("epoch"));
    }
    private PhoneSync() { }
}
