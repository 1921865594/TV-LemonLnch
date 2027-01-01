package com.LemonLnch.service;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;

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
            SharedPreferences prefs = context.getSharedPreferences("launcher_settings", Context.MODE_PRIVATE);
            boolean wasUpdateFlow = prefs.getBoolean("apk_pending_install_is_update", false);
            long previousVersion = prefs.getLong("apk_pending_previous_version_code", -1L);
            if (wasUpdateFlow) {
                long installedVersion = -1L;
                try {
                    PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
                    installedVersion = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                            ? info.getLongVersionCode() : (long) info.versionCode;
                } catch (Exception ignored) { }
                String result = (previousVersion < 0L || installedVersion > previousVersion)
                        ? "应用更新安装成功（系统已替换当前应用）"
                        : "系统已触发应用替换广播，当前版本号=" + installedVersion;
                prefs.edit().putBoolean("apk_install_result_pending", true)
                        .putString("apk_install_result_message", result)
                        .putBoolean("apk_install_result_is_update", true)
                        .remove("apk_pending_install_uri")
                        .remove("apk_pending_install_is_update")
                        .remove("apk_legacy_session_fallback_attempted")
                        .remove("apk_pending_previous_version_code")
                        .remove("apk_pending_started_at")
                        .remove("apk_system_installer_launched_at")
                        .remove("apk_system_installer_last_launch_at")
                        .remove("apk_pending_user_action_launched_session_id")
                        .remove("apk_pending_target_package")
                        .remove("apk_pending_target_version_code")
                        .remove("apk_pending_target_previous_version_code")
                        .remove("apk_install_package_session_id")
                        .remove("apk_expected_package_change_observed")
                        .putBoolean("installed_apps_changed", true).commit();
                deleteStagedInstallerApk(context, prefs);
                AppLog.i("Self-update replacement confirmed previous=%d installed=%d result=%s",
                        previousVersion, installedVersion, result);
            } else {
                prefs.edit().putBoolean("installed_apps_changed", true).apply();
            }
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

        SharedPreferences installPrefs = context.getSharedPreferences("launcher_settings", Context.MODE_PRIVATE);
        String changedPackage = intent.getData() != null
                ? intent.getData().getSchemeSpecificPart() : null;
        boolean installEvent = Intent.ACTION_PACKAGE_ADDED.equals(action)
                || Intent.ACTION_PACKAGE_REPLACED.equals(action);

        // Self-update remains isolated in its existing apk_* preference namespace.
        String expectedPackage = installPrefs.getString("apk_pending_target_package", null);
        boolean updateInstallEvent = installEvent && expectedPackage != null
                && expectedPackage.equals(changedPackage);
        if (updateInstallEvent) {
            boolean isUpdate = installPrefs.getBoolean("apk_pending_install_is_update", false);
            String result = isUpdate ? "应用更新安装成功（系统已确认目标应用替换）"
                    : "应用安装成功（系统已确认目标应用安装）";
            installPrefs.edit()
                    .putBoolean("apk_expected_package_change_observed", true)
                    .putBoolean("apk_install_result_pending", true)
                    .putString("apk_install_result_message", result)
                    .putBoolean("apk_install_result_is_update", isUpdate)
                    .putBoolean("installed_apps_changed", true)
                    .remove("apk_pending_install_uri")
                    .remove("apk_pending_install_is_update")
                    .remove("apk_legacy_session_fallback_attempted")
                    .remove("apk_pending_previous_version_code")
                    .remove("apk_pending_target_package")
                    .remove("apk_pending_target_version_code")
                    .remove("apk_pending_target_previous_version_code")
                    .remove("apk_install_package_session_id")
                    .remove("apk_system_installer_launched_at")
                    .remove("apk_system_installer_last_launch_at")
                    .remove("apk_pending_user_action_launched_session_id")
                    .commit();
            deleteStagedInstallerApk(context, installPrefs, "apk_pending_installer_cache_path");
            AppLog.i("Confirmed self-update from package broadcast package=%s action=%s",
                    changedPackage, action);
        }

        // File-transfer installs have their own independent keys and result channel.
        // They never create or consume the updater's PackageInstaller session state.
        String transferExpectedPackage = installPrefs.getString("file_transfer_apk_target_package", null);
        boolean transferInstallEvent = installEvent && transferExpectedPackage != null
                && transferExpectedPackage.equals(changedPackage);
        if (transferInstallEvent) {
            String result = "文件快传安装成功（系统已确认目标应用安装或更新）";
            boolean resultAlreadyWritten = installPrefs.getBoolean("file_transfer_apk_result_written", false);
            SharedPreferences.Editor transferResult = installPrefs.edit()
                    .putBoolean("file_transfer_apk_expected_package_change_observed", true)
                    .putBoolean("installed_apps_changed", true);
            if (!resultAlreadyWritten) {
                transferResult.putBoolean("file_transfer_apk_result_written", true)
                        .putBoolean("file_transfer_apk_install_result_pending", true)
                        .putString("file_transfer_apk_install_result_message", result);
            }
            transferResult
                    .remove("file_transfer_apk_pending_install_uri")
                    .remove("file_transfer_apk_previous_version_code")
                    .remove("file_transfer_apk_target_package")
                    .remove("file_transfer_apk_target_version_code")
                    .remove("file_transfer_apk_target_previous_version_code")
                    .remove("file_transfer_apk_started_at")
                    .remove("file_transfer_apk_system_installer_launched_at")
                    .remove("file_transfer_apk_system_installer_action")
                    .remove("file_transfer_apk_system_installer_component")
                    .remove("file_transfer_apk_installer_stage")
                    .commit();
            deleteStagedInstallerApk(context, installPrefs, "file_transfer_apk_installer_cache_path");
            AppLog.i("Confirmed file-transfer APK installation package=%s action=%s",
                    changedPackage, action);
        }

        installPrefs.edit().putBoolean("installed_apps_changed", true).apply();
        Intent changed = new Intent(ACTION_APPS_CHANGED);
        changed.setPackage(context.getPackageName());
        context.sendBroadcast(changed);
    }

    private void deleteStagedInstallerApk(Context context, SharedPreferences prefs) {
        deleteStagedInstallerApk(context, prefs, "apk_pending_installer_cache_path");
    }

    private void deleteStagedInstallerApk(Context context, SharedPreferences prefs, String pathKey) {
        String path = prefs.getString(pathKey, null);
        if (path != null && !path.trim().isEmpty()) {
            try {
                java.io.File candidate = new java.io.File(path).getCanonicalFile();
                java.io.File cacheRoot = context.getCacheDir().getCanonicalFile();
                if (candidate.getPath().startsWith(cacheRoot.getPath() + java.io.File.separator)
                        && candidate.isFile()) {
                    //noinspection ResultOfMethodCallIgnored
                    candidate.delete();
                }
            } catch (Exception error) {
                AppLog.w(error, "Unable to remove staged APK after package-change broadcast");
            }
        }
        prefs.edit().remove(pathKey).apply();
    }

}
