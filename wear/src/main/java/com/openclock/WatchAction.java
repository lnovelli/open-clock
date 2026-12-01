package com.openclock;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONObject;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exact watch snooze admission. Dismissals are owned by WatchDismissalCoordinator. */
final class WatchAction {
    interface Callback { void done(boolean ok, String message); }
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORK = Executors.newFixedThreadPool(2);
    private static final ConcurrentHashMap<WatchPresentationKey, Pending> PENDING = new ConcurrentHashMap<>();

    private static final class Pending {
        final WatchPresentationKey presentation;
        final Context context;
        final AtomicBoolean finished = new AtomicBoolean();
        WatchPresentationCoordinator.Suppression suppression;
        Pending(Context context, WatchPresentationKey presentation) {
            this.context = context;
            this.presentation = presentation;
        }
        void linked(JSONObject record) {
            PhoneOccurrenceKey phone = PhoneOccurrenceKey.fromSnoozeRecord(record);
            if (suppression == null) return;
            suppression.link(null, phone);
            WatchPresentationCoordinator.linkCounterparts(context, suppression, phone);
            WatchPresentationCoordinator.refreshOutputs();
        }
    }

    static boolean beginSnooze(Context context, boolean mirror, long id, String token, Callback callback) {
        WatchPresentationKey presentation = mirror
                ? WatchPresentationKey.mirror(id, token) : WatchPresentationKey.local(id, token);
        if (context == null || presentation == null) return false;
        Context app = context.getApplicationContext();
        JSONObject source = mirror ? PhoneMirror.current(app, id, token)
                : AlarmStore.active(app, id, token);
        if (source == null) return false;
        Pending p = new Pending(app, presentation);
        if (PENDING.putIfAbsent(presentation, p) != null) return false;
        PhoneOccurrenceKey phone = mirror
                ? PhoneSync.mirrorOccurrenceKey(app, id, token)
                : PhoneSync.fallbackOccurrenceKey(app, source);
        p.suppression = WatchPresentationCoordinator.suppressOutput(presentation, phone,
                AlarmStore.RING_TIMEOUT + 15_000L);
        WatchPresentationCoordinator.linkCounterparts(app, p.suppression, phone);
        RingingService.silenceForSnooze();
        PhoneMirrorService.silenceForSnooze();
        WatchPresentationCoordinator.refreshOutputs();
        WORK.execute(() -> {
            try {
                WatchSnooze.Callback completion = (ok, message) -> finish(p, callback, ok, message);
                if (mirror) WatchSnooze.mirror(app, id, token, null, completion, p::linked);
                else WatchSnooze.local(app, id, token, null, completion, p::linked);
            } catch (Exception failure) {
                finish(p, callback, false, "Snooze not completed: " + AlarmStore.message(failure));
            }
        });
        return true;
    }

    private static void finish(Pending p, Callback callback, boolean ok, String message) {
        if (!p.finished.compareAndSet(false, true)) return;
        PENDING.remove(p.presentation, p);
        WatchPresentationCoordinator.release(p.suppression);
        WatchPresentationCoordinator.refreshOutputs();
        MAIN.post(() -> { if (callback != null) callback.done(ok, message); });
    }

    static boolean pending(boolean mirror, long id, String token) {
        WatchPresentationKey key = mirror ? WatchPresentationKey.mirror(id, token)
                : WatchPresentationKey.local(id, token);
        return key != null && PENDING.containsKey(key);
    }

    private WatchAction() { }
}
