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

/** Focused list UI controller for the phone alarm screen. */
final class PhoneAlarmListController {
    private final MainActivity a;
    PhoneAlarmListController(MainActivity activity) { a = activity; }

    void showHome() {
        a.base("home");
        a.header("Alarm", false, v -> a.editor.newAlarm());
        a.scrollBody();
        ScrollView target = a.scroller;
        a.homeRestoreTarget = target;
        target.setOnScrollChangeListener((View v, int x, int y, int oldX, int oldY) -> {
            if (a.scroller == target && a.homeRestoreTarget != target && "home".equals(a.screen)) a.homeScrollY = y;
        });
        if (AlarmStore.incompatibleStorageExists(a) || AccessPolicy.incompatibleStorageExists(a)) {
            LinearLayout note = a.card(a.SOFT, 20);
            TextView title = a.text("Previous Open Clock data is incompatible", 16, a.BLUE);
            title.setTypeface(null, Typeface.BOLD);
            note.addView(title);
            TextView detail = a.text("This release started a clean schema 3 store. Previous alarm files and app-access approvals were left untouched and are not loaded. Recreate alarms and review Apps & access.", 13, a.MUTED);
            detail.setPadding(0, a.dp(5), 0, 0);
            note.addView(detail);
            a.addBlock(a.body, note, 16);
        }
        if (!a.exactAllowed() || !a.notificationsAllowed() || !a.fullScreenAllowed()) {
            LinearLayout note = a.card(a.SOFT, 20);
            TextView title = a.text(!a.exactAllowed() ? "Allow precise alarms" : !a.notificationsAllowed() ? "Allow alarm notifications" : "Show alarms on the lock screen", 16, a.BLUE);
            title.setTypeface(null, Typeface.BOLD);
            note.addView(title);
            TextView detail = a.text("Review permissions so your alarms can ring and appear reliably.  ›", 13, a.MUTED);
            detail.setPadding(0, a.dp(5), 0, 0);
            note.addView(detail);
            note.setOnClickListener(v -> a.showPermissions());
            a.addBlock(a.body, note, 16);
        }
        String storageProblem = AlarmStore.storageProblem(a);
        if (storageProblem != null) {
            LinearLayout note = a.card(a.SOFT, 20);
            TextView title = a.text("Alarm storage unavailable", 16, a.BLUE);
            title.setTypeface(null, Typeface.BOLD);
            note.addView(title);
            TextView detail = a.text(storageProblem, 13, a.MUTED);
            detail.setPadding(0, a.dp(5), 0, 0);
            note.addView(detail);
            a.addBlock(a.body, note, 16);
            a.header("Alarm", false, null);
            return;
        }
        JSONArray alarms = AlarmStore.alarms(a), groups = AlarmStore.groups(a);
        java.util.List<JSONObject> orderedAlarms = AlarmListOrder.byTime(alarms);
        TextView overview = a.text(alarms.length() == 0 ? "A little peace of mind." : a.enabledCount(alarms) + " enabled · " + alarms.length() + " total", 14, a.MUTED);
        overview.setPadding(a.dp(4), a.dp(2), 0, a.dp(18));
        a.body.addView(overview);
        for (int i = 0; i < groups.length(); i++) {
            JSONObject group = groups.optJSONObject(i);
            if (group == null) continue;
            long id = group.optLong("id");
            ArrayList<JSONObject> members = new ArrayList<>();
            for (JSONObject a : orderedAlarms) {
                if (a != null && !a.isNull("groupId") && a.optLong("groupId") == id) members.add(a);
            }
            LinearLayout container = a.card(a.GROUP, 18);
            LinearLayout heading = a.row();
            LinearLayout names = a.column();
            TextView name = a.text(group.optString("name", "Group"), 20, a.INK);
            name.setTypeface(null, Typeface.BOLD);
            names.addView(name);
            int groupEnabled = 0;
            for (JSONObject member : members) if (member.optBoolean("enabled")) groupEnabled++;
            TextView count = a.text(groupEnabled + " on · " + (members.size() - groupEnabled) + " off", 13, a.MUTED);
            count.setPadding(0, a.dp(4), 0, 0);
            names.addView(count);
            heading.addView(names, new LinearLayout.LayoutParams(0, -2, 1));
            boolean isCollapsed = a.collapsed.contains(id);
            ImageView fold = new ImageView(a);
            fold.setImageResource(R.drawable.ic_group_chevron);
            if (a.night) fold.setImageTintList(ColorStateList.valueOf(a.MUTED));
            fold.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            fold.setPadding(a.dp(12), a.dp(12), a.dp(12), a.dp(12));
            fold.setRotation(isCollapsed ? 0f : 180f);
            fold.setContentDescription((isCollapsed ? "Expand " : "Collapse ") + group.optString("name"));
            fold.setBackground(new RippleDrawable(ColorStateList.valueOf(a.RIPPLE), null, a.round(a.WHITE, 24)));
            fold.setOnClickListener(v -> {
                if (!a.collapsed.remove(id)) a.collapsed.add(id);
                showHome();
            });
            heading.addView(fold, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
            heading.addView(a.icon("⋮", "Edit " + group.optString("name"), v -> a.groupsController.groupMenu(v, group)), new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
            container.addView(heading);
            names.setOnClickListener(v -> { if (!a.collapsed.remove(id)) a.collapsed.add(id); showHome(); });
            if (!a.collapsed.contains(id)) {
                for (JSONObject alarm : members) a.addBlock(container, alarmCard(alarm), 0, 8);
                if (members.isEmpty()) {
                    TextView empty = a.text("No alarms yet · Add or assign an alarm", 14, a.MUTED);
                    empty.setPadding(0, a.dp(18), 0, a.dp(6));
                    empty.setOnClickListener(v -> a.groupsController.showGroupEditor(id));
                    container.addView(empty);
                }
            }
            a.addBlock(a.body, container, 16);
        }
        Set<Long> groupIds = new HashSet<>();
        for (int i = 0; i < groups.length(); i++) if (groups.optJSONObject(i) != null) groupIds.add(groups.optJSONObject(i).optLong("id"));
        boolean ungroupedHeading = false;
        for (JSONObject alarm : orderedAlarms) {
            if (!alarm.isNull("groupId") && groupIds.contains(alarm.optLong("groupId"))) continue;
            if (groups.length() > 0 && !ungroupedHeading) {
                TextView heading = a.text("Other alarms", 15, a.MUTED);
                heading.setPadding(a.dp(4), a.dp(6), 0, a.dp(14));
                a.body.addView(heading);
                ungroupedHeading = true;
            }
            a.addBlock(a.body, alarmCard(alarm), 8);
        }
        if (alarms.length() == 0 && groups.length() == 0) {
            LinearLayout empty = a.card(a.WHITE, 28);
            TextView mark = a.text("◷", 62, a.BLUE);
            mark.setGravity(Gravity.CENTER);
            empty.addView(mark);
            TextView title = a.text("Your next fresh start", 23, a.INK);
            title.setGravity(Gravity.CENTER);
            title.setTypeface(null, Typeface.BOLD);
            empty.addView(title);
            TextView sub = a.text("Create an alarm, choose your days,\nand leave the rest to your clock.", 15, a.MUTED);
            sub.setGravity(Gravity.CENTER);
            sub.setPadding(0, a.dp(12), 0, a.dp(24));
            empty.addView(sub);
            empty.addView(a.button("Add alarm", true, v -> a.editor.newAlarm()));
            a.body.addView(empty);
        }
        TextView addGroup = a.text("+  Create group", 15, a.BLUE);
        addGroup.setGravity(Gravity.CENTER);
        addGroup.setMinHeight(a.dp(56));
        addGroup.setOnClickListener(v -> a.groupsController.showGroupEditor(-1));
        a.body.addView(addGroup);
        // Restore only after measurement, so ScrollView clamps against the new content,
        // not an unlaid-out (zero-height) child. Ignore callbacks from superseded views.
        target.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                if (target.getViewTreeObserver().isAlive()) target.getViewTreeObserver().removeOnPreDrawListener(this);
                if (a.scroller == target && a.homeRestoreTarget == target && "home".equals(a.screen)) {
                    target.scrollTo(0, a.homeScrollY);
                    a.homeRestoreTarget = null;
                    a.homeScrollY = target.getScrollY();
                }
                return true;
            }
        });
    }

    void rememberHomeScroll() {
        // A refresh can arrive before the previous restoration is laid out; in that
        // case retain the requested position rather than capturing its temporary zero.
        if ("home".equals(a.screen) && a.scroller != null && a.scroller != a.homeRestoreTarget) {
            a.homeScrollY = a.scroller.getScrollY();
        }
    }

    View alarmCard(JSONObject alarm) {
        boolean enabled = alarm.optBoolean("enabled", true);
        SwipeAlarmCard card = new SwipeAlarmCard(alarm);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(a.round(a.WHITE, 26));
        card.setPadding(a.dp(16), a.dp(10), a.dp(16), a.dp(10));
        LinearLayout top = a.row();
        LinearLayout info = a.column();
        String displayTime = a.timeString(alarm);
        String label = alarm.optString("label", "").trim();
        TextView name = null;
        if (!label.isEmpty()) {
            name = a.text(label, 16, enabled ? a.INK : a.OFF);
            name.setTypeface(null, Typeface.BOLD);
            name.setPadding(a.dp(2), 0, a.dp(8), a.dp(2));
            name.setMaxLines(1);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            info.addView(name);
        }
        TextView time = a.text(displayTime, 34, enabled ? a.INK : a.OFF);
        time.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        time.setFontFeatureSettings("tnum");
        time.setMaxLines(1);
        time.setAutoSizeTextTypeUniformWithConfiguration(24, 34, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        LinearLayout timeLine = a.row();
        timeLine.setGravity(Gravity.CENTER_VERTICAL);
        timeLine.addView(time, new LinearLayout.LayoutParams(-2, -2, 1));
        AlarmOutputIcons.addTo(timeLine, alarm, enabled ? a.MUTED : a.OFF, 18);
        info.addView(timeLine, new LinearLayout.LayoutParams(-2, -2));
        String description = a.scheduleText(alarm);
        TextView schedule = a.text(description, 13, enabled ? a.MUTED : a.OFF);
        schedule.setPadding(a.dp(2), a.dp(3), a.dp(8), 0);
        schedule.setMaxLines(2);
        schedule.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(schedule);
        String zone = alarm.isNull("timeZone") ? "" : alarm.optString("timeZone", "").trim();
        TextView timeZone = null;
        if (!zone.isEmpty()) {
            timeZone = a.text("🌐 " + zone, 12, enabled ? a.MUTED : a.OFF);
            timeZone.setPadding(a.dp(2), a.dp(3), a.dp(8), 0);
            timeZone.setContentDescription("Time zone " + zone);
            info.addView(timeZone);
        }
        // The store owns a pending occurrence; don't hide it merely because its
        // deadline has passed while delivery is queued or the device is busy.
        long snoozedUntil = alarm.optLong("snoozedUntil", 0);
        String snoozeDescription = "";
        if (snoozedUntil > 0) {
            snoozeDescription = "Snoozed until " + new SimpleDateFormat("HH:mm · EEE, d MMM yyyy", Locale.getDefault()).format(new java.util.Date(snoozedUntil));
            TextView snooze = a.text(snoozeDescription, 14, a.BLUE);
            snooze.setTypeface(null, Typeface.BOLD);
            snooze.setPadding(a.dp(9), a.dp(5), a.dp(9), a.dp(5));
            snooze.setBackground(a.round(a.SOFT, 12));
            LinearLayout.LayoutParams badge = new LinearLayout.LayoutParams(-2, -2);
            badge.topMargin = a.dp(8);
            info.addView(snooze, badge);
        }
        if (!alarm.isNull("schedulingError") && !alarm.optString("schedulingError", "").isEmpty()) {
            TextView error = a.text(alarm.optString("schedulingError"), 12, a.RED);
            error.setPadding(a.dp(2), a.dp(8), a.dp(8), 0);
            info.addView(error);
        }
        info.setContentDescription("Edit alarm " + time.getText() + AlarmOutputIcons.description(alarm)
                + (label.isEmpty() ? "" : ", " + label) + ", " + schedule.getText()
                + (timeZone == null ? "" : ", time zone " + zone)
                + (snoozeDescription.isEmpty() ? "" : ", " + snoozeDescription));
        info.setOnClickListener(v -> a.editor.editAlarm(alarm));
        info.setOnLongClickListener(v -> { alarmMenu(alarm); return true; });
        addAlarmDeleteAccessibilityAction(info, alarm);
        top.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        Switch toggle = a.makeSwitch(enabled);
        toggle.setContentDescription("Enable alarm " + time.getText());
        final boolean[] resetting = {false};
        toggle.setOnCheckedChangeListener((view, checked) -> {
            if (resetting[0]) return;
            try {
                JSONObject changed = a.cloneObject(alarm);
                changed.put("enabled", checked);
                if (checked && !a.editor.canEnable(changed)) {
                    resetting[0] = true;
                    view.setChecked(false);
                    resetting[0] = false;
                    return;
                }
                JSONObject saved = AlarmStore.saveAlarm(a, changed);
                showHome();
                if (checked) a.editor.showAlarmConfirmation(saved);
            } catch (Exception e) {
                view.setOnCheckedChangeListener(null);
                view.setChecked(enabled);
                a.failure("Could not change alarm", e);
                showHome();
            }
        });
        top.addView(toggle, new LinearLayout.LayoutParams(a.dp(58), a.dp(52)));
        FrameLayout swipeLayer = new FrameLayout(a);
        TextView swipeHint = a.text("Delete", 12, a.RED);
        swipeHint.setTypeface(null, Typeface.BOLD);
        swipeHint.setPadding(a.dp(3), 0, a.dp(3), 0);
        swipeHint.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        swipeHint.setVisibility(View.INVISIBLE);
        swipeLayer.addView(swipeHint, new FrameLayout.LayoutParams(-1, -1));
        top.setBackground(a.round(a.WHITE, 12));
        swipeLayer.addView(top, new FrameLayout.LayoutParams(-1, -2));
        card.addView(swipeLayer);
        card.setSwipeViews(top, toggle, swipeHint);
        card.setOnClickListener(v -> a.editor.editAlarm(alarm));
        card.setOnLongClickListener(v -> { alarmMenu(alarm); return true; });
        addAlarmDeleteAccessibilityAction(card, alarm);
        return card;
    }

    void addAlarmDeleteAccessibilityAction(View view, JSONObject alarm) {
        view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                        AccessibilityNodeInfo.ACTION_DISMISS, "Delete alarm"));
            }
            @Override public boolean performAccessibilityAction(View host, int action, Bundle args) {
                if (action == AccessibilityNodeInfo.ACTION_DISMISS) {
                    a.editor.confirmDeleteAlarm(alarm);
                    return true;
                }
                return super.performAccessibilityAction(host, action, args);
            }
        });
    }

    // Observe the entire a.row, including its clickable info child, without consuming
    // taps, long presses, switch gestures or vertical ScrollView drags.
    final class SwipeAlarmCard extends LinearLayout {
        final JSONObject alarm;
        final int slop = ViewConfiguration.get(a).getScaledTouchSlop();
        View content, toggle;
        TextView hint;
        float startX, startY;
        long downTime;
        boolean tracking, dragging;

        SwipeAlarmCard(JSONObject alarm) { super(a); this.alarm = alarm; }
        void setSwipeViews(View content, View toggle, TextView hint) {
            this.content = content; this.toggle = toggle; this.hint = hint;
        }

        @Override public boolean dispatchTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                resetSwipe();
                Rect switchBounds = new Rect();
                toggle.getDrawingRect(switchBounds);
                offsetDescendantRectToMyCoords(toggle, switchBounds);
                tracking = !switchBounds.contains((int) event.getX(), (int) event.getY());
                startX = event.getX(); startY = event.getY(); downTime = event.getEventTime();
            } else if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP) {
                tracking = false;
                if (dragging) { resetSwipeAppearance(); return true; }
            } else if (action == MotionEvent.ACTION_MOVE && tracking && event.getPointerCount() == 1) {
                float dx = event.getX() - startX, dy = event.getY() - startY;
                if (!dragging) {
                    // Once vertical movement or a hold wins, do not later reinterpret it as a swipe.
                    if (Math.abs(dy) > slop && Math.abs(dy) >= Math.abs(dx)) tracking = false;
                    else if (event.getEventTime() - downTime >= ViewConfiguration.getLongPressTimeout()) tracking = false;
                    else if (Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                        dragging = true;
                        getParent().requestDisallowInterceptTouchEvent(true);
                        // Cancel the original child/card press so release cannot edit or toggle.
                        MotionEvent cancel = MotionEvent.obtain(event);
                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                        super.dispatchTouchEvent(cancel);
                        cancel.recycle();
                        setBackground(a.round(a.SOFT, 26));
                    }
                }
                if (dragging) {
                    hint.setGravity(Gravity.CENTER_VERTICAL | (dx >= 0 ? Gravity.LEFT : Gravity.RIGHT));
                    hint.setVisibility(View.VISIBLE);
                    content.setTranslationX(Math.max(-a.dp(48), Math.min(a.dp(48), dx)));
                    return true;
                }
            }
            if (dragging) {
                if (action == MotionEvent.ACTION_UP) {
                    float dx = event.getX() - startX, dy = event.getY() - startY;
                    boolean completed = tracking && event.getPointerCount() == 1
                            && Math.abs(dx) >= Math.max(a.dp(96), getWidth() * 0.25f)
                            && Math.abs(dx) > Math.abs(dy) * 1.5f;
                    resetSwipe();
                    if (completed && isAttachedToWindow() && "home".equals(a.screen)) a.editor.confirmDeleteAlarm(alarm);
                } else if (action == MotionEvent.ACTION_CANCEL) resetSwipe();
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) tracking = false;
            return super.dispatchTouchEvent(event);
        }

        void resetSwipeAppearance() {
            if (content != null) content.setTranslationX(0);
            if (hint != null) hint.setVisibility(View.INVISIBLE);
            setBackground(a.round(a.WHITE, 26));
        }
        void resetSwipe() {
            if (dragging) {
                resetSwipeAppearance();
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
            }
            tracking = false; dragging = false;
        }
        @Override protected void onDetachedFromWindow() { resetSwipe(); super.onDetachedFromWindow(); }
    }

    void alarmMenu(JSONObject alarm) {
        new AlertDialog.Builder(a).setTitle("Alarm " + a.timeString(alarm)).setItems(new String[]{"Edit alarm", "Advanced details", "Delete alarm"}, (d, which) -> {
            if (which == 0) a.editor.editAlarm(alarm);
            else if (which == 1) showAlarmIdentity(alarm.optLong("id", -1));
            else a.editor.confirmDeleteAlarm(alarm);
        }).show();
    }

    void showAlarmIdentity(long id) {
        try {
            JSONObject details = AlarmStore.identityDetails(a, id);
            String uuid = details.getString("uuid");
            JSONObject origin = details.optJSONObject("origin");
            String originText = origin == null ? "Unbound" : origin.getString("source") + "\nReference: " + origin.getString("reference");
            TextView value = a.text("UUID: " + uuid + "\n\nNumeric ID: " + details.getLong("id")
                    + "\nRevision: " + details.getLong("revision") + "\nOrigin: " + originText, 14, a.INK);
            value.setTextIsSelectable(true);
            value.setPadding(a.dp(24), a.dp(12), a.dp(24), a.dp(12));
            new AlertDialog.Builder(a).setTitle("Advanced alarm details").setView(value)
                    .setNegativeButton("Close", null).setPositiveButton("Copy UUID", (dialog, which) -> {
                        try {
                            android.content.ClipboardManager clipboard = a.getSystemService(android.content.ClipboardManager.class);
                            if (clipboard == null) { a.toast("Clipboard unavailable"); return; }
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Alarm UUID", uuid));
                            a.toast("Alarm UUID copied");
                        } catch (RuntimeException e) { a.failure("Could not copy alarm UUID", e); }
                    }).show();
        } catch (Exception e) { a.failure("Could not read alarm details", e); }
    }
}
