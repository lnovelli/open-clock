package com.openclock;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.NumberPicker;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.wear.widget.DismissibleFrameLayout;
import androidx.wear.widget.SwipeDismissFrameLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Calendar;
import java.util.Locale;

/** Focused watch phone UI controller. */
final class WatchPhoneController {
    private final MainActivity a;
    WatchPhoneController(MainActivity activity) { a = activity; }

    boolean createBlocked() {
        try {
            JSONObject pendingCreate = a.data.creation;
            return pendingCreate != null && (!"created".equals(pendingCreate.optString("status"))
                    || (a.page != 0 && a.createOnPhone && !a.draftCreateId.isEmpty()
                    && a.draftCreateId.equals(pendingCreate.optString("requestId"))));
        } catch (RuntimeException unreadable) { return true; }
    }

    String draftCreateStatus() {
        try {
            JSONObject pendingCreate = a.data.creation;
            return pendingCreate != null && a.draftCreateId.equals(pendingCreate.optString("requestId"))
                    ? pendingCreate.optString("status", "unknown") : "";
        } catch (RuntimeException unreadable) { return "unavailable"; }
    }

    void createStatus() {
        JSONObject pendingCreate;
        try { pendingCreate = a.data.creation; }
        catch (RuntimeException unreadable) { a.note("Phone creation state unavailable; new phone alarms are blocked."); return; }
        if (pendingCreate == null) return;
        if ("created".equals(pendingCreate.optString("status"))) {
            long id = pendingCreate.optLong("alarmId", -1), rev = pendingCreate.optLong("revision", -1);
            JSONObject cached = snapshot(); JSONArray alarms = cached.optJSONArray("alarms");
            boolean present = pendingCreate.optString("epoch").equals(cached.optString("epoch"))
                    && cached.optLong("revision", -1) >= rev && alarms != null;
            boolean matched = false;
            if (present) for (int i = 0; i < alarms.length(); i++) {
                JSONObject alarm = alarms.optJSONObject(i);
                if (alarm != null && alarm.optLong("id", -1) == id) { matched = true; break; }
            }
            if (!matched) a.note("Phone confirmed the new alarm; refresh the phone list to see current state.");
            return;
        }
        a.note("Previous phone alarm not confirmed. It may already exist; check the phone before creating another.");
        a.add(a.button("Check phone result", a.CARD, this::checkCreateResult), 8);
        a.add(a.button("Clear unconfirmed", a.CARD, () -> {
            String requestId = pendingCreate.optString("requestId", "");
            new AlertDialog.Builder(a).setTitle("Clear unconfirmed request?")
                .setMessage("The alarm may already exist on the phone. Creating another could duplicate it. Check the phone first.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear", (d, w) -> {
                    a.clearPhoneStatus(true, requestId);
                }).show();
        }), 8);
    }

    void checkCreateResult() {
        a.startPhoneOperation("Synchronizing with phone…", (app, op) -> PhoneSync.reconcileCreate(app, (status, request, alarm, revision) ->
            a.phoneResult(op, status, alarm, revision, "", false)));
    }

