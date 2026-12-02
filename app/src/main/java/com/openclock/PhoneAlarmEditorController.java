package com.openclock;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.InputMethodManager;
import android.content.Context;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.NumberPicker;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.text.DateFormatSymbols;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Focused editor UI controller for the phone alarm screen. */
final class PhoneAlarmEditorController {
    private final MainActivity a;
    PhoneAlarmEditorController(MainActivity activity) { a = activity; }

    void newAlarm() {
        Calendar now = Calendar.getInstance();
        a.draft = new JSONObject();
        try {
            a.draft.put("hour", now.get(Calendar.HOUR_OF_DAY)); a.draft.put("minute", now.get(Calendar.MINUTE));
            a.draft.put("date", JSONObject.NULL); a.draft.put("days", new JSONArray()); a.draft.put("timeZone", JSONObject.NULL);
            a.draft.put("label", ""); a.draft.put("enabled", true); a.draft.put("sound", false);
            a.draft.put("vibrate", true); a.draft.put("snoozeEnabled", true);
            a.draft.put("snoozeMinutes", 5); a.draft.put("snoozeCount", 3); a.draft.put("groupId", JSONObject.NULL);
        } catch (Exception ignored) { }
        a.alarmBaseline = a.alarmSnapshot(a.draft);
        showAlarmEditor();
    }

    void editAlarm(JSONObject alarm) {
        try { a.draft = a.cloneObject(alarm); a.alarmBaseline = a.alarmSnapshot(a.draft); showAlarmEditor(); }
        catch (Exception e) { a.failure("Could not open alarm", e); }
    }

