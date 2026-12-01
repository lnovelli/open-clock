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

/** Focused watch list UI controller. */
final class WatchAlarmListController {
    private final MainActivity a;
    WatchAlarmListController(MainActivity activity) { a = activity; }

    void renderList() {
        a.title("Alarm");
        if (AlarmStore.incompatibleStorageExists(a))
            a.note("Previous alarms are incompatible with schema 3 and were not loaded. Recreate the watch alarms; old files were left untouched.");
        if (!a.data.available) { a.note("unavailable".equals(a.data.key) ? "Alarm state unavailable; reopen to retry." : "Loading alarm state…"); return; }
        activeControls();
        a.phone.permissions();
        a.section("Watch alarms");
        try {
            JSONArray alarms = a.data.alarms;
            if (alarms.length() == 0) a.note("No watch alarms yet");
            for (JSONObject alarm : a.data.orderedAlarms) a.add(alarmRow(alarm, false), 8);
        } catch (Exception e) { a.note("Watch alarms unavailable: " + AlarmStore.message(e)); }
        a.add(a.button("+  Add on watch", 0xff3d465d, () -> a.editor.beginCreate(false)), 10);
        a.section("Phone alarms");
        Button createPhone = a.button("+  Add phone alarm", 0xff3d465d, () -> a.editor.beginCreate(true));
        createPhone.setEnabled(!a.phone.createBlocked());
        a.add(createPhone, 10);
        a.phone.phoneList();
        a.phone.syncStatus();
        if (a.phone.connected(a.phone.snapshot())) a.add(a.button("Refresh phone", a.CARD, a::refreshPhone), 10);
        a.add(a.button("Test double shake", a.CARD, () -> a.startActivity(new Intent(a, ShakeTestActivity.class))), 20);
        a.add(a.button("Check for updates", a.CARD, () -> UpdateChecker.show(a, "watch")), 20);
    }

    void activeControls() {
        JSONArray local = a.data.active;
        java.util.List<JSONObject> mirrors = a.data.mirrors;
        if (local.length() == 0 && mirrors.isEmpty()) return;
        a.section("Ringing now");
        for (int i = 0; i < local.length(); i++) {
            JSONObject alarm = local.optJSONObject(i);
            if (alarm == null || alarm.optJSONObject("_active") == null) continue;
            String label = alarm.optString("label", "").trim();
            String origin = alarm.optBoolean("_phoneFallback") ? "Phone fallback" : "Watch alarm";
            String value = origin + (label.isEmpty() ? "" : ": " + label);
            long id = alarm.optLong("id");
            String token = alarm.optJSONObject("_active").optString("token");
            a.add(a.button(value, 0xff4b287f, () -> {
                openActive(id, token, false);
            }), 8);
        }
        for (JSONObject alarm : mirrors) {
            String label = alarm.optString("label", "").trim();
            String value = "Phone alarm" + (label.isEmpty() ? "" : ": " + label);
            long id = alarm.optLong("id"); String token = alarm.optString("token");
            a.add(a.button(value, 0xff4b287f, () -> {
                openActive(id, token, true);
            }), 8);
        }
    }

