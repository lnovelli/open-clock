package com.openclock;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;
import org.json.JSONObject;

/** Controls one exact phone occurrence; an intent is never authority to operate it. */
public final class PhoneMirrorActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private long id = -1;
    private String token;
    private TextView status;
    private Button dismiss, snooze;
    private JSONObject phoneIdentity;
    private boolean dismissalRegistered;
    private final android.content.BroadcastReceiver dismissal = new android.content.BroadcastReceiver() {
        @Override public void onReceive(android.content.Context c, Intent i) {
            if (WatchAction.dismissPending(true, id, token) || WatchAction.dismissedPhoneIdentity(phoneIdentity)) finish();
        }
    };

    private final Runnable check = new Runnable() {
        @Override public void run() {
            if (WatchAction.dismissPending(true, id, token) || WatchAction.dismissedPhoneIdentity(phoneIdentity)) { finish(); return; }
            JSONObject a = PhoneMirror.current(PhoneMirrorActivity.this, id, token);
            if (a == null || WatchAction.dismissedMirror(a) || PhoneSync.hasActiveFallback(PhoneMirrorActivity.this, id, token)) { finish(); return; }
            update(a);
            handler.postDelayed(this, 500);
        }
    };
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true); }
        else getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().setStatusBarColor(Color.TRANSPARENT); getWindow().setNavigationBarColor(Color.TRANSPARENT);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        show(getIntent());
    }
    @Override public void onNewIntent(Intent intent) {
        super.onNewIntent(intent); setIntent(intent); show(intent);
    }
    private void show(Intent intent) {
        handler.removeCallbacks(check);
        id = intent == null ? -1 : intent.getLongExtra("id", -1);
        token = intent == null ? null : intent.getStringExtra("token");
        if (WatchAction.dismissPending(true, id, token)) { finish(); return; }
        JSONObject a = PhoneMirror.current(this, id, token);
        if (a == null || WatchAction.dismissedMirror(a) || PhoneSync.hasActiveFallback(this, id, token)) { finish(); return; }
        phoneIdentity = WatchAction.identityHint(this, a, true);
        if (WatchAction.dismissedPhoneIdentity(phoneIdentity)) { finish(); return; }
        build(a); handler.post(check);
        // If a background foreground-service start was restricted, retry while
        // the alarm Activity is visible rather than leaving only a silent alert.
        PhoneMirror.start(this);
        PhoneSync.requestSnapshot(this);
    }
    private void build(JSONObject a) {
        String label = a.optString("label").trim();
        java.util.Calendar scheduled = java.util.Calendar.getInstance();
        if (a.has("targetAt")) scheduled.setTimeInMillis(a.optLong("startedAt"));
        else {
            scheduled.set(java.util.Calendar.HOUR_OF_DAY, a.optInt("hour"));
            scheduled.set(java.util.Calendar.MINUTE, a.optInt("minute"));
        }
        String time = android.text.format.DateFormat.getTimeFormat(this).format(scheduled.getTime());
        RingingScreen screen = new RingingScreen(this, label.isEmpty() ? "Phone alarm" : label, time);
        status = screen.status;
        dismiss = screen.dismiss;
        snooze = screen.snooze;
        dismiss.setContentDescription("Dismiss phone alarm. Swipe in any direction, or hold Select");
        screen.dismiss.setSwipeAction(() -> complete(false));
        screen.snooze.setSwipeAction(() -> complete(true));
        setContentView(RingingNavigation.wrap(this, screen));
        update(a);
    }
    @Override public void onBackPressed() {
        complete(false);
    }
    private void update(JSONObject a) {
        boolean busy = WatchAction.pending(true, id, token);
        boolean available = a.optBoolean("canSnooze");
        dismiss.setEnabled(!busy); dismiss.setAlpha(busy ? .45f : 1f);
        snooze.setEnabled(!busy && available); snooze.setAlpha(!busy && available ? 1f : .45f);
        snooze.setContentDescription(available ? "Snooze phone alarm. Swipe in any direction, or hold Select" : "Snooze unavailable");
        JSONObject snapshot = PhoneSync.cached(this);
        boolean connected = snapshot != null && snapshot.optBoolean("connected");
        String message = busy ? "Processing…" : !connected ? "Phone offline" : "";
        if (!available) message += (message.isEmpty() ? "" : "\n") + "Snooze unavailable";
        RingingScreen.setStatus(status, message);
    }
    private void complete(boolean wantSnooze) {
        final long sentId = id;
        final String sentToken = token;
        if (!wantSnooze) {
            if (WatchAction.begin(this, true, sentId, sentToken, false, phoneIdentity, null)) finish();
            return;
        }
        if (WatchAction.begin(this, true, sentId, sentToken, wantSnooze, (ok, message) -> {
            android.widget.Toast.makeText(getApplicationContext(), message, android.widget.Toast.LENGTH_LONG).show();
            if (isFinishing() || isDestroyed() || sentId != id || !sentToken.equals(token)) return;
            if (ok) finish();
            else {
                JSONObject current = PhoneMirror.current(this, id, token);
                if (current == null) finish(); else update(current);
            }
        })) {
            dismiss.setEnabled(false);
            snooze.setEnabled(false);
            RingingScreen.setStatus(status, "Processing…");
        }
    }
    @Override protected void onResume() {
        super.onResume(); handler.removeCallbacks(check);
        if (WatchAction.dismissPending(true, id, token) || WatchAction.dismissedPhoneIdentity(phoneIdentity)
                || PhoneSync.hasActiveFallback(this, id, token)) { finish(); return; }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(dismissal, new android.content.IntentFilter(WatchAction.DISMISS_ADMITTED), android.content.Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(dismissal, new android.content.IntentFilter(WatchAction.DISMISS_ADMITTED));
        dismissalRegistered = true;
        if (token != null) handler.post(check);
    }
    @Override protected void onPause() {
        handler.removeCallbacks(check);
        if (dismissalRegistered) { unregisterReceiver(dismissal); dismissalRegistered = false; }
        super.onPause();
    }
    @Override protected void onDestroy() { handler.removeCallbacksAndMessages(null); super.onDestroy(); }
}