    void showAlarmEditor() {
        a.base("alarm");
        a.header(a.draft.has("id") ? "Edit alarm" : "New alarm", true, null);
        a.scrollBody();
        boolean fixed = a.draft.has("targetAt");
        TextView timeHint = a.text(fixed ? "FIXED INSTANT · UTC" : "24-HOUR TIME", 12, a.MUTED);
        timeHint.setGravity(Gravity.CENTER);
        timeHint.setLetterSpacing(0.13f);
        timeHint.setPadding(0, a.dp(8), 0, a.dp(4));
        a.body.addView(timeHint);
        if (fixed) {
            a.hourPicker = null; a.minutePicker = null;
            TextView fixedTime = a.text(a.timeString(a.draft), 20, a.INK);
            fixedTime.setGravity(Gravity.CENTER);
            fixedTime.setPadding(a.dp(8), a.dp(12), a.dp(8), a.dp(12));
            a.body.addView(fixedTime);
        } else {
            LinearLayout clock = a.row();
            clock.setGravity(Gravity.CENTER);
            clock.setPadding(a.dp(14), 0, a.dp(14), a.dp(20));
            a.hourPicker = a.numberPicker(0, 23, a.draft.optInt("hour", 7), true);
            a.minutePicker = a.numberPicker(0, 59, a.draft.optInt("minute"), true);
            a.hourPicker.setOnValueChangedListener((picker, oldValue, newValue) -> picker.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS));
            a.minutePicker.setOnValueChangedListener((picker, oldValue, newValue) -> picker.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS));
            a.hourPicker.setContentDescription("Hour, 24-hour time");
            a.minutePicker.setContentDescription("Minute");
            clock.addView(a.hourPicker, new LinearLayout.LayoutParams(0, a.dp(164), 1));
            TextView colon = a.text(":", 34, a.INK);
            clock.addView(colon, new LinearLayout.LayoutParams(a.dp(24), -2));
            clock.addView(a.minutePicker, new LinearLayout.LayoutParams(0, a.dp(164), 1));
            a.body.addView(clock);
        }

        LinearLayout options = a.card(a.WHITE, 20);
        if (!fixed) {
            LinearLayout zoneRow = a.optionRow("Time zone", "");
            a.timeZoneValue = (TextView) ((LinearLayout) zoneRow.getChildAt(0)).getChildAt(1);
            zoneRow.setOnClickListener(v -> chooseTimeZone());
            options.addView(zoneRow);
            LinearLayout dateRow = a.optionRow("Date", "");
            a.dateValue = (TextView) ((LinearLayout) dateRow.getChildAt(0)).getChildAt(1);
            dateRow.setOnClickListener(v -> chooseDate());
            options.addView(dateRow);
            LinearLayout days = a.row();
            days.setPadding(0, a.dp(8), 0, a.dp(4));
            String[] dayNames = new DateFormatSymbols().getShortWeekdays();
            for (int i = 0; i < 7; i++) {
                final int day = i + 1;
                TextView chip = a.text(dayNames[day].substring(0, 1), 14, a.MUTED);
                chip.setGravity(Gravity.CENTER);
                chip.setMinHeight(a.dp(48));
                chip.setContentDescription(new DateFormatSymbols().getWeekdays()[day]);
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, a.dp(48), 1);
                params.setMargins(a.dp(2), 0, a.dp(2), 0);
                days.addView(chip, params);
                a.dayChips[i] = chip;
                chip.setOnClickListener(v -> toggleDay(day));
            }
            options.addView(days);
            a.repeatNote = a.text("", 12, a.MUTED);
            a.repeatNote.setPadding(0, a.dp(5), 0, a.dp(14));
            options.addView(a.repeatNote); a.divider(options);
        }
        TextView labelTitle = a.text("Label", 14, a.MUTED);
        labelTitle.setPadding(0, a.dp(16), 0, 0);
        options.addView(labelTitle);
        a.labelInput = new EditText(a);
        a.labelInput.setTextColor(a.INK);
        a.labelInput.setTextSize(17);
        a.labelInput.setSingleLine(true);
        a.labelInput.setHint("Alarm name");
        a.labelInput.setHintTextColor(a.OFF);
        a.labelInput.setPadding(0, a.dp(8), 0, a.dp(12));
        a.labelInput.setBackgroundColor(Color.TRANSPARENT);
        a.labelInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(200)});
        a.labelInput.setText(a.draft.optString("label", ""));
        options.addView(a.labelInput, new LinearLayout.LayoutParams(-1, a.dp(52)));
        a.divider(options);
        a.soundSwitch = a.addSwitchOption(options, "Alarm sound", "Standard system alarm tone", a.draft.optBoolean("sound", true));
        a.divider(options);
        a.vibrationSwitch = a.addSwitchOption(options, "Vibration", "Vibrate when the alarm rings", a.draft.optBoolean("vibrate", true));
        LinearLayout vibrationRow = a.optionRow("Vibration pattern", "");
        a.vibrationValue = (TextView) ((LinearLayout) vibrationRow.getChildAt(0)).getChildAt(1);
        vibrationRow.setOnClickListener(v -> chooseVibration());
        options.addView(vibrationRow);
        vibrationRow.setVisibility(a.vibrationSwitch.isChecked() ? View.VISIBLE : View.GONE);
        a.vibrationSwitch.setOnCheckedChangeListener((b, enabled) -> vibrationRow.setVisibility(enabled ? View.VISIBLE : View.GONE));
        a.divider(options);
        a.snoozeSwitch = a.addSwitchOption(options, "Snooze", "Pause the alarm and ring again", a.draft.optBoolean("snoozeEnabled", true));
        LinearLayout intervalRow = a.optionRow("Snooze interval", "");
        a.snoozeValue = (TextView) ((LinearLayout) intervalRow.getChildAt(0)).getChildAt(1);
        intervalRow.setOnClickListener(v -> chooseNumber("Snooze interval (minutes)", 1, 1440, a.draft.optInt("snoozeMinutes", 5), false));
        options.addView(intervalRow);
        LinearLayout countRow = a.optionRow("Snooze limit", "");
        a.countValue = (TextView) ((LinearLayout) countRow.getChildAt(0)).getChildAt(1);
        countRow.setOnClickListener(v -> chooseNumber("Snooze limit", 0, 1000, a.draft.optInt("snoozeCount", 3), true));
        options.addView(countRow);
        a.snoozeSwitch.setOnCheckedChangeListener((b, enabled) -> {
            intervalRow.setVisibility(enabled ? View.VISIBLE : View.GONE);
            countRow.setVisibility(enabled ? View.VISIBLE : View.GONE);
        });
        intervalRow.setVisibility(a.snoozeSwitch.isChecked() ? View.VISIBLE : View.GONE);
        countRow.setVisibility(a.snoozeSwitch.isChecked() ? View.VISIBLE : View.GONE);
        a.divider(options);
        LinearLayout groupRow = a.optionRow("Group", "");
        a.groupValue = (TextView) ((LinearLayout) groupRow.getChildAt(0)).getChildAt(1);
        groupRow.setOnClickListener(v -> chooseGroup());
        options.addView(groupRow);
        a.addBlock(a.body, options, 12);
        TextView policy = a.text(fixed ? "This alarm is tied to one instant, shown in UTC. Changing time zones does not move it. You can edit its settings, but not its date or time."
                : "Choose Device time zone for a floating alarm that follows travel, or a named time zone for an alarm fixed to that region. Date and weekday choices use the selected zone.", 12, a.MUTED);
        policy.setPadding(a.dp(8), a.dp(8), a.dp(8), a.dp(8));
        a.body.addView(policy);
        if (a.draft.has("id")) {
            final long savedId = a.draft.optLong("id", -1);
            a.body.addView(a.button("Advanced details", false, v -> a.list.showAlarmIdentity(savedId)));
            TextView delete = a.button("Delete alarm", false, v -> confirmDeleteAlarm(a.draft));
            delete.setTextColor(a.RED);
            a.body.addView(delete);
        }
        a.bottomActions("Save", v -> saveAlarm());
        refreshEditorValues();
    }

    void captureAlarm() {
        if (a.draft == null || a.labelInput == null) return;
        try {
            if (a.hourPicker != null) {
                // Clearing focus commits typed NumberPicker input before reading its value.
                a.hourPicker.clearFocus(); a.minutePicker.clearFocus();
                a.draft.put("hour", a.hourPicker.getValue()); a.draft.put("minute", a.minutePicker.getValue());
            }
            a.draft.put("label", a.labelInput.getText().toString().trim());
            a.draft.put("sound", a.soundSwitch.isChecked());
            a.draft.put("vibrate", a.vibrationSwitch.isChecked()); a.draft.put("snoozeEnabled", a.snoozeSwitch.isChecked());
        } catch (Exception ignored) { }
    }

    void refreshEditorValues() {
        if (!a.draft.has("targetAt")) {
            a.timeZoneValue.setText(a.draft.isNull("timeZone")?"Device time zone · follows travel":"Fixed · "+a.draft.optString("timeZone"));
            String date = a.draft.optString("date", "");
            if (a.draft.isNull("date") || date.isEmpty()) a.dateValue.setText("Next occurrence");
            else {
                try { a.dateValue.setText(new SimpleDateFormat("EEE, d MMM yyyy", Locale.getDefault()).format(a.isoFormat().parse(date))); }
                catch (Exception e) { a.dateValue.setText(date); }
            }
            JSONArray selected = a.draft.optJSONArray("days");
            for (int i = 0; i < 7; i++) {
                boolean active = a.containsDay(selected, i + 1);
                a.dayChips[i].setTextColor(active ? a.ON_BLUE : a.MUTED);
                a.dayChips[i].setBackground(a.round(active ? a.BLUE : a.BG, 24));
                a.dayChips[i].setSelected(active);
                a.dayChips[i].setContentDescription(new DateFormatSymbols().getWeekdays()[i + 1] + (active ? ", selected" : ", not selected"));
            }
            a.repeatNote.setText(selected != null && selected.length() > 0 ? "Repeats every week · Date cleared" : "One-time alarm · Select days to repeat");
        }
        a.snoozeValue.setText(a.draft.optInt("snoozeMinutes", 5) + " minutes");
        int count = a.draft.optInt("snoozeCount", 3);
        a.countValue.setText(count == 0 ? "Unlimited" : count + (count == 1 ? " time" : " times"));
        a.groupValue.setText(a.groupLabel(a.draft));
        String pattern = a.draft.optString("vibrationPattern", "basic");
        a.vibrationValue.setText("pulse".equals(pattern) ? "Pulse" : "heartbeat".equals(pattern) ? "Heartbeat" : "Basic");
    }

    void chooseVibration() {
        final String[] values = {"basic", "pulse", "heartbeat"};
        final String[] labels = {"Basic", "Pulse", "Heartbeat"};
        String selected = a.draft.optString("vibrationPattern", "basic");
        int checked = "pulse".equals(selected) ? 1 : "heartbeat".equals(selected) ? 2 : 0;
        new AlertDialog.Builder(a).setTitle("Vibration pattern")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    try { a.draft.put("vibrationPattern", values[which]); }
                    catch (Exception e) { a.failure("Could not change vibration", e); }
                    refreshEditorValues();
                    dialog.dismiss();
                }).setNegativeButton("Cancel", null).show();
    }

    void chooseTimeZone() {
        java.util.List<String> ids=new java.util.ArrayList<>(java.time.ZoneId.getAvailableZoneIds());
        java.util.Collections.sort(ids); ids.add(0,"");
        String current=a.draft.isNull("timeZone")?"":a.draft.optString("timeZone",""); int selected=0;
        String[] labels=new String[ids.size()];
        for(int i=0;i<ids.size();i++) {
            labels[i]=ids.get(i).isEmpty()?"Device time zone (follows travel)":ids.get(i);
            if(ids.get(i).equals(current)) selected=i;
        }
        new AlertDialog.Builder(a).setTitle("Alarm time zone").setSingleChoiceItems(labels,selected,(dialog,which)->{
            try { a.draft.put("timeZone",ids.get(which).isEmpty()?JSONObject.NULL:ids.get(which)); }
            catch(Exception e) { a.failure("Could not change time zone",e); }
            refreshEditorValues(); dialog.dismiss();
        }).setNegativeButton("Cancel",null).show();
    }

    void toggleDay(int day) {
        JSONArray previous = a.draft.optJSONArray("days"), next = new JSONArray();
        boolean remove = a.containsDay(previous, day);
        for (int i = 1; i <= 7; i++) if (i == day ? !remove : a.containsDay(previous, i)) next.put(i);
        try {
            a.draft.put("days", next);
            if (next.length() > 0) a.draft.put("date", JSONObject.NULL);
        } catch (Exception ignored) { }
        refreshEditorValues();
    }

    void chooseDate() {
        Calendar initial = Calendar.getInstance(java.util.TimeZone.getTimeZone(AlarmTimes.zone(a.draft)));
        try { if (!a.draft.isNull("date")) initial.setTime(a.isoFormat().parse(a.draft.optString("date"))); }
        catch (Exception ignored) { }
        DatePickerDialog picker = new DatePickerDialog(a, (view, year, month, day) -> {
            Calendar selected = Calendar.getInstance();
            selected.set(year, month, day, 0, 0, 0); selected.set(Calendar.MILLISECOND, 0);
            try { a.draft.put("date", a.isoFormat().format(selected.getTime())); a.draft.put("days", new JSONArray()); }
            catch (Exception ignored) { }
            refreshEditorValues();
        }, initial.get(Calendar.YEAR), initial.get(Calendar.MONTH), initial.get(Calendar.DAY_OF_MONTH));
        Calendar today = Calendar.getInstance(java.util.TimeZone.getTimeZone(AlarmTimes.zone(a.draft)));
        today.set(Calendar.HOUR_OF_DAY, 0); today.set(Calendar.MINUTE, 0); today.set(Calendar.SECOND, 0); today.set(Calendar.MILLISECOND, 0);
        picker.getDatePicker().setMinDate(today.getTimeInMillis());
        picker.setButton(AlertDialog.BUTTON_NEUTRAL, "Clear date", (d, which) -> {
            try { a.draft.put("date", JSONObject.NULL); } catch (Exception ignored) { }
            refreshEditorValues();
        });
        picker.show();
    }

    void chooseNumber(String title, int min, int max, int selected, boolean count) {
        NumberPicker picker = a.numberPicker(min, Math.max(max, selected), selected, false);
        if (count) {
            String[] labels = new String[Math.max(max, selected) + 1];
            for (int i = 0; i < labels.length; i++) labels[i] = i == 0 ? "Unlimited" : String.valueOf(i);
            picker.setDisplayedValues(labels);
        }
        LinearLayout wrap = a.column();
        wrap.setGravity(Gravity.CENTER);
        wrap.setPadding(a.dp(24), a.dp(8), a.dp(24), a.dp(8));
        wrap.addView(picker, new LinearLayout.LayoutParams(a.dp(180), a.dp(180)));
        new AlertDialog.Builder(a).setTitle(title).setView(wrap).setNegativeButton("Cancel", null).setPositiveButton("Set", (d, which) -> {
            picker.clearFocus();
            try { a.draft.put(count ? "snoozeCount" : "snoozeMinutes", picker.getValue()); } catch (Exception ignored) { }
            refreshEditorValues();
        }).show();
    }

    void chooseGroup() {
        JSONArray groups = AlarmStore.groups(a);
        String[] names = new String[groups.length() + 1];
        names[0] = "No group";
        int selected = 0;
        for (int i = 0; i < groups.length(); i++) {
            JSONObject g = groups.optJSONObject(i);
            names[i + 1] = g == null ? "Group" : g.optString("name");
            if (g != null && !a.draft.isNull("groupId") && g.optLong("id") == a.draft.optLong("groupId")) selected = i + 1;
        }
        new AlertDialog.Builder(a).setTitle("Assign to group").setSingleChoiceItems(names, selected, (d, which) -> {
            try { a.draft.put("groupId", which == 0 ? JSONObject.NULL : groups.getJSONObject(which - 1).getLong("id")); }
            catch (Exception e) { a.failure("Could not assign group", e); }
            refreshEditorValues(); d.dismiss();
        }).setNegativeButton("Cancel", null).show();
    }

    void saveAlarm() {
        captureAlarm();
        final JSONObject toSave;
        try {
            toSave = a.cloneObject(a.draft);
            if (a.draft.has("targetAt")) {
                // A fixed alarm's metadata save must not rearm it, reset its snooze or
                // overwrite the enabled state from a stale editor a.draft.
                for (String key : new String[]{"targetAt", "hour", "minute", "date", "days", "enabled"}) toSave.remove(key);
            } else if (toSave.has("id")) toSave.put("enabled", true);
        } catch (Exception e) { a.failure("Could not save alarm", e); return; }
        if (toSave.optBoolean("enabled") && !canEnable(toSave)) return;
        if (toSave.optBoolean("enabled", a.draft.optBoolean("enabled")) && !toSave.optBoolean("sound") && !toSave.optBoolean("vibrate")) {
            new AlertDialog.Builder(a).setTitle("Silent alarm?").setMessage("Sound and vibration are both off. This alarm will only show on screen.")
                    .setNegativeButton("Review", null).setPositiveButton("Save silent alarm", (d, w) -> persistAlarm(toSave)).show();
            return;
        }
        persistAlarm(toSave);
    }

    void persistAlarm(JSONObject toSave) {
        try {
            JSONObject saved = AlarmStore.saveAlarm(a, toSave);
            a.hideKeyboard();
            a.list.showHome();
            if (saved.has("targetAt")) a.toast("Alarm settings saved");
            else if (saved.optBoolean("enabled")) showAlarmConfirmation(saved);
            else a.toast("Alarm saved");
        } catch (Exception e) { a.failure("Could not save alarm", e); }
    }

    boolean hasUpcomingTrigger(JSONObject alarm, long now) {
        return alarm != null && alarm.optBoolean("enabled") && alarm.isNull("schedulingError")
                && alarm.optLong("nextTriggerAt", 0) > now;
    }

    void showAlarmConfirmation(JSONObject alarm) {
        String message = null;
        try {
            long now = System.currentTimeMillis();
            if (AlarmStore.accessProblem(a) == null && hasUpcomingTrigger(alarm, now))
                message = AlarmConfirmation.phoneMessage(alarm, now,
                        java.time.ZoneId.systemDefault(), Locale.getDefault());
        } catch (RuntimeException ignored) { /* Saving already succeeded; don't report it as failed. */ }
        if (message == null) message = "Alarm saved; next trigger unavailable. Check the alarm list.";
        Toast.makeText(a, message, Toast.LENGTH_LONG).show();
    }

    boolean canEnable(JSONObject alarm) {
        if (alarm.has("targetAt")) {
            if (alarm.optLong("targetAt") <= System.currentTimeMillis()) {
                a.notice("This instant has passed", "This one-time alarm cannot move to another time. Create a new alarm if needed.");
                return false;
            }
        } else if (!alarm.isNull("date") && !alarm.optString("date", "").isEmpty()) {
            try {
                long when=AlarmTimes.next(alarm.getInt("hour"),alarm.getInt("minute"),alarm.getString("date"),
                        java.util.Collections.emptySet(),System.currentTimeMillis()-1,AlarmTimes.zone(alarm));
                if (when <= System.currentTimeMillis()) {
                    a.notice("This date has passed", "Choose a future date or clear the date to use the next occurrence.");
                    return false;
                }
            } catch (Exception e) { a.notice("Invalid date", "Choose the alarm date again."); return false; }
        }
        if (!a.exactAllowed()) {
            new AlertDialog.Builder(a).setTitle("Allow precise alarms").setMessage("Android requires Alarms & reminders access to schedule this alarm reliably. Allow it in Settings, then return and save or enable the alarm again. Your draft will stay here.")
                    .setNegativeButton("Not now", null).setPositiveButton("Open settings", (d, w) -> a.openExactSettings()).show();
            return false;
        }
        if (!a.notificationsAllowed()) {
            new AlertDialog.Builder(a).setTitle("Allow alarm notifications").setMessage("Notifications are required to show the ringing alarm and its snooze/dismiss controls. Allow them, then save or enable the alarm again.")
                    .setNegativeButton("Not now", null).setPositiveButton("Allow", (d, w) -> a.requestNotifications()).show();
            return false;
        }
        return true;
    }

    void confirmDeleteAlarm(JSONObject alarm) {
        new AlertDialog.Builder(a).setTitle("Delete alarm?").setMessage(a.timeString(alarm) + " will be removed and cancelled.")
                .setNegativeButton("Cancel", null).setPositiveButton("Delete", (d, w) -> {
                    try { AlarmStore.deleteAlarm(a, alarm.getLong("id")); a.hideKeyboard(); a.list.showHome(); }
                    catch (Exception e) { a.failure("Could not delete alarm", e); }
                }).show();
    }
}
