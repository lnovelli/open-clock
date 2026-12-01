package com.openclock;

import com.openclock.companion.CompanionProtocol;
import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.CapabilityClient;
import com.google.android.gms.wearable.CapabilityInfo;
import com.google.android.gms.wearable.MessageEvent;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.Wearable;
import com.google.android.gms.wearable.WearableListenerService;

import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Only matching v3 signed apps can use the Play-services Data Layer. */
public final class WearPhoneListener extends WearableListenerService {
    @Override public void onMessageReceived(MessageEvent event) {
        String node=event.getSourceNodeId(); byte[] body=event.getData();
        if(!CompanionProtocol.COMMAND_PATH.equals(event.getPath())||node==null||node.isEmpty()||
                node.length()>256||body==null) return;
        handle(node,body);
    }

    private void handle(String node,byte[] body) {
        try {
            CompanionProtocol.Message message=CompanionProtocol.decode(body);
            if(message.reply()) return;
            CapabilityInfo info=Tasks.await(Wearable.getCapabilityClient(this)
                .getCapability(CompanionProtocol.WATCH_CAPABILITY,CapabilityClient.FILTER_REACHABLE),5,TimeUnit.SECONDS);
            boolean found=false; for(Node peer:info.getNodes()) if(node.equals(peer.getId())) found=true;
            if(!found) return;
            String local=Tasks.await(Wearable.getNodeClient(this).getLocalNode(),3,TimeUnit.SECONDS).getId();
            long now=System.currentTimeMillis();
            if(!local.equals(message.owner)||
                    !(WearSync.epoch(this).equals(message.epoch)||
                        (CompanionProtocol.REQUEST_SNAPSHOT.equals(message.operation)&&
                            "00000000-0000-0000-0000-000000000000".equals(message.epoch)))||
                    message.issuedAt>now+5_000||message.expiresAt<=now) return;
            boolean status=CompanionProtocol.CREATE_STATUS.equals(message.operation)||
                CompanionProtocol.MUTATE_STATUS.equals(message.operation)||
                CompanionProtocol.SNOOZE_STATUS.equals(message.operation);
            if(!status&&!CompanionProtocol.REQUEST_SNAPSHOT.equals(message.operation)&&
                    !CompanionProtocol.DISMISS_ALL.equals(message.operation)&&
                    message.issuedAt<now-CompanionProtocol.WRITE_WINDOW) return;
            switch(message.operation) {
                case CompanionProtocol.REQUEST_SNAPSHOT -> WearSync.requestFromListener(this);
                case CompanionProtocol.DISMISS_ALL -> dismissAll(node,message);
                case CompanionProtocol.SNOOZE, CompanionProtocol.SNOOZE_STATUS -> snooze(node,message);
                case CompanionProtocol.CREATE, CompanionProtocol.CREATE_STATUS -> create(node,message);
                case CompanionProtocol.MUTATE, CompanionProtocol.MUTATE_STATUS -> mutate(node,message);
                case CompanionProtocol.COMMAND -> command(node,message);
                default -> { }
            }
        } catch(Exception ignored) { }
    }

    private void dismissAll(String node,CompanionProtocol.Message message) throws Exception {
        if(message.payload.length()!=0||message.identity.length()!=0||
                message.expiresAt-message.issuedAt!=CompanionProtocol.COMMAND_LIFETIME) return;
        boolean ok=false;
        try { ok=AlarmStore.wearDismissAll(this,node,message.requestId,message.issuedAt,message.expiresAt); }
        catch(Exception failure) { android.util.Log.w("OpenClock","Dismiss-all failed",failure); }
        if(ok) {
            try { AlarmStore.reconcileDismissedNotifications(this); }
            catch(Exception failure) { android.util.Log.w("OpenClock","Dismiss-all notification repair failed",failure); }
            try { AlarmStore.refreshService(this); } catch(RuntimeException ignored) { }
            WearSync.publishSoon(this);
        }
        reply(node,message,new JSONObject().put("ok",ok));
    }

