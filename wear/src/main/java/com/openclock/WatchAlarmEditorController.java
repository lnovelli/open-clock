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

/** Focused watch editor UI controller. */
final class WatchAlarmEditorController {
    private final MainActivity a;
    WatchAlarmEditorController(MainActivity activity) { a = activity; }

    void beginCreate(boolean phone) {
        Calendar c = Calendar.getInstance();
        a.hour = c.get(Calendar.HOUR_OF_DAY); a.minute = c.get(Calendar.MINUTE);
        a.month = c.get(Calendar.MONTH) + 1; a.day = c.get(Calendar.DAY_OF_MONTH);
        a.hasDate = false; a.sound = false; a.vibrate = true; a.label = ""; a.timeZone="";
        a.editingId = -1; a.editingOriginal = ""; a.editingTarget = ""; a.dateChanged = false; a.dateChosen = false; a.chosenDate = "";
        a.draftCreateId = ""; a.work.draftRequestId = ""; a.interruptedOperation = false;
        a.createOnPhone = phone; a.page = 1; a.render();
    }

    void beginEdit(JSONObject alarm, boolean phone, JSONObject target) {
        try {
            if (alarm.has("targetAt")) {
                new AlertDialog.Builder(a).setTitle("Fixed instant")
                        .setMessage(AlarmTimes.fixedDisplay(alarm.getLong("targetAt"))
                                + "\n\nThis alarm stays at the same instant across time zones. Edit its settings on the phone.")
                        .setPositiveButton("Close", null).show();
                return;
            }
            if (phone && (target == null || a.phone.mutationBlocked())) { a.toast("Check the previous phone change first"); return; }
            a.interruptedOperation = false;
            a.editingId = alarm.getLong("id"); a.editingOriginal = alarm.toString();
            a.editingTarget = phone ? target.toString() : "";
            a.hour = alarm.getInt("hour"); a.minute = alarm.getInt("minute");
            a.label = alarm.optString("label", ""); a.sound = alarm.optBoolean("sound", true);
            a.timeZone = alarm.isNull("timeZone")?"":alarm.optString("timeZone","");
            a.vibrate = alarm.optBoolean("vibrate", true); a.dateChanged = false; a.dateChosen = false;
            String savedDate = alarm.isNull("date") ? "" : alarm.optString("date", "");
            a.chosenDate = savedDate;
            a.hasDate = !savedDate.isEmpty();
            if (a.hasDate) { LocalDate d = LocalDate.parse(savedDate); a.month = d.getMonthValue(); a.day = d.getDayOfMonth(); }
            else { Calendar now = Calendar.getInstance(); a.month = now.get(Calendar.MONTH) + 1; a.day = now.get(Calendar.DAY_OF_MONTH); }
            a.createOnPhone = phone; a.draftCreateId = ""; a.page = 1; a.render();
        } catch (Exception e) { a.editingId = -1; a.toast("Alarm is unavailable; refresh and try again"); }
    }
    boolean editChanged() {
        try {
            JSONObject old = new JSONObject(a.editingOriginal);
            return a.hour != old.getInt("hour") || a.minute != old.getInt("minute")
                || !a.label.trim().equals(old.optString("label", "").trim())
                || a.sound != old.optBoolean("sound", true) || a.vibrate != old.optBoolean("vibrate", true)
                || a.dateChanged || !a.timeZone.equals(old.isNull("timeZone")?"":old.optString("timeZone",""));
        } catch (Exception e) { return true; }
    }




