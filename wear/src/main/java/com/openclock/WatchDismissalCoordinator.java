package com.openclock;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Immediate local dismissal admission with silent bounded completion in the background. */
final class WatchDismissalCoordinator {
    static final String DISMISS_ADMITTED = "com.openclock.WATCH_DISMISS_ADMITTED";
    private static final long RETAIN = AlarmStore.RING_TIMEOUT + 5_000L;
    private static final ExecutorService WORK = Executors.newFixedThreadPool(2);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ConcurrentHashMap<WatchPresentationKey, Long> ADMITTED =
            new ConcurrentHashMap<>();

    static boolean begin(Context context, WatchPresentationKey presentation, PhoneOccurrenceKey hint,
                         Runnable completion) {
        if (context == null || presentation == null) return false;
        Context c = context.getApplicationContext();
        PhoneOccurrenceKey phone = hint;
        long now = SystemClock.elapsedRealtime(), expires = now + RETAIN;
        Long prior = ADMITTED.putIfAbsent(presentation, expires);
        if (prior != null && (prior > now || !ADMITTED.replace(presentation, prior, expires))) return false;
        WatchPresentationCoordinator.Suppression suppression =
                WatchPresentationCoordinator.suppress(presentation, phone, RETAIN);
        silenceAndNotify(c, presentation, phone);
        if (phone == null) {
            try {
                if (presentation.source == WatchPresentationKey.Source.MIRROR)
                    phone = PhoneSync.mirrorOccurrenceKey(c, presentation.alarmId, presentation.sessionToken);
                else {
                    JSONObject source = AlarmStore.active(c, presentation.alarmId, presentation.sessionToken);
                    if (source != null) phone = PhoneSync.fallbackOccurrenceKey(c, source);
                }
            } catch (RuntimeException ignored) { /* Local admission is already complete. */ }
        }
        WatchPresentationCoordinator.linkCounterparts(c, suppression, phone);
        final PhoneOccurrenceKey admittedPhone = phone;
        WORK.execute(() -> complete(c, presentation, admittedPhone, completion));
        return true;
    }

    static boolean beginMirror(Context context, long id, String token, PhoneOccurrenceKey phone,
                               Runnable completion) {
        return begin(context, WatchPresentationKey.mirror(id, token), phone, completion);
    }

    static boolean beginLocal(Context context, long id, String token, PhoneOccurrenceKey phone,
                              Runnable completion) {
        return begin(context, WatchPresentationKey.local(id, token), phone, completion);
    }

    static boolean isDismissed(Context c, WatchPresentationKey presentation, PhoneOccurrenceKey phone) {
        return WatchPresentationCoordinator.dismissed(c, presentation, phone);
    }

    static boolean beginShake(Context context, WatchPresentationKey anchor) {
        if (context == null || anchor == null) return false;
        Context c = context.getApplicationContext();
        ShakeCutoff cutoff = capture(c, anchor);
        if (cutoff == null) return false;
        for (Entry entry : cutoff.entries)
            WatchPresentationCoordinator.suppress(entry.presentation, entry.phone, RETAIN);
        silenceAndNotify(c, null, null);
        for (Entry entry : cutoff.entries)
            WatchPresentationCoordinator.silenceMatchingNotifications(c, entry.phone, entry.presentation);
        WORK.execute(() -> {
            try { PhoneMirror.dismissAllFromShake(c, cutoff); }
            catch (Exception failure) {
                android.util.Log.w("WatchDismissal", "Background shake dismissal failed", failure);
            } finally { WatchPresentationCoordinator.refreshOutputs(); }
        });
        return true;
    }

    static final class ShakeCutoff {
        final WatchPresentationKey anchor;
        final List<Entry> entries;
        private ShakeCutoff(WatchPresentationKey anchor, List<Entry> entries) {
            this.anchor = anchor;
            this.entries = entries;
        }
        boolean stillLive(Context c) {
            if (anchor.source == WatchPresentationKey.Source.LOCAL)
                return AlarmStore.active(c, anchor.alarmId, anchor.sessionToken) != null;
            return PhoneSync.mirrorOccurrenceKey(c, anchor.alarmId, anchor.sessionToken) != null;
        }
    }

    static final class Entry {
        final WatchPresentationKey presentation;
        final PhoneOccurrenceKey phone;
        final long expiresAt;
        private Entry(WatchPresentationKey presentation, PhoneOccurrenceKey phone, long expiresAt) {
            this.presentation = presentation;
            this.phone = phone;
            this.expiresAt = expiresAt;
        }
    }

    private static ShakeCutoff capture(Context c, WatchPresentationKey anchor) {
        try {
            List<Entry> result = new ArrayList<>();
            JSONArray local = AlarmStore.active(c);
            for (int i = 0; i < local.length(); i++) {
                JSONObject row = local.optJSONObject(i);
                WatchPresentationKey presentation = WatchPresentationKey.fromLocal(row);
                if (presentation == null) continue;
                PhoneOccurrenceKey phone = PhoneSync.fallbackOccurrenceKey(c, row);
                long expires = row.optJSONObject("_active").optLong("expiresAt",
                        System.currentTimeMillis() + AlarmStore.RING_TIMEOUT);
                result.add(new Entry(presentation, phone, expires));
            }
            for (JSONObject row : PhoneMirror.live(c)) {
                WatchPresentationKey presentation = WatchPresentationKey.fromMirror(row);
                if (presentation == null) continue;
                PhoneOccurrenceKey phone = PhoneSync.mirrorOccurrenceKey(c,
                        presentation.alarmId, presentation.sessionToken);
                if (!WatchPresentationCoordinator.shouldPresentMirror(c, row)) continue;
                result.add(new Entry(presentation, phone, row.optLong("expiresAt", 0)));
            }
            boolean anchored = false;
            for (Entry entry : result) if (anchor.equals(entry.presentation)) { anchored = true; break; }
            return anchored ? new ShakeCutoff(anchor, result) : null;
        } catch (RuntimeException failure) { return null; }
    }

    private static void complete(Context c, WatchPresentationKey presentation, PhoneOccurrenceKey phone,
                                 Runnable completion) {
        try {
            if (presentation.source == WatchPresentationKey.Source.MIRROR) {
                PhoneMirror.dismiss(c, presentation.alarmId, presentation.sessionToken, phone);
            } else {
                JSONObject dismissed = null;
                synchronized (AlarmStore.class) {
                    dismissed = AlarmStore.active(c, presentation.alarmId, presentation.sessionToken);
                    if (dismissed == null) return;
                    AlarmStore.finish(c, presentation.alarmId, presentation.sessionToken, false);
                }
                PhoneMirror.localDismissed(c, dismissed);
                AlarmStore.refreshService(c);
            }
        } catch (Exception failure) {
            android.util.Log.w("WatchDismissal", "Local dismissal retained; completion deferred", failure);
        } finally {
            WatchPresentationCoordinator.refreshOutputs();
            PhoneDismissalJob.schedule(c);
            if (completion != null) MAIN.post(completion);
        }
    }

    private static void silenceAndNotify(Context c, WatchPresentationKey presentation,
                                         PhoneOccurrenceKey phone) {
        RingingService.silenceForDismissal();
        PhoneMirrorService.silenceForDismissal();
        WatchPresentationCoordinator.silenceMatchingNotifications(c, phone, presentation);
        try {
            c.sendBroadcast(new android.content.Intent(DISMISS_ADMITTED).setPackage(c.getPackageName()));
        } catch (RuntimeException ignored) { }
        WatchPresentationCoordinator.refreshOutputs();
    }

    private WatchDismissalCoordinator() { }
}
