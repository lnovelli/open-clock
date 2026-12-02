package com.openclock;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.widget.Toast;

/** Receives PackageInstaller's trusted callback for the phone's self-update session. */
public final class UpdateInstallReceiver extends BroadcastReceiver {
    private static final String ACTION = "com.openclock.action.INSTALL_STATUS";
    private static final String EXTRA_EXPECTED_VERSION = "com.openclock.extra.EXPECTED_VERSION";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!ACTION.equals(intent.getAction())) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE_INVALID);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
            if (confirmation == null) {
                toast(context, "Could not open the update confirmation.");
                return;
            }
            try {
                confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(confirmation);
            } catch (RuntimeException e) {
                toast(context, "Could not open the update confirmation.");
            }
            return;
        }
        if (status == PackageInstaller.STATUS_SUCCESS) {
            long expected = intent.getLongExtra(EXTRA_EXPECTED_VERSION, -1);
            try {
                PackageInfo installed = context.getPackageManager().getPackageInfo(
                        context.getPackageName(), 0);
                long actual = Build.VERSION.SDK_INT >= 28
                        ? installed.getLongVersionCode() : installed.versionCode;
                if (actual != expected) {
                    toast(context, "Update installed, but the installed version could not be verified.");
                } else {
                    toast(context, "Open Clock update installed.");
                }
            } catch (PackageManager.NameNotFoundException e) {
                toast(context, "Update finished, but the installed app could not be verified.");
            }
            return;
        }
        if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
            toast(context, "Open Clock update cancelled.");
            return;
        }
        toast(context, "Open Clock update failed. Check the installed version before retrying.");
    }

    private static void toast(Context context, String message) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show();
    }
}