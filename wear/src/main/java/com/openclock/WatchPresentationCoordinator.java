package com.openclock;

import android.app.NotificationManager;
import android.content.Context;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/** One process-wide arbitration boundary for watch-local and phone-mirror output. */
final class WatchPresentationCoordinator {
    static final String PRESENTATION_CHANGED = "com.openclock.WATCH_PRESENTATION_CHANGED";
    private static final ConcurrentHashMap<WatchPresentationKey, Suppression> PRESENTATIONS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<PhoneOccurrenceKey, Suppression> PHONE_OCCURRENCES =
            new ConcurrentHashMap<>();

    static final class Suppression {
        private final java.util.Set<WatchPresentationKey> presentations = ConcurrentHashMap.newKeySet();
        private volatile PhoneOccurrenceKey phone;
        private volatile long expiresElapsed;
        private final boolean dismissal;
        private Suppression(WatchPresentationKey presentation, PhoneOccurrenceKey phone,
                            long expiresElapsed, boolean dismissal) {
            this.phone = phone;
            this.expiresElapsed = expiresElapsed;
            this.dismissal = dismissal;
            presentations.add(presentation);
        }
        void link(WatchPresentationKey presentation, PhoneOccurrenceKey key) {
            if (presentation != null) {
                presentations.add(presentation);
                PRESENTATIONS.put(presentation, this);
            }
            if (key != null) {
                phone = key;
                expiresElapsed = Math.max(expiresElapsed,
                        SystemClock.elapsedRealtime() + AlarmStore.RING_TIMEOUT + 5_000L);
                PHONE_OCCURRENCES.put(key, this);
            }
        }
    }

    static Suppression suppress(WatchPresentationKey presentation, PhoneOccurrenceKey phone, long durationMillis) {
        return suppress(presentation, phone, durationMillis, true);
    }

    static Suppression suppressOutput(WatchPresentationKey presentation, PhoneOccurrenceKey phone,
                                      long durationMillis) {
        return suppress(presentation, phone, durationMillis, false);
    }

    private static Suppression suppress(WatchPresentationKey presentation, PhoneOccurrenceKey phone,
                                        long durationMillis, boolean dismissal) {
        if (presentation == null) return null;
        long expires = SystemClock.elapsedRealtime() + Math.max(0, durationMillis);
        Suppression suppression = new Suppression(presentation, phone, expires, dismissal);
        PRESENTATIONS.put(presentation, suppression);
        if (phone != null) PHONE_OCCURRENCES.put(phone, suppression);
        return suppression;
    }

    static void release(Suppression suppression) {
        if (suppression == null) return;
        for (WatchPresentationKey presentation : suppression.presentations)
            PRESENTATIONS.remove(presentation, suppression);
        PhoneOccurrenceKey phone = suppression.phone;
        if (phone != null) PHONE_OCCURRENCES.remove(phone, suppression);
    }

    static void linkCounterparts(Context c, Suppression suppression, PhoneOccurrenceKey phone) {
        if (c == null || suppression == null || phone == null) return;
        try {
            JSONArray active = AlarmStore.active(c);
            for (int i = 0; i < active.length(); i++) {
                JSONObject row = active.optJSONObject(i);
                if (phone.equals(PhoneSync.fallbackOccurrenceKey(c, row)))
                    suppression.link(WatchPresentationKey.fromLocal(row), phone);
            }
            JSONObject mirror = PhoneMirror.current(c, phone.alarmId, phone.sessionToken);
            if (mirror != null && phone.equals(PhoneSync.mirrorOccurrenceKey(
                    c, phone.alarmId, phone.sessionToken)))
                suppression.link(WatchPresentationKey.fromMirror(mirror), phone);
        } catch (RuntimeException ignored) { }
    }

    static boolean suppressedLocal(JSONObject alarm) {
        WatchPresentationKey key = WatchPresentationKey.fromLocal(alarm);
        return key != null && suppressed(key, null, false);
    }

    static boolean suppressedLocal(Context context, JSONObject alarm) {
        WatchPresentationKey key = WatchPresentationKey.fromLocal(alarm);
        PhoneOccurrenceKey phone = context == null ? null : PhoneSync.fallbackOccurrenceKey(context, alarm);
        return key != null && suppressed(key, phone, false);
    }

    static boolean dismissedLocal(Context context, JSONObject alarm) {
        WatchPresentationKey key = WatchPresentationKey.fromLocal(alarm);
        PhoneOccurrenceKey phone = context == null ? null : PhoneSync.fallbackOccurrenceKey(context, alarm);
        return key != null && suppressed(key, phone, true);
    }

    static boolean suppressedMirror(JSONObject alarm) {
        WatchPresentationKey key = WatchPresentationKey.fromMirror(alarm);
        return key != null && suppressed(key, null, false);
    }

    static boolean suppressed(Context context, WatchPresentationKey key, PhoneOccurrenceKey phone) {
        return suppressed(key, phone, false);
    }

    static boolean dismissed(Context context, WatchPresentationKey key, PhoneOccurrenceKey phone) {
        return suppressed(key, phone, true);
    }

