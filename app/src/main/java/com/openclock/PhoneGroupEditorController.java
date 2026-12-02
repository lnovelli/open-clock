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

/** Focused groups UI controller for the phone alarm screen. */
final class PhoneGroupEditorController {
    private final MainActivity a;
    PhoneGroupEditorController(MainActivity activity) { a = activity; }

    void groupMenu(View anchor, JSONObject group) {
        PopupMenu popup = new PopupMenu(a, anchor);
        popup.getMenu().add("Edit group & alarms").setOnMenuItemClickListener(item -> { showGroupEditor(group.optLong("id")); return true; });
        popup.getMenu().add("Enable all alarms").setOnMenuItemClickListener(item -> { setGroupEnabled(group.optLong("id"), true); return true; });
        popup.getMenu().add("Disable all alarms").setOnMenuItemClickListener(item -> { setGroupEnabled(group.optLong("id"), false); return true; });
        popup.getMenu().add("Delete group").setOnMenuItemClickListener(item -> { deleteGroup(group); return true; });
        popup.show();
    }

    void setGroupEnabled(long groupId, boolean enabled) {
        try {
            JSONArray alarms = AlarmStore.alarms(a);
            ArrayList<JSONObject> changes = new ArrayList<>();
            for (int i = 0; i < alarms.length(); i++) {
                JSONObject alarm = alarms.getJSONObject(i);
                if (alarm.isNull("groupId") || alarm.optLong("groupId") != groupId || alarm.optBoolean("enabled") == enabled) continue;
                JSONObject changed = a.cloneObject(alarm);
                changed.put("enabled", enabled);
                if (enabled && !a.editor.canEnable(changed)) return;
                changes.add(changed);
            }
            ArrayList<JSONObject> saved = new ArrayList<>();
            for (JSONObject changed : changes) saved.add(AlarmStore.saveAlarm(a, changed));
            a.list.showHome();
            if (changes.isEmpty()) a.toast("No alarms to change");
            else if (!enabled) a.toast("Group alarms disabled");
            else if (saved.size() == 1) a.editor.showAlarmConfirmation(saved.get(0));
            else {
                JSONObject earliest = null;
                long now = System.currentTimeMillis();
                for (JSONObject alarm : saved) {
                    if (!a.editor.hasUpcomingTrigger(alarm, now)) { earliest = null; break; }
                    if (earliest == null || alarm.optLong("nextTriggerAt") < earliest.optLong("nextTriggerAt")) earliest = alarm;
                }
                if (earliest == null || AlarmStore.accessProblem(a) != null)
                    a.toast("Alarms enabled; check the list for scheduling problems");
                else {
                    String message = AlarmConfirmation.phoneMessage(earliest, now,
                            java.time.ZoneId.systemDefault(), Locale.getDefault());
                    Toast.makeText(a, "Group enabled. Next: " + message, Toast.LENGTH_LONG).show();
                }
            }
        } catch (Exception e) {
            a.list.showHome();
            a.failure("Some group alarms may not have changed. Review the list", e);
        }
    }