    private void snooze(String node,CompanionProtocol.Message message) throws Exception {
        if(message.payload.length()!=(CompanionProtocol.SNOOZE_STATUS.equals(message.operation)?2:1)) return;
        JSONObject request=message.snoozeRequest(); CompanionProtocol.validateSnooze(request);
        if(message.expiresAt-message.issuedAt>CompanionProtocol.WRITE_WINDOW+5_000) return;
        JSONObject receipt=null; String status="unknown";
        try {
            receipt=CompanionProtocol.SNOOZE.equals(message.operation)?AlarmStore.wearSnooze(this,node,request):
                AlarmStore.wearSnoozeReceipt(this,node,request);
        } catch(AlarmStore.WearReceiptCapacityException full) { status="capacity"; }
        catch(AlarmStore.WearSnoozeRejectedException rejected) { status="rejected"; }
        catch(Exception uncertain) { /* Only a durable positive receipt proves commit. */ }
        JSONObject result=new JSONObject().put("status",receipt==null?status:"committed");
        if(receipt!=null) { result.put("receipt",receipt); WearSync.publishSoon(this); }
        reply(node,message,result);
    }

    private void create(String node,CompanionProtocol.Message message) throws Exception {
        JSONObject payload=message.payload;
        String nonce=payload.getString("nonce"); if(!CompanionProtocol.uuid(nonce)) return;
        boolean write=CompanionProtocol.CREATE.equals(message.operation);
        JSONObject alarm=null;
        if(write) {
            if(payload.length()==7) requireAllowed(payload,"hour","minute","date","label","sound","vibrate","nonce");
            else if(payload.length()==8) requireAllowed(payload,"hour","minute","date","timeZone","label","sound","vibrate","nonce");
            else throw new IllegalArgumentException("Invalid create fields");
            for(String key:new String[]{"hour","minute","date","label","sound","vibrate","nonce"})
                if(!payload.has(key)) throw new IllegalArgumentException("Missing field");
            long hour=CompanionProtocol.integer(payload,"hour"), minute=CompanionProtocol.integer(payload,"minute");
            String date=payload.getString("date"), label=payload.getString("label");
            if(hour<0||hour>23||minute<0||minute>59||!(payload.get("date") instanceof String)||
                    !(payload.get("label") instanceof String)||label.length()>200||!label.equals(label.trim())||
                    !(payload.get("sound") instanceof Boolean)||!(payload.get("vibrate") instanceof Boolean)) return;
            if(!date.isEmpty()) AlarmTimes.parseDate(date);
            alarm=new JSONObject().put("hour",hour).put("minute",minute).put("label",label)
                .put("sound",payload.getBoolean("sound")).put("vibrate",payload.getBoolean("vibrate"));
            if(payload.has("timeZone")) alarm.put("timeZone",payload.get("timeZone"));
            if(!date.isEmpty()) alarm.put("date",date);
        } else if(payload.length()!=1) return;
        JSONObject receipt=null;
        try {
            receipt=write?AlarmStore.wearCreate(this,alarm,node,message.requestId,message.expiresAt,
                    android.os.SystemClock.elapsedRealtime()+Math.max(0,message.expiresAt-System.currentTimeMillis())):
                    AlarmStore.wearCreateReceipt(this,node,message.requestId);
        } catch(Exception ignored) { /* A failure can follow commit: only reconcile, never retry. */ }
        JSONObject result=new JSONObject().put("nonce",nonce).put("status",receipt==null?"unknown":"created");
        if(receipt!=null) {
            result.put("alarmId",receipt.getLong("alarmId")).put("revision",receipt.getLong("revision"));
            WearSync.publishSoon(this);
        }
        reply(node,message,result);
    }

