package com.LemonLnch.ui;

import com.weekd.miracastreceiver.util.AppLog;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.LemonLnch.system.RootShell;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.regex.Matcher;

/**
 * Stops eligible third-party apps when the launcher is in the foreground.
 * Root mode uses ActivityManager's force-stop shell command. Without root,
 * Android's public killBackgroundProcesses API is used only on Android 13 and
 * earlier; Android 14+ explicitly prevents ordinary apps from killing other
 * packages' processes.
 */
public class MemoryCleaner {
    private static final String PREFS_NAME = "launcher_settings";
    private static final String KEY_AUTO_CLEAN_ENABLED = "auto_clean_enabled";
    private static final String KEY_WHITE_LIST = "auto_clean_white_list";
    private static final String KEY_LIVE_PREVIEW_ENABLED = "live_preview_enabled";
    // The live-preview Surface is rendered by this companion app. Do not force-stop it
    // while the launcher preview is enabled; the preview controller restarts playback
    // after the rest of the cleanup has completed.
    private static final String LIVE_PREVIEW_PLAYER_PACKAGE = "com.lemoniptv.lite";
    private static final Pattern SAFE_PACKAGE_NAME = Pattern.compile("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+");
    private static final Pattern CLEANED_COUNT = Pattern.compile("CLEANED:(\\d+)");

    private final Context context;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean cleaning = new AtomicBoolean(false);

