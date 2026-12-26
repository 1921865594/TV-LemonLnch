package com.LemonLnch.service;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.LemonLnch.ui.MainActivity;
import com.weekd.miracastreceiver.util.AppLog;

/** Forwards package-install/remove events to the running launcher without stealing foreground. */
public class PackageChangedReceiver extends BroadcastReceiver {
    public static final String ACTION_APPS_CHANGED = "com.lemonlnch.action.APPS_CHANGED";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        AppLog.i("PackageChangedReceiver action=%s package=%s replacing=%s", action,
                intent.getData() != null ? intent.getData().getSchemeSpecificPart() : "self",
                intent.getBooleanExtra(Intent.EXTRA_REPLACING, false));

        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            context.getSharedPreferences("launcher_settings", Context.MODE_PRIVATE)
                    .edit().putBoolean("installed_apps_changed", true).apply();
            Intent launch = new Intent(context, MainActivity.class);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            context.startActivity(launch);
            return;
        }

        boolean packageChanged = Intent.ACTION_PACKAGE_ADDED.equals(action)
                || Intent.ACTION_PACKAGE_REMOVED.equals(action)
                || Intent.ACTION_PACKAGE_FULLY_REMOVED.equals(action)
                || Intent.ACTION_PACKAGE_REPLACED.equals(action);
        if (!packageChanged) return;

        // PACKAGE_REMOVED/ADDED with EXTRA_REPLACING are part of an in-place update;
        // wait for PACKAGE_REPLACED so the list is scanned only after replacement finishes.
        if ((Intent.ACTION_PACKAGE_REMOVED.equals(action)
                || Intent.ACTION_PACKAGE_ADDED.equals(action))
                && intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) {
            return;
        }

        context.getSharedPreferences("launcher_settings", Context.MODE_PRIVATE)
                .edit().putBoolean("installed_apps_changed", true).apply();
        Intent changed = new Intent(ACTION_APPS_CHANGED);
        changed.setPackage(context.getPackageName());
        context.sendBroadcast(changed);
    }
}