    NumberPicker picker(int min, int max, int value, NumberPicker.OnValueChangeListener listener) {
        NumberPicker p = new NumberPicker(a); p.setMinValue(min); p.setMaxValue(max); p.setValue(value);
        p.setWrapSelectorWheel(true); p.setFormatter(v -> String.format(Locale.getDefault(), "%02d", v));
        p.setOnValueChangedListener(listener); return p;
    }
    void timePage() {
        a.title("Time");
        LinearLayout pickers = new LinearLayout(a); pickers.setGravity(Gravity.CENTER);
        NumberPicker h = picker(0, 23, a.hour, (p, old, val) -> { a.hour = val; p.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); });
        NumberPicker m = picker(0, 59, a.minute, (p, old, val) -> { a.minute = val; p.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); });
        h.setDescendantFocusability(NumberPicker.FOCUS_BLOCK_DESCENDANTS);
        m.setDescendantFocusability(NumberPicker.FOCUS_BLOCK_DESCENDANTS);
        h.setContentDescription("Hour, 24 hour clock"); m.setContentDescription("Minute");
        pickers.addView(h, new LinearLayout.LayoutParams(0, -1, 1));
        TextView colon = a.text(":", 24, a.WHITE, true); pickers.addView(colon);
        pickers.addView(m, new LinearLayout.LayoutParams(0, -1, 1));
        a.content.addView(pickers, new LinearLayout.LayoutParams(-1, 0, 1));
        a.content.addView(a.button("Next", 0xff43557d, () -> { a.page = 2; a.render(); }),
                new LinearLayout.LayoutParams(-1, a.dp(48)));
    }
    void optionsPage() {
        TextView heading = a.text("Customize", 20, a.WHITE, true); heading.setGravity(Gravity.CENTER);
        a.content.addView(heading, new LinearLayout.LayoutParams(-1, a.dp(26)));
        LinearLayout row1 = new LinearLayout(a); row1.setGravity(Gravity.CENTER);
        Button labelButton = a.button(a.label.trim().isEmpty() ? "Label" : "Label ✓", a.CARD, this::labelDialog);
        labelButton.setContentDescription(a.label.trim().isEmpty() ? "Add alarm label" : "Alarm label: " + a.label.trim());
        Button dateButton = a.button(a.hasDate ? "Date\n" + a.chosenDate : "Date", a.CARD, this::dateDialog);
        dateButton.setMaxLines(2);
        dateButton.setContentDescription(a.hasDate ? "Alarm date " + a.chosenDate + "; change or clear" : "Add alarm date");
        compactPair(row1, labelButton, dateButton);
        dateButton.setAutoSizeTextTypeUniformWithConfiguration(8, 11, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        a.content.addView(row1, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout row2 = new LinearLayout(a); row2.setGravity(Gravity.CENTER);
        Button soundButton = a.button(a.sound ? "Sound on" : "Sound off", a.CARD, () -> { a.sound = !a.sound; a.render(); });
        Button vibrationButton = a.button(a.vibrate ? "Vibrate on" : "Vibrate off", a.CARD, () -> { a.vibrate = !a.vibrate; a.render(); });
        compactPair(row2, soundButton, vibrationButton);
        a.content.addView(row2, new LinearLayout.LayoutParams(-1, 0, 1));
        a.renderedCreateStatus = a.phone.draftCreateStatus();
        boolean blocked = a.interruptedOperation || (a.createOnPhone && (a.editingId <= 0 ? a.phone.createBlocked() : a.phone.mutationBlocked()));
        Button zoneButton = a.button(a.timeZone.isEmpty()?"Time zone\nDevice": "Time zone\n"+a.timeZone, a.CARD, this::chooseTimeZone);
        zoneButton.setMaxLines(2); zoneButton.setAutoSizeTextTypeUniformWithConfiguration(8,11,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        a.content.addView(zoneButton,new LinearLayout.LayoutParams(-1,a.dp(44)));
        Button saveButton = a.button(a.interruptedOperation ? "Check list first" : blocked ? "Phone pending" : "Save", 0xff43557d, this::save);
        saveButton.setEnabled(!blocked); saveButton.setAlpha(blocked ? .5f : 1f);
        a.content.addView(saveButton, new LinearLayout.LayoutParams(-1, a.dp(48)));
    }
    void compactPair(LinearLayout row, Button first, Button second) {
        first.setTextSize(12); second.setTextSize(12); first.setMinHeight(0); second.setMinHeight(0);
        first.setPadding(a.dp(3), 0, a.dp(3), 0); second.setPadding(a.dp(3), 0, a.dp(3), 0);
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, -1, 1);
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, -1, 1);
        left.setMargins(0, a.dp(3), a.dp(3), a.dp(3)); right.setMargins(a.dp(3), a.dp(3), 0, a.dp(3));
        row.addView(first, left); row.addView(second, right);
    }
    void labelDialog() {
        final String before = a.label;
        EditText input = new EditText(a); input.setSingleLine(true); input.setTextColor(a.WHITE); input.setHintTextColor(a.MUTED);
        input.setTextSize(14); input.setHint("Label (optional)"); input.setText(a.label);
        input.setContentDescription("Alarm label");
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(200)});
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            public void onTextChanged(CharSequence s, int start, int before, int count) { a.label = s.toString(); }
            public void afterTextChanged(Editable e) { }
        });
        AlertDialog dialog = new AlertDialog.Builder(a).setTitle("Label").setView(input)
            .setNegativeButton("Cancel", (d, w) -> { a.label = before; })
            .setPositiveButton("Done", (d, w) -> { a.label = input.getText().toString(); if (a.page == 2) a.render(); }).create();
        dialog.setOnCancelListener(d -> { a.label = before; }); dialog.show();
    }
    void chooseTimeZone() {
        java.util.List<String> ids=new java.util.ArrayList<>(java.time.ZoneId.getAvailableZoneIds());
        java.util.Collections.sort(ids); ids.add(0,"");
        String[] labels=new String[ids.size()]; int selected=0;
        for(int i=0;i<ids.size();i++) {
            labels[i]=ids.get(i).isEmpty()?"Device (follows travel)":ids.get(i);
            if(ids.get(i).equals(a.timeZone)) selected=i;
        }
        new AlertDialog.Builder(a).setTitle("Alarm time zone").setSingleChoiceItems(labels,selected,(d,which)->{
            a.timeZone=ids.get(which); d.dismiss(); a.render();
        }).setNegativeButton("Cancel",null).show();
    }

    void dateDialog() {
        final int[] selection = {a.month, a.day};
        final String draft = saveDraftKey();
        LinearLayout row = new LinearLayout(a); row.setGravity(Gravity.CENTER);
        NumberPicker m = picker(1, 12, a.month, (p, old, val) -> selection[0] = val);
        NumberPicker d = picker(1, 31, a.day, (p, old, val) -> selection[1] = val);
        m.setDescendantFocusability(NumberPicker.FOCUS_BLOCK_DESCENDANTS); d.setDescendantFocusability(NumberPicker.FOCUS_BLOCK_DESCENDANTS);
        m.setContentDescription("Month"); d.setContentDescription("Day of month");
        row.addView(m, new LinearLayout.LayoutParams(0, a.dp(125), 1)); row.addView(a.text("/", 22, a.WHITE, true));
        row.addView(d, new LinearLayout.LayoutParams(0, a.dp(125), 1));
        AlertDialog dialog = new AlertDialog.Builder(a).setTitle("Month / day").setView(row)
            .setNegativeButton("Cancel", null)
            .setNeutralButton(a.hasDate ? "Clear" : null, (x, y) -> {
                if (!editorReady() || !draft.equals(saveDraftKey())) return;
                a.hasDate = false; a.chosenDate = ""; a.dateChosen = false; a.dateChanged = originalDateChanged(null); a.render();
            })
            .setPositiveButton("Use date", null).create();
        dialog.setOnShowListener(x -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                if (!editorReady() || !draft.equals(saveDraftKey())) { dialog.dismiss(); return; }
                ZoneId chosenZone=a.timeZone.isEmpty()?ZoneId.systemDefault():ZoneId.of(a.timeZone);
                LocalDate chosen = WatchDateChoice.resolve(selection[0], selection[1], a.hour, a.minute,
                        System.currentTimeMillis(), chosenZone);
                dialog.dismiss();
                boolean repeats = false;
                if (a.editingId > 0) {
                    JSONArray days = new JSONObject(a.editingOriginal).optJSONArray("days"); repeats = days != null && days.length() > 0;
                }
                String warning = repeats ? " This replaces the repeating schedule." : "";
                new AlertDialog.Builder(a).setTitle("One-time date")
                    .setMessage("Alarm for " + chosen + "." + warning)
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Use date", (d1, w) -> {
                        if (!editorReady() || !draft.equals(saveDraftKey())) return;
                        a.month = selection[0]; a.day = selection[1]; a.hasDate = true; a.chosenDate = chosen.toString();
                        a.dateChosen = true; a.dateChanged = originalDateChanged(a.chosenDate); a.render();
                    }).show();
            }
            catch (Exception e) { a.toast(AlarmStore.message(e)); }
        }));
        dialog.show();
    }
    boolean originalDateChanged(String date) {
        if (a.editingId <= 0) return true;
        try {
            JSONObject old = new JSONObject(a.editingOriginal);
            String previous = old.isNull("date") ? null : old.optString("date", null);
            return !java.util.Objects.equals(previous, date);
        } catch (Exception e) { return true; }
    }
    void save() {
        saveChecked(null, null, null, false);
    }
    boolean editorReady() {
        return a.registered && a.resumed && !a.isFinishing() && !a.isDestroyed() && a.page == 2 && !a.work.busy();
    }
    String saveDraftKey() {
        return new JSONArray().put(a.page).put(a.hour).put(a.minute).put(a.month).put(a.day).put(a.hasDate).put(a.timeZone)
            .put(a.sound).put(a.vibrate).put(a.label).put(a.createOnPhone).put(a.editingId)
            .put(a.editingOriginal).put(a.editingTarget).put(a.dateChanged).put(a.dateChosen).put(a.chosenDate)
            .put(a.draftCreateId).put(a.interruptedOperation).toString();
    }
    void saveChecked(String expectedDraft, LocalDate confirmedDate, String expectedZone, boolean scheduleConfirmed) {
        if (!editorReady()) return;
        if (a.interruptedOperation) { a.toast("Previous update may have completed. Return to the list and check before saving again."); return; }
        if (expectedDraft != null && !expectedDraft.equals(saveDraftKey())) {
            a.toast("Alarm changed; review it and save again"); return;
        }
        try {
            ZoneId zone = a.timeZone.isEmpty()?ZoneId.systemDefault():ZoneId.of(a.timeZone); long now = System.currentTimeMillis();
            if (expectedZone != null && !expectedZone.equals(zone.getId()))
                throw new IllegalArgumentException("Time zone changed; review the alarm and save again");
            LocalDate date = a.hasDate && (a.editingId <= 0 || a.dateChanged || a.dateChosen)
                ? WatchDateChoice.resolve(a.month, a.day, a.hour, a.minute, now, zone) : null;
            if (confirmedDate != null && !confirmedDate.equals(date))
                throw new IllegalArgumentException("Date changed; review the alarm and save again");
            // An unchosen existing fixed date stays fixed, even when the time is edited.
            // Do not pre-judge a phone-owned alarm using the watch's clock or zone.
            if (!a.createOnPhone && a.hasDate && a.editingId > 0 && date == null) {
                JSONObject original = new JSONObject(a.editingOriginal);
                if (!original.optBoolean("enabled", false) || scheduleChanged())
                    AlarmTimes.next(a.hour, a.minute, a.chosenDate, java.util.Collections.emptySet(), now, zone);
            }
            String draft = saveDraftKey(); String zoneId = zone.getId();
            if (date != null && confirmedDate == null && WatchDateChoice.needsConfirmation(date, a.chosenDate, now, zone)) {
                int year = java.time.Instant.ofEpochMilli(now).atZone(zone).getYear();
                String notice = date.getYear() == year + 1
                    ? "This alarm will be set for next year: " + date + ". Save?"
                    : date.getYear() > year ? "This alarm will be set for a future year: " + date + ". Save?"
                    : "Save alarm for " + date + "?";
                new AlertDialog.Builder(a).setTitle("Confirm alarm date")
                    .setMessage(notice)
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Save", (d, w) -> saveChecked(draft, date, zoneId, false)).show();
            } else if (a.editingId > 0 && (scheduleChanged() || (date != null && originalDateChanged(date.toString()))) && !scheduleConfirmed) {
                new AlertDialog.Builder(a).setTitle("Change schedule?")
                    .setMessage("Changing the schedule can stop an active ring or snooze.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Save", (d, w) -> saveChecked(draft, date, zoneId, true)).show();
            } else {
                if (date != null) { a.chosenDate = date.toString(); a.dateChanged = originalDateChanged(a.chosenDate); }
                if (a.editingId > 0) saveEdit(date);
                else if (a.createOnPhone) saveOnPhone(date); else saveResolved(date);
            }
        } catch (Exception e) { a.toast(AlarmStore.message(e)); }
    }
    boolean scheduleChanged() {
        try {
            JSONObject old = new JSONObject(a.editingOriginal);
            return a.hour != old.getInt("hour") || a.minute != old.getInt("minute") || a.dateChanged
                    || !a.timeZone.equals(old.isNull("timeZone")?"":old.optString("timeZone",""));
        } catch (Exception e) { return true; }
    }
    void saveEdit(LocalDate date) throws Exception {
        JSONObject original = new JSONObject(a.editingOriginal);
        if (!editChanged() && original.optBoolean("enabled", false)) { a.page = 0; a.render(); return; }
        JSONObject patch = new JSONObject().put("id", a.editingId).put("enabled", true);
        if (a.hour != original.getInt("hour")) patch.put("hour", a.hour);
        if (a.minute != original.getInt("minute")) patch.put("minute", a.minute);
        if (!a.label.trim().equals(original.optString("label", "").trim())) patch.put("label", a.label.trim());
        if (a.sound != original.optBoolean("sound", true)) patch.put("sound", a.sound);
        if (a.vibrate != original.optBoolean("vibrate", true)) patch.put("vibrate", a.vibrate);
        if (a.dateChanged) {
            patch.put("date", date == null ? JSONObject.NULL : date.toString());
            if (date != null) patch.put("days", new JSONArray());
        }
        String oldZone=original.isNull("timeZone")?"":original.optString("timeZone","");
        if(!a.timeZone.equals(oldZone)) patch.put("timeZone",a.timeZone.isEmpty()?JSONObject.NULL:a.timeZone);
        if (a.createOnPhone) { savePhoneEdit(patch); return; }
        final long id = a.editingId;
        a.diskAction(app -> {
            synchronized (AlarmStore.class) {
                JSONObject current = AlarmStore.find(AlarmStore.alarms(app), id);
                if (current == null || !sameEditableAlarm(original, current))
                    throw new IllegalStateException("Alarm changed; return to the list and reopen it");
                return AlarmStore.saveAlarm(app, patch);
            }
        }, true, true);
    }
    static boolean sameEditableAlarm(JSONObject a, JSONObject b) {
        for (String key : new String[]{"targetAt", "hour", "minute", "label", "sound", "vibrate", "date", "days", "timeZone",
                "enabled", "groupId", "snoozeEnabled", "snoozeMinutes", "snoozeCount", "vibrationPattern"})
            if (!String.valueOf(a.opt(key)).equals(String.valueOf(b.opt(key)))) return false;
        return true;
    }
    void savePhoneEdit(JSONObject withId) throws Exception {
        if (a.phone.mutationBlocked()) { a.toast("Check the previous phone change first"); return; }
        JSONObject target = new JSONObject(a.editingTarget);
        JSONObject patch = new JSONObject(withId.toString()); patch.remove("id");
        a.startPhoneOperation((app, op) -> PhoneSync.editAlarm(app, target, patch, (status, request, alarm, revision) ->
            a.phoneResult(op, status, alarm, revision, target.optString("epoch"), true)));
    }
    void deletePhoneAlarm(JSONObject target) {
        if (a.phone.mutationBlocked()) { a.toast("Check the previous phone change first"); return; }
        a.startPhoneOperation((app, op) -> PhoneSync.deleteAlarm(app, target, (status, request, alarm, revision) ->
            a.phoneResult(op, status, 0, revision, target.optString("epoch"), false)));
    }
    void saveOnPhone(LocalDate date) throws Exception {
        if (a.phone.createBlocked()) { a.toast("Check the previous phone request first"); return; }
        String cleanLabel = a.label.trim();
        if (cleanLabel.length() > 200) { a.toast("Label is too long"); return; }
        JSONObject alarm = new JSONObject().put("hour", a.hour).put("minute", a.minute)
            .put("label", cleanLabel).put("date", date == null ? JSONObject.NULL : date.toString())
            .put("sound", a.sound).put("vibrate", a.vibrate);
        alarm.put("timeZone",a.timeZone.isEmpty()?JSONObject.NULL:a.timeZone);
        a.startPhoneOperation((app, op) -> {
            JSONObject before = PhoneSync.pendingCreate(app);
            String previous = before == null ? "" : before.optString("requestId");
            PhoneSync.createAlarm(app, alarm, (status, request, id, revision) -> {
                if (!request.isEmpty()) op.draftRequestId = request;
                a.phoneResult(op, status, id, revision, "", true);
            });
            JSONObject after = PhoneSync.pendingCreate(app);
            if (after != null && !previous.equals(after.optString("requestId"))) op.draftRequestId = after.optString("requestId");
        });
    }
    void saveResolved(LocalDate date) {
        try {
            JSONObject alarm = new JSONObject().put("hour", a.hour).put("minute", a.minute).put("label", a.label.trim())
                .put("date", date == null ? JSONObject.NULL : date.toString()).put("days", new JSONArray())
                .put("sound", a.sound).put("vibrate", a.vibrate).put("enabled", true).put("groupId", JSONObject.NULL);
            alarm.put("timeZone",a.timeZone.isEmpty()?JSONObject.NULL:a.timeZone);
            a.diskAction(app -> AlarmStore.saveAlarm(app, alarm), true, true);
        } catch (Exception e) { a.toast(AlarmStore.message(e)); }
    }
    void showAlarmConfirmation(JSONObject alarm, boolean phone) {
        String message = null;
        try {
            long now = System.currentTimeMillis();
            if ((phone || (a.data.available && a.data.accessProblem == null)) && alarm != null
                    && alarm.optBoolean("enabled") && alarm.isNull("schedulingError"))
                message = AlarmConfirmation.message(alarm, now,
                        ZoneId.systemDefault(), Locale.getDefault());
        } catch (RuntimeException ignored) { /* Save succeeded; formatting must not report it as failed. */ }
        a.toast(message == null ? (phone ? "Phone alarm" : "Watch alarm")
                + " saved; next trigger unavailable. Check the alarm list." : message);
    }
}
