package com.LemonLnch.service;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.text.TextUtils;
import android.widget.Toast;

import com.weekd.miracastreceiver.util.AppLog;

/**
 * Receives PackageInstaller status through a system-launched Activity PendingIntent.
 *
 * STATUS_PENDING_USER_ACTION is not a final result. This visible Activity launches the
 * exact platform-provided confirmation Intent with startActivity(), then waits for the
 * independent PackageInstaller final status. It never treats Activity return codes as
 * installation results.
 */
public class ApkInstallStatusActivity extends Activity {
    public static final String ACTION_INSTALL_STATUS = "com.lemonlnch.action.APK_INSTALL_STATUS";

    private static final String PREFS_NAME = "launcher_settings";
    private static final String KEY_SESSION_ID_UPDATE = "apk_install_package_session_id";
    private static final String KEY_SESSION_ID_TRANSFER = "file_transfer_apk_install_package_session_id";
    private static final String KEY_RESULT_PENDING_UPDATE = "apk_install_result_pending";
    private static final String KEY_RESULT_MESSAGE_UPDATE = "apk_install_result_message";
    private static final String KEY_RESULT_IS_UPDATE = "apk_install_result_is_update";
    private static final String KEY_LAST_CONFIRM_LAUNCH_SESSION_UPDATE = "apk_pending_user_action_launched_session_id";
    private static final String KEY_LAST_CONFIRM_LAUNCH_SESSION_TRANSFER = "file_transfer_apk_pending_user_action_launched_session_id";

    private static final long CONFIRMATION_LAUNCH_FALLBACK_MS = 2200L;
    private static final long RETURNED_INSTALLER_PROMPT_MS = 1200L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Intent pendingConfirmationIntent;
    private SharedPreferences installPrefs;
    private int currentSessionId = -1;
    private boolean currentIsUpdate;
    private boolean awaitingUserAction;
    private boolean launchAttempted;
    private boolean launchInProgress;
    private boolean leftForExternalInstaller;
    private boolean activityResumed;
    private TextView waitingMessageView;
    private Button retryInstallerButton;
    private String pendingFallbackMessage;

    private final Runnable launchFallback = () -> {
        if (!awaitingUserAction || isFinishing() || isDestroyed() || !activityResumed
                || leftForExternalInstaller) {
            return;
        }
        AppLog.w("PackageInstaller confirmation did not take foreground session=%d; expose non-modal retry",
                currentSessionId);
        showManualRetry(
                "系统已接收安装请求，但确认界面没有持续显示。"
                        + "请先检查系统安装提示；若没有出现安装窗口，再点击下方按钮重新打开。 ");
    };

    private final Runnable returnedInstallerCheck = () -> {
        if (!awaitingUserAction || isFinishing() || isDestroyed() || !activityResumed) {
            return;
        }
        AppLog.w("Returned from installer without final PackageInstaller status session=%d",
                currentSessionId);
        // Do not place a modal dialog over the system package-installer UI. Some OEM
        // InstallStart activities return to the caller while showing confirmation as
        // a system-owned dialog/window. A modal app dialog can cover that confirmation.
        showManualRetry(
                "系统安装器已被调用，但尚未收到最终安装结果。"
                        + "请检查是否有系统安装确认窗口；如果没有显示，再点击下方按钮重新打开。");
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        installPrefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        createWaitingView();
        handleStatus(getIntent());
    }

    private String sessionIdKey(boolean isUpdate) {
        return isUpdate ? KEY_SESSION_ID_UPDATE : KEY_SESSION_ID_TRANSFER;
    }

    private String lastConfirmSessionKey(boolean isUpdate) {
        return isUpdate ? KEY_LAST_CONFIRM_LAUNCH_SESSION_UPDATE
                : KEY_LAST_CONFIRM_LAUNCH_SESSION_TRANSFER;
    }

