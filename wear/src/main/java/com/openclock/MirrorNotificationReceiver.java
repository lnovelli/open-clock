package com.openclock;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;


/** Handles an explicit notification action or clearance for one phone occurrence. */
public final class MirrorNotificationReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!"com.openclock.MIRROR_DISMISS".equals(action)
                && !"com.openclock.MIRROR_DELETE".equals(action)
                && !"com.openclock.MIRROR_FALLBACK_DELETE".equals(action)) return;
        final Context app = context.getApplicationContext();
        final long id = intent.getLongExtra("id", -1);
        final String token = intent.getStringExtra("token");
        if (id <= 0 || token == null) return;
        final PendingResult pending = goAsync();
        // Admission silences immediately; keep the receiver alive for the journal write.
        try {
            if (!WatchAction.begin(app, true, id, token, false, (ok, message) -> pending.finish())) pending.finish();
        } catch (RuntimeException failure) {
            pending.finish(); android.util.Log.w("PhoneMirror", "Dismissal admission failed", failure);
        }
    }
}
