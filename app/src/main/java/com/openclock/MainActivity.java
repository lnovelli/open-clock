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

/** Alarm-only interface. Persistence and scheduling are exclusively owned by AlarmStore. */
public class MainActivity extends Activity {
    final PhoneAlarmListController list = new PhoneAlarmListController(this);
    final PhoneAlarmEditorController editor = new PhoneAlarmEditorController(this);
    final PhoneGroupEditorController groupsController = new PhoneGroupEditorController(this);
    // Resolved once per activity: Android recreates it when the system night mode changes.
    int BG, WHITE, INK, MUTED, BLUE, SOFT, OFF, RED, ON_BLUE;
    int GROUP, SUCCESS, TRACK_ON, TRACK_OFF, RIPPLE, RIPPLE_SUBTLE, RIPPLE_ON_BLUE;
    boolean night;
    LinearLayout root, body;
    ScrollView scroller;
    String screen = "home";
    int homeScrollY;
    ScrollView homeRestoreTarget;
    JSONObject draft;
    String alarmBaseline;
    private static final String VIEW_ALARM_ACTION = "com.openclock.action.VIEW_ALARM";
    long pendingAlarmLink = -1;
    AlertDialog alarmLinkPrompt;
    NumberPicker hourPicker, minutePicker;
    EditText labelInput;
    Switch soundSwitch, vibrationSwitch, snoozeSwitch;
    TextView dateValue, timeZoneValue, repeatNote, groupValue, snoozeValue, countValue, vibrationValue;
    final TextView[] dayChips = new TextView[7];
    final Set<Long> collapsed = new HashSet<>();
    long groupEditorId = -1;
    EditText groupName;
    String groupBaseline;
    final ArrayList<CheckBox> memberChecks = new ArrayList<>();
    final ArrayList<Long> memberIds = new ArrayList<>();
    String lastPermissionState;
    static java.lang.ref.WeakReference<MainActivity> visibleHome = new java.lang.ref.WeakReference<>(null);
    static final java.util.concurrent.atomic.AtomicBoolean homeRefreshPending = new java.util.concurrent.atomic.AtomicBoolean();

