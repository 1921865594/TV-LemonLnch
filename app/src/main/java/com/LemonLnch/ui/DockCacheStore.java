package com.LemonLnch.ui;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URISyntaxException;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Independent persistent cache for the five home-screen Dock shortcuts.
 * The Dock can be rendered from this cache before the full installed-app scan completes.
 */
final class DockCacheStore {
    private static final String PREFS_NAME = "dock_app_icon_cache_v1";
    private static final String KEY_PACKAGES = "cached_packages";
    private static final String KEY_PREFIX = "app.";
    private static final int SLOT_COUNT = 5;
    private static final int ICON_SIZE = 128;

    private DockCacheStore() { }

    static Map<String, MainActivity.AppEntry> loadPinnedEntries(MainActivity activity) {
        Map<String, MainActivity.AppEntry> result = new HashMap<>();
        SharedPreferences cache = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        File iconDir = getIconDirectory(activity);

        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            String packageName = activity.prefs.getString("dock_slot_" + slot, "");
            if (TextUtils.isEmpty(packageName) || result.containsKey(packageName)) continue;

            String prefix = keyPrefix(packageName);
            String label = cache.getString(prefix + "label", packageName);
            String launchUri = cache.getString(prefix + "launch_uri", null);
            long lastUpdateTime = cache.getLong(prefix + "last_update", -1L);
            String iconName = cache.getString(prefix + "icon_file", iconFileName(packageName));

            Intent launchIntent = parseLaunchIntent(launchUri, packageName);
            if (launchIntent == null) continue;
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

            Bitmap iconBitmap = null;
            try {
                iconBitmap = BitmapFactory.decodeFile(new File(iconDir, iconName).getAbsolutePath());
            } catch (RuntimeException ignored) {
                // A missing/corrupt icon must not prevent the home screen from being displayed.
            }
            Drawable icon = iconBitmap == null ? null
                    : new BitmapDrawable(activity.getResources(), iconBitmap);

            result.put(packageName, new MainActivity.AppEntry(packageName, label, launchIntent,
                    null, null, icon, Integer.MIN_VALUE, lastUpdateTime));
        }
        return result;
    }

    /** Runs on a worker thread. Only the currently pinned shortcuts are persisted. */
    static void savePinnedEntries(MainActivity activity, List<MainActivity.AppEntry> entries) {
        if (activity == null || entries == null) return;

        Map<String, MainActivity.AppEntry> byPackage = new HashMap<>();
        for (MainActivity.AppEntry entry : entries) {
            if (entry != null && !entry.isFolder && !TextUtils.isEmpty(entry.packageName)) {
                byPackage.put(entry.packageName, entry);
            }
        }

        Set<String> pinnedPackages = new HashSet<>();
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            String packageName = activity.prefs.getString("dock_slot_" + slot, "");
            if (!TextUtils.isEmpty(packageName)) pinnedPackages.add(packageName);
        }

        SharedPreferences cache = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        Set<String> oldPackages = new HashSet<>(cache.getStringSet(KEY_PACKAGES, Collections.emptySet()));
        File iconDir = getIconDirectory(activity);
        if (!iconDir.exists() && !iconDir.mkdirs()) return;

        SharedPreferences.Editor editor = cache.edit();
        Set<String> successfullyCached = new HashSet<>();

        for (String packageName : pinnedPackages) {
            MainActivity.AppEntry entry = byPackage.get(packageName);
            String prefix = keyPrefix(packageName);
            if (entry == null || entry.launchIntent == null) {
                removeEntry(editor, iconDir, cache, packageName);
                continue;
            }

            String launchUri;
            try {
                launchUri = entry.launchIntent.toUri(0);
            } catch (RuntimeException e) {
                continue;
            }

            String iconName = iconFileName(packageName);
            File iconFile = new File(iconDir, iconName);
            long previousUpdateTime = cache.getLong(prefix + "last_update", -1L);
            boolean iconReady = iconFile.isFile() && iconFile.length() > 0;
            boolean iconNeedsRefresh = !iconReady || previousUpdateTime != entry.lastUpdateTime;
            boolean iconMatchesCurrentVersion = !iconNeedsRefresh && iconReady;
            if (iconNeedsRefresh) {
                Bitmap bitmap = drawableToBitmap(activity, entry);
                if (bitmap != null) {
                    boolean written = writeBitmapAtomically(bitmap, iconFile);
                    if (!bitmap.isRecycled()) bitmap.recycle();
                    if (written) {
                        iconReady = true;
                        iconMatchesCurrentVersion = true;
                    }
                }
            }

            editor.putString(prefix + "label", entry.label == null ? packageName : entry.label);
            editor.putString(prefix + "launch_uri", launchUri);
            // Keep the old timestamp if icon persistence failed, so the next pass retries it.
            editor.putLong(prefix + "last_update",
                    iconMatchesCurrentVersion ? entry.lastUpdateTime : previousUpdateTime);
            if (iconReady) editor.putString(prefix + "icon_file", iconName);
            successfullyCached.add(packageName);
        }

        // Remove stale records for shortcuts that were unpinned or uninstalled.
        for (String oldPackage : oldPackages) {
            if (!pinnedPackages.contains(oldPackage)) {
                removeEntry(editor, iconDir, cache, oldPackage);
            }
        }
        editor.putStringSet(KEY_PACKAGES, successfullyCached);
        editor.commit();
    }

    private static void removeEntry(SharedPreferences.Editor editor, File iconDir,
                                    SharedPreferences cache, String packageName) {
        String prefix = keyPrefix(packageName);
        editor.remove(prefix + "label");
        editor.remove(prefix + "launch_uri");
        editor.remove(prefix + "last_update");
        editor.remove(prefix + "icon_file");
        new File(iconDir, cache.getString(prefix + "icon_file", iconFileName(packageName))).delete();
    }

    private static Intent parseLaunchIntent(String launchUri, String packageName) {
        if (!TextUtils.isEmpty(launchUri)) {
            try {
                return Intent.parseUri(launchUri, 0);
            } catch (URISyntaxException | RuntimeException ignored) {
                // Fall through to a package-scoped launcher intent.
            }
        }
        Intent fallback = new Intent(Intent.ACTION_MAIN);
        fallback.addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        fallback.setPackage(packageName);
        return fallback;
    }

    private static Bitmap drawableToBitmap(Context context, MainActivity.AppEntry entry) {
        Drawable source = entry.icon;
        if (source == null && entry.info != null) {
            try {
                source = entry.info.loadIcon(context.getPackageManager());
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        if (source == null) return null;

        Drawable drawable = source;
        Drawable.ConstantState state = source.getConstantState();
        if (state != null) drawable = state.newDrawable(context.getResources()).mutate();

        Bitmap bitmap = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Rect oldBounds = new Rect(drawable.getBounds());
        try {
            drawable.setBounds(0, 0, ICON_SIZE, ICON_SIZE);
            drawable.draw(canvas);
        } catch (RuntimeException e) {
            bitmap.recycle();
            return null;
        } finally {
            drawable.setBounds(oldBounds);
        }
        return bitmap;
    }

    private static boolean writeBitmapAtomically(Bitmap bitmap, File target) {
        File temp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (BufferedOutputStream output = new BufferedOutputStream(new FileOutputStream(temp))) {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                temp.delete();
                return false;
            }
            output.flush();
        } catch (IOException | RuntimeException e) {
            temp.delete();
            return false;
        }
        if (target.exists() && !target.delete()) {
            temp.delete();
            return false;
        }
        return temp.renameTo(target);
    }

    private static File getIconDirectory(Context context) {
        return new File(context.getFilesDir(), "dock-shortcut-icons");
    }

    private static String keyPrefix(String packageName) {
        return KEY_PREFIX + packageName + ".";
    }

    private static String iconFileName(String packageName) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(packageName.getBytes("UTF-8"));
            StringBuilder name = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                name.append(Character.forDigit((value >> 4) & 0x0f, 16));
                name.append(Character.forDigit(value & 0x0f, 16));
            }
            return name + ".png";
        } catch (Exception ignored) {
            return Integer.toHexString(packageName.hashCode()) + ".png";
        }
    }
}