    boolean mutationBlocked() {
        try { return a.data.mutation != null; }
        catch (RuntimeException unreadable) { return true; }
    }
    boolean receiptObserved(JSONObject receipt, JSONObject cache) {
        return receipt != null && receipt.optString("epoch", "").equals(cache.optString("epoch", ""))
            && !receipt.optString("epoch", "").isEmpty() && receipt.optLong("revision", -1) >= 0
            && cache.optLong("revision", -1) >= receipt.optLong("revision", -1);
    }
    void mutationStatus() {
        JSONObject p;
        try { p = a.data.mutation; }
        catch (RuntimeException e) { a.note("Phone change state unavailable; edits and deletions are blocked."); return; }
        if (p == null) return;
        String request = p.optString("requestId", "");
        if ("committed".equals(p.optString("status"))) {
            JSONObject cache = snapshot();
            boolean seen = receiptObserved(p, cache);
            boolean phoneReplaced = !cache.optString("epoch", "").isEmpty()
                    && !p.optString("epoch", "").equals(cache.optString("epoch", ""));
            if (seen || phoneReplaced) {
                // Only a positively confirmed change whose snapshot is observed (or
                // whose phone identity changed) may be cleared automatically.
                // Cleared only by an explicit IO action; rendering never writes disk.
                a.note("Phone confirmed the change; clearing its local status is pending.");
                a.add(a.button("Clear confirmed change", a.CARD, () -> {
                    a.clearPhoneStatus(false, request);
                }), 8);
                return;
            }
            a.note("Phone confirmed the change; waiting for the updated list.");
            a.add(a.button("Refresh phone", a.CARD, a::refreshPhone), 8);
            return;
        }
        a.note("capacity".equals(p.optString("status"))
            ? "Phone receipt storage is full. The change remains unconfirmed; check the phone."
            : "Previous phone change is unconfirmed; it may already have changed or deleted the alarm.");
        a.add(a.button("Check phone change", a.CARD, this::checkMutationResult), 8);
        a.add(a.button("Clear unconfirmed change", a.CARD, () -> new AlertDialog.Builder(a)
            .setTitle("Clear unconfirmed change?")
            .setMessage("The phone may already have changed or deleted the alarm. Check the phone before making another change.")
            .setNegativeButton("Cancel", null).setPositiveButton("Clear", (d, w) -> {
                a.clearPhoneStatus(false, request);
            }).show()), 8);
    }
    void checkMutationResult() {
        a.startPhoneOperation("Synchronizing with phone…", (app, op) -> PhoneSync.reconcileMutation(app, (status, request, alarm, revision) ->
            a.phoneResult(op, status, alarm, revision, "", false)));
    }