    @Override protected void onStart() {
        super.onStart(); visibleHome = new java.lang.ref.WeakReference<>(this);
    }
    @Override protected void onStop() {
        if (visibleHome.get() == this) visibleHome.clear();
        super.onStop();
    }
    // In-process only: external apps cannot inject a UI invalidation broadcast.
    static void wearChanged() {
        if (!homeRefreshPending.compareAndSet(false, true)) return;
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            homeRefreshPending.set(false);
            MainActivity a = visibleHome.get();
            if (a == null || a.isFinishing() || !"home".equals(a.screen)) return;
            a.list.showHome();
        });
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        pendingAlarmLink = state == null ? alarmLinkId(getIntent()) : state.getLong("pendingAlarmLink", -1);
        initColors();
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        View decor = getWindow().getDecorView();
        int lightBars = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | (Build.VERSION.SDK_INT >= 26 ? View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
        int visibility = decor.getSystemUiVisibility();
        decor.setSystemUiVisibility(night ? visibility & ~lightBars : visibility | lightBars);
        if (state != null) {
            homeScrollY = state.getInt("homeScrollY", 0);
            long[] closed = state.getLongArray("collapsed");
            if (closed != null) for (long id : closed) collapsed.add(id);
            String previous = state.getString("screen", "home");
            try {
                if ("alarm".equals(previous)) {
                    draft = new JSONObject(state.getString("draft", "{}"));
                    alarmBaseline = state.getString("alarmBaseline", alarmSnapshot(draft));
                    editor.showAlarmEditor();
                    return;
                }
                if ("group".equals(previous)) {
                    groupsController.showGroupEditor(state.getLong("groupId", -1));
                    groupName.setText(state.getString("groupName", ""));
                    long[] members = state.getLongArray("members");
                    Set<Long> checked = new HashSet<>();
                    if (members != null) for (long id : members) checked.add(id);
                    for (int i = 0; i < memberChecks.size(); i++) memberChecks.get(i).setChecked(checked.contains(memberIds.get(i)));
                    groupBaseline = state.getString("groupBaseline", groupBaseline);
                    return;
                }
                if ("permissions".equals(previous)) { showPermissions(); return; }
            } catch (Exception e) { /* Fall back to the list if saved editor state is invalid. */ }
        }
        list.showHome();
    }

    void initColors() {
        night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        BG = night ? 0xff121722 : 0xfff0f3f9;
        WHITE = night ? 0xff1e2635 : 0xffffffff; // Card surface, not text on a primary button.
        INK = night ? 0xffe9edf7 : 0xff202635;
        MUTED = night ? 0xffb5c0d4 : 0xff737d90;
        BLUE = night ? 0xffaabeff : 0xff365ee9;
        SOFT = night ? 0xff283451 : 0xffe6ecff;
        OFF = night ? 0xff9eaac0 : 0xffa4acba;
        RED = night ? 0xffff9aaa : 0xffba354a;
        ON_BLUE = night ? 0xff172348 : 0xffffffff;
        GROUP = night ? 0xff293244 : 0xffe8edf7;
        SUCCESS = night ? 0xff85d5ac : 0xff27765a;
        TRACK_ON = night ? 0xff667bb5 : 0xffaabcf9;
        TRACK_OFF = night ? 0xff4b566b : 0xffdae0eb;
        RIPPLE = night ? 0x33a8bcff : 0x22365ee9;
        RIPPLE_SUBTLE = night ? 0x20a8bcff : 0x15365ee9;
        RIPPLE_ON_BLUE = night ? 0x33172348 : 0x33ffffff;
    }

    @Override protected void onResume() {
        super.onResume();
        String permissionState = exactAllowed() + ":" + notificationsAllowed() + ":" + fullScreenAllowed();
        if (!permissionState.equals(lastPermissionState)) {
            // Reconcile restored/revoked access, including expired dated alarms, without
            // rebuilding an unsaved editor or silently enabling disabled alarms.
            AlarmStore.rescheduleAll(this);
            lastPermissionState = permissionState;
        }
        // Never discard an editor when returning from a system permission page.
        if ("home".equals(screen)) list.showHome();
        else if ("permissions".equals(screen)) showPermissions();
        openPendingAlarmLink();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        long id = alarmLinkId(intent);
        if (id <= 0) return;
        if (alarmLinkPrompt != null) { alarmLinkPrompt.dismiss(); alarmLinkPrompt = null; }
        pendingAlarmLink = id;
        openPendingAlarmLink();
    }

    // Explicit, read-only navigation only. Alarm mutation still requires the regular editor.
    static long alarmLinkId(Intent intent) {
        if (intent == null || !VIEW_ALARM_ACTION.equals(intent.getAction())) return -1;
        Uri uri = intent.getData();
        if (uri == null) return -1;
        String raw = uri.toString();
        String prefix = "openclock://alarm/";
        if (!raw.startsWith(prefix)) return -1;
        String number = raw.substring(prefix.length());
        if (!number.matches("[1-9][0-9]{0,18}")) return -1;
        try { return Long.parseLong(number); } catch (NumberFormatException ignored) { return -1; }
    }

    void openPendingAlarmLink() {
        if (pendingAlarmLink <= 0 || alarmLinkPrompt != null || isFinishing() || isDestroyed()) return;
        boolean dirty = false;
        if ("alarm".equals(screen) && draft != null) {
            editor.captureAlarm();
            dirty = alarmBaseline == null || !alarmBaseline.equals(alarmSnapshot(draft));
        } else if ("group".equals(screen)) {
            dirty = groupBaseline == null || !groupBaseline.equals(groupSnapshot());
        }
        if (!dirty) { openLinkedAlarm(); return; }
        AlertDialog prompt = new AlertDialog.Builder(this).setTitle("Open requested alarm?")
                .setMessage("This screen has unsaved changes. Discard them to open the requested alarm?")
                .setNegativeButton("Keep editing", (dialog, which) -> pendingAlarmLink = -1)
                .setPositiveButton("Discard and open", (dialog, which) -> openLinkedAlarm())
                .setOnCancelListener(dialog -> pendingAlarmLink = -1).create();
        prompt.setOnDismissListener(dialog -> { if (alarmLinkPrompt == prompt) alarmLinkPrompt = null; });
        alarmLinkPrompt = prompt;
        prompt.show();
    }

    void openLinkedAlarm() {
        long id = pendingAlarmLink;
        pendingAlarmLink = -1;
        try {
            JSONArray alarms = AlarmStore.alarms(this);
            for (int i = 0; i < alarms.length(); i++) {
                JSONObject alarm = alarms.optJSONObject(i);
                if (alarm != null && alarm.optLong("id", -1) == id) { hideKeyboard(); editor.editAlarm(alarm); return; }
            }
            toast("Alarm is no longer available");
        } catch (RuntimeException e) { toast("Could not load the requested alarm"); }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putLong("pendingAlarmLink", pendingAlarmLink);
        list.rememberHomeScroll();
        state.putInt("homeScrollY", homeScrollY);
        state.putString("screen", screen);
        long[] closed = new long[collapsed.size()];
        int p = 0;
        for (Long id : collapsed) closed[p++] = id;
        state.putLongArray("collapsed", closed);
        if ("alarm".equals(screen) && draft != null) {
            editor.captureAlarm();
            state.putString("draft", draft.toString());
            state.putString("alarmBaseline", alarmBaseline);
        } else if ("group".equals(screen)) {
            state.putLong("groupId", groupEditorId);
            state.putString("groupName", groupName.getText().toString());
            state.putString("groupBaseline", groupBaseline);
            ArrayList<Long> checked = new ArrayList<>();
            for (int i = 0; i < memberChecks.size(); i++) if (memberChecks.get(i).isChecked()) checked.add(memberIds.get(i));
            long[] ids = new long[checked.size()];
            for (int i = 0; i < ids.length; i++) ids[i] = checked.get(i);
            state.putLongArray("members", ids);
        }
    }

    void base(String mode) {
        list.rememberHomeScroll();
        screen = mode;
        root = column();
        root.setBackgroundColor(BG);
        root.setFitsSystemWindows(false);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top, bottom, left, right;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
                top = bars.top; bottom = Math.max(bars.bottom, ime.bottom); left = bars.left; right = bars.right;
            } else {
                top = insets.getSystemWindowInsetTop(); bottom = insets.getSystemWindowInsetBottom();
                left = insets.getSystemWindowInsetLeft(); right = insets.getSystemWindowInsetRight();
            }
            v.setPadding(left, top, right, bottom);
            return insets;
        });
        setContentView(root);
        root.requestApplyInsets();
    }

    void scrollBody() {
        scroller = new ScrollView(this);
        scroller.setFillViewport(true);
        scroller.setClipToPadding(false);
        scroller.setVerticalScrollBarEnabled(false);
        body = column();
        body.setPadding(dp(20), dp(8), dp(20), dp(28));
        scroller.addView(body, new ScrollView.LayoutParams(-1, -2));
        root.addView(scroller, new LinearLayout.LayoutParams(-1, 0, 1));
    }

    void header(String title, boolean back, View.OnClickListener add) {
        LinearLayout row = row();
        row.setPadding(dp(back ? 8 : 24), dp(14), dp(12), dp(10));
        if (back) row.addView(icon("‹", "Back", v -> leaveEditor()), new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView heading = text(title, back ? 25 : 39, INK);
        heading.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        row.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        if (add != null) row.addView(icon("+", "Create alarm", add), new LinearLayout.LayoutParams(dp(48), dp(48)));
        if (!back) {
            TextView menu = icon("⋮", "More options", null);
            menu.setOnClickListener(v -> {
                PopupMenu popup = new PopupMenu(this, menu);
                popup.getMenu().add("Create group").setOnMenuItemClickListener(item -> { groupsController.showGroupEditor(-1); return true; });
                popup.getMenu().add("Alarm permissions").setOnMenuItemClickListener(item -> { showPermissions(); return true; });
                popup.getMenu().add("Apps & access").setOnMenuItemClickListener(item -> { startActivity(new Intent(this, AccessActivity.class)); return true; });
                popup.getMenu().add("Check for updates").setOnMenuItemClickListener(item -> { UpdateChecker.show(this, "phone"); return true; });
                popup.show();
            });
            row.addView(menu, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }
        root.addView(row);
    }




    void showPermissions() {
        base("permissions");
        header("Alarm permissions", true, null);
        scrollBody();
        TextView intro = text("Keep your alarms ready", 25, INK);
        intro.setTypeface(null, Typeface.BOLD); body.addView(intro);
        TextView explanation = text("Android controls when alarms can ring and how they appear. Return here after changing a permission to see its current status.", 14, MUTED);
        explanation.setPadding(0, dp(12), 0, dp(22)); body.addView(explanation);
        permissionCard("Precise alarms", exactAllowed(), "Required on Android 12 and later to ring at the selected time, even while the phone is idle.", v -> openExactSettings());
        permissionCard("Notifications", notificationsAllowed(), "Shows the ringing alarm and its snooze/dismiss controls. Required on Android 13 and later.", v -> requestNotifications());
        permissionCard("Full-screen alarms", fullScreenAllowed(), "Allow full-screen intents to bring a ringing alarm over the lock screen. Also keep the Ringing alarms channel at High importance; DND and device settings can still block the screen. Without full-screen access, Android may show a notification instead.", v -> {
            if (Build.VERSION.SDK_INT >= 34) openSettings(new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:" + getPackageName())));
            else openNotificationSettings();
        });
        LinearLayout dnd = card(WHITE, 22);
        TextView dndHeading = text("Do Not Disturb", 20, INK); dndHeading.setTypeface(null, Typeface.BOLD); dnd.addView(dndHeading);
        TextView dndDetail = text("In Android's Do Not Disturb settings, allow alarms for each mode you use. Open Clock requests alarm sound and vibration only when enabled for that alarm. Android, device settings, or a zero alarm volume may still silence them; total silence may block alarms. This is not a guarantee.", 14, MUTED);
        dndDetail.setPadding(0, dp(10), 0, 0); dnd.addView(dndDetail);
        TextView dndButton = button("Open DND alarm settings", false, v -> openDndSettings());
        LinearLayout.LayoutParams dndParams = new LinearLayout.LayoutParams(-1, dp(50)); dndParams.topMargin = dp(18); dnd.addView(dndButton, dndParams);
        TextView channelDetail = text("Optional DND access lets Open Clock request priority-mode bypass for the ringing channel, where Android permits. After granting access, check that the channel is High importance and may override DND. This does not bypass DND for separate alarm sound or vibration. Leave channel sound and vibration off to respect each alarm's choices.", 14, MUTED);
        channelDetail.setPadding(0, dp(16), 0, 0); dnd.addView(channelDetail);
        TextView policyButton = button("Open DND access", false, v -> openSettings(new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)));
        LinearLayout.LayoutParams policyParams = new LinearLayout.LayoutParams(-1, dp(50)); policyParams.topMargin = dp(18); dnd.addView(policyButton, policyParams);
        TextView channelButton = button("Open ringing channel settings", false, v -> openRingingChannelSettings());
        LinearLayout.LayoutParams channelParams = new LinearLayout.LayoutParams(-1, dp(50)); channelParams.topMargin = dp(18); dnd.addView(channelButton, channelParams);
        addBlock(body, dnd, 16);
        TextView help = text("Also check the system alarm volume, notification channel, Do Not Disturb, and any manufacturer battery restrictions. Sound uses the standard system alarm tone; vibration depends on your device.", 13, MUTED);
        help.setPadding(dp(6), dp(12), dp(6), dp(12)); body.addView(help);
    }

    void permissionCard(String title, boolean allowed, String detail, View.OnClickListener action) {
        LinearLayout card = card(WHITE, 22);
        TextView heading = text(title, 20, INK); heading.setTypeface(null, Typeface.BOLD); card.addView(heading);
        TextView status = text(allowed ? "Allowed" : "Action needed", 14, allowed ? SUCCESS : RED);
        status.setPadding(0, dp(8), 0, dp(8)); card.addView(status);
        card.addView(text(detail, 14, MUTED));
        TextView button = button(allowed ? "Review settings" : "Allow in settings", !allowed, action);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(50)); params.topMargin = dp(18); card.addView(button, params);
        addBlock(body, card, 16);
    }

    boolean exactAllowed() {
        return Build.VERSION.SDK_INT < 31 || ((AlarmManager) getSystemService(ALARM_SERVICE)).canScheduleExactAlarms();
    }
    boolean notificationsAllowed() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false;
        return Build.VERSION.SDK_INT < 24 || ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).areNotificationsEnabled();
    }
    boolean fullScreenAllowed() {
        return Build.VERSION.SDK_INT < 34 || ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).canUseFullScreenIntent();
    }
    void openExactSettings() {
        if (Build.VERSION.SDK_INT >= 31) openSettings(new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + getPackageName())));
        else openSettings(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
    }
    void requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            if (shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                new AlertDialog.Builder(this).setTitle("Show ringing alarms").setMessage("Allow notifications so you can see, snooze and dismiss alarms.")
                        .setNegativeButton("Cancel", null).setPositiveButton("Allow", (d, w) -> requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 41)).show();
            } else if (getPreferences(MODE_PRIVATE).getBoolean("notificationAsked", false)) openNotificationSettings();
            else {
                getPreferences(MODE_PRIVATE).edit().putBoolean("notificationAsked", true).apply();
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 41);
            }
        } else openNotificationSettings();
    }
    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == 41) {
            if (!notificationsAllowed()) notice("Notifications are off", "Alarms cannot be enabled here until notifications are allowed. Open Alarm permissions to change this in Settings.");
            else toast("Notifications allowed. You can now save or enable your alarm.");
            if ("permissions".equals(screen)) showPermissions();
            else if ("home".equals(screen)) list.showHome();
        }
    }
    void openNotificationSettings() {
        if (Build.VERSION.SDK_INT >= 26) openSettings(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
        else openSettings(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
    }
    void openDndSettings() {
        try { startActivity(new Intent(Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS)); }
        catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_SOUND_SETTINGS));
                toast("Find Do Not Disturb and allow alarms in the modes you use.");
            } catch (Exception again) { notice("Settings unavailable", "Open Android Settings → Do Not Disturb and allow alarms in the modes you use."); }
        }
    }
    void openRingingChannelSettings() {
        AlarmNotifications.channels(this);
        openSettings(new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                .putExtra(Settings.EXTRA_CHANNEL_ID, AlarmNotifications.RING_CHANNEL));
    }
    void openSettings(Intent intent) {
        try { startActivity(intent); }
        catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); }
            catch (Exception again) { notice("Settings unavailable", "Open Android Settings → Apps → Open Clock → Permissions and notifications."); }
        }
    }

    @Override public void onBackPressed() {
        if ("home".equals(screen)) super.onBackPressed(); else leaveEditor();
    }
    void leaveEditor() {
        if ("alarm".equals(screen)) {
            editor.captureAlarm();
            if (alarmBaseline != null && alarmBaseline.equals(alarmSnapshot(draft))) {
                hideKeyboard(); list.showHome(); return;
            }
        }
        if ("group".equals(screen) && groupBaseline != null && groupBaseline.equals(groupSnapshot())) {
            hideKeyboard(); list.showHome(); return;
        }
        if ("alarm".equals(screen) || "group".equals(screen)) {
            new AlertDialog.Builder(this).setTitle("Discard changes?").setMessage("Changes on this screen have not been saved.")
                    .setNegativeButton("Keep editing", null).setPositiveButton("Discard", (d, w) -> { hideKeyboard(); list.showHome(); }).show();
        } else list.showHome();
    }
    void bottomActions(String save, View.OnClickListener action) {
        LinearLayout bar = row();
        bar.setPadding(dp(20), dp(10), dp(20), dp(14));
        TextView cancel = button("Cancel", false, v -> leaveEditor());
        TextView saveButton = button(save, true, action);
        LinearLayout.LayoutParams a = new LinearLayout.LayoutParams(0, dp(52), 1); a.rightMargin = dp(12);
        bar.addView(cancel, a); bar.addView(saveButton, new LinearLayout.LayoutParams(0, dp(52), 1));
        root.addView(bar);
    }
    LinearLayout column() { LinearLayout view = new LinearLayout(this); view.setOrientation(LinearLayout.VERTICAL); return view; }
    LinearLayout row() { LinearLayout view = new LinearLayout(this); view.setOrientation(LinearLayout.HORIZONTAL); view.setGravity(Gravity.CENTER_VERTICAL); return view; }
    LinearLayout card(int color, int padding) {
        LinearLayout view = column(); view.setPadding(dp(padding), dp(padding), dp(padding), dp(padding)); view.setBackground(round(color, 26)); return view;
    }
    TextView text(String value, int size, int color) {
        TextView view = new TextView(this); view.setText(value); view.setTextSize(size); view.setTextColor(color);
        view.setFontFeatureSettings("kern"); view.setIncludeFontPadding(false); return view;
    }
    TextView icon(String value, String description, View.OnClickListener action) {
        TextView view = text(value, 30, INK); view.setGravity(Gravity.CENTER); view.setContentDescription(description);
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, round(WHITE, 24)));
        if (action != null) view.setOnClickListener(action); return view;
    }
    TextView button(String title, boolean primary, View.OnClickListener action) {
        TextView view = text(title, 16, primary ? ON_BLUE : BLUE); view.setTypeface(null, Typeface.BOLD);
        view.setGravity(Gravity.CENTER); view.setMinHeight(dp(52)); view.setPadding(dp(12), dp(8), dp(12), dp(8));
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(primary ? RIPPLE_ON_BLUE : RIPPLE), round(primary ? BLUE : SOFT, 18), null));
        view.setOnClickListener(action); return view;
    }
    GradientDrawable round(int color, int radius) { GradientDrawable shape = new GradientDrawable(); shape.setColor(color); shape.setCornerRadius(dp(radius)); return shape; }
    ColorStateList tint() { return new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}}, new int[]{BLUE, OFF}); }
    Switch makeSwitch(boolean checked) {
        Switch view = new Switch(this); view.setChecked(checked); view.setShowText(false); view.setThumbTintList(tint());
        view.setTrackTintList(new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}}, new int[]{TRACK_ON, TRACK_OFF}));
        view.setMinHeight(dp(48)); view.setSwitchMinWidth(dp(46)); view.setGravity(Gravity.CENTER); return view;
    }
    LinearLayout optionRow(String title, String subtitle) {
        LinearLayout line = row(); line.setMinimumHeight(dp(74)); line.setPadding(0, dp(12), 0, dp(12));
        LinearLayout labels = column(); TextView name = text(title, 17, INK); labels.addView(name);
        TextView value = text(subtitle, 13, MUTED); value.setPadding(0, dp(6), 0, 0); labels.addView(value);
        line.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        TextView chevron = text("›", 25, OFF); chevron.setGravity(Gravity.CENTER); line.addView(chevron, new LinearLayout.LayoutParams(dp(28), dp(48)));
        line.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE_SUBTLE), null, round(WHITE, 10))); return line;
    }
    Switch addSwitchOption(LinearLayout parent, String title, String detail, boolean checked) {
        LinearLayout line = row(); line.setPadding(0, dp(14), 0, dp(14)); line.setMinimumHeight(dp(82));
        LinearLayout labels = column(); labels.addView(text(title, 17, INK)); TextView sub = text(detail, 12, MUTED); sub.setPadding(0, dp(6), dp(10), 0); labels.addView(sub);
        line.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        Switch toggle = makeSwitch(checked); toggle.setContentDescription(title);
        line.addView(toggle, new LinearLayout.LayoutParams(dp(58), dp(48))); line.setOnClickListener(v -> toggle.setChecked(!toggle.isChecked()));
        parent.addView(line); return toggle;
    }
    NumberPicker numberPicker(int min, int max, int selected, boolean pad) {
        NumberPicker picker = new NumberPicker(this); picker.setMinValue(min); picker.setMaxValue(max); picker.setValue(Math.max(min, Math.min(max, selected)));
        picker.setWrapSelectorWheel(true);
        if (pad) picker.setFormatter(value -> String.format(Locale.getDefault(), "%02d", value));
        if (Build.VERSION.SDK_INT >= 29) { picker.setTextColor(INK); picker.setTextSize(dp(30)); }
        return picker;
    }
    void divider(LinearLayout parent) { View line = new View(this); line.setBackgroundColor(BG); parent.addView(line, new LinearLayout.LayoutParams(-1, dp(1))); }
    void addBlock(LinearLayout parent, View child, int bottom) { addBlock(parent, child, bottom, 0); }
    void addBlock(LinearLayout parent, View child, int bottom, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2); params.bottomMargin = dp(bottom); params.topMargin = dp(top); parent.addView(child, params);
    }
    int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    JSONObject cloneObject(JSONObject original) throws Exception { return new JSONObject(original.toString()); }
    // Group names are saved trimmed; member identity, not display order, defines a change.
    String groupSnapshot() {
        java.util.TreeSet<Long> selected = new java.util.TreeSet<>();
        for (int i = 0; i < memberChecks.size(); i++) if (memberChecks.get(i).isChecked()) selected.add(memberIds.get(i));
        JSONArray members = new JSONArray();
        for (Long id : selected) members.put(id);
        return new JSONArray().put(groupName.getText().toString().trim()).put(members).toString();
    }
    // Compare only editable values, not transient scheduler fields or JSON key order.
    String alarmSnapshot(JSONObject alarm) {
        JSONArray days = alarm.optJSONArray("days");
        int dayMask = 0;
        for (int day = 1; day <= 7; day++) if (containsDay(days, day)) dayMask |= 1 << day;
        return new JSONArray().put(alarm.optInt("hour", 7)).put(alarm.optInt("minute", 0))
                .put(alarm.isNull("date") ? JSONObject.NULL : alarm.optString("date"))
                .put(dayMask).put(alarm.optString("label", "").trim())
                .put(alarm.optBoolean("enabled", true)).put(alarm.optBoolean("sound", true))
                .put(alarm.optBoolean("vibrate", true)).put(alarm.optString("vibrationPattern", "basic"))
                .put(alarm.optBoolean("snoozeEnabled", true)).put(alarm.optInt("snoozeMinutes", 5))
                .put(alarm.optInt("snoozeCount", 3))
                .put(alarm.isNull("timeZone") ? JSONObject.NULL : alarm.optString("timeZone"))
                .put(alarm.isNull("groupId") ? JSONObject.NULL : alarm.optLong("groupId"))
                .toString();
    }
    boolean containsDay(JSONArray days, int day) { if (days != null) for (int i = 0; i < days.length(); i++) if (days.optInt(i) == day) return true; return false; }
    SimpleDateFormat isoFormat() { SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US); f.setLenient(false); return f; }
    String timeString(JSONObject a) { return a.has("targetAt") ? AlarmTimes.fixedDisplay(a.optLong("targetAt"))
            : String.format(Locale.getDefault(), "%02d:%02d", a.optInt("hour"), a.optInt("minute")); }
    int enabledCount(JSONArray alarms) { int count = 0; for (int i = 0; i < alarms.length(); i++) if (alarms.optJSONObject(i) != null && alarms.optJSONObject(i).optBoolean("enabled")) count++; return count; }
    String groupLabel(JSONObject alarm) {
        if (!alarm.isNull("groupId")) {
            JSONArray groups = AlarmStore.groups(this);
            for (int i = 0; i < groups.length(); i++) { JSONObject group = groups.optJSONObject(i); if (group != null && group.optLong("id") == alarm.optLong("groupId")) return group.optString("name"); }
        }
        return "No group";
    }
    String scheduleText(JSONObject alarm) {
        if (alarm.has("targetAt")) return "Fixed instant · " + AlarmTimes.utc(alarm.optLong("targetAt")).toLocalDate() + " UTC";
        String zone=alarm.isNull("timeZone")?"":alarm.optString("timeZone","");
        String zoneSuffix=zone.isEmpty()?"":" · "+zone;
        JSONArray days = alarm.optJSONArray("days");
        if (days != null && days.length() > 0) {
            if (days.length() == 7) return "Every day"+zoneSuffix;
            if (days.length() == 5 && !containsDay(days, 1) && !containsDay(days, 7)) return "Weekdays · Mon–Fri"+zoneSuffix;
            if (days.length() == 2 && containsDay(days, 1) && containsDay(days, 7)) return "Weekends · Sat, Sun"+zoneSuffix;
            StringBuilder result = new StringBuilder();
            String[] names = new DateFormatSymbols().getShortWeekdays();
            for (int i = 1; i <= 7; i++) if (containsDay(days, i)) { if (result.length() > 0) result.append(", "); result.append(names[i]); }
            return result.toString()+zoneSuffix;
        }
        Calendar when = Calendar.getInstance();
        if (!alarm.isNull("date") && !alarm.optString("date", "").isEmpty()) {
            try { when.setTime(isoFormat().parse(alarm.optString("date"))); }
            catch (Exception e) { return "Choose a valid date"; }
            long trigger=alarm.optLong("nextTriggerAt",0);
            return (trigger>0?"Once · ":"Date pending · ")+alarm.optString("date")+zoneSuffix;
        }
        long trigger=alarm.optLong("nextTriggerAt",0);
        if(trigger<=0) return "Once · schedule pending"+zoneSuffix;
        java.time.ZonedDateTime occurrence=java.time.Instant.ofEpochMilli(trigger).atZone(AlarmTimes.zone(alarm));
        java.time.LocalDate today=java.time.ZonedDateTime.now(AlarmTimes.zone(alarm)).toLocalDate();
        String relative=occurrence.toLocalDate().equals(today)?"Today":occurrence.toLocalDate().equals(today.plusDays(1))?"Tomorrow":"Once";
        return relative+" · "+java.time.format.DateTimeFormatter.ofPattern("EEE, d MMM",Locale.getDefault()).format(occurrence)+zoneSuffix;
    }
    void hideKeyboard() { View focused = getCurrentFocus(); if (focused != null) ((InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(focused.getWindowToken(), 0); }
    void notice(String title, String message) { new AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("OK", null).show(); }
    void failure(String title, Exception e) {
        String message = e.getMessage();
        notice(title, message == null || message.trim().isEmpty() ? "Android could not complete this action. Review alarm permissions and try again." : message);
    }
    void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }
}