    void openActive(long id, String token, boolean mirror) {
        if (!a.work.begin("Opening ringing alarm…")) return;
        WatchUiWork operation = a.work; Context app = a.getApplicationContext();
        WatchUiWork.IO.execute(() -> {
            try {
                JSONObject current = mirror ? PhoneMirror.current(app, id, token) : AlarmStore.active(app, id, token);
                if (current == null) operation.finish(a -> { });
                else operation.finishReadOnly(activity -> activity.startActivity(mirror ? PhoneMirror.openIntent(a, current) : AlarmNotifications.alertIntent(a, current)));
            } catch (Exception unavailable) { operation.finish(a -> a.toast("Ringing state unavailable; reopen controls")); }
        });
    }
    View alarmRow(JSONObject alarm, boolean phone) {
        LinearLayout row = new DeleteSwipeRow(alarm, phone); row.setGravity(Gravity.CENTER_VERTICAL);
        if (a.complicationScrollPending && a.complicationScrollRow == null
                && ((phone ? "phone:" : "watch:") + alarm.optLong("id", -1)).equals(a.complicationScrollKey))
            a.complicationScrollRow = row;
        row.setPadding(a.dp(14), a.dp(8), a.dp(8), a.dp(8)); row.setMinimumHeight(a.dp(66)); row.setBackground(a.shape(a.CARD, 26));
        LinearLayout details = a.column(); details.setGravity(Gravity.CENTER_VERTICAL);
        boolean fixed = alarm.has("targetAt");
        String displayTime = fixed ? AlarmTimes.fixedTime(alarm.optLong("targetAt"))
                : String.format(Locale.getDefault(), "%02d:%02d", alarm.optInt("hour"), alarm.optInt("minute"));
        TextView time = a.text(displayTime, fixed ? 18 : 22, a.WHITE, true);
        LinearLayout timeLine = new LinearLayout(a); timeLine.setGravity(Gravity.CENTER_VERTICAL);
        timeLine.addView(time, new LinearLayout.LayoutParams(-2, -2, 1));
        AlarmOutputIcons.addTo(timeLine, alarm, a.MUTED, 14);
        details.addView(timeLine, new LinearLayout.LayoutParams(-2, -2)); String l = alarm.optString("label", "").trim();
        String schedule = schedule(alarm);
        TextView sub = a.text(fixed ? schedule + (l.isEmpty() ? "" : "\n" + l)
                : (l.isEmpty() ? "Alarm" : l) + " · " + schedule, 11, a.MUTED, false);
        sub.setMaxLines(3); details.addView(sub);
        // The store owns pending state: even a past deadline can remain queued
        // or have a scheduling error, and must not disappear based on the clock.
        long snoozedUntil = alarm.optLong("snoozedUntil", 0);
        String snoozeDescription = "";
        if (snoozedUntil > 0) {
            snoozeDescription = "Snoozed until " + (fixed ? AlarmTimes.fixedDisplay(snoozedUntil)
                    : new java.text.SimpleDateFormat("HH:mm · EEE, d MMM yyyy", Locale.getDefault()).format(new java.util.Date(snoozedUntil)));
            TextView snooze = a.text(snoozeDescription, 11, a.BLUE, true);
            snooze.setPadding(a.dp(6), a.dp(3), a.dp(6), a.dp(3));
            snooze.setBackground(a.shape(0xff343b50, 10));
            LinearLayout.LayoutParams badge = new LinearLayout.LayoutParams(-2, -2);
            badge.topMargin = a.dp(4); details.addView(snooze, badge);
        }
        String ownership=alarm.optString("ownershipWarning",alarm.optString("fallbackNotice",""));
        if(!ownership.isEmpty()) details.addView(a.text(ownership,11,a.BLUE,false));
        String error = alarm.optString("schedulingError", "");
        if (!error.isEmpty() && !"null".equals(error)) { TextView e = a.text("Not scheduled: " + error, 11, a.RED, false); details.addView(e); }
        row.addView(details, new LinearLayout.LayoutParams(0, -2, 1));
        final long id = alarm.optLong("id", -1); final boolean old = alarm.optBoolean("enabled", false);
        Switch toggle = new Switch(a); toggle.setMinWidth(a.dp(48)); toggle.setMinHeight(a.dp(48));
        toggle.setChecked(old); toggle.setContentDescription((phone ? "Phone" : "Watch") + " alarm " + time.getText()
                + (fixed ? " UTC" : "") + (l.isEmpty() ? "" : ", " + l));
        if (phone && (id <= 0 || !a.phone.connected(a.phone.snapshot()))) toggle.setEnabled(false);
        toggle.setOnCheckedChangeListener((button, checked) -> {
            if (a.work.busy()) { button.setOnCheckedChangeListener(null); button.setChecked(old); return; }
            if (phone) {
                button.setOnCheckedChangeListener(null); button.setChecked(old);
                a.phone.phoneToggle(id, checked);
            } else {
                a.diskAction(app -> AlarmStore.saveAlarm(app, new JSONObject().put("id", id).put("enabled", checked)), false, checked);
            }
        });
        row.addView(toggle);
        details.setContentDescription((phone ? "Phone" : "Watch") + " alarm " + time.getText() + AlarmOutputIcons.description(alarm)
                + ", " + sub.getText() + (snoozeDescription.isEmpty() ? "" : ", " + snoozeDescription)
                + (!error.isEmpty() && !"null".equals(error) ? ", Not scheduled: " + error : "")
                + (fixed ? ". Tap for details" : ". Tap to edit") + "; swipe left to delete, or touch and hold for actions.");
        details.setOnClickListener(v -> openAlarmRow(alarm, phone, false));
        details.setOnLongClickListener(v -> { openAlarmRow(alarm, phone, true); return true; });
        row.setOnClickListener(v -> openAlarmRow(alarm, phone, false));
        row.setOnLongClickListener(v -> { openAlarmRow(alarm, phone, true); return true; });
        return row;
    }
    /** Intercept only a physical leftward horizontal drag; leave taps, switches,
     * vertical scrolling and the parent navigator's rightward swipe alone. */
    final class DeleteSwipeRow extends LinearLayout {
        final JSONObject displayed;
        final boolean phone;
        final int slop = ViewConfiguration.get(a).getScaledTouchSlop();
        float startX, startY;
        int pointer = -1;
        boolean valid, dragging;