    void showGroupEditor(long id) {
        a.groupEditorId = id;
        a.base("group");
        a.header(id < 0 ? "New group" : "Edit group", true, null);
        a.scrollBody();
        JSONObject existing = null;
        JSONArray groups = AlarmStore.groups(a);
        for (int i = 0; i < groups.length(); i++) if (groups.optJSONObject(i) != null && groups.optJSONObject(i).optLong("id") == id) existing = groups.optJSONObject(i);
        LinearLayout card = a.card(a.WHITE, 22);
        TextView title = a.text("Group name", 14, a.MUTED);
        card.addView(title);
        a.groupName = new EditText(a);
        a.groupName.setTextSize(22); a.groupName.setTextColor(a.INK); a.groupName.setSingleLine();
        a.groupName.setHint("e.g. Workdays"); a.groupName.setHintTextColor(a.OFF);
        a.groupName.setFilters(new InputFilter[]{new InputFilter.LengthFilter(100)});
        if (existing != null) a.groupName.setText(existing.optString("name"));
        card.addView(a.groupName, new LinearLayout.LayoutParams(-1, a.dp(60)));
        a.addBlock(a.body, card, 20);
        TextView heading = a.text("Alarms in this group", 20, a.INK);
        heading.setTypeface(null, Typeface.BOLD);
        a.body.addView(heading);
        TextView detail = a.text("Selected alarms move into this group. Deselect an alarm to keep it without a group.", 13, a.MUTED);
        detail.setPadding(0, a.dp(8), 0, a.dp(16));
        a.body.addView(detail);
        a.memberChecks.clear(); a.memberIds.clear();
        JSONArray alarms = AlarmStore.alarms(a);
        LinearLayout choices = a.card(a.WHITE, 12);
        for (int i = 0; i < alarms.length(); i++) {
            JSONObject alarm = alarms.optJSONObject(i);
            if (alarm == null) continue;
            CheckBox check = new CheckBox(a);
            check.setTextColor(a.INK); check.setTextSize(16); check.setMinHeight(a.dp(68));
            check.setButtonTintList(a.tint());
            String label = alarm.optString("label", "");
            check.setText(a.timeString(alarm) + (label.isEmpty() ? "" : "  ·  " + label) + "\n" + a.groupLabel(alarm));
            check.setChecked(id >= 0 && !alarm.isNull("groupId") && alarm.optLong("groupId") == id);
            choices.addView(check, new LinearLayout.LayoutParams(-1, -2));
            a.memberChecks.add(check); a.memberIds.add(alarm.optLong("id"));
        }
        if (alarms.length() == 0) {
            TextView empty = a.text("Create your first alarm, then assign it here.", 14, a.MUTED);
            empty.setPadding(a.dp(8), a.dp(16), a.dp(8), a.dp(16)); choices.addView(empty);
        }
        a.addBlock(a.body, choices, 16);
        if (existing != null) {
            JSONObject target = existing;
            TextView delete = a.button("Delete group", false, v -> deleteGroup(target));
            delete.setTextColor(a.RED);
            a.body.addView(delete);
        }
        a.groupBaseline = a.groupSnapshot();
        a.bottomActions("Save group", v -> saveGroup());
    }

    void saveGroup() {
        String name = a.groupName.getText().toString().trim();
        if (name.isEmpty()) { a.groupName.setError("Enter a group name"); a.groupName.requestFocus(); return; }
        try {
            JSONObject group = new JSONObject();
            if (a.groupEditorId >= 0) group.put("id", a.groupEditorId);
            group.put("name", name);
            JSONObject saved = AlarmStore.saveGroup(a, group);
            // Retain the returned ID even if a subsequent membership update fails.
            a.groupEditorId = saved.getLong("id");
            JSONArray alarms = AlarmStore.alarms(a);
            Set<Long> selected = new HashSet<>();
            for (int i = 0; i < a.memberChecks.size(); i++) if (a.memberChecks.get(i).isChecked()) selected.add(a.memberIds.get(i));
            for (int i = 0; i < alarms.length(); i++) {
                JSONObject alarm = alarms.optJSONObject(i);
                if (alarm == null) continue;
                boolean wasMember = !alarm.isNull("groupId") && alarm.optLong("groupId") == a.groupEditorId;
                boolean shouldBeMember = selected.contains(alarm.optLong("id"));
                if (wasMember == shouldBeMember) continue;
                JSONObject updated = a.cloneObject(alarm);
                updated.put("groupId", shouldBeMember ? a.groupEditorId : JSONObject.NULL);
                AlarmStore.saveAlarm(a, updated);
            }
            a.hideKeyboard(); a.list.showHome(); a.toast("Group saved");
        } catch (Exception e) {
            a.failure("Group changes could not be completed. Some changes may already be saved; review and retry", e);
        }
    }

    void deleteGroup(JSONObject group) {
        new AlertDialog.Builder(a).setTitle("Delete “" + group.optString("name") + "”?").setMessage("The group will be removed. Its alarms will stay, without a group.")
                .setNegativeButton("Cancel", null).setPositiveButton("Delete group", (d, w) -> {
                    try { AlarmStore.deleteGroup(a, group.getLong("id")); a.hideKeyboard(); a.list.showHome(); }
                    catch (Exception e) { a.failure("Could not delete group", e); }
                }).show();
    }
}
