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

/** Small, self-contained watch UI. The watch store and phone cache are separate authorities. */
public class MainActivity extends Activity {
    final WatchAlarmListController list = new WatchAlarmListController(this);
    final WatchPhoneController phone = new WatchPhoneController(this);
    final WatchAlarmEditorController editor = new WatchAlarmEditorController(this);
    static final String ACTION_OPEN_COMPLICATION = "com.openclock.action.OPEN_NEXT_ALARM";
    static final int BG = Color.BLACK, CARD = 0xff28292d, WHITE = 0xfff3f3f5;
    static final int MUTED = 0xffbec0c8, BLUE = 0xffa7bfff, RED = 0xffffb4ab;
    static final long FRESH_MS = 5 * 60 * 1000L;
    WatchUiData data = new WatchUiData();
    WatchUiWork work;
    android.widget.FrameLayout windowRoot;
    View progress;
    boolean loading, reloadAgain, refreshAfterWork;
    long dataGeneration;
    int savedListScroll;
    boolean renderedListAvailable, restoringListScroll;
    LinearLayout content;
    ScrollView scroll;
    SwipeDismissFrameLayout swipeRoot;
    int page; // 0 list, 1 time, 2 options
    int hour, minute, month, day;
    boolean hasDate, sound = false, vibrate = true;
    boolean createOnPhone;
    boolean interruptedOperation;
    long editingId = -1;
    String editingOriginal = "";
    String editingTarget = "";
    boolean dateChanged, dateChosen;
    String chosenDate = "";
    String draftCreateId = "", renderedCreateStatus = "";
    String label = "", timeZone = "";
    String phoneNotice = "";
    boolean registered, resumed;
    final Handler uiHandler = new Handler(Looper.getMainLooper());
    boolean complicationScrollPending;
    String complicationScrollKey;
    View complicationScrollRow;
    final Runnable expireComplicationScroll = () -> complicationScrollPending = false;
    final Runnable agePhoneSnapshot = new Runnable() {
        @Override public void run() {
            if (!registered) return;
            if (page == 0) renderListIfChanged();
            uiHandler.postDelayed(this, 60_000L);
        }
    };
    int renderedPage = -1;
    String renderedListState = "";
    final BroadcastReceiver phoneChanged = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            reloadData();
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Object retained = getLastNonConfigurationInstance();
        work = retained instanceof WatchUiWork ? (WatchUiWork) retained : new WatchUiWork();
        interruptedOperation = state != null && !(retained instanceof WatchUiWork)
            && state.getBoolean("operationActive", false);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        Calendar now = Calendar.getInstance();
        hour = now.get(Calendar.HOUR_OF_DAY); minute = now.get(Calendar.MINUTE);
        month = now.get(Calendar.MONTH) + 1; day = now.get(Calendar.DAY_OF_MONTH);
        if (state != null) {
            page = state.getInt("page", 0); hour = state.getInt("hour", hour);
            minute = state.getInt("minute", minute); month = state.getInt("month", month);
            day = state.getInt("day", day); hasDate = state.getBoolean("hasDate", false);
            sound = state.getBoolean("sound", false); vibrate = state.getBoolean("vibrate", true);
            label = state.getString("label", ""); timeZone=state.getString("timeZone","");
            createOnPhone = state.getBoolean("createOnPhone", false);
            draftCreateId = state.getString("draftCreateId", "");
            editingId = state.getLong("editingId", -1); editingOriginal = state.getString("editingOriginal", "");
            editingTarget = state.getString("editingTarget", ""); dateChanged = state.getBoolean("dateChanged", false);
            dateChosen = state.getBoolean("dateChosen", false);
            chosenDate = state.getString("chosenDate", "");
        }
        if (state == null && ACTION_OPEN_COMPLICATION.equals(getIntent().getAction())) beginComplicationScroll();
        if (state != null) savedListScroll = state.getInt("listScroll", 0);
        render();
        reloadData();
    }

    @Override public Object onRetainNonConfigurationInstance() { return work; }
    @Override protected void onDestroy() { work.detach(this); super.onDestroy(); }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (!ACTION_OPEN_COMPLICATION.equals(intent.getAction())) return;
        if (work.busy()) return;
        if (page != 0) {
            // Leave an in-progress editor and its draft intact underneath the new list.
            startActivity(new Intent(this, MainActivity.class).setAction(ACTION_OPEN_COMPLICATION));
            return;
        }
        beginComplicationScroll();
        render();
    }

    void beginComplicationScroll() {
        complicationScrollPending = true;
        uiHandler.removeCallbacks(expireComplicationScroll);
        uiHandler.postDelayed(expireComplicationScroll, 5_000L);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (work != null && work.busy()) return true;
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN && complicationScrollPending) {
            complicationScrollPending = false;
            uiHandler.removeCallbacks(expireComplicationScroll);
        }
        return super.dispatchTouchEvent(event);
    }

    String nextKnownAlarmKey() {
        return data.nextKey;
    }

    @Override protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter(PhoneSync.ACTION_CHANGED);
        filter.addAction(WearSync.LOCAL_CHANGED);
        filter.addAction("com.openclock.PHONE_MIRROR_CHANGED");
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(phoneChanged, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(phoneChanged, filter);
        registered = true;
        work.attach(this); showWork(); reloadData();
        if (interruptedOperation) toast("Previous update may have completed. Check the list before saving again.");
        uiHandler.postDelayed(agePhoneSnapshot, 60_000L);
        try { PhoneSync.requestSnapshot(this); }
        catch (Exception e) { phoneNotice = "Phone refresh unavailable."; }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (page == 0) renderListIfChanged();
    }

    @Override protected void onPause() { resumed = false; super.onPause(); }

    @Override protected void onStop() {
        work.detach(this);
        uiHandler.removeCallbacks(agePhoneSnapshot);
        uiHandler.removeCallbacks(expireComplicationScroll);
        complicationScrollPending = false;
        if (registered) { unregisterReceiver(phoneChanged); registered = false; }
        super.onStop();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("page", page); out.putInt("hour", hour); out.putInt("minute", minute);
        out.putInt("month", month); out.putInt("day", day); out.putBoolean("hasDate", hasDate);
        out.putBoolean("sound", sound); out.putBoolean("vibrate", vibrate); out.putString("label", label);
        out.putString("timeZone",timeZone);
        out.putBoolean("createOnPhone", createOnPhone);
        out.putString("draftCreateId", work.draftRequestId.isEmpty() ? draftCreateId : work.draftRequestId);
        out.putLong("editingId", editingId); out.putString("editingOriginal", editingOriginal);
        out.putString("editingTarget", editingTarget); out.putBoolean("dateChanged", dateChanged);
        out.putBoolean("dateChosen", dateChosen);
        out.putString("chosenDate", chosenDate);
        out.putBoolean("operationActive", work.phase != null || interruptedOperation);
        out.putInt("listScroll", scroll != null && renderedListAvailable && !restoringListScroll && scroll.isLaidOut()
            ? scroll.getScrollY() : savedListScroll);
    }

    @Override public void onBackPressed() {
        if (work.busy()) return;
        if (page == 2) { page = 1; render(); }
        else if (page == 1) {
            if (editingId > 0 && editor.editChanged()) {
                new AlertDialog.Builder(this).setTitle("Discard changes?").setNegativeButton("Keep editing", null)
                    .setPositiveButton("Discard", (dialog, which) -> { page = 0; render(); }).show();
            } else { page = 0; render(); }
        }
        else super.onBackPressed();
    }

    int dp(float v) { return (int) (v * getResources().getDisplayMetrics().density + .5f); }
    GradientDrawable shape(int color, int radius) {
        GradientDrawable d = new GradientDrawable(); d.setColor(color); d.setCornerRadius(dp(radius)); return d;
    }
    TextView text(String value, int sp, int color, boolean bold) {
        TextView v = new TextView(this); v.setText(value); v.setTextColor(color); v.setTextSize(sp);
        if (bold) v.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        v.setGravity(Gravity.CENTER_VERTICAL); return v;
    }
    LinearLayout column() { LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.VERTICAL); return l; }
    void add(View v, int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2); p.topMargin = dp(top); content.addView(v, p);
    }
    // Data Layer discovery and identical snapshot publications are advisory;
    // they must not replace the list view, reset focus, or interrupt a gesture.
    String listStateKey() {
        return data.key + ":" + phoneNotice + ":overlay=" + Settings.canDrawOverlays(this);
    }
    void renderListIfChanged() {
        reloadData();
    }
    void render() {
        if (scroll != null && renderedPage == 0 && renderedListAvailable && !restoringListScroll && scroll.isLaidOut())
            savedListScroll = scroll.getScrollY();
        final int oldScroll = page == 0 ? savedListScroll : 0;
        complicationScrollKey = page == 0 && complicationScrollPending ? nextKnownAlarmKey() : null;
        complicationScrollRow = null;
        if (page == 0) renderedListState = listStateKey();
        renderedPage = page;
        renderedListAvailable = page == 0 && data.available;
        restoringListScroll = false;
        getWindow().getDecorView().setSystemUiVisibility(page == 0 ? 0 :
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN |
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        content = column(); content.setBackgroundColor(BG);
        if (page == 0) {
            scroll = new ScrollView(this); scroll.setFillViewport(true); scroll.setBackgroundColor(BG);
            content.setPadding(dp(20), dp(28), dp(20), dp(36)); scroll.addView(content);
        } else {
            scroll = null;
            // These fixed-height steps fit the watch viewport and never scroll.
            content.setPadding(dp(26), dp(18), dp(26), dp(18));
        }
        SwipeDismissFrameLayout root = new SwipeDismissFrameLayout(this);
        // The window swipe is disabled in our theme; explicitly enable the
        // in-Activity navigator instead of letting a swipe finish the Activity.
        root.setSwipeable(true);
        root.setBackButtonDismissible(false); // The Activity handles hardware Back.
        root.addView(page == 0 ? scroll : content);
        root.registerCallback(new DismissibleFrameLayout.Callback() {
            @Override public void onDismissFinished(DismissibleFrameLayout layout) {
                if (layout == swipeRoot && !isFinishing() && !isDestroyed()) onBackPressed();
            }
        });
        swipeRoot = root;
        windowRoot = new android.widget.FrameLayout(this);
        windowRoot.addView(root);
        setContentView(windowRoot);
        progress = null;
        showWork();
        if (page == 0) list.renderList(); else if (page == 1) editor.timePage(); else editor.optionsPage();
        if (scroll != null && complicationScrollPending && complicationScrollRow != null) {
            final ScrollView listScroll = scroll;
            final View target = complicationScrollRow;
            listScroll.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    if (listScroll.getViewTreeObserver().isAlive()) listScroll.getViewTreeObserver().removeOnPreDrawListener(this);
                    if (complicationScrollPending && page == 0 && scroll == listScroll && target.isAttachedToWindow()) {
                        complicationScrollPending = false;
                        uiHandler.removeCallbacks(expireComplicationScroll);
                        listScroll.scrollTo(0, target.getTop() - (listScroll.getHeight() - target.getHeight()) / 2);
                    }
                    return true;
                }
            });
        } else if (oldScroll > 0 && scroll != null && data.available && !complicationScrollPending) {
            final ScrollView listScroll = scroll;
            restoringListScroll = true;
            listScroll.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    if (listScroll.getViewTreeObserver().isAlive()) listScroll.getViewTreeObserver().removeOnPreDrawListener(this);
                    if (scroll == listScroll && !complicationScrollPending) {
                        listScroll.scrollTo(0, oldScroll); restoringListScroll = false;
                    }
                    return true;
                }
            });
        }
    }
    void workChanged(boolean refresh) {
        showWork();
        if (work.busy()) {
            if (loading) refreshAfterWork = true;
            return;
        }
        if (refresh || refreshAfterWork) { refreshAfterWork = false; reloadData(); }
        else if (registered && page == 0 && (renderedPage != 0 || !listStateKey().equals(renderedListState))) render();
        else if (registered && page == 2 && createOnPhone && !phone.draftCreateStatus().equals(renderedCreateStatus)) render();
    }
    void showWork() {
        if (windowRoot == null) return;
        if (progress != null) { windowRoot.removeView(progress); progress = null; }
        String phase = work.visiblePhase();
        if (phase == null) {
            if (swipeRoot != null) { swipeRoot.setSwipeable(true); swipeRoot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO); }
            return;
        }
        swipeRoot.setSwipeable(false);
        swipeRoot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        LinearLayout shield = column(); shield.setGravity(Gravity.CENTER);
        shield.setPadding(dp(36), dp(28), dp(36), dp(28));
        shield.setBackgroundColor(0xbb000000); shield.setClickable(true); shield.setFocusable(true);
        // Keep the visible watch awake only while this progress view is attached.
        shield.setKeepScreenOn(true);
        shield.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        shield.addView(new android.widget.ProgressBar(this), new LinearLayout.LayoutParams(dp(40), dp(40)));
        TextView message = text(phase, 15, WHITE, true); message.setGravity(Gravity.CENTER);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(-1, -2); mp.topMargin = dp(12);
        shield.addView(message, mp);
        windowRoot.addView(shield, new android.widget.FrameLayout.LayoutParams(-1, -1)); progress = shield;
        shield.setFocusableInTouchMode(true); shield.requestFocus();
    }
    void acceptWorkData(WatchUiData fresh) { dataGeneration++; data = fresh; }
    void reloadData() {
        // A read started under the admission fence may skip committed-receipt cleanup.
        // Ensure one post-work refresh, but a normal later reload already satisfies it.
        refreshAfterWork = work.busy();
        if (loading) { reloadAgain = true; return; }
        loading = true;
        final long generation = dataGeneration;
        Context app = getApplicationContext();
        WatchUiWork.IO.execute(() -> {
            WatchUiData fresh;
            try { fresh = WatchUiData.read(app); }
            catch (Exception unavailable) { fresh = new WatchUiData(); fresh.key = "unavailable"; }
            final WatchUiData loaded = fresh;
            uiHandler.post(() -> {
                loading = false;
                if (!isDestroyed() && generation == dataGeneration) {
                    data = loaded;
                    if (!data.available) phoneNotice = "Alarm state unavailable; no new action is safe. Reopen to retry.";

                    if (registered && !work.busy()) {
                        if (page == 0 && (renderedPage != 0 || !listStateKey().equals(renderedListState))) render();
                        else if (page == 2 && createOnPhone && !phone.draftCreateStatus().equals(renderedCreateStatus)) render();
                    }
                }
                if (reloadAgain) { reloadAgain = false; reloadData(); }

            });
        });
    }
    interface DiskAction { JSONObject run(Context app) throws Exception; }
    void diskAction(DiskAction action, boolean leaveEditor, boolean confirm) {
        if (!work.begin("Updating watch storage…")) return;
        WatchUiWork operation = work; Context app = getApplicationContext();
        WatchUiWork.IO.execute(() -> {
            try {
                JSONObject saved = action.run(app);
                operation.finish(a -> {
                    if (leaveEditor) a.page = 0;
                    a.render();
                    if (confirm) {
                        JSONObject current = saved == null ? null : AlarmStore.find(a.data.alarms, saved.optLong("id", -1));
                        a.editor.showAlarmConfirmation(current, false);
                    }
                });
            } catch (Exception failure) {
                String message = AlarmStore.message(failure);
                operation.finish(a -> { a.render(); a.toast(message); });
            }
        });
    }
    interface PhoneAction { void run(Context app, WatchUiWork operation) throws Exception; }
    void startPhoneOperation(PhoneAction action) { startPhoneOperation("Updating sync storage…", action); }
    void startPhoneOperation(String phase, PhoneAction action) {
        if (!work.begin(phase)) return;
        WatchUiWork operation = work; Context app = getApplicationContext();
        WatchUiWork.IO.execute(() -> {
            try {
                action.run(app, operation);
                uiHandler.post(operation::syncing);
            } catch (Exception failure) {
                operation.finish(a -> { a.phoneNotice = "Phone result unknown; check the phone before trying again."; a.render(); a.toast(a.phoneNotice); });
            }
        });
    }
    void clearPhoneStatus(boolean creation, String request) {
        if (!work.begin("Updating sync storage…")) return;
        WatchUiWork operation = work; Context app = getApplicationContext();
        WatchUiWork.IO.execute(() -> {
            try {
                boolean cleared = creation ? PhoneSync.forgetCreate(app, request) : PhoneSync.forgetMutation(app, request);
                operation.finish(a -> {
                    a.phoneNotice = cleared ? "Local request status cleared; check the phone before another change."
                        : "Request still being checked; try later.";
                    a.render(); a.toast(a.phoneNotice);
                });
            } catch (Exception unavailable) {
                operation.finish(a -> { a.render(); a.toast("Local request status unavailable; check the phone"); });
            }
        });
    }
    void refreshPhone() {
        startPhoneOperation("Synchronizing with phone…", (app, op) -> {
            long deadline = android.os.SystemClock.elapsedRealtime() + 25_000L;
            try { awaitExplicitRefresh(op, PhoneSync.requestExplicitRefresh(app), deadline); }
            catch (Exception unavailable) {
                op.finish(a -> { a.phoneNotice = "Phone refresh unavailable; cached state may be stale."; a.render(); a.toast(a.phoneNotice); });
            }
        });
    }
    static void awaitExplicitRefresh(WatchUiWork operation, PhoneSync.RefreshAttempt attempt, long deadline) {
        // A successful DataItem read can precede the phone's asynchronous publication,
        // even when the data differs from our baseline. It is not a request receipt.
        String status = PhoneSync.explicitRefreshStatus(attempt);
        boolean failed = "send_failed".equals(status) || "read_failed".equals(status)
                || "local_incomplete".equals(status) || "owner_changed".equals(status);
        if (failed || "newer".equals(status) || android.os.SystemClock.elapsedRealtime() >= deadline) {
            String notice = "newer".equals(status) ? "Newer phone snapshot received."
                : "send_failed".equals(status) ? "Phone refresh request failed; cached state may be stale."
                : "read_failed".equals(status) ? "Phone snapshot could not be read or accepted; cached state may be stale."
                : "local_incomplete".equals(status) ? "Phone snapshot read; local sync incomplete. Check cached state."
                : "owner_changed".equals(status) ? "Phone identity changed during refresh; check the phone list."
                : "unchanged".equals(status) ? "Same phone snapshot read; refresh not confirmed. Cached state may be stale."
                : "read".equals(status) ? "Phone snapshot read; refresh not confirmed. Cached state may be stale."
                : "Phone refresh not confirmed; cached state may be stale.";
            operation.finish(a -> { a.phoneNotice = notice; a.render(); a.toast(notice); });
        } else {
            new Handler(Looper.getMainLooper()).postDelayed(() -> WatchUiWork.IO.execute(() ->
                awaitExplicitRefresh(operation, attempt, deadline)), 400L);
        }
    }
    void phoneResult(WatchUiWork operation, String status, long id, long revision, String epoch, boolean closeEditor) {
        Context app = getApplicationContext();
        if (!"created".equals(status) && !"committed".equals(status)) {
            operation.finish(a -> {
                if (!operation.draftRequestId.isEmpty()) a.draftCreateId = operation.draftRequestId;
                a.phoneNotice = "not_sent".equals(status) ? "Request not sent. Check the connection and previous request."
                    : "Phone result unconfirmed; check the phone before trying again. It may already have changed.";
                a.render(); a.toast(a.phoneNotice);
            });
            return;
        }
        WatchUiWork.IO.execute(() -> {
            try {
                String ownerEpoch = epoch;
                if (ownerEpoch.isEmpty()) {
                    JSONObject receipt = "created".equals(status) ? PhoneSync.pendingCreate(app) : PhoneSync.pendingMutation(app);
                    if (receipt != null) ownerEpoch = receipt.optString("epoch");
                }
                PhoneSync.requestSnapshot(app);
                awaitPhone(operation, app, ownerEpoch, revision, id, null, id > 0, closeEditor, -1,
                    android.os.SystemClock.elapsedRealtime() + 15_000L);
            } catch (Exception unavailable) {
                operation.finish(a -> { a.phoneNotice = "Phone acknowledged; local confirmation unavailable. Check the phone."; a.render(); a.toast(a.phoneNotice); });
            }
        });
    }
    static void awaitPhone(WatchUiWork operation, Context app, String epoch, long revision,
            long id, Boolean expected, boolean confirm, boolean closeEditor, long updatedAfter, long deadline) {
        // Runs on IO. Poll only accepted snapshots; never replay a mutation on timeout.
        JSONObject snapshot;
        try { synchronized (PhoneSync.class) { snapshot = new JSONObject(PhoneSync.cached(app).toString()); } }
        catch (Exception unavailable) { snapshot = new JSONObject(); }
        boolean matched = phoneSnapshotMatched(snapshot, epoch, revision, id, expected, updatedAfter);
        if (matched || android.os.SystemClock.elapsedRealtime() >= deadline) {
            final boolean observed = matched;
            operation.finish(a -> {
                if (closeEditor) a.page = 0;
                a.phoneNotice = observed ? "Phone list updated." : updatedAfter >= 0
                    ? "Phone refresh not confirmed; cached state may be stale."
                    : "Phone acknowledged the change; updated list not confirmed. Check the phone before retrying.";
                a.render();
                JSONObject current = null;
                JSONObject latest = a.phone.snapshot(); JSONArray latestRows = latest.optJSONArray("alarms");
                if (observed && confirm && epoch.equals(latest.optString("epoch"))
                        && latest.optLong("revision", -1) >= revision && latestRows != null)
                    current = AlarmStore.find(latestRows, id);
                if (current != null && current.optBoolean("enabled")) a.editor.showAlarmConfirmation(current, true);
                else a.toast(a.phoneNotice);
            });
        } else {
            new Handler(Looper.getMainLooper()).postDelayed(() -> WatchUiWork.IO.execute(() ->
                awaitPhone(operation, app, epoch, revision, id, expected, confirm, closeEditor, updatedAfter, deadline)), 400L);
        }
    }
    static boolean phoneSnapshotMatched(JSONObject snapshot, String epoch, long revision,
            long id, Boolean expected, long updatedAfter) {
        boolean matched = updatedAfter >= 0 ? snapshot.optLong("updatedAt") > updatedAfter
            : revision >= 0 && !epoch.isEmpty() && epoch.equals(snapshot.optString("epoch")) && snapshot.optLong("revision", -1) >= revision;
        if (!matched || expected == null) return matched;
        JSONArray rows = snapshot.optJSONArray("alarms");
        if (rows != null) for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && row.optLong("id") == id)
                return row.opt("enabled") instanceof Boolean && row.optBoolean("enabled") == expected;
        }
        return false;
    }
    void title(String s) { TextView t = text(s, 24, WHITE, true); t.setGravity(Gravity.CENTER); add(t, 0); }
    void section(String s) { TextView t = text(s, 16, WHITE, true); add(t, 20); }
    void note(String s) { TextView t = text(s, 12, MUTED, false); add(t, 8); }
    Button button(String text, int color, Runnable action) {
        Button b = new Button(this); b.setText(text); b.setAllCaps(false); b.setTextSize(14);
        b.setTextColor(WHITE); b.setMinHeight(dp(48)); b.setBackground(shape(color, 28));
        b.setOnClickListener(v -> { if (!work.busy() && data.available) action.run(); }); return b;
    }
    void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }
}
