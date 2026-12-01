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
    static final String DISMISS_ADMITTED = "com.openclock.WATCH_DISMISS_ADMITTED";
    interface Callback { void done(boolean ok, String message); }
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORK = Executors.newFixedThreadPool(2);
    private static final ConcurrentHashMap<String, Pending> PENDING = new ConcurrentHashMap<>();

    private static final class Pending {
        final boolean mirror, snooze;
        final long id;
        final String token, key;
        final Context context;
        final AtomicBoolean finished = new AtomicBoolean();
        volatile JSONObject identity;
        Pending(Context context, boolean mirror, long id, String token, boolean snooze) {
            this.context = context;
            this.mirror = mirror; this.id = id; this.token = token; this.snooze = snooze;
            this.key = (mirror ? "mirror:" : "local:") + id + ":" + token;
        }
        void linked(JSONObject record) {
            identity = record;
            if (!snooze) announceDismiss(context);
            refreshOutput();
        }
    }

    // Called on the main thread. Failed dismissals stay silent for this occurrence;
    // failed snoozes restore the original active ring.
    static boolean begin(Context context, boolean mirror, long id, String token, boolean snooze, Callback callback) {
        return begin(context, mirror, id, token, snooze, null, callback);
    }
    static boolean begin(Context context, boolean mirror, long id, String token, boolean snooze,
                         JSONObject hint, Callback callback) {
        if (id <= 0 || token == null || token.isEmpty()) return false;
        Context app = context.getApplicationContext();
        Pending p = new Pending(app, mirror, id, token, snooze);
        p.identity = hint;
        if (PENDING.putIfAbsent(p.key, p) != null) return false;
        RingingService.silenceForShake();
        PhoneMirrorService.silenceForShake();
        if (!snooze) try {
            if (mirror) PhoneMirror.cancel(app, new JSONObject().put("id", id).put("token", token));
        } catch (Exception unavailable) { android.util.Log.w("OpenClock", "Could not clear dismissed notification", unavailable); }
        if (!snooze) announceDismiss(app);
        WORK.execute(() -> {
            try {
                JSONObject source = mirror ? PhoneMirror.current(app, id, token) : AlarmStore.active(app, id, token);
                if (source == null) { finish(p, callback, false, "Alarm no longer active"); return; }
                // Only an exact owner/epoch/occurrence join may suppress a linked ring.
                try {
                    if (mirror || (source.optBoolean("_phoneFallback") && (snooze || !AlarmStore.localPhoneSnooze(source)))) {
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
                        catch (RuntimeException repair) { android.util.Log.w("OpenClock", "Could not clear the alarm notification", repair); }
                    }
                    try {
                        PhoneMirror.localDismissed(app, dismissed);
                        AlarmStore.refreshService(app);
                    } catch (RuntimeException repair) {
                        android.util.Log.w("OpenClock", "Dismissed; ringing cleanup pending", repair);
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
        if (!ok && !p.snooze) {
            // A failed journal write must not restart this occurrence after the
            // user dismissed it. Process death still loses this transient guard.
            MAIN.postDelayed(() -> { PENDING.remove(p.key, p); refreshOutput(); }, AlarmStore.RING_TIMEOUT + 5_000L);
        } else PENDING.remove(p.key, p);
        refreshOutput();
        MAIN.post(() -> { if (callback != null) callback.done(ok, message); });
    }

    private static void refreshOutput() {
        RingingService.refreshWatchOutput();
        PhoneMirrorService.refreshWatchOutput();
    }

    private static void announceDismiss(Context c) {
        try { c.sendBroadcast(new android.content.Intent(DISMISS_ADMITTED).setPackage(c.getPackageName())); }
        catch (RuntimeException failure) { android.util.Log.w("OpenClock", "Dismiss UI invalidation failed", failure); }
    }

    static boolean pending(boolean mirror, long id, String token) {
        return PENDING.containsKey((mirror ? "mirror:" : "local:") + id + ":" + token);
    }

    static boolean dismissPending(boolean mirror, long id, String token) {
        Pending p = PENDING.get((mirror ? "mirror:" : "local:") + id + ":" + token);
        return p != null && !p.snooze;
    }

    /** A cached identity allows the already-created other screen to close without waiting for I/O. */
    static JSONObject identityHint(Context c, JSONObject source, boolean mirror) {
        try {
            JSONObject origin;
            if (mirror) {
                origin = PhoneSync.mirrorIdentity(c, source.getLong("id"), source.getString("token"));
                if (origin == null) return null;
                origin.put("phoneId", origin.getLong("id")).put("phoneToken", origin.getString("token"));
            } else {
                if (!source.optBoolean("_phoneFallback") || AlarmStore.localPhoneSnooze(source)) return null;
                JSONObject active = source.getJSONObject("_active");
                origin = new JSONObject().put("node", source.getString("_phoneNode"))
                        .put("epoch", source.getString("_phoneEpoch"))
                        .put("phoneId", source.getLong("_phoneId"))
                        .put("occurrenceId", active.optString("occurrenceId"));
            }
            if (origin.optString("node").isEmpty() || origin.optLong("phoneId") <= 0
                    || !SnoozeProtocol.uuid(origin.optString("epoch"))
                    || !SnoozeProtocol.uuid(origin.optString("occurrenceId"))) return null;
            return origin;
        } catch (Exception invalid) { return null; }
    }
    static boolean dismissedPhoneIdentity(JSONObject candidate) {
        if (candidate == null) return false;
        for (Pending p : PENDING.values()) {
            JSONObject r = p.identity;
            if (!p.snooze && r != null && PhoneOccurrence.same(
                    candidate.optString("node"), candidate.optString("epoch"), candidate.optLong("phoneId", -1), candidate.optString("occurrenceId"),
                    r.optString("node"), r.optString("epoch"), r.optLong("phoneId", -1), r.optString("occurrenceId"))) return true;
        }
        return false;
    }

    static boolean suppressLocal(JSONObject alarm) {
        return suppressLocal(alarm, false);
    }
    static boolean dismissedLocal(JSONObject alarm) { return suppressLocal(alarm, true); }
    private static boolean suppressLocal(JSONObject alarm, boolean dismissOnly) {
        if (alarm == null) return false;
        JSONObject active = alarm.optJSONObject("_active");
        if (active == null) return false;
        String token = active.optString("token");
        for (Pending p : PENDING.values()) {
            if (dismissOnly && p.snooze) continue;
            if (!p.mirror && p.id == alarm.optLong("id") && p.token.equals(token)) return true;
            JSONObject r = p.identity;
            if (r != null && alarm.optBoolean("_phoneFallback") && (p.snooze || !AlarmStore.localPhoneSnooze(alarm))
                    && SnoozeProtocol.uuid(r.optString("occurrenceId"))
                    && r.optString("occurrenceId").equals(active.optString("occurrenceId"))
                    && r.optString("node").equals(alarm.optString("_phoneNode"))
                    && r.optString("epoch").equals(alarm.optString("_phoneEpoch"))
                    && r.optLong("phoneId", -1) == alarm.optLong("_phoneId", -2)) return true;
        }
        return false;
    }

    static boolean suppressMirror(JSONObject alarm) {
        return suppressMirror(alarm, false);
    }
    static boolean dismissedMirror(JSONObject alarm) { return suppressMirror(alarm, true); }
    private static boolean suppressMirror(JSONObject alarm, boolean dismissOnly) {
        if (alarm == null) return false;
        for (Pending p : PENDING.values()) {
            if (dismissOnly && p.snooze) continue;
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
