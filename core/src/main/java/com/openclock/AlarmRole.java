package com.openclock;

import android.app.Activity;
import android.content.Context;
import org.json.JSONObject;

/** Role-specific hooks used by the shared alarm engine. */
public final class AlarmRole {
    public interface Hooks {
        Class<? extends Activity> mainActivity();
        Class<? extends Activity> alarmActivity();
        boolean fullScreenIntentSupported();
        void presentLocalAlarm(Context context, long id);
        void localShake(Context context, boolean running);
        boolean suppressWatchOutput(Context context, JSONObject alarm);
        boolean hideWatchDismissal(Context context, JSONObject alarm);
        boolean asyncWatchDismissal();
        boolean routeWatchDismissal(Context context, long id, String token, Runnable done);
        void recoverSnoozes(Context context);
        boolean routeSnooze(Context context, long id, String token, Integer minutes);
        void beforeCommit(Context context);
        boolean enqueueGenericDismissal(JSONObject state) throws org.json.JSONException;
        void afterPhoneFallbackOccurrence(Context context);
        void afterLocalDismissal(Context context, JSONObject dismissed);
        void afterCommit(Context context);
    }

    private static volatile Hooks hooks;

    public static void install(Hooks value) {
        if (value == null) throw new IllegalArgumentException("hooks");
        hooks = value;
    }

    static Hooks get() {
        Hooks value = hooks;
        if (value == null) throw new IllegalStateException("Alarm role not initialized");
        return value;
    }

    private AlarmRole() { }
}
