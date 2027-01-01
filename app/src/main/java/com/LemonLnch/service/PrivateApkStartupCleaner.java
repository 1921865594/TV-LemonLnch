package com.LemonLnch.service;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.os.Build;

import com.weekd.miracastreceiver.util.AppLog;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Removes APK artifacts stored in this application's private directories once per boot.
 * It never scans the public Download directory or another application's data directory.
 */
public final class PrivateApkStartupCleaner {
    private static final String PREFS_NAME = "launcher_settings";
    // Used only to match a PackageInstaller callback with its system session.
    private static final String KEY_INSTALL_SESSION_ID = "apk_install_package_session_id";

    private PrivateApkStartupCleaner() { }

    public static int cleanPrivateApks(Context context) {
        if (context == null) return 0;
        Context app = context.getApplicationContext();
        Set<String> visitedRoots = new HashSet<>();
        List<File> roots = new ArrayList<>();

        File internalDataRoot = app.getFilesDir() == null
                ? null : app.getFilesDir().getParentFile();
        addRoot(roots, internalDataRoot);
        try { addRoots(roots, app.getExternalFilesDirs(null)); }
        catch (Exception error) { AppLog.w(error, "Unable to enumerate app-private external files directories"); }
        try { addRoots(roots, app.getExternalCacheDirs()); }
        catch (Exception error) { AppLog.w(error, "Unable to enumerate app-private external cache directories"); }
        try { addRoots(roots, app.getObbDirs()); }
        catch (Exception error) { AppLog.w(error, "Unable to enumerate app-private OBB directories"); }
        // Compatibility fallback for unusual vendor Context implementations.
        try { addRoot(roots, app.getExternalFilesDir(null)); } catch (Exception ignored) { }
        try { addRoot(roots, app.getExternalCacheDir()); } catch (Exception ignored) { }
        try { addRoot(roots, app.getObbDir()); } catch (Exception ignored) { }

        int[] deleted = new int[]{0};
        for (File root : roots) {
            try {
                File canonicalRoot = root.getCanonicalFile();
                String rootPath = canonicalRoot.getPath();
                if (!visitedRoots.add(rootPath) || !canonicalRoot.isDirectory()) continue;
                scanDirectory(canonicalRoot, canonicalRoot, 0, deleted);
            } catch (Exception error) {
                AppLog.w(error, "Unable to scan private APK directory %s", root.getAbsolutePath());
            }
        }

        clearStaleInstallReferenceAfterBoot(app);
        AppLog.i("Boot private APK cleanup finished deleted=%d roots=%d", deleted[0], visitedRoots.size());
        return deleted[0];
    }

    private static void addRoot(List<File> roots, File root) {
        if (root != null) roots.add(root);
    }

    private static void addRoots(List<File> roots, File[] values) {
        if (values == null) return;
        for (File value : values) addRoot(roots, value);
    }

    private static void scanDirectory(File directory, File canonicalRoot, int depth, int[] deleted) {
        if (depth > 24) return;
        File[] children = directory.listFiles();
        if (children == null) return;
        String rootPath = canonicalRoot.getPath();
        for (File child : children) {
            try {
                File canonical = child.getCanonicalFile();
                String path = canonical.getPath();
                if (!path.equals(rootPath) && !path.startsWith(rootPath + File.separator)) {
                    // Do not follow symlinks outside the application's own private tree.
                    continue;
                }
                if (canonical.isDirectory()) {
                    scanDirectory(canonical, canonicalRoot, depth + 1, deleted);
                } else if (canonical.isFile() && isApkArtifact(canonical.getName())) {
                    if (canonical.delete()) {
                        deleted[0]++;
                        AppLog.i("Deleted private APK artifact at boot: %s", canonical.getAbsolutePath());
                    } else {
                        AppLog.w("Unable to delete private APK artifact at boot: %s", canonical.getAbsolutePath());
                    }
                }
            } catch (Exception error) {
                AppLog.w(error, "Unable to inspect private file during APK cleanup: %s", child.getName());
            }
        }
    }

    private static boolean isApkArtifact(String fileName) {
        if (fileName == null) return false;
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".apk") || lower.endsWith(".apk.part") || lower.endsWith(".apk.tmp");
    }

    /**
     * Clear stale callback metadata after boot; this does not gate future installs.
     * A still-existing PackageInstaller session is left to Android and does not prevent
     * the user from starting another install.
     */
    private static void clearStaleInstallReferenceAfterBoot(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        int sessionId = prefs.getInt(KEY_INSTALL_SESSION_ID, -1);
        boolean systemSessionExists = false;
        if (sessionId >= 0) {
            try {
                PackageInstaller.SessionInfo info = context.getPackageManager()
                        .getPackageInstaller().getSessionInfo(sessionId);
                systemSessionExists = info != null;
                if (systemSessionExists) {
                    AppLog.i("Boot cleanup found existing PackageInstaller session id=%d active=%s; it is not an app lock",
                            sessionId, info.isActive());
                }
            } catch (Exception error) {
                AppLog.w(error, "Unable to inspect prior PackageInstaller callback session id=%d", sessionId);
            }
        }

        SharedPreferences.Editor editor = prefs.edit()
                .remove("apk_pending_installer_cache_path")
                .remove("apk_pending_install_uri")
                .remove("apk_pending_download_apk_path");

        if (sessionId >= 0 && !systemSessionExists) {
            editor.putBoolean("apk_install_result_pending", true)
                    .putBoolean("apk_install_result_is_update",
                            prefs.getBoolean("apk_pending_install_is_update", false))
                    .putString("apk_install_result_message",
                            "上次系统安装会话在设备重启后已不存在，安装没有完成。请重新选择 APK 并安装。")
                    .remove(KEY_INSTALL_SESSION_ID)
                    .remove("apk_pending_install_is_update")
                    .remove("apk_pending_previous_version_code")
                    .remove("apk_pending_target_package")
                    .remove("apk_pending_target_version_code")
                    .remove("apk_pending_target_previous_version_code")
                    .remove("apk_system_installer_launched_at")
                    .remove("apk_system_installer_last_launch_at")
                    .remove("apk_pending_user_action_launched_session_id")
                    .putBoolean("apk_expected_package_change_observed", false);
        } else if (sessionId < 0) {
            // No system session survives: stale legacy metadata can be removed freely.
            editor.remove("apk_pending_install_is_update")
                    .remove("apk_pending_previous_version_code")
                    .remove("apk_pending_target_package")
                    .remove("apk_pending_target_version_code")
                    .remove("apk_pending_target_previous_version_code")
                    .remove("apk_system_installer_launched_at")
                    .remove("apk_system_installer_last_launch_at")
                    .remove("apk_pending_user_action_launched_session_id")
                    .putBoolean("apk_expected_package_change_observed", false);
        }
        editor.commit();
        AppLog.i("Boot cleanup removed private APK staging references; surviving system session=%s id=%d",
                systemSessionExists, sessionId);
    }

}