    private String lastConfirmAtKey(boolean isUpdate) {
        return isUpdate ? "apk_system_installer_last_launch_at"
                : "file_transfer_apk_system_installer_last_launch_at";
    }

    private String resultPendingKey(boolean isUpdate) {
        return isUpdate ? KEY_RESULT_PENDING_UPDATE : "file_transfer_apk_install_result_pending";
    }

    private String resultMessageKey(boolean isUpdate) {
        return isUpdate ? KEY_RESULT_MESSAGE_UPDATE : "file_transfer_apk_install_result_message";
    }

    private String stagedCachePathKey(boolean isUpdate) {
        return isUpdate ? "apk_pending_installer_cache_path" : "file_transfer_apk_installer_cache_path";
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        int incomingSessionId = extractSessionId(intent);
        int incomingStatus = intent == null
                ? PackageInstaller.STATUS_FAILURE
                : intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        // Ignore only a repeated PENDING_USER_ACTION callback for the same session.
        // A later SUCCESS/FAILURE callback for that same session is the actual install
        // result and must always be processed; the old check accidentally discarded it.
        if (awaitingUserAction && pendingConfirmationIntent != null
                && incomingSessionId >= 0 && incomingSessionId == currentSessionId
                && incomingStatus == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            AppLog.w("Ignoring duplicate pending-user-action callback on active status Activity session=%d",
                    currentSessionId);
            return;
        }
        handleStatus(intent);
    }

    private int extractSessionId(Intent intent) {
        if (intent == null) return -1;
        int sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        if (sessionId >= 0) return sessionId;

        // Some Android TV PackageInstaller builds omit EXTRA_SESSION_ID from the
        // PendingIntent extras but preserve the unique session id in the callback URI.
        if (intent.getData() != null) {
            try {
                String segment = intent.getData().getLastPathSegment();
                if (!TextUtils.isEmpty(segment)) return Integer.parseInt(segment);
            } catch (NumberFormatException ignored) {
                AppLog.w("Unable to parse PackageInstaller session id from callback URI: %s",
                        intent.getDataString());
            }
        }
        return -1;
    }

    @Override
    protected void onPostResume() {
        super.onPostResume();
        activityResumed = true;
        if (awaitingUserAction && pendingConfirmationIntent != null && !launchAttempted) {
            mainHandler.postDelayed(() -> launchConfirmationIntent(false), 250L);
        } else if (awaitingUserAction && !TextUtils.isEmpty(pendingFallbackMessage)) {
            String message = pendingFallbackMessage;
            pendingFallbackMessage = null;
            showManualRetry(message);
        }
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        if (awaitingUserAction && launchInProgress) {
            leftForExternalInstaller = true;
            AppLog.i("PackageInstaller confirmation Activity took foreground session=%d",
                    currentSessionId);
        }
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        if (awaitingUserAction && leftForExternalInstaller) {
            leftForExternalInstaller = false;
            launchInProgress = false;
            mainHandler.removeCallbacks(launchFallback);
            mainHandler.postDelayed(returnedInstallerCheck, RETURNED_INSTALLER_PROMPT_MS);
        }
    }

    private void handleStatus(Intent intent) {
        if (intent == null || !ACTION_INSTALL_STATUS.equals(intent.getAction())) {
            AppLog.w("PackageInstaller status activity launched without expected action");
            finish();
            return;
        }

        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE);
        String statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        int sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        if (sessionId < 0 && intent.getData() != null) {
            try {
                sessionId = Integer.parseInt(intent.getData().getLastPathSegment());
            } catch (Exception ignored) { }
        }
        SharedPreferences prefs = installPrefs != null
                ? installPrefs : getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        // The callback carries the flow explicitly. Never infer file transfer from the
        // updater's apk_pending_install_is_update flag; that was the old cross-flow bug.
        boolean isUpdate = intent.hasExtra("is_update_install")
                ? intent.getBooleanExtra("is_update_install", false)
                : prefs.getBoolean("apk_pending_install_is_update", false);
        currentIsUpdate = isUpdate;
        String sessionKey = sessionIdKey(isUpdate);
        int activeSessionId = prefs.getInt(sessionKey, -1);