    static boolean dismissedLocal(JSONObject alarm) {
        WatchPresentationKey key = WatchPresentationKey.fromLocal(alarm);
        return key != null && suppressed(key, null, true);
    }
    static boolean dismissedMirror(JSONObject alarm) {
        WatchPresentationKey key = WatchPresentationKey.fromMirror(alarm);
        return key != null && suppressed(key, null, true);
    }

    static boolean shouldPresentLocal(Context c, JSONObject alarm) {
        return alarm != null && !dismissedLocal(c, alarm);
    }

    static boolean shouldPresentMirror(Context c, JSONObject alarm) {
        if (alarm == null || dismissedMirror(alarm)) return false;
        PhoneOccurrenceKey phone = PhoneSync.mirrorOccurrenceKey(c, alarm.optLong("id", -1), alarm.optString("token", ""));
        if (phone != null && dismissed( c, WatchPresentationKey.fromMirror(alarm), phone)) return false;
        return phone == null || !PhoneSync.hasActiveFallback(c, phone);
    }

    static boolean shouldOutputMirror(Context c, JSONObject alarm) {
        return shouldPresentMirror(c, alarm) && !suppressed(c,
                WatchPresentationKey.fromMirror(alarm), PhoneSync.mirrorOccurrenceKey(c,
                        alarm.optLong("id", -1), alarm.optString("token", "")));
    }

    static List<JSONObject> presentableMirrors(Context c, List<JSONObject> mirrors) {
        List<JSONObject> result = new ArrayList<>();
        for (JSONObject mirror : mirrors) if (shouldPresentMirror(c, mirror)) result.add(mirror);
        return result;
    }

    static void claimLocal(Context c, JSONObject alarm) {
        WatchPresentationKey local = WatchPresentationKey.fromLocal(alarm);
        if (local == null || suppressedLocal(alarm)) return;
        PhoneOccurrenceKey phone = PhoneSync.fallbackOccurrenceKey(c, alarm);
        if (phone == null) return;
        suppressLinkedMirror(c, phone);
        PhoneMirrorService.silenceForArbitration();
        try {
            c.sendBroadcast(new android.content.Intent(PRESENTATION_CHANGED)
                    .setPackage(c.getPackageName()));
        } catch (RuntimeException ignored) { }
        PhoneMirrorService.refreshWatchOutput();
    }

    static void suppressLinkedMirror(Context c, PhoneOccurrenceKey phone) {
        if (phone == null) return;
        JSONObject mirror = PhoneMirror.current(c, phone.alarmId, phone.sessionToken);
        WatchPresentationKey key = WatchPresentationKey.fromMirror(mirror);
        if (key == null) return;
        try {
            PhoneOccurrenceKey current = PhoneSync.mirrorOccurrenceKey(c, phone.alarmId, phone.sessionToken);
            if (phone.equals(current)) PhoneMirror.cancel(c, mirror);
        } catch (RuntimeException ignored) { }
    }

    static void silenceMatchingNotifications(Context c, PhoneOccurrenceKey admitted,
                                               WatchPresentationKey source) {
        if (c == null) return;
        if (admitted != null) {
            try {
                synchronized (AlarmStore.class) {
                    JSONArray active = AlarmStore.active(c);
                    for (int i = 0; i < active.length(); i++) {
                        JSONObject row = active.optJSONObject(i);
                        if (row == null || !admitted.equals(PhoneSync.fallbackOccurrenceKey(c, row))) continue;
                        c.getSystemService(NotificationManager.class).cancel("alarm:" + row.optLong("id"), 11);
                    }
                }
            } catch (RuntimeException ignored) { }
            try {
                JSONObject mirror = PhoneMirror.current(c, admitted.alarmId, admitted.sessionToken);
                if (mirror != null && admitted.equals(PhoneSync.mirrorOccurrenceKey(
                        c, admitted.alarmId, admitted.sessionToken))) PhoneMirror.cancel(c, mirror);
            } catch (RuntimeException ignored) { }
        }
        if (source != null && source.source == WatchPresentationKey.Source.LOCAL) {
            try {
                synchronized (AlarmStore.class) {
                    if (AlarmStore.active(c, source.alarmId, source.sessionToken) != null)
                        c.getSystemService(NotificationManager.class).cancel("alarm:" + source.alarmId, 11);
                }
            } catch (RuntimeException ignored) { }
        }
    }

    static void refreshOutputs() {
        RingingService.refreshWatchOutput();
        PhoneMirrorService.refreshWatchOutput();
    }

    private static boolean suppressed(WatchPresentationKey presentation, PhoneOccurrenceKey phone,
                                      boolean dismissalOnly) {
        Suppression direct = presentation == null ? null : PRESENTATIONS.get(presentation);
        if (live(direct, dismissalOnly)) return true;
        if (direct != null && !live(direct, false)) PRESENTATIONS.remove(presentation, direct);
        if (phone == null) return false;
        Suppression linked = PHONE_OCCURRENCES.get(phone);
        if (live(linked, dismissalOnly)) return true;
        if (linked != null && !live(linked, false)) PHONE_OCCURRENCES.remove(phone, linked);
        return false;
    }

    private static boolean live(Suppression suppression, boolean dismissalOnly) {
        return suppression != null && (!dismissalOnly || suppression.dismissal)
                && suppression.expiresElapsed >= SystemClock.elapsedRealtime();
    }

    private WatchPresentationCoordinator() { }
}