    private void mutate(String node,CompanionProtocol.Message message) throws Exception {
        JSONObject payload=message.payload; String nonce=payload.getString("nonce");
        if(!CompanionProtocol.uuid(nonce)) return;
        JSONObject patch=null; String op=""; long id=0,revision=0;
        boolean write=CompanionProtocol.MUTATE.equals(message.operation);
        if(write) {
            requireAllowed(payload,"op","alarmId","revision","patch","nonce"); op=payload.getString("op");
            id=CompanionProtocol.integer(payload,"alarmId"); revision=CompanionProtocol.integer(payload,"revision");
            if(id<1||revision<0) return;
            if("edit".equals(op)) { patch=payload.getJSONObject("patch"); AlarmStore.validateWearPatch(patch); }
            else if(!"delete".equals(op)||payload.has("patch")) return;
            if(!("edit".equals(op)?payload.length()==5:payload.length()==4)) return;
        } else if(payload.length()!=1) return;
        JSONObject receipt=null; boolean capacity=false;
        try {
            receipt=write?AlarmStore.wearMutation(this,node,message.epoch,message.requestId,op,id,revision,patch,
                    message.expiresAt,android.os.SystemClock.elapsedRealtime()+Math.max(0,message.expiresAt-System.currentTimeMillis())):
                    AlarmStore.wearMutationReceipt(this,node,message.epoch,message.requestId);
        } catch(AlarmStore.WearReceiptCapacityException full) { capacity=true; }
        catch(Exception ignored) { /* Commit may already have succeeded; never retry the write. */ }
        JSONObject result=new JSONObject().put("nonce",nonce).put("status",receipt!=null?"committed":capacity?"capacity":"unknown");
        if(receipt!=null) {
            result.put("op",receipt.getString("op")).put("alarmId",receipt.getLong("alarmId"))
                .put("revision",receipt.getLong("revision")).put("fingerprint",receipt.getString("fingerprint"));
            WearSync.publishSoon(this);
        }
        reply(node,message,result);
    }

    private void command(String node,CompanionProtocol.Message message) throws Exception {
        JSONObject payload=message.payload; String op=payload.getString("op"); boolean ok=false;
        long committedRevision=-1;
        try {
            if("setEnabled".equals(op)) {
                requireKeys(payload,"op","alarmId","enabled","revision");
                if(message.identity.length()!=0||!(payload.get("enabled") instanceof Boolean)) return;
                long id=CompanionProtocol.integer(payload,"alarmId"), revision=CompanionProtocol.integer(payload,"revision");
                if(id<1||revision<0) return;
                AlarmStore.wearSetEnabled(this,revision,id,payload.getBoolean("enabled"),message.expiresAt);
            } else if("finish".equals(op)) {
                requireKeys(payload,"op","snooze");
                if(payload.getBoolean("snooze")||message.identity.length()!=3) return;
                AlarmStore.wearFinish(this,message.alarmId(),message.sessionToken(),message.occurrenceId(),false,message.expiresAt);
            } else return;
            ok=true;
            try { committedRevision=AlarmStore.wearSnapshot(this).getLong("revision"); } catch(Exception ignored) { }
        } catch(Exception ignored) { }
        if(ok) WearSync.publishSoon(this);
        JSONObject result=new JSONObject().put("ok",ok).put("message",ok?"Phone alarm updated":
            "Could not update phone alarm; refresh on watch");
        if(ok&&committedRevision>=0) result.put("revision",committedRevision);
        reply(node,message,result);
    }

    private void reply(String node,CompanionProtocol.Message request,JSONObject result) throws Exception {
        Tasks.await(Wearable.getMessageClient(this).sendMessage(node,CompanionProtocol.COMMAND_PATH,
            CompanionProtocol.encode(CompanionProtocol.result(request,result))),5,TimeUnit.SECONDS);
    }

    private static void requireKeys(JSONObject object,String... keys) throws Exception {
        requireAllowed(object,keys);
        for(String key:keys) if(!object.has(key)) throw new IllegalArgumentException("Missing field");
    }
    private static void requireAllowed(JSONObject object,String... keys) {
        java.util.Set<String> allowed=new java.util.HashSet<>(java.util.Arrays.asList(keys));
        java.util.Iterator<String> actual=object.keys();
        while(actual.hasNext()) if(!allowed.contains(actual.next())) throw new IllegalArgumentException("Unknown field");
    }
}