    public MemoryCleaner(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public boolean isAutoCleanEnabled() {
        return prefs.getBoolean(KEY_AUTO_CLEAN_ENABLED, false);
    }

    public void setAutoCleanEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_AUTO_CLEAN_ENABLED, enabled).apply();
    }

    public Set<String> getWhiteList() {
        return new HashSet<>(prefs.getStringSet(KEY_WHITE_LIST, Collections.<String>emptySet()));
    }

    public void setWhiteList(Set<String> whiteList) {
        prefs.edit().putStringSet(KEY_WHITE_LIST, new HashSet<>(whiteList)).apply();
    }

    public void addToWhiteList(String packageName) {
        Set<String> set = getWhiteList();
        set.add(packageName);
        setWhiteList(set);
    }

    public void removeFromWhiteList(String packageName) {
        Set<String> set = getWhiteList();
        set.remove(packageName);
        setWhiteList(set);
    }

    public List<AppInfo> getInstalledApps() {
        List<AppInfo> apps = new ArrayList<>();
        PackageManager pm = context.getPackageManager();
        List<ApplicationInfo> installed = pm.getInstalledApplications(PackageManager.GET_META_DATA);
        for (ApplicationInfo appInfo : installed) {
            String pkg = appInfo.packageName;
            if (pm.getLaunchIntentForPackage(pkg) != null || pm.getLeanbackLaunchIntentForPackage(pkg) != null) {
                String label = appInfo.loadLabel(pm).toString();
                Drawable icon = appInfo.loadIcon(pm);
                apps.add(new AppInfo(pkg, label, icon));
            }
        }
        return apps;
    }

    public static class AppInfo {
        public final String packageName;
        public final String label;
        public final Drawable icon;

        public AppInfo(String packageName, String label, Drawable icon) {
            this.packageName = packageName;
            this.label = label;
            this.icon = icon;
        }
    }

    public interface CleanCallback {
        void onCleaned(long freedMb);
    }

    private static final class CleanResult {
        long availableMemoryIncreaseMb;
        int eligibleApps;
        int processedApps;
        boolean rootMode;
        boolean android14Restriction;
        boolean rootCommandFailed;
    }

    /** Runs in the background so that a large app list cannot block TV input. */
    public void cleanMemory(boolean showToast, CleanCallback callback) {
        // Automatic cleanup eligibility is decided by the launcher's visible desktop page.
        if (!cleaning.compareAndSet(false, true)) {
            if (showToast) {
                mainHandler.post(() -> Toast.makeText(context,
                        "正在清理运行内存，请稍候", Toast.LENGTH_SHORT).show());
            }
            if (callback != null) mainHandler.post(() -> callback.onCleaned(0));
            return;
        }

        Thread worker = new Thread(() -> {
            CleanResult result;
            try {
                result = doClean();
            } catch (Throwable error) {
                AppLog.e(error, "MemoryCleaner failed");
                result = new CleanResult();
            } finally {
                cleaning.set(false);
            }

            final CleanResult completed = result;
            if (showToast) {
                mainHandler.post(() -> Toast.makeText(context, buildResultMessage(completed), Toast.LENGTH_LONG).show());
            }
            if (callback != null) {
                mainHandler.post(() -> callback.onCleaned(completed.availableMemoryIncreaseMb));
            }
        }, "launcher-memory-cleaner");
        worker.setDaemon(true);
        worker.start();
    }

    private CleanResult doClean() {
        CleanResult result = new CleanResult();
        long before = getAvailableMemory();

        Set<String> exclusions = getWhiteList();
        exclusions.add(context.getPackageName());
        if (prefs.getBoolean(KEY_LIVE_PREVIEW_ENABLED, false)) {
            exclusions.add(LIVE_PREVIEW_PLAYER_PACKAGE);
            AppLog.i("Memory clean preserves live-preview companion package=%s", LIVE_PREVIEW_PLAYER_PACKAGE);
        }
        List<String> targets = getThirdPartyPackages(exclusions);
        result.eligibleApps = targets.size();

        if (!targets.isEmpty()) {
            boolean rootAvailable = RootShell.isRootAvailable();
            if (rootAvailable) {
                result.rootMode = true;
                RootShell.Result rootResult = forceStopWithRoot(targets);
                if (rootResult.ok()) {
                    result.processedApps = parseCleanedCount(rootResult.output, targets.size());
                } else {
                    result.rootCommandFailed = true;
                    result.rootMode = false;
                    AppLog.w("Root memory clean failed; falling back to ordinary cleanup: %s", rootResult.error);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        // On Android 14+, the ordinary API cannot stop other packages.
                        result.android14Restriction = true;
                        result.processedApps = 0;
                    } else {
                        result.processedApps = cleanWithoutRoot(targets);
                    }
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android 14 restricts this public API to the caller's own package.
                // Calling it for other packages would silently do nothing.
                result.android14Restriction = true;
                AppLog.w("Memory clean skipped for third-party apps: no root on Android 14+");
            } else {
                result.processedApps = cleanWithoutRoot(targets);
            }
        }

        try {
            Thread.sleep(1000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            AppLog.w(interrupted, "Interrupted while waiting for memory reclamation");
        }

        long after = getAvailableMemory();
        result.availableMemoryIncreaseMb = Math.max(0L, after - before);
        AppLog.i("Memory clean finished mode=%s eligible=%d processed=%d availableIncreaseMb=%d android14Restriction=%s",
                result.rootMode ? "root" : "ordinary", result.eligibleApps, result.processedApps,
                result.availableMemoryIncreaseMb, result.android14Restriction);
        return result;
    }

    /** Include every installed third-party package, not only currently reported processes. */
    private List<String> getThirdPartyPackages(Set<String> exclusions) {
        List<String> targets = new ArrayList<>();
        PackageManager pm = context.getPackageManager();
        List<ApplicationInfo> installed = pm.getInstalledApplications(0);
        for (ApplicationInfo info : installed) {
            if (info == null || info.packageName == null) continue;
            String packageName = info.packageName;
            if (exclusions.contains(packageName)) continue;
            if ((info.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                    || (info.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0) continue;
            if (!SAFE_PACKAGE_NAME.matcher(packageName).matches()) continue;
            targets.add(packageName);
        }
        Collections.sort(targets);
        return targets;
    }

    /** One root shell session, instead of starting su once for every package. */
    private RootShell.Result forceStopWithRoot(List<String> packages) {
        StringBuilder command = new StringBuilder(32 + packages.size() * 48);
        command.append("cleaned=0; ");
        for (String packageName : packages) {
            // Package names have already passed SAFE_PACKAGE_NAME, so shell metacharacters are impossible.
            command.append("if am force-stop '").append(packageName)
                    .append("' >/dev/null 2>&1; then cleaned=$((cleaned+1)); fi; ");
        }
        command.append("echo CLEANED:$cleaned");
        long timeoutMs = Math.min(60000L, Math.max(10000L, 5000L + packages.size() * 350L));
        return RootShell.exec(command.toString(), timeoutMs);
    }

    private int parseCleanedCount(String output, int fallback) {
        if (output == null) return fallback;
        Matcher matcher = CLEANED_COUNT.matcher(output);
        int count = 0;
        boolean found = false;
        while (matcher.find()) {
            found = true;
            try {
                count = Integer.parseInt(matcher.group(1));
            } catch (NumberFormatException ignored) {
                count = fallback;
            }
        }
        if (!found) return 0;
        return Math.max(0, Math.min(count, fallback));
    }

    /** Public Android API works for other packages only through Android 13. */
    private int cleanWithoutRoot(List<String> packages) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return 0;
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return 0;
        int processed = 0;
        for (String packageName : packages) {
            try {
                am.killBackgroundProcesses(packageName);
                processed++;
            } catch (SecurityException error) {
                AppLog.w(error, "No-root memory clean denied for package=%s", packageName);
            } catch (RuntimeException error) {
                AppLog.w(error, "No-root memory clean failed for package=%s", packageName);
            }
        }
        return processed;
    }

    private String buildResultMessage(CleanResult result) {
        if (result.android14Restriction) {
            if (result.rootCommandFailed) {
                return "Root 清理执行失败，请检查 Root 授权或 su 环境";
            }
            return "普通清理受 Android 14+ 限制，无法清理其他应用。/n 请授予 Root 权限使用完整清理";
        }
        if (result.eligibleApps == 0) {
            return "没有需要清理的第三方应用（白名单、本应用和系统应用已保留）";
        }
        String mode = result.rootMode ? "Root 清理" : "普通清理";
        if (result.rootCommandFailed) mode += "（Root 执行失败，已尝试普通模式）";
        return mode + "完成：处理 " + result.processedApps + "/" + result.eligibleApps
                + " 个第三方应用，释放 " + result.availableMemoryIncreaseMb + " MB";
    }

    private long getAvailableMemory() {
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (am != null) {
            am.getMemoryInfo(mi);
            return mi.availMem / (1024 * 1024);
        }
        return 0;
    }
}
