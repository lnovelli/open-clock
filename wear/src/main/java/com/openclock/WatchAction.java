package com.openclock;

import android.app.NotificationManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONObject;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Transient output suppression while an exact ringing-screen action is committed. */
final class WatchAction {
    interface Callback { void done(boolean ok, String message); }
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORK = Executors.newFixedThreadPool(2);
    private static final ConcurrentHashMap<String, Pending> PENDING = new ConcurrentHashMap<>();

    private static final class Pending {
        final boolean mirror;
        final long id;
        final String token, key;
        final AtomicBoolean finished = new AtomicBoolean();
        volatile JSONObject identity;
        Pending(boolean mirror, long id, String token) {
            this.mirror = mirror; this.id = id; this.token = token;
            this.key = (mirror ? "mirror:" : "local:") + id + ":" + token;
        }
        void linked(JSONObject record) {
            identity = record;
            refreshOutput();
        }
    }

    // Called on the main thread. A failed operation restores the original active ring.
    static boolean begin(Context context, boolean mirror, long id, String token, boolean snooze, Callback callback) {
        if (id <= 0 || token == null || token.isEmpty()) return false;
        Pending p = new Pending(mirror, id, token);
        if (PENDING.putIfAbsent(p.key, p) != null) return false;
        RingingService.silenceForShake();
        PhoneMirrorService.silenceForShake();
        Context app = context.getApplicationContext();
        WORK.execute(() -> {
            try {
                JSONObject source = mirror ? PhoneMirror.current(app, id, token) : AlarmStore.active(app, id, token);
                if (source == null) { finish(p, callback, false, "Alarm no longer active"); return; }
                // Only an exact owner/epoch/occurrence join may suppress a linked ring.
                try {
                    if (mirror || source.optBoolean("_phoneFallback")) {
                        JSONObject identity = PhoneSync.snoozeIdentity(app, source, mirror);
                        if (identity != null) p.linked(new JSONObject().put("node", identity.optString("node"))
                                .put("epoch", identity.optString("epoch"))
                                .put("phoneId", identity.optLong("id"))
                                .put("phoneToken", identity.optString("mirrorToken"))
                                .put("occurrenceId", identity.optString("occurrenceId")));
                    }
                } catch (Exception unavailable) { /* Never guess a linked identity. */ }
                refreshOutput();
                if (snooze) {
                    WatchSnooze.Callback completion = (ok, message) -> {
                        if (mirror && ok) WORK.execute(() -> {
                            try { PhoneMirror.acknowledged(app, id, token); }
                            catch (RuntimeException repair) { AlarmNotifications.warning(app, "Snoozed; mirror cleanup pending"); }
                            finally { finish(p, callback, true, message); }
                        });
                        else finish(p, callback, ok, message);
                    };
                    if (mirror) WatchSnooze.mirror(app, id, token, null, completion, p::linked);
                    else WatchSnooze.local(app, id, token, null, completion, p::linked);
                } else if (mirror) {
                    boolean ok = PhoneMirror.dismiss(app, id, token);
                    finish(p, callback, ok, ok ? "Mirror silenced; phone dismissal not confirmed" : "Dismissal not completed; check alarm");
                } else {
                    JSONObject dismissed;
                    synchronized (AlarmStore.class) {
                        dismissed = AlarmStore.active(app, id, token);
                        if (dismissed == null) { finish(p, callback, false, "Alarm no longer active"); return; }
                        AlarmStore.finish(app, id, token, false);
                        try { app.getSystemService(NotificationManager.class).cancel("alarm:" + id, 11); }
                        catch (RuntimeException repair) { AlarmNotifications.warning(app, "Could not clear the alarm notification"); }
                    }
                    try {
                        PhoneMirror.localDismissed(app, dismissed);
                        AlarmStore.refreshService(app);
                    } catch (RuntimeException repair) {
                        AlarmNotifications.warning(app, "Dismissed; ringing cleanup pending");
                    }
                    finish(p, callback, true, "Dismissed on watch; phone dismissal not confirmed");
                }
            } catch (Exception failure) {
                finish(p, callback, false, "Alarm action not completed: " + AlarmStore.message(failure));
            }
        });
        return true;
    }

    private static void finish(Pending p, Callback callback, boolean ok, String message) {
        if (!p.finished.compareAndSet(false, true)) return;
        PENDING.remove(p.key, p);
        refreshOutput();
        MAIN.post(() -> { if (callback != null) callback.done(ok, message); });
    }

    private static void refreshOutput() {
        RingingService.refreshWatchOutput();
        PhoneMirrorService.refreshWatchOutput();
    }

    static boolean pending(boolean mirror, long id, String token) {
        return PENDING.containsKey((mirror ? "mirror:" : "local:") + id + ":" + token);
    }

    static boolean suppressLocal(JSONObject alarm) {
        if (alarm == null) return false;
        JSONObject active = alarm.optJSONObject("_active");
        if (active == null) return false;
        String token = active.optString("token");
        for (Pending p : PENDING.values()) {
            if (!p.mirror && p.id == alarm.optLong("id") && p.token.equals(token)) return true;
            JSONObject r = p.identity;
            if (r != null && alarm.optBoolean("_phoneFallback")
                    && SnoozeProtocol.uuid(r.optString("occurrenceId"))
                    && r.optString("occurrenceId").equals(active.optString("occurrenceId"))
                    && r.optString("node").equals(alarm.optString("_phoneNode"))
                    && r.optString("epoch").equals(alarm.optString("_phoneEpoch"))
                    && r.optLong("phoneId", -1) == alarm.optLong("_phoneId", -2)) return true;
        }
        return false;
    }

    static boolean suppressMirror(JSONObject alarm) {
        if (alarm == null) return false;
        for (Pending p : PENDING.values()) {
            if (p.mirror && p.id == alarm.optLong("id") && p.token.equals(alarm.optString("token"))) return true;
            JSONObject r = p.identity;
            if (r != null && SnoozeProtocol.uuid(r.optString("phoneToken"))
                    && r.optLong("phoneId", -1) == alarm.optLong("id", -2)
                    && r.optString("phoneToken").equals(alarm.optString("token"))) return true;
        }
        return false;
    }
    private WatchAction() { }
}
