package com.LemonLnch.service;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.Settings;
import android.content.SharedPreferences;

import com.LemonLnch.ui.MainActivity;
import com.weekd.miracastreceiver.util.AppLog;

public class BootReceiver extends BroadcastReceiver {
    public static final String EXTRA_BOOT_ENTRY = "com.LemonLnch.extra.BOOT_ENTRY";
    private static final String PREF_BOOT_APPS_PENDING = "boot_apps_launch_pending";
    private static final String PREF_LAST_BOOT_COUNT = "boot_apps_last_boot_count";
    private static final String PREF_LAST_BOOT_EPOCH = "boot_apps_last_epoch";
    private static final String PREF_APK_CLEAN_BOOT_COUNT = "private_apk_cleanup_last_boot_count";
    private static final String PREF_APK_CLEAN_BOOT_EPOCH = "private_apk_cleanup_last_boot_epoch";
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        AppLog.i("Launcher BootReceiver action=%s", action);
        boolean physicalBootAction = Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action);
        boolean userUnlockedAction = "android.intent.action.USER_UNLOCKED".equals(action);
        boolean bootAction = physicalBootAction
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action);
        boolean wakeAction = Intent.ACTION_DREAMING_STOPPED.equals(action);

        SharedPreferences prefs = context.getSharedPreferences("launcher_settings", Context.MODE_PRIVATE);
        // APK cleanup is independent of the launch-on-boot preference. It runs after
        // user storage is unlocked, even when the launcher itself is not auto-started.
        if (physicalBootAction || userUnlockedAction) {
            cleanupPrivateApksOncePerBoot(context, prefs);
        }
        if (userUnlockedAction) return;

        if (bootAction && !prefs.getBoolean("start_on_boot", true)) {
            if (physicalBootAction) prefs.edit().putBoolean(PREF_BOOT_APPS_PENDING, false).apply();
            return;
        }
        if (wakeAction && !prefs.getBoolean("auto_open_on_wake", true)) return;

        if (physicalBootAction) markBootAppsPending(context, prefs);

        launchNow(context, physicalBootAction);
        if (bootAction) {
            scheduleLauncher(context, 350, 201, physicalBootAction);
            scheduleLauncher(context, 900, 202, physicalBootAction);
            scheduleLauncher(context, 1800, 203, physicalBootAction);
            scheduleLauncher(context, 3200, 204, physicalBootAction);
        } else {
            scheduleLauncher(context, 350, 205, false);
            scheduleLauncher(context, 900, 206, false);
        }
    }

    /** Clean APK files from this app's own private storage once for each physical boot. */
    private void cleanupPrivateApksOncePerBoot(Context context, SharedPreferences prefs) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                UserManager userManager = (UserManager) context.getSystemService(Context.USER_SERVICE);
                if (userManager != null && !userManager.isUserUnlocked()) {
                    AppLog.i("Deferring private APK cleanup until user storage is unlocked");
                    return;
                }
            } catch (Exception error) {
                AppLog.w(error, "Unable to check user-unlocked state; defer private APK cleanup");
                return;
            }
        }

        long bootCount = -1L;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                bootCount = Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT);
            } catch (Exception ignored) { }
        }
        if (bootCount >= 0L) {
            if (prefs.getLong(PREF_APK_CLEAN_BOOT_COUNT, Long.MIN_VALUE) == bootCount) {
                AppLog.i("Private APK cleanup already completed for bootCount=%d", bootCount);
                return;
            }
            int deleted = PrivateApkStartupCleaner.cleanPrivateApks(context);
            prefs.edit().putLong(PREF_APK_CLEAN_BOOT_COUNT, bootCount).commit();
            AppLog.i("Private APK cleanup finished for bootCount=%d deleted=%d", bootCount, deleted);
            return;
        }

        long bootEpoch = System.currentTimeMillis() - SystemClock.elapsedRealtime();
        long previousEpoch = prefs.getLong(PREF_APK_CLEAN_BOOT_EPOCH, -1L);
        if (previousEpoch > 0L && Math.abs(bootEpoch - previousEpoch) < 2L * 60L * 1000L) {
            AppLog.i("Private APK cleanup already completed for estimated boot epoch=%d", bootEpoch);
            return;
        }
        int deleted = PrivateApkStartupCleaner.cleanPrivateApks(context);
        prefs.edit().putLong(PREF_APK_CLEAN_BOOT_EPOCH, bootEpoch).commit();
        AppLog.i("Private APK cleanup finished for estimated boot epoch=%d deleted=%d", bootEpoch, deleted);
    }

    /**
     * BOOT_COMPLETED and vendor QUICKBOOT broadcasts can both arrive during one startup.
     * Persist a one-shot marker so retry intents cannot launch the selected apps twice.
     */
    private void markBootAppsPending(Context context, SharedPreferences prefs) {
        long bootCount = -1L;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                bootCount = Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT);
            } catch (Exception ignored) {
            }
        }

        if (bootCount >= 0L) {
            if (prefs.getLong(PREF_LAST_BOOT_COUNT, Long.MIN_VALUE) == bootCount) return;
            prefs.edit()
                    .putLong(PREF_LAST_BOOT_COUNT, bootCount)
                    .putBoolean(PREF_BOOT_APPS_PENDING, true)
                    .apply();
            return;
        }

        long bootEpoch = System.currentTimeMillis() - SystemClock.elapsedRealtime();
        long previousBootEpoch = prefs.getLong(PREF_LAST_BOOT_EPOCH, -1L);
        // API 21-23 lack a public boot counter. The estimated wall-clock boot epoch
        // remains stable across duplicate broadcasts in one boot and changes on reboot.
        if (previousBootEpoch > 0L
                && Math.abs(bootEpoch - previousBootEpoch) < 2L * 60L * 1000L) return;
        prefs.edit()
                .putLong(PREF_LAST_BOOT_EPOCH, bootEpoch)
                .putBoolean(PREF_BOOT_APPS_PENDING, true)
                .apply();
    }

    private void launchNow(Context context, boolean physicalBootAction) {
        Intent launch = new Intent(context, MainActivity.class);
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (physicalBootAction) launch.putExtra(EXTRA_BOOT_ENTRY, true);
        try {
            context.startActivity(launch);
        } catch (Exception error) {
            AppLog.e(error, "BootReceiver could not launch MainActivity");
        }
    }

    private void scheduleLauncher(Context context, long delayMs, int requestCode, boolean physicalBootAction) {
        Intent launch = new Intent(context, MainActivity.class);
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (physicalBootAction) launch.putExtra(EXTRA_BOOT_ENTRY, true);
        PendingIntent pending = PendingIntent.getActivity(
                context,
                requestCode,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        AlarmManager alarm = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarm != null) {
            alarm.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + delayMs, pending);
        }
    }
}
