package com.openclock;

import android.app.Activity;
import android.content.Context;
import org.json.JSONObject;

final class PhoneAlarmRole implements AlarmRole.Hooks {
    static final PhoneAlarmRole INSTANCE = new PhoneAlarmRole();

    @Override public Class<? extends Activity> mainActivity() { return MainActivity.class; }
    @Override public Class<? extends Activity> alarmActivity() { return AlarmActivity.class; }
    @Override public boolean fullScreenIntentSupported() { return AlarmPresentation.fullScreenIntentSupported(); }
    @Override public void presentLocalAlarm(Context c, long id) { AlarmPresentation.local(c, id); }
    @Override public void localShake(Context c, boolean running) { WatchShakeBridge.local(c, running); }
    @Override public boolean suppressWatchOutput(Context c, JSONObject alarm) { return WearSync.suppressWatchOutput(c, alarm); }
    @Override public boolean hideWatchDismissal(Context c, JSONObject alarm) { return WearSync.hideWatchDismissal(c, alarm); }
    @Override public boolean asyncWatchDismissal() { return WearSync.asyncWatchDismissal(); }
    @Override public boolean routeWatchDismissal(Context c, long id, String token, Runnable done) {
        return WearSync.routeWatchDismissal(c, id, token, done);
    }
    @Override public void recoverSnoozes(Context c) { WearSync.recoverSnoozes(c); }
    @Override public boolean routeSnooze(Context c, long id, String token, Integer minutes) {
        return WearSync.routeSnooze(c, id, token, minutes);
    }
    @Override public void beforeCommit(Context c) { WearSync.beforeCommit(c); }
    @Override public boolean enqueueGenericDismissal(JSONObject state) throws org.json.JSONException {
        return WearSync.enqueueGenericDismissal(state);
    }
    @Override public void afterPhoneFallbackOccurrence(Context c) { WearSync.afterPhoneFallbackOccurrence(c); }
    @Override public void afterLocalDismissal(Context c, JSONObject dismissed) { WearSync.afterLocalDismissal(c, dismissed); }
    @Override public void afterCommit(Context c) { WearSync.afterCommit(c); }

    private PhoneAlarmRole() { }
}
