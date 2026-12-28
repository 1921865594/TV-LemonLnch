package com.LemonLnch.ui;

import android.content.Context;
import android.content.ContentValues;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.os.ParcelFileDescriptor;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.os.Build;
import android.os.Process;
import android.os.Handler;
import android.os.Looper;
import android.net.Uri;
import android.provider.MediaStore;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Checks and downloads the latest public GitHub release for LemonLnch. */
final class AppUpdateManager {
    // Settings > About checks this repository's public GitHub Releases.
    static final String RELEASES_PAGE_URL =
            "https://github.com/1921865594/TV-LemonLnch/releases";
    private static final String LATEST_RELEASE_API =
            "https://api.github.com/repos/1921865594/TV-LemonLnch/releases/latest";
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;
    private static final long MAX_APK_SIZE_BYTES = 350L * 1024L * 1024L;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "LemonLnch-Updater");
        thread.setDaemon(true);
        return thread;
    });
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    interface CheckCallback {
        void onComplete(CheckResult result);
    }

    interface DownloadCallback {
        void onProgress(int percent);
        void onDownloaded(Uri apkUri);
        void onError(String message);
    }

    static final class ReleaseInfo {
        final String version;
        final String tagName;
        final String releaseNotes;
        final String releasePageUrl;
        final String apkName;
        final String apkDownloadUrl;
        final String apkDigest;
        final String abi;

        ReleaseInfo(String version, String tagName, String releaseNotes,
                    String releasePageUrl, String apkName, String apkDownloadUrl,
                    String apkDigest, String abi) {
            this.version = version;
            this.tagName = tagName;
            this.releaseNotes = releaseNotes;
            this.releasePageUrl = releasePageUrl;
            this.apkName = apkName;
            this.apkDownloadUrl = apkDownloadUrl;
            this.apkDigest = apkDigest;
            this.abi = abi;
        }
    }

    static final class CheckResult {
        final boolean successful;
        final boolean updateAvailable;
        final String currentVersion;
        final ReleaseInfo release;
        final String errorMessage;

        private CheckResult(boolean successful, boolean updateAvailable,
                            String currentVersion, ReleaseInfo release, String errorMessage) {
            this.successful = successful;
            this.updateAvailable = updateAvailable;
            this.currentVersion = currentVersion;
            this.release = release;
            this.errorMessage = errorMessage;
        }

        static CheckResult failure(String currentVersion, String message) {
            return new CheckResult(false, false, currentVersion, null, message);
        }

        static CheckResult success(String currentVersion, ReleaseInfo release, boolean updateAvailable) {
            return new CheckResult(true, updateAvailable, currentVersion, release, null);
        }
    }

    void checkForUpdates(String currentVersion, CheckCallback callback) {
        executor.execute(() -> {
            CheckResult result;
            try {
                String currentAbi = getCurrentAbi();
                JSONObject json = getJson(LATEST_RELEASE_API);
                String tagName = json.optString("tag_name", "").trim();
                String releaseName = json.optString("name", "").trim();

                // Support both a semantic tag (v1.3) and a descriptive release title
                // (TV-LemonLnch v1.3_release).
                String version = extractVersionNumber(tagName);
                if (version == null) version = extractVersionNumber(releaseName);
                if (version == null) {
                    throw new IOException("GitHub Releases 的 tag_name/name 中没有可识别的版本号"
                            + "（tag_name=" + tagName + ", name=" + releaseName + "）");
                }

                boolean available = compareVersions(version, currentVersion) > 0;
                JSONArray assets = json.optJSONArray("assets");
                // Never fall back to another ABI or a universal APK. When a release
                // has no matching asset, still show the update dialog but offer the
                // Releases page instead of downloading an incompatible file.
                JSONObject apkAsset = available ? selectApkAsset(assets, currentAbi) : null;

                // Use the requested public Releases page as the user-facing link.
                String pageUrl = RELEASES_PAGE_URL;
                String notes = json.optString("body", "").trim();
                String apkName = apkAsset != null ? apkAsset.optString("name", "update.apk") : null;
                String apkUrl = apkAsset != null ? apkAsset.optString("browser_download_url", "") : null;
                String digest = apkAsset != null ? apkAsset.optString("digest", "") : null;
                if (apkUrl != null && apkUrl.trim().isEmpty()) apkUrl = null;
                // Include the extracted version when a release reuses a constant tag.
                String stableTagName = tagName.isEmpty() ? version
                        : (extractVersionNumber(tagName) == null ? tagName + "|" + version : tagName);
                ReleaseInfo release = new ReleaseInfo(version, stableTagName, notes, pageUrl,
                        apkName, apkUrl, digest == null ? "" : digest.trim(), currentAbi);
                result = CheckResult.success(currentVersion, release, available);
            } catch (Exception e) {
                result = CheckResult.failure(currentVersion, readableError(e));
            }

            CheckResult finalResult = result;
            mainHandler.post(() -> callback.onComplete(finalResult));
        });
    }

    void downloadRelease(Context context, ReleaseInfo release, long installedVersionCode,
                         DownloadCallback callback) {
        executor.execute(() -> {
            Uri destinationUri = null;
            File legacyPartialFile = null;
            File legacyFinalFile = null;
            OutputStream destinationOutput = null;
            boolean downloadCompleted = false;
            try {
                if (release == null || release.apkDownloadUrl == null) {
                    throw new IOException("此 GitHub Release 没有当前架构可下载的 APK 文件");
                }
                String runtimeAbi = getCurrentAbi();
                if (release.abi == null || !runtimeAbi.equals(release.abi)) {
                    throw new IOException("当前应用架构已变化，拒绝下载错误架构 APK（当前 "
                            + runtimeAbi + "，更新包 " + release.abi + "）");
                }
                if (!release.apkDownloadUrl.startsWith("https://")) {
                    throw new IOException("APK 下载地址不是安全的 HTTPS 地址");
                }

                String safeName = sanitizeFileName(release.apkName);
                if (!safeName.toLowerCase(Locale.US).endsWith(".apk")) safeName += ".apk";
                String displayName = "TV-LemonLnch-" + safeName;

                // Create the final destination in the shared public Download directory
                // BEFORE opening the network stream. No APK is downloaded to app cache.
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    Uri downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
                    String selection = MediaStore.Downloads.DISPLAY_NAME + "=? AND "
                            + MediaStore.Downloads.RELATIVE_PATH + "=?";
                    context.getContentResolver().delete(downloads, selection,
                            new String[]{displayName, Environment.DIRECTORY_DOWNLOADS + "/"});

                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, displayName);
                    values.put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive");
                    values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    values.put(MediaStore.Downloads.IS_PENDING, 1);
                    destinationUri = context.getContentResolver().insert(downloads, values);
                    if (destinationUri == null) {
                        throw new IOException("无法在公共 Download 目录创建安装包");
                    }
                    destinationOutput = context.getContentResolver().openOutputStream(destinationUri, "w");
                    if (destinationOutput == null) {
                        throw new IOException("无法写入公共 Download 目录");
                    }
                } else {
                    File publicDirectory = Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS);
                    if (!publicDirectory.exists() && !publicDirectory.mkdirs()) {
                        throw new IOException("无法创建公共 Download 目录");
                    }
                    legacyFinalFile = new File(publicDirectory, displayName);
                    legacyPartialFile = new File(publicDirectory, displayName + ".part");
                    if (legacyPartialFile.exists() && !legacyPartialFile.delete()) {
                        throw new IOException("无法清理上次未完成的下载文件");
                    }
                    if (legacyFinalFile.exists() && !legacyFinalFile.delete()) {
                        throw new IOException("无法替换 Download 目录中的旧安装包");
                    }
                    destinationOutput = new FileOutputStream(legacyPartialFile, false);
                }

                HttpURLConnection connection = openConnection(release.apkDownloadUrl, false);
                try {
                    int responseCode = connection.getResponseCode();
                    if (responseCode != HttpURLConnection.HTTP_OK) {
                        throw new IOException("APK 下载失败（HTTP " + responseCode + "）");
                    }
                    long contentLength = connection.getContentLengthLong();
                    if (contentLength > MAX_APK_SIZE_BYTES) {
                        throw new IOException("更新安装包超过允许的大小限制");
                    }

                    MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
                    long totalBytes = 0;
                    int lastReportedPercent = -1;
                    InputStream networkInput = new BufferedInputStream(connection.getInputStream());
                    OutputStream outputStream = destinationOutput;
                    destinationOutput = null;
                    try (InputStream input = networkInput;
                         OutputStream output = outputStream) {
                        byte[] buffer = new byte[64 * 1024];
                        int count;
                        while ((count = input.read(buffer)) != -1) {
                            totalBytes += count;
                            if (totalBytes > MAX_APK_SIZE_BYTES) {
                                throw new IOException("更新安装包超过允许的大小限制");
                            }
                            output.write(buffer, 0, count);
                            sha256.update(buffer, 0, count);
                            if (contentLength > 0) {
                                int percent = (int) Math.min(100L, totalBytes * 100L / contentLength);
                                if (percent != lastReportedPercent) {
                                    lastReportedPercent = percent;
                                    final int progress = percent;
                                    mainHandler.post(() -> callback.onProgress(progress));
                                }
                            }
                        }
                        output.flush();
                        if (output instanceof FileOutputStream) {
                            ((FileOutputStream) output).getFD().sync();
                        }
                    }

                    if (totalBytes <= 0 || (contentLength > 0 && totalBytes != contentLength)) {
                        throw new IOException("下载文件不完整，请重试");
                    }
                    verifyDigest(release.apkDigest, sha256.digest());

                    // On Android 10+, parse the APK through its MediaStore file descriptor.
                    // On Android 9, the temporary .part file is already in public Download.
                    PackageInfo downloadedInfo;
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        downloadedInfo = getPackageArchiveInfoFromUri(context, destinationUri);
                    } else {
                        if (!legacyPartialFile.renameTo(legacyFinalFile)) {
                            throw new IOException("无法完成 Download 目录中的安装包文件");
                        }
                        legacyPartialFile = null;
                        downloadedInfo = context.getPackageManager().getPackageArchiveInfo(
                                legacyFinalFile.getAbsolutePath(), 0);
                    }

                    if (downloadedInfo == null
                            || !context.getPackageName().equals(downloadedInfo.packageName)) {
                        throw new IOException("下载的 APK 不是本应用，已阻止安装");
                    }
                    if (downloadedInfo.getLongVersionCode() <= installedVersionCode) {
                        throw new IOException("下载的 APK 版本号没有高于当前版本，无法作为更新安装");
                    }
                    if (downloadedInfo.versionName != null
                            && compareVersions(downloadedInfo.versionName, release.version) < 0) {
                        throw new IOException("APK 内部版本号低于 GitHub Release 标记，已阻止安装");
                    }

                    // Verify the APK itself contains native libraries for this process ABI.
                    // This prevents a misnamed/wrong-architecture GitHub asset from being installed.
                    verifyApkArchitecture(context, destinationUri, legacyFinalFile, release.abi);

                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        ContentValues ready = new ContentValues();
                        ready.put(MediaStore.Downloads.IS_PENDING, 0);
                        int updated = context.getContentResolver().update(destinationUri, ready, null, null);
                        if (updated <= 0) throw new IOException("无法将安装包发布到公共 Download 目录");
                    }

                    downloadCompleted = true;
                    Uri publicApkUri = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
                            ? destinationUri
                            : FileProvider.getUriForFile(context,
                                    context.getPackageName() + ".fileprovider", legacyFinalFile);
                    mainHandler.post(() -> callback.onProgress(100));
                    mainHandler.post(() -> callback.onDownloaded(publicApkUri));
                } finally {
                    connection.disconnect();
                }
            } catch (Exception e) {
                String message = readableError(e);
                mainHandler.post(() -> callback.onError(message));
            } finally {
                if (destinationOutput != null) {
                    try { destinationOutput.close(); } catch (IOException ignored) { }
                }
                if (!downloadCompleted) {
                    if (destinationUri != null) {
                        // Remove the incomplete/invalid public Download item.
                        context.getContentResolver().delete(destinationUri, null, null);
                    }
                    if (legacyPartialFile != null && legacyPartialFile.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        legacyPartialFile.delete();
                    }
                    if (legacyFinalFile != null && legacyFinalFile.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        legacyFinalFile.delete();
                    }
                }
            }
        });
    }

    private PackageInfo getPackageArchiveInfoFromUri(Context context, Uri apkUri) throws IOException {
        if (apkUri == null) throw new IOException("Download 目录中的 APK 地址无效");

        // The MediaStore row was created by this app. On Android versions exposing
        // DATA for owned downloads, this resolves the real public Download file path.
        String[] projection = {MediaStore.MediaColumns.DATA};
        try (Cursor cursor = context.getContentResolver().query(apkUri, projection, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(MediaStore.MediaColumns.DATA);
                if (index >= 0 && !cursor.isNull(index)) {
                    String path = cursor.getString(index);
                    if (path != null && !path.isEmpty()) {
                        PackageInfo info = context.getPackageManager().getPackageArchiveInfo(path, 0);
                        if (info != null) return info;
                    }
                }
            }
        } catch (Exception ignored) {
            // Fall back to parsing via the open file descriptor below.
        }

        // No private cache copy is made: PackageManager reads the exact public
        // Download file through this still-open descriptor.
        try (ParcelFileDescriptor descriptor = context.getContentResolver()
                .openFileDescriptor(apkUri, "r")) {
            if (descriptor != null) {
                String descriptorPath = "/proc/self/fd/" + descriptor.getFd();
                PackageInfo info = context.getPackageManager().getPackageArchiveInfo(descriptorPath, 0);
                if (info != null) return info;
            }
        } catch (Exception ignored) {
            // Report a clear validation error below; never install an unverified archive.
        }
        throw new IOException("APK 已下载到公共 Download，但系统无法读取其安装信息，已阻止安装");
    }

    void shutdown() {
        executor.shutdownNow();
    }

    private JSONObject getJson(String address) throws Exception {
        HttpURLConnection connection = openConnection(address, true);
        try {
            int responseCode = connection.getResponseCode();
            if (responseCode != HttpURLConnection.HTTP_OK) {
                throw new IOException("GitHub API 请求失败（HTTP " + responseCode + "）");
            }
            StringBuilder response = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    connection.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) response.append(line);
            }
            return new JSONObject(response.toString());
        } finally {
            connection.disconnect();
        }
    }

    private HttpURLConnection openConnection(String address, boolean apiRequest) throws Exception {
        URL url = new URL(address);
        if (!"https".equalsIgnoreCase(url.getProtocol())) {
            throw new IOException("仅允许使用 HTTPS 连接更新服务器");
        }
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", "TV-LemonLnch-Android-Updater");
        if (apiRequest) {
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        }
        return connection;
    }

    /**
     * Detect the ABI used by this installed app process rather than simply choosing
     * the device's first supported ABI. A 32-bit app running on a 64-bit device must
     * receive the armeabi-v7a split so PackageInstaller can update it in place.
     */
    private static String getCurrentAbi() throws IOException {
        boolean process64Bit = Process.is64Bit();
        String[] supported = Build.SUPPORTED_ABIS;
        if (process64Bit) {
            for (String abi : supported) {
                if ("arm64-v8a".equalsIgnoreCase(abi)) return "arm64-v8a";
            }
        } else {
            for (String abi : supported) {
                if ("armeabi-v7a".equalsIgnoreCase(abi)) return "armeabi-v7a";
            }
        }
        throw new IOException("当前应用进程不是受支持的 ARM 架构（仅支持 arm64-v8a / armeabi-v7a）");
    }

    /** Selects only an APK whose filename explicitly identifies the current ABI. */
    private JSONObject selectApkAsset(JSONArray assets, String requiredAbi) {
        if (assets == null || assets.length() == 0 || requiredAbi == null) return null;
        JSONObject selected = null;
        int selectedScore = Integer.MIN_VALUE;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) continue;
            String name = asset.optString("name", "").trim();
            String lower = name.toLowerCase(Locale.US);
            if (!lower.endsWith(".apk") || !assetMatchesAbi(lower, requiredAbi)) continue;

            // Prefer release builds over debug builds when both exist for one ABI.
            int score = 100;
            if (lower.contains("release")) score += 20;
            if (lower.contains("debug")) score -= 20;
            if (score > selectedScore) {
                selected = asset;
                selectedScore = score;
            }
        }
        return selected;
    }

    private boolean assetMatchesAbi(String fileName, String requiredAbi) {
        boolean hasArm64 = fileName.contains("arm64-v8a")
                || fileName.contains("arm64") || fileName.contains("aarch64");
        boolean hasArmV7 = fileName.contains("armeabi-v7a")
                || fileName.contains("armv7") || fileName.contains("arm32-v7a");
        if (hasArm64 && hasArmV7) return false;
        return "arm64-v8a".equals(requiredAbi) ? hasArm64
                : "armeabi-v7a".equals(requiredAbi) && hasArmV7;
    }

    /**
     * Reads the APK from its public Download URI/file and checks lib/<abi>/*.so entries.
     * No private cache copy is created.
     */
    private void verifyApkArchitecture(Context context, Uri apkUri, File legacyFile,
                                       String expectedAbi) throws IOException {
        InputStream source;
        if (legacyFile != null) {
            source = new FileInputStream(legacyFile);
        } else {
            if (apkUri == null) throw new IOException("无法验证下载 APK 的 CPU 架构");
            source = context.getContentResolver().openInputStream(apkUri);
            if (source == null) throw new IOException("无法读取 Download 目录中的 APK 以验证 CPU 架构");
        }

        boolean foundExpectedNativeLibrary = false;
        boolean foundOtherAbiNativeLibrary = false;
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(source))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String entryName = entry.getName();
                if (entryName.startsWith("lib/") && entryName.endsWith(".so")) {
                    String expectedPrefix = "lib/" + expectedAbi + "/";
                    if (entryName.startsWith(expectedPrefix)) {
                        foundExpectedNativeLibrary = true;
                    } else {
                        foundOtherAbiNativeLibrary = true;
                    }
                }
                zip.closeEntry();
            }
        }
        if (foundOtherAbiNativeLibrary || !foundExpectedNativeLibrary) {
            throw new IOException("下载的 APK 原生库架构与当前应用不匹配（需要 "
                    + expectedAbi + "），已阻止安装");
        }
    }

    private static String sanitizeFileName(String name) {
        String value = name == null ? "update.apk" : name.trim();
        value = value.replaceAll("[^A-Za-z0-9._-]", "_");
        if (value.isEmpty() || value.equals(".") || value.equals("..")) return "update.apk";
        return value;
    }

    private static void verifyDigest(String expectedDigest, byte[] actualDigest) throws IOException {
        if (expectedDigest == null || expectedDigest.trim().isEmpty()) return;
        String expected = expectedDigest.trim();
        int separator = expected.indexOf(':');
        String algorithm = separator >= 0 ? expected.substring(0, separator) : "sha256";
        String hex = separator >= 0 ? expected.substring(separator + 1) : expected;
        if (!"sha256".equalsIgnoreCase(algorithm) || hex.length() != 64) {
            throw new IOException("GitHub 提供的安装包摘要格式不受支持");
        }
        String actual = toHex(actualDigest);
        if (!actual.equalsIgnoreCase(hex)) {
            throw new IOException("安装包 SHA-256 校验失败，已阻止安装");
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) builder.append(String.format(Locale.US, "%02x", value & 0xff));
        return builder.toString();
    }

    private static String readableError(Exception error) {
        if (error == null) return "未知错误";
        String message = error.getMessage();
        if (message == null || message.trim().isEmpty()) return error.getClass().getSimpleName();
        return message;
    }

    /**
     * Extracts a semantic version from either a plain tag ("v1.2") or a
     * descriptive release title ("TV-LemonLnch v1.2_release"). Returns null
     * when the input contains no dotted numeric version.
     */
    private static String extractVersionNumber(String value) {
        if (value == null || value.trim().isEmpty()) return null;
        Pattern pattern = Pattern.compile(
                "(?i)(?:^|[^A-Za-z0-9])v?(\\d+(?:\\.\\d+)+(?:[-_][A-Za-z0-9][A-Za-z0-9.-]*)?)");
        Matcher matcher = pattern.matcher(value.trim());
        return matcher.find() ? matcher.group(1) : null;
    }

    /** Semantic numeric comparison; accepts tags such as v1.2, 1.2.0 and v1.10. */
    static int compareVersions(String left, String right) {
        VersionParts a = parseVersion(left);
        VersionParts b = parseVersion(right);
        if (a == null && b == null) return 0;
        if (a == null) return -1;
        if (b == null) return 1;

        int length = Math.max(a.numbers.size(), b.numbers.size());
        for (int i = 0; i < length; i++) {
            BigInteger av = i < a.numbers.size() ? a.numbers.get(i) : BigInteger.ZERO;
            BigInteger bv = i < b.numbers.size() ? b.numbers.get(i) : BigInteger.ZERO;
            int compare = av.compareTo(bv);
            if (compare != 0) return compare;
        }
        if (a.preRelease.isEmpty() && !b.preRelease.isEmpty()) return 1;
        if (!a.preRelease.isEmpty() && b.preRelease.isEmpty()) return -1;
        return a.preRelease.compareToIgnoreCase(b.preRelease);
    }

    private static VersionParts parseVersion(String version) {
        if (version == null) return null;
        Matcher matcher = Pattern.compile("(?i)(\\d+(?:\\.\\d+)*)(.*)").matcher(version.trim());
        if (!matcher.find()) return null;
        String[] tokens = matcher.group(1).split("\\.");
        List<BigInteger> numbers = new ArrayList<>();
        try {
            for (String token : tokens) numbers.add(new BigInteger(token));
        } catch (NumberFormatException e) {
            return null;
        }
        String suffix = matcher.group(2) == null ? "" : matcher.group(2).trim();
        if (suffix.startsWith("+") || suffix.isEmpty()) suffix = "";
        return new VersionParts(numbers, suffix);
    }

    private static final class VersionParts {
        final List<BigInteger> numbers;
        final String preRelease;

        VersionParts(List<BigInteger> numbers, String preRelease) {
            this.numbers = numbers;
            this.preRelease = preRelease;
        }
    }
}