    void permissions() {
        if (!Settings.canDrawOverlays(a)) {
            a.add(a.text("Alarm screen may not open automatically without display-over-apps access.", 12, a.RED, false), 12);
            a.add(a.button("Alarm screen access", a.CARD, this::overlayAccessInfo), 8);
        }
        String problem;
        try { problem = a.data.accessProblem; }
        catch (Exception e) { problem = "Alarm access could not be checked"; }
        if (problem != null) {
            TextView warning = a.text(problem, 12, a.RED, false); a.add(warning, 12);
            if (Build.VERSION.SDK_INT >= 31) {
                AlarmManager am = a.getSystemService(AlarmManager.class);
                if (am != null && !am.canScheduleExactAlarms())
                    a.add(a.button("Allow alarms", a.CARD, () -> settings(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)), 8);
            }
            if (Build.VERSION.SDK_INT >= 33 && a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                a.add(a.button("Allow notifications", a.CARD, () -> a.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7)), 8);
            a.add(a.button("Notification settings", a.CARD, this::notificationSettings), 8);
        }

        try {
            NotificationManager nm = a.getSystemService(NotificationManager.class);
            android.app.NotificationChannel ring = nm == null ? null : nm.getNotificationChannel(AlarmNotifications.RING_CHANNEL);
            if (ring != null && ring.getImportance() < NotificationManager.IMPORTANCE_HIGH) {
                a.note("Set Ringing alarms notifications to High for prominent alerts.");
                a.add(a.button("Ringing alarm channel", a.CARD, () -> channelSettings(AlarmNotifications.RING_CHANNEL)), 8);
            }
            android.app.NotificationChannel mirror = nm == null ? null : nm.getNotificationChannel(PhoneMirror.CHANNEL);
            if (mirror == null || mirror.getImportance() < NotificationManager.IMPORTANCE_HIGH) {
                a.note("Set Phone alarms notifications to High for prominent alerts.");
                a.add(a.button("Phone alarm channel", a.CARD, () -> channelSettings(PhoneMirror.CHANNEL)), 8);
            }
        } catch (RuntimeException unavailable) {
            a.note("Phone alarm notification settings could not be checked.");
            a.add(a.button("Notification settings", a.CARD, this::notificationSettings), 8);
        }
    }
    void overlayAccessInfo() {
        if (Build.VERSION.SDK_INT < 33) {
            new AlertDialog.Builder(a).setTitle("Alarm screen access")
                .setMessage("Allow display over other apps to help the alarm screen open automatically. Android can still block it.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Settings", (dialog, which) -> settings(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)).show();
        } else {
            new AlertDialog.Builder(a).setTitle("Alarm screen access")
                .setMessage("Wear OS may not provide an overlay permission screen. With wireless debugging, a computer can grant access using:\n\nadb shell appops set com.openclock SYSTEM_ALERT_WINDOW allow\n\nThis allows the app to appear over other apps. Android can still block the alarm screen; test it and keep a backup alarm.")
                .setPositiveButton("OK", null).show();
        }
    }
    void channelSettings(String channel) {
        try { a.startActivity(new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, a.getPackageName()).putExtra(Settings.EXTRA_CHANNEL_ID, channel)); }
        catch (Exception e) { notificationSettings(); }
    }
    void settings(String action) {
        try { a.startActivity(new Intent(action, Uri.parse("package:" + a.getPackageName()))); }
        catch (Exception e) { a.toast("Settings unavailable on this watch"); }
    }
    void notificationSettings() {
        try { a.startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, a.getPackageName())); }
        catch (Exception e) { settings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS); }
    }

    JSONObject snapshot() {
        return a.data.phone;
    }
    boolean connected(JSONObject o) { return o.optBoolean("connected", false); }
    void syncStatus() {
        try {
            JSONArray snoozes=a.data.snoozes;
            for(int i=0;i<snoozes.length();i++) {
                JSONObject request=snoozes.getJSONObject(i);
                if("expired".equals(request.optString("state"))) a.note("Snooze missed while watch unavailable; check both devices.");
                if("pending".equals(request.optString("state"))) a.note(request.has("receipt")?
                    "Phone snooze committed; watch fallback registration pending. Original watch ring retained.":"Phone snooze unconfirmed; watch-only recovery pending.");
                else if("branched".equals(request.optString("state"))) {
                    JSONObject branch=AlarmStore.find(a.data.alarms,request.optLong("branchId"));
                    if(branch!=null&&branch.optBoolean("enabled")) a.note(request.has("receipt")?
                        "Phone also committed this snooze. Independent watch snooze retained; possible duplicates.":"Watch-only snooze; phone result unknown. Possible duplicates.");
                }
            }
        } catch(Exception unavailable) { a.note("Snooze ownership state unavailable"); }
        createStatus();
        mutationStatus();
        JSONObject cache = snapshot(); boolean online = connected(cache); long updated = cache.optLong("updatedAt", 0);
        long age = System.currentTimeMillis() - updated;
        String fallbackProblem = a.data.fallbackProblem;
        if (!fallbackProblem.isEmpty()) a.note("Watch phone-alarm fallback problem: " + fallbackProblem);
        if (!online) a.note("Phone unavailable. Cached alarms may be stale; controls are disabled.");
        else if (updated <= 0 || age < 0 || age > a.FRESH_MS) a.note("Phone connected · snapshot is stale or not yet available.");
        if (!a.phoneNotice.isEmpty()) a.note(a.phoneNotice);
    }
    void phoneList() {
        JSONObject cache = snapshot(); boolean online = connected(cache);
        WatchSchedule.View committed;
        try { committed=a.data.schedule; }
        catch(Exception unavailable) { a.note("Committed watch fallback state unavailable"); return; }
        for(int i=0;i<committed.retained.length();i++) {
            JSONObject row=committed.retained.optJSONObject(i);
            long next = row.optLong("nextTriggerAt");
            TextView retained=a.text("Retained phone fallback (uncertain): "+row.optString("label")+" · "+
                (row.optBoolean("ringing")?"ringing":next>0?(row.has("targetAt")?AlarmTimes.fixedDisplay(next):
                    new java.text.SimpleDateFormat("HH:mm · EEE, d MMM",Locale.getDefault()).format(new java.util.Date(next))):"check scheduling"),12,a.BLUE,false);
            a.add(retained,8);
            if(a.complicationScrollPending&&a.complicationScrollRow==null&&("fallback:"+row.optLong("id")).equals(a.complicationScrollKey)) a.complicationScrollRow=retained;
        }
        JSONArray alarms = committed.phone, groups = cache.optJSONArray("groups");
        if (alarms == null) { a.note(online ? "Waiting for phone alarms…" : "No cached phone alarms."); return; }
        if (groups != null) for (int i = 0; i < groups.length(); i++) {
            JSONObject g = groups.optJSONObject(i); if (g == null || g.optLong("id", -1) <= 0) continue;
            long groupId = g.optLong("id");
            TextView heading = a.text(g.optString("name", "Group"), 14, a.BLUE, true); a.add(heading, 14);
            java.util.List<JSONObject> rows = a.data.grouped.get(groupId);
            if (rows != null) for (JSONObject alarm : rows) a.add(a.list.alarmRow(alarm, true), 8);
            if (rows == null || rows.isEmpty()) a.note("No alarms in this group");
        }
        int rest = 0;
        for (JSONObject alarm : a.data.other) {
            if (rest++ == 0 && groups != null && groups.length() > 0) { TextView h = a.text("Other alarms", 14, a.BLUE, true); a.add(h, 14); }
            a.add(a.list.alarmRow(alarm, true), 8);
        }
        if (alarms.length() == 0 && (groups == null || groups.length() == 0)) a.note("No phone alarms in snapshot");
    }
    void phoneToggle(long id, boolean enabled) {
        if (id <= 0 || !connected(snapshot())) { a.toast("Phone unavailable; change not sent."); return; }
        a.startPhoneOperation((app, op) -> {
            synchronized (PhoneSync.class) {
                JSONObject base = PhoneSync.cached(app);
                String epoch = base.optString("epoch");
                JSONArray rows = base.optJSONArray("alarms"); JSONObject row = null;
                if (rows != null) for (int i = 0; i < rows.length(); i++) {
                    JSONObject candidate = rows.optJSONObject(i);
                    if (candidate != null && candidate.optLong("id", -1) == id) { row = candidate; break; }
                }
                // Capture only the row paired with the command's cached revision.
                final String cachedDate = row != null && !row.has("targetAt") && row.opt("date") instanceof String ? row.optString("date") : "";
                final int cachedHour = row == null ? -1 : row.optInt("hour", -1);
                final int cachedMinute = row == null ? -1 : row.optInt("minute", -1);
                final ZoneId cachedZone = row == null ? ZoneId.systemDefault() : AlarmTimes.zone(row);
                PhoneSync.commandWithRevision(app, new JSONObject().put("op", "setEnabled").put("id", id).put("enabled", enabled),
                    (ok, safeMessage, revision) -> {
                        if (!ok && enabled && WatchDateChoice.appearsPast(cachedDate, cachedHour, cachedMinute,
                                System.currentTimeMillis(), cachedZone)) op.finish(a -> {
                            a.phoneNotice = "Cached phone date " + cachedDate + " and time appear past on this watch. "
                                + "The cache or phone clock/zone may differ; edit the date on the phone if needed. "
                                + "Phone result unconfirmed; check the phone before retrying. It may already have changed.";
                            a.render(); a.toast(a.phoneNotice);
                        });
                        else if (!ok) a.phoneResult(op, "unknown", id, -1, epoch, false);
                        else if (revision < 0) op.finish(a -> {
                            a.phoneNotice = "Phone acknowledged the change; updated list not confirmed. Check the phone before retrying.";
                            a.render(); a.toast(a.phoneNotice);
                        });
                        else WatchUiWork.IO.execute(() -> a.awaitPhone(op, app, epoch, revision, id, enabled,
                            enabled, false, -1, android.os.SystemClock.elapsedRealtime() + 15_000L));
                    });
            }
        });
    }
}