        // Match the callback only against the session id for this flow. It is a result
        // correlation value, never a gate that prevents another installation request.
        if (sessionId < 0 || activeSessionId < 0 || sessionId != activeSessionId) {
            AppLog.w("Ignoring unmatched/stale PackageInstaller callback flow=%s callbackSession=%d recordedSession=%d",
                    isUpdate ? "self-update" : "file-transfer", sessionId, activeSessionId);
            finish();
            return;
        }

        // This ID only correlates this system callback to the flow that created it.
        // It never prevents MainActivity from starting another installation.
        currentSessionId = sessionId;
        String lastConfirmSessionKey = lastConfirmSessionKey(isUpdate);
        String lastConfirmAtKey = lastConfirmAtKey(isUpdate);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            int previouslyLaunchedSession = prefs.getInt(lastConfirmSessionKey, -1);
            long previousLaunchAt = prefs.getLong(lastConfirmAtKey, 0L);
            long sincePreviousLaunch = previousLaunchAt > 0L
                    ? Math.max(0L, System.currentTimeMillis() - previousLaunchAt) : Long.MAX_VALUE;
            // A second Activity PendingIntent can arrive while the system installer is
            // already above the first status Activity. Finishing this duplicate instance
            // reveals the installer underneath instead of putting a second waiting screen
            // over it. The 30-second window only suppresses duplicate delivery, not a later
            // user-initiated retry.
            if (previouslyLaunchedSession == currentSessionId && sincePreviousLaunch < 30_000L
                    && !awaitingUserAction) {
                AppLog.w("Finishing duplicate PackageInstaller status Activity to uncover confirmation UI session=%d elapsedMs=%d",
                        currentSessionId, sincePreviousLaunch);
                finish();
                return;
            }
        }
        AppLog.i("PackageInstaller Activity callback session=%d status=%d message=%s action=%s data=%s",
                currentSessionId, status, statusMessage == null ? "" : statusMessage,
                intent.getAction(), intent.getDataString());

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            if (awaitingUserAction && currentSessionId == (sessionId >= 0 ? sessionId : activeSessionId)
                    && pendingConfirmationIntent != null) {
                AppLog.i("Ignoring duplicate pending-user-action callback session=%d", currentSessionId);
                return;
            }
            Intent confirmation = getConfirmationIntent(intent);
            if (confirmation == null) {
                AppLog.e("PackageInstaller pending-user-action has no EXTRA_INTENT session=%d extras=%s",
                        currentSessionId, intent.getExtras() == null
                                ? "null" : intent.getExtras().keySet().toString());
                awaitingUserAction = true;
                launchAttempted = true;
                pendingConfirmationIntent = null;
                pendingFallbackMessage = "系统安装器要求用户确认，但没有返回可启动的确认界面。"
                        + "请检查设备的系统安装器是否可用；当前无法自动打开确认窗口。";
                return;
            }

            pendingConfirmationIntent = new Intent(confirmation);
            awaitingUserAction = true;
            launchInProgress = false;
            leftForExternalInstaller = false;
            currentSessionId = sessionId >= 0 ? sessionId : activeSessionId;
            currentIsUpdate = isUpdate;
            int previousLaunchSession = prefs.getInt(lastConfirmSessionKey, -1);
            boolean confirmationAlreadyLaunched = previousLaunchSession == currentSessionId;
            launchAttempted = confirmationAlreadyLaunched;

            // Persist the waiting state before displaying or launching the system UI.
            // A repeated status PendingIntent must not create an automatic launch loop.
            prefs.edit()
                    .putLong(lastConfirmAtKey, System.currentTimeMillis())
                    .commit();

            logConfirmationIntent(pendingConfirmationIntent);
            if (confirmationAlreadyLaunched) {
                pendingFallbackMessage = "系统已收到安装请求，但确认界面此前已启动并返回。"
                        + "请检查是否有系统安装提示；如没有，再点击下方按钮重新打开安装器。";
                showWaitingMessage(pendingFallbackMessage);
                showRetryButton(true);
                AppLog.w("Confirmation UI already launched for session=%d; no automatic relaunch",
                        currentSessionId);
            } else {
                showWaitingMessage("正在打开 Android 系统安装确认界面…");
            }
            Toast.makeText(this, "请在 Android 系统安装界面确认安装", Toast.LENGTH_LONG).show();
            if (activityResumed && !confirmationAlreadyLaunched) {
                mainHandler.postDelayed(() -> launchConfirmationIntent(false), 250L);
            }
            return;
        }

        awaitingUserAction = false;
        pendingConfirmationIntent = null;
        showRetryButton(false);
        mainHandler.removeCallbacks(launchFallback);
        mainHandler.removeCallbacks(returnedInstallerCheck);
        if (status == PackageInstaller.STATUS_SUCCESS) {
            finishInstall(true, currentIsUpdate, "安装成功", currentSessionId);
            return;
        }
        finishInstall(false, currentIsUpdate,
                buildFailureMessage(status, statusMessage), currentSessionId);
    }

    /**
     * Converts PackageInstaller status codes into a user-readable failure reason.
     * Keep this mapping local to the status Activity so update and file-transfer
     * callbacks can report their own final result without depending on MainActivity.
     */
    private String buildFailureMessage(int status, String systemMessage) {
        String reason;
        switch (status) {
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                reason = "安装被系统策略或未知来源权限阻止";
                break;
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                reason = "安装已取消";
                break;
            case PackageInstaller.STATUS_FAILURE_INVALID:
                reason = "APK 无效、损坏或签名不正确";
                break;
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
                reason = "应用冲突或签名与已安装版本不一致";
                break;
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                reason = "设备存储空间不足";
                break;
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                reason = "应用与当前设备或 Android 版本不兼容";
                break;
            case PackageInstaller.STATUS_FAILURE_TIMEOUT:
                reason = "系统安装超时";
                break;
            default:
                reason = "系统安装失败，状态码=" + status;
                break;
        }
        if (!TextUtils.isEmpty(systemMessage)) {
            String detail = systemMessage.trim();
            if (!detail.isEmpty()) reason += "；系统原因：" + detail;
        }
        return reason;
    }

    /** Returns a non-empty diagnostic message for an exception. */
    private String safeMessage(Exception error) {
        if (error == null) return "未知错误";
        String message = error.getMessage();
        if (message != null) {
            message = message.trim();
            if (!message.isEmpty()) return message;
        }
        String type = error.getClass().getSimpleName();
        return type == null || type.trim().isEmpty() ? "未知错误" : type;
    }

    @SuppressWarnings("deprecation")
    private Intent getConfirmationIntent(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
        }
        return intent.getParcelableExtra(Intent.EXTRA_INTENT);
    }

    private void logConfirmationIntent(Intent confirmation) {
        String component = confirmation.getComponent() == null
                ? "implicit" : confirmation.getComponent().flattenToShortString();
        String packageName = confirmation.getPackage();
        ResolveInfo resolved = null;
        try {
            resolved = getPackageManager().resolveActivity(
                    confirmation, PackageManager.MATCH_DEFAULT_ONLY);
        } catch (Exception error) {
            AppLog.w(error, "Unable to resolve PackageInstaller confirmation intent");
        }
        String resolvedName = resolved == null || resolved.activityInfo == null
                ? "unresolved"
                : resolved.activityInfo.packageName + "/" + resolved.activityInfo.name;
        AppLog.i("PackageInstaller confirmation intent session=%d action=%s component=%s package=%s data=%s flags=0x%s resolved=%s",
                currentSessionId, confirmation.getAction(), component,
                packageName == null ? "" : packageName,
                confirmation.getDataString(),
                Integer.toHexString(confirmation.getFlags()), resolvedName);
    }

    private void launchConfirmationIntent(boolean userInitiated) {
        if (!awaitingUserAction || pendingConfirmationIntent == null
                || isFinishing() || isDestroyed()) {
            return;
        }
        if (launchInProgress) return;

        // Android's PackageInstaller contract supplies the confirmation Intent in
        // EXTRA_INTENT. Launch that exact Intent with startActivity(); do not use
        // startActivityForResult(). Several OEM InstallStart trampoline Activities
        // return RESULT_OK almost immediately without completing or displaying the
        // actual installation UI, which previously triggered a false retry loop.
        Intent confirmation = new Intent(pendingConfirmationIntent);
        launchAttempted = true;
        launchInProgress = true;
        installPrefs.edit().putInt(lastConfirmSessionKey(currentIsUpdate), currentSessionId)
                .putLong(lastConfirmAtKey(currentIsUpdate), System.currentTimeMillis()).commit();
        AppLog.i("Launching PackageInstaller confirmation session=%d userInitiated=%s flags=0x%s",
                currentSessionId, userInitiated, Integer.toHexString(confirmation.getFlags()));
        showWaitingMessage("正在打开 Android 系统安装确认界面…");
        showRetryButton(false);
        try {
            // Use the exact Intent supplied by PackageInstaller. Do not request an
            // Activity result: OEM InstallStart trampolines may return immediately,
            // and that return code is not the installation result.
            startActivity(confirmation);
            mainHandler.removeCallbacks(launchFallback);
            mainHandler.postDelayed(launchFallback, CONFIRMATION_LAUNCH_FALLBACK_MS);
        } catch (Exception error) {
            launchInProgress = false;
            AppLog.e(error, "Unable to open PackageInstaller confirmation UI session=%d",
                    currentSessionId);
            showManualRetry("无法打开系统安装确认界面：" + safeMessage(error)
                    + "。请点击下方按钮重试。");
        }
    }

    private void createWaitingView() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(dp(32), dp(24), dp(32), dp(24));
        root.setBackgroundColor(Color.rgb(24, 28, 34));
        TextView title = new TextView(this);
        title.setText("等待系统确认安装");
        title.setTextColor(Color.WHITE);
        title.setTextSize(24);
        title.setGravity(Gravity.CENTER);
        root.addView(title, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        waitingMessageView = new TextView(this);
        waitingMessageView.setTextColor(Color.LTGRAY);
        waitingMessageView.setTextSize(17);
        waitingMessageView.setGravity(Gravity.CENTER);
        waitingMessageView.setPadding(0, dp(18), 0, dp(22));
        root.addView(waitingMessageView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        retryInstallerButton = new Button(this);
        retryInstallerButton.setText("重新打开系统安装器");
        retryInstallerButton.setVisibility(View.GONE);
        retryInstallerButton.setOnClickListener(view -> {
            if (pendingConfirmationIntent == null) {
                showWaitingMessage("系统没有提供可重新启动的安装确认 Intent，请返回并重新发起安装。");
                showRetryButton(false);
                return;
            }
            mainHandler.removeCallbacks(launchFallback);
            mainHandler.removeCallbacks(returnedInstallerCheck);
            launchAttempted = false;
            launchInProgress = false;
            leftForExternalInstaller = false;
            launchConfirmationIntent(true);
        });
        root.addView(retryInstallerButton, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        setContentView(root);
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void showWaitingMessage(String message) {
        if (waitingMessageView != null) waitingMessageView.setText(message);
    }

    private void showManualRetry(String message) {
        if (isFinishing() || isDestroyed()) return;
        showWaitingMessage(message);
        showRetryButton(pendingConfirmationIntent != null);
    }

    private void showRetryButton(boolean visible) {
        if (retryInstallerButton != null) {
            retryInstallerButton.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
    }

    private void finishInstall(boolean success, boolean isUpdate, String message, int sessionId) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String sessionKey = sessionIdKey(isUpdate);
        String lastConfirmSessionKey = lastConfirmSessionKey(isUpdate);
        String lastConfirmAtKey = lastConfirmAtKey(isUpdate);
        String resultPendingKey = resultPendingKey(isUpdate);
        String resultMessageKey = resultMessageKey(isUpdate);
        boolean resultAlreadyWritten = !isUpdate
                && prefs.getBoolean("file_transfer_apk_result_written", false);
        SharedPreferences.Editor result = prefs.edit();
        if (!resultAlreadyWritten) {
            result.putBoolean(resultPendingKey, true)
                    .putString(resultMessageKey, message);
            if (!isUpdate) result.putBoolean("file_transfer_apk_result_written", true);
        }
        result.putBoolean("installed_apps_changed", true)
                .remove(sessionKey)
                .remove(lastConfirmSessionKey)
                .remove(lastConfirmAtKey);
        if (isUpdate) {
            result.putBoolean(KEY_RESULT_IS_UPDATE, true)
                    .remove("apk_pending_install_uri")
                    .remove("apk_pending_previous_version_code")
                    .remove("apk_pending_install_is_update")
                    .remove("apk_system_installer_launched_at")
                    .remove("apk_system_installer_last_launch_at")
                    .remove("apk_legacy_session_fallback_attempted")
                    .remove("apk_pending_install_is_update")
                    .remove("apk_pending_started_at")
                    .remove("apk_pending_target_package")
                    .remove("apk_pending_target_version_code")
                    .remove("apk_pending_target_previous_version_code")
                    .remove("apk_expected_package_change_observed");
        } else {
            result.remove("file_transfer_apk_pending_install_uri")
                    .remove("file_transfer_apk_previous_version_code")
                    .remove("file_transfer_apk_started_at")
                    .remove("file_transfer_apk_system_installer_launched_at")
                    .remove("file_transfer_apk_target_package")
                    .remove("file_transfer_apk_target_version_code")
                    .remove("file_transfer_apk_target_previous_version_code")
                    .remove("file_transfer_apk_expected_package_change_observed")
                    .remove("file_transfer_apk_installer_stage");
        }
        boolean persisted = result.commit();
        deleteStagedInstallerApk(prefs, isUpdate);
        AppLog.i("PackageInstaller finished flow=%s session=%d success=%s persisted=%s message=%s",
                isUpdate ? "self-update" : "file-transfer", sessionId, success, persisted, message);

        String userMessage = isUpdate
                ? (success ? "应用更新安装成功" : "应用更新安装失败：" + message)
                : (success ? "文件快传安装成功" : "文件快传安装失败：" + message);
        Toast.makeText(this, userMessage, Toast.LENGTH_LONG).show();
        finish();
    }

    private void deleteStagedInstallerApk(SharedPreferences prefs, boolean isUpdate) {
        String path = prefs.getString(stagedCachePathKey(isUpdate), null);
        if (path != null && !path.trim().isEmpty()) {
            try {
                java.io.File candidate = new java.io.File(path).getCanonicalFile();
                java.io.File cacheRoot = getCacheDir().getCanonicalFile();
                if (candidate.getPath().startsWith(cacheRoot.getPath() + java.io.File.separator)
                        && candidate.isFile()) {
                    //noinspection ResultOfMethodCallIgnored
                    candidate.delete();
                }
            } catch (Exception error) {
                AppLog.w(error, "Unable to remove staged APK after PackageInstaller result flow=%s",
                        isUpdate ? "self-update" : "file-transfer");
            }
        }
        prefs.edit().remove(stagedCachePathKey(isUpdate)).apply();
    }

}