        DeleteSwipeRow(JSONObject displayed, boolean phone) {
            super(a); this.displayed = displayed; this.phone = phone;
        }
        void cancelGesture() { valid = false; pointer = -1; }
        void disallowParentIntercept(boolean disallow) {
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(disallow);
        }
        @Override public void onWindowFocusChanged(boolean hasFocus) {
            super.onWindowFocusChanged(hasFocus);
            if (!hasFocus) cancelGesture();
        }
        @Override protected void onDetachedFromWindow() {
            cancelGesture(); super.onDetachedFromWindow();
        }
        @Override public boolean onInterceptTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                pointer = event.getPointerId(0); startX = event.getX(); startY = event.getY();
                // A leftward switch drag must remain a switch gesture, not delete.
                Rect switchBounds = new Rect();
                View toggle = getChildAt(getChildCount() - 1);
                if (toggle != null) {
                    toggle.getDrawingRect(switchBounds);
                    offsetDescendantRectToMyCoords(toggle, switchBounds);
                }
                valid = toggle == null || !switchBounds.contains((int) startX, (int) startY);
                dragging = false;
            } else if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP
                    || action == MotionEvent.ACTION_CANCEL) {
                cancelGesture();
            } else if (action == MotionEvent.ACTION_MOVE && valid) {
                int index = event.findPointerIndex(pointer);
                if (event.getPointerCount() != 1 || index < 0) cancelGesture();
                else {
                    float dx = event.getX(index) - startX, dy = event.getY(index) - startY;
                    if (dx < -slop && -dx > Math.abs(dy)) {
                        dragging = true;
                        disallowParentIntercept(true);
                        return true;
                    }
                    // A scroll or rightward swipe must not later become a delete.
                    if (Math.abs(dy) > slop || dx > slop) cancelGesture();
                }
            } else if (action == MotionEvent.ACTION_UP) cancelGesture();
            return super.onInterceptTouchEvent(event);
        }
        @Override public boolean onTouchEvent(MotionEvent event) {
            // A touch on the row background targets the row itself, so there is
            // no child for onInterceptTouchEvent to intercept on later moves.
            if (!dragging && event.getActionMasked() == MotionEvent.ACTION_MOVE && valid
                    && event.getPointerCount() == 1) {
                int index = event.findPointerIndex(pointer);
                if (index < 0) cancelGesture();
                else {
                    float dx = event.getX(index) - startX, dy = event.getY(index) - startY;
                    if (dx < -slop && -dx > Math.abs(dy)) {
                        dragging = true;
                        disallowParentIntercept(true);
                        MotionEvent cancel = MotionEvent.obtain(event);
                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                        super.onTouchEvent(cancel); cancel.recycle();
                    } else if (Math.abs(dy) > slop || dx > slop) cancelGesture();
                }
            } else if (!dragging && (event.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN
                    || event.getActionMasked() == MotionEvent.ACTION_POINTER_UP
                    || event.getActionMasked() == MotionEvent.ACTION_CANCEL
                    || event.getPointerCount() != 1)) cancelGesture();
            if (!dragging) return super.onTouchEvent(event);
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP
                    || action == MotionEvent.ACTION_CANCEL || event.getPointerCount() != 1) cancelGesture();
            if (action == MotionEvent.ACTION_UP) {
                int index = event.findPointerIndex(pointer);
                float dx = index < 0 ? 0 : event.getX(index) - startX;
                float dy = index < 0 ? 0 : event.getY(index) - startY;
                boolean complete = valid && index >= 0 && hasWindowFocus() && isAttachedToWindow()
                        && a.page == 0 && -dx >= Math.max(a.dp(48), getWidth() * .30f)
                        && -dx > Math.abs(dy);
                cancelGesture(); dragging = false;
                disallowParentIntercept(false);
                if (complete) openAlarmRow(displayed, phone, true, true);
            } else if (action == MotionEvent.ACTION_CANCEL) {
                dragging = false; disallowParentIntercept(false);
            }
            return true;
        }
    }
    void openAlarmRow(JSONObject displayed, boolean phone, boolean actions) {
        openAlarmRow(displayed, phone, actions, false);
    }
    void openAlarmRow(JSONObject displayed, boolean phone, boolean actions, boolean directDelete) {
        if (a.work.busy() || !a.data.available) return;
        if (displayed.has("targetAt") && !actions && !directDelete) {
            a.editor.beginEdit(displayed, phone, null); // Read-only fixed time works offline too.
            return;
        }
        if (!phone) {
            if (directDelete) confirmDelete(displayed, false, null);
            else if (actions) alarmActions(displayed, false, null);
            else a.editor.beginEdit(displayed, false, null);
            return;
        }
        // A no-op phone publication can advance the revision without redrawing
        // a row. Resolve it at the moment of the tap, but only if the
        // displayed alarm still matches the authoritative cached fields.
        if (a.phone.mutationBlocked()) { a.toast("Check the previous phone change first"); return; }
        if (!a.work.begin("Reading phone alarm…")) return;
        WatchUiWork operation = a.work; Context app = a.getApplicationContext();
        WatchUiWork.IO.execute(() -> {
            JSONObject target = PhoneSync.captureMutationTarget(app, displayed.optLong("id", -1));
            JSONObject current = target == null ? null : target.optJSONObject("alarm");
            if (current == null || !a.editor.sameEditableAlarm(displayed, current)) {
                operation.finish(a -> a.toast("Phone changed or disconnected; refresh the list"));
                return;
            }
            operation.finishReadOnly(activity -> {
                if (directDelete) confirmDelete(current, true, target);
                else if (actions) alarmActions(current, true, target);
                else activity.editor.beginEdit(current, true, target);
            });
        });
    }
    void alarmActions(JSONObject alarm, boolean phone, JSONObject target) {
        new AlertDialog.Builder(a).setTitle(phone ? "Phone alarm" : "Watch alarm")
            .setItems(new String[]{"Delete alarm"}, (dialog, which) -> confirmDelete(alarm, phone, target)).show();
    }
    void confirmDelete(JSONObject alarm, boolean phone, JSONObject target) {
        new AlertDialog.Builder(a)
            .setMessage(phone ? "Delete this alarm on the phone? This also stops any active ring or snooze."
                    : "Delete this watch alarm? This also stops any active ring or snooze.")
            .setNegativeButton("Cancel", null).setPositiveButton("Delete", (d, w) -> {
                if (phone) a.editor.deletePhoneAlarm(target);
                else a.diskAction(app -> { deleteLocalIfUnchanged(app, alarm); return null; }, false, false);
            }).show();
    }
    static void deleteLocalIfUnchanged(Context app, JSONObject expected) throws Exception {
        long id = expected.optLong("id", -1);
        synchronized (AlarmStore.class) {
            JSONArray alarms = AlarmStore.alarms(app); JSONObject current = null;
            for (int i = 0; i < alarms.length(); i++) {
                JSONObject a = alarms.optJSONObject(i);
                if (a != null && a.optLong("id", -1) == id) { current = a; break; }
            }
            if (current == null || !WatchAlarmEditorController.sameEditableAlarm(expected, current))
                throw new IllegalStateException("Alarm changed; return to the list and reopen it");
            AlarmStore.deleteAlarm(app, id);
        }
    }
    String schedule(JSONObject a) {
        if (a.has("targetAt")) return "Fixed instant · " + a.optString("date") + " UTC";
        String zone=a.isNull("timeZone")?"":a.optString("timeZone","");
        String suffix=zone.isEmpty()?"":" · "+zone;
        if (a.has("date") && !a.isNull("date")) return a.optString("date", "")+suffix;
        JSONArray days = a.optJSONArray("days");
        if (days == null || days.length() == 0) return "Once"+suffix;
        if (days.length() == 7) return "Every day"+suffix;
        String[] names = {"", "Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"};
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < days.length(); i++) { int d = days.optInt(i); if (d >= 1 && d <= 7) { if (s.length() > 0) s.append(", "); s.append(names[d]); } }
        return (s.length() == 0 ? "Schedule unavailable" : s.toString())+suffix;
    }
}
