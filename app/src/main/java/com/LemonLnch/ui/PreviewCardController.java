package com.LemonLnch.ui;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.LemonLnch.R;
import com.LemonLnch.service.BootReceiver;
import com.LemonLnch.system.RootShell;
import com.tv.player.IPlayerCallback;
import com.tv.player.IPlayerService;
import com.weekd.miracastreceiver.util.AppLog;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps the Lemon TV live-preview service attached to the launcher card.
 *
 * The service is started independently of the companion UI. AIDL health polling is isolated
 * from the launcher main thread, and a Surface re-attachment resumes the existing stream rather
 * than restarting its manifest/network request. A one-shot boot-only activity warm-up is used
 * only after the card has failed to render its first frame.
 */
public final class PreviewCardController implements SurfaceHolder.Callback {
    private static final String PLAYER_PACKAGE = "com.lemoniptv.lite";
    private static final String PLAYER_SERVICE = "top.yogiczy.mytv.preview.PreviewService";
    private static final String PLAYER_MAIN_ACTIVITY = "top.yogiczy.mytv.activities.LeanbackActivity";
    private static final String PLAYER_BOOTSTRAP_ACTIVITY = "top.yogiczy.mytv.preview.PreviewPlayerActivity";
    private static final String PLAYER_SERVICE_COMPONENT = PLAYER_PACKAGE + "/" + PLAYER_SERVICE;
    private static final String EXTRA_BOOTSTRAP_RETURN = "com.tv.player.extra.BOOTSTRAP_RETURN";

    private static final long CHECK_INTERVAL_MS = 1500L;
    private static final long RETRY_BASE_DELAY_MS = 700L;
    private static final long RETRY_MAX_DELAY_MS = 8000L;
    private static final long NO_PLAYING_TIMEOUT_MS = 6000L;
    private static final long FIRST_FRAME_TIMEOUT_MS = 6500L;
    private static final long BOOT_WARMUP_TIMEOUT_MS = 4800L;
    private static final long STALE_FRAME_TIMEOUT_MS = 9000L;
    private static final long START_COMMAND_DEBOUNCE_MS = 1200L;
    private static final long RECOVERY_DEBOUNCE_MS = 1800L;
    private static final long ROOT_CACHE_MS = 60000L;
    private static final long PLAYBACK_POSITION_STALL_TIMEOUT_MS = 18000L;

    private final MainActivity activity;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    // Binder transactions may wait for the remote service's main Looper. Never perform
    // periodic health reads on the launcher UI thread.
    private final ExecutorService healthExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "live-preview-health");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean healthCheckInFlight = new AtomicBoolean(false);

    private FrameLayout container;
    private SurfaceView surfaceView;
    private IPlayerService playerService;
    private IBinder playerBinder;
    private boolean serviceBound;
    private boolean binding;
    private boolean retryPending;
    private boolean rootBootstrapInProgress;
    private boolean recoveryPending;
    private boolean surfaceReady;
    private boolean destroyed;
    private boolean activityInForeground;
    private boolean homePageVisible = true;
    private boolean isLoading;
    private boolean pendingResume;
    private boolean forceReloadOnNextAttach;
    private boolean bootWarmupAttempted;

    private int retryCount;
    private int playbackFailureCount;
    private long lastRefreshAt;
    private long lastStartCommandAt;
    private long lastRecoverAt;
    private long rootProbeAt;
    private long lastPlaybackPosition = -1L;
    private long lastPlaybackProgressAt;
    private Boolean cachedRootAvailable;

    private View loadingView;
    private TextView loadingTextView;
    private TextView previewInfoView;

    // PixelCopy is available from API 24. Once it successfully captures the card, it gives
    // an additional signal that the Surface actually contains rendered pixels, not merely
    // that the remote player process reports itself as playing.
    private Bitmap frameBitmap;
    private int frameBitmapWidth;
    private int frameBitmapHeight;
    private boolean pixelCopyInFlight;
    private boolean pixelCopyDisabled;
    private boolean visualEvidenceAvailable;
    private boolean visualContentSeen;
    private int successfulPixelCopies;
    private int failedPixelCopies;
    private int noDataPixelCopies;
    private long lastVisualContentAt;
    private long lastVisualSampleAt;

    private final Runnable checkRunnable = new Runnable() {
        @Override public void run() {
            if (destroyed || !activityInForeground || !homePageVisible || !activity.isLivePreviewEnabled()) return;
            if (surfaceReady) {
                if (serviceBound && playerService != null) {
                    checkPlaybackHealth();
                } else if (!binding && !rootBootstrapInProgress) {
                    scheduleRetry();
                }
            }
            if (surfaceReady && !destroyed && homePageVisible) {
                mainHandler.postDelayed(this, CHECK_INTERVAL_MS);
            }
        }
    };

    private final Runnable loadingCheckRunnable = new Runnable() {
        @Override public void run() {
            if (destroyed || !activityInForeground || !homePageVisible || !isLoading || !surfaceReady) return;
            checkPlaybackHealth();
            if (isLoading && !destroyed && activityInForeground && homePageVisible) {
                mainHandler.postDelayed(this, 1000L);
            }
        }
    };

    private final Runnable bindingTimeoutRunnable = () -> {
        if (destroyed || !homePageVisible || !binding || !serviceBound || playerService != null) return;
        AppLog.w("Live preview service bind timed out; releasing and retrying");
        releasePlayerConnection(false);
        scheduleRetry();
    };

    private final Runnable retryRunnable = new Runnable() {
        @Override public void run() {
            retryPending = false;
            if (destroyed || !activityInForeground || !homePageVisible
                    || !activity.isLivePreviewEnabled() || !surfaceReady) return;
            if (serviceBound && playerService != null) {
                refreshPreview("retry-existing-service");
            } else {
                bootstrapPlayerServiceAndBind("retry");
            }
        }
    };

    public PreviewCardController(MainActivity activity) {
        this.activity = activity;
    }

    /** Called when the user enables preview or the launcher is first built after boot. */
    public void ensureServiceStarted() {
        if (destroyed || !activity.isLivePreviewEnabled() || !homePageVisible) return;
        if (serviceBound && playerService != null) {
            if (surfaceReady) attachAndPlay(false);
            return;
        }
        bootstrapPlayerServiceAndBind("ensure-service-started");
    }

    private void bootstrapPlayerServiceAndBind(String reason) {
        if (destroyed || !homePageVisible || !activity.isLivePreviewEnabled()) return;
        if (serviceBound && playerService != null) {
            if (surfaceReady) attachAndPlay(false);
            return;
        }
        if (serviceBound && playerService == null && !binding) {
            releasePlayerConnection(false);
        }
        if (binding || rootBootstrapInProgress) return;

        rootBootstrapInProgress = true;
        showLoading("正在启动直播播放器...");
        AppLog.i("Live preview bootstrap requested reason=%s", reason);

        // Do not make the first frame wait for `su` startup or a root permission prompt.
        // Start/bind through Android immediately, while the worker independently checks
        // whether the optional privileged start path is available on this device.
        boolean ordinaryStartAccepted = startPlayerServiceNormally();
        bindServiceAsync();
        final boolean normalStartAccepted = ordinaryStartAccepted;

        Thread worker = new Thread(() -> {
            boolean rootAvailable = false;
            boolean rootStartSucceeded = false;
            try {
                rootAvailable = isRootAvailableCached();
                if (rootAvailable) {
                    String startCommand = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            ? "am start-foreground-service -n " + PLAYER_SERVICE_COMPONENT
                            : "am startservice -n " + PLAYER_SERVICE_COMPONENT;
                    RootShell.Result result = RootShell.exec(startCommand, 8000L);
                    rootStartSucceeded = result.ok();
                    AppLog.i("Live preview root service start exit=%d output=%s error=%s",
                            result.code, result.output, result.error);
                }
            } catch (Exception rootError) {
                AppLog.w(rootError, "Live preview root bootstrap failed; falling back to ordinary Android start");
            }

            final boolean resultRootAvailable = rootAvailable;
            final boolean resultRootStartSucceeded = rootStartSucceeded;
            mainHandler.post(() -> {
                rootBootstrapInProgress = false;
                if (destroyed || !activityInForeground || !homePageVisible || !activity.isLivePreviewEnabled()) return;
                if (resultRootAvailable && resultRootStartSucceeded) {
                    AppLog.i("Live preview service start also confirmed through root");
                } else if (!normalStartAccepted) {
                    // Last-resort retry if both the initial ordinary start and root path
                    // were rejected; bindService(BIND_AUTO_CREATE) remains available.
                    startPlayerServiceNormally();
                }
                if (!serviceBound && !binding) bindServiceAsync();
            });
        }, "live-preview-bootstrap");
        worker.setDaemon(true);
        worker.start();
    }

    private boolean isRootAvailableCached() {
        long now = System.currentTimeMillis();
        if (cachedRootAvailable != null && now - rootProbeAt < ROOT_CACHE_MS) {
            return cachedRootAvailable;
        }
        boolean available = RootShell.isRootAvailable();
        cachedRootAvailable = available;
        rootProbeAt = now;
        AppLog.i("Live preview root mode=%s", available ? "enabled" : "ordinary");
        return available;
    }

    /** Normal Android start path used when root is unavailable or the root command fails. */
    private boolean startPlayerServiceNormally() {
        Intent intent = new Intent();
        intent.setComponent(new ComponentName(PLAYER_PACKAGE, PLAYER_SERVICE));
        try {
            ComponentName started;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                started = activity.startForegroundService(intent);
            } else {
                started = activity.startService(intent);
            }
            AppLog.i("Live preview ordinary service start result=%s", started);
            return started != null;
        } catch (Exception error) {
            // The companion may expose this component as bind-only. bindService below is
            // still attempted and BIND_AUTO_CREATE can create the service when permitted.
            AppLog.w(error, "Live preview ordinary startService was rejected; trying bindService");
            return false;
        }
    }

    private void bindServiceAsync() {
        if (destroyed || !activityInForeground || !homePageVisible
                || !activity.isLivePreviewEnabled() || binding || serviceBound) return;
        binding = true;
        showLoading("正在连接直播播放器...");
        Intent intent = new Intent();
        intent.setComponent(new ComponentName(PLAYER_PACKAGE, PLAYER_SERVICE));
        try {
            serviceBound = activity.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE);
            if (!serviceBound) {
                binding = false;
                AppLog.w("Live preview bindService returned false");
                scheduleRetry();
            } else {
                AppLog.i("Live preview bindService accepted");
                mainHandler.removeCallbacks(bindingTimeoutRunnable);
                mainHandler.postDelayed(bindingTimeoutRunnable, 12000L);
            }
        } catch (Exception error) {
            serviceBound = false;
            binding = false;
            AppLog.e(error, "Live preview bindService failed");
            scheduleRetry();
        }
    }

    public void attachToContainer(FrameLayout card) {
        detachView();
        this.container = card;
        card.setFocusable(true);
        card.setClickable(true);
        card.setClipChildren(false);
        card.setBackgroundResource(R.drawable.app_container_card);
        card.setElevation(activity.dp(12));
        card.setPadding(activity.dp(10), activity.dp(10), activity.dp(10), activity.dp(10));
        card.setContentDescription("直播预览");

        SurfaceView preview = new SurfaceView(activity);
        preview.setId(R.id.surface_preview);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            preview.setTransitionName("preview_surface");
        }
        preview.setFocusable(false);
        preview.setZOrderMediaOverlay(false);
        preview.getHolder().addCallback(this);
        card.addView(preview, new FrameLayout.LayoutParams(-1, -1));

        TextView title = new TextView(activity);
        title.setText(R.string.live_preview_title);
        title.setTextColor(Color.WHITE);
        title.setTextSize(13);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.BOTTOM | Gravity.START);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setPadding(activity.dp(8), 0, activity.dp(8), activity.dp(7));
        title.setBackgroundColor(Color.argb(150, 0, 0, 0));
        FrameLayout.LayoutParams titleLp = new FrameLayout.LayoutParams(-1, activity.dp(34), Gravity.BOTTOM);
        card.addView(title, titleLp);
        previewInfoView = title;

        loadingView = createLoadingView();
        card.addView(loadingView, new FrameLayout.LayoutParams(-1, -1));
        TextView focusBorder = new TextView(activity);
        focusBorder.setBackgroundResource(R.drawable.preview_card_focus);
        focusBorder.setClickable(false);
        focusBorder.setFocusable(false);
        card.addView(focusBorder, new FrameLayout.LayoutParams(-1, -1));

        card.setOnFocusChangeListener((v, hasFocus) -> FocusEffects.apply(v, hasFocus, 1.07f, activity));
        card.setOnClickListener(v -> openPlayerFullScreen());
        card.setOnLongClickListener(v -> {
            triggerAutoPlay();
            return true;
        });
        card.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                openPlayerFullScreen();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                activity.focusDockFirst();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP && activity.searchPill != null) {
                activity.searchPill.requestFocus();
                return true;
            }
            return false;
        });

        this.surfaceView = preview;
        updatePreviewInfo();
        startChecking();
    }

    private View createLoadingView() {
        FrameLayout loading = new FrameLayout(activity);
        loading.setBackgroundColor(Color.argb(140, 255, 255, 255));
        loading.setClickable(false);
        loading.setFocusable(false);
        ProgressBar progressBar = new ProgressBar(activity);
        progressBar.setIndeterminate(true);
        progressBar.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
        FrameLayout.LayoutParams progressLp = new FrameLayout.LayoutParams(
                activity.dp(48), activity.dp(48), Gravity.CENTER);
        loading.addView(progressBar, progressLp);

        TextView text = new TextView(activity);
        text.setText("正在启动直播播放器...");
        text.setTextColor(Color.WHITE);
        text.setTextSize(14);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams textLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL | Gravity.TOP);
        textLp.topMargin = activity.dp(64);
        loading.addView(text, textLp);
        loadingTextView = text;
        loading.setVisibility(View.GONE);
        return loading;
    }

    private void setLoadingText(String text) {
        if (loadingTextView != null) loadingTextView.setText(text);
    }

    private void showLoading() {
        showLoading("正在加载直播画面...");
    }

    private void showLoading(String message) {
        if (loadingTextView != null) loadingTextView.setText(message);
        if (loadingView != null && !isLoading) {
            isLoading = true;
            loadingView.setVisibility(View.VISIBLE);
            loadingView.bringToFront();
            mainHandler.removeCallbacks(loadingCheckRunnable);
            mainHandler.postDelayed(loadingCheckRunnable, 1000L);
        }
    }

    private void hideLoading() {
        if (loadingView != null && isLoading) {
            isLoading = false;
            loadingView.setVisibility(View.GONE);
            mainHandler.removeCallbacks(loadingCheckRunnable);
        }
    }

    private void startChecking() {
        stopChecking();
        if (surfaceReady && homePageVisible && !destroyed) {
            mainHandler.post(checkRunnable);
        }
    }

    private void stopChecking() {
        mainHandler.removeCallbacks(checkRunnable);
    }

    private void checkPlaybackHealth() {
        if (destroyed || !activityInForeground || !homePageVisible
                || !activity.isLivePreviewEnabled() || !surfaceReady) return;
        if (!serviceBound || playerService == null) {
            if (!binding && !rootBootstrapInProgress) scheduleRetry();
            return;
        }
        if (!healthCheckInFlight.compareAndSet(false, true)) return;

        final IPlayerService serviceSnapshot = playerService;
        final long startedAtSnapshot = lastRefreshAt;
        try {
            healthExecutor.execute(() -> {
                Bundle info = null;
                boolean playing = false;
                long playbackPosition = -1L;
                Exception queryFailure = null;
                try {
                    info = serviceSnapshot.getPreviewInfo();
                    if (info != null && info.containsKey("is_playing")) {
                        playing = info.getBoolean("is_playing", false);
                        playbackPosition = info.getLong("position", -1L);
                    } else {
                        // Compatibility with older companion builds whose metadata API
                        // predates the atomic playback snapshot fields.
                        playing = serviceSnapshot.isPlaying();
                        playbackPosition = serviceSnapshot.getCurrentPosition();
                    }
                } catch (Exception error) {
                    queryFailure = error;
                }
                final Bundle resultInfo = info;
                final boolean resultPlaying = playing;
                final long resultPosition = playbackPosition;
                final Exception resultFailure = queryFailure;
                mainHandler.post(() -> {
                    healthCheckInFlight.set(false);
                    if (destroyed || !activityInForeground || !homePageVisible
                            || !activity.isLivePreviewEnabled() || !surfaceReady
                            || serviceSnapshot != playerService) return;
                    if (resultFailure != null) {
                        AppLog.e(resultFailure, "Live preview AIDL health query failed");
                        handleServiceLost();
                        return;
                    }
                    applyPlaybackHealth(resultInfo, resultPlaying, resultPosition, startedAtSnapshot);
                });
            });
        } catch (Exception rejected) {
            healthCheckInFlight.set(false);
            AppLog.w(rejected, "Live preview health executor rejected a check");
        }
    }

    private void applyPlaybackHealth(Bundle info, boolean playing, long playbackPosition, long startedAt) {
        long now = System.currentTimeMillis();
        if (info != null) updatePreviewInfo(info);
        int previewState = info != null ? info.getInt("state", 0) : 0;
        if (playbackPosition > 0L) {
            if (lastPlaybackPosition < 0L || playbackPosition != lastPlaybackPosition) {
                lastPlaybackPosition = playbackPosition;
                lastPlaybackProgressAt = now;
            } else if (playing && now - lastPlaybackProgressAt >= PLAYBACK_POSITION_STALL_TIMEOUT_MS) {
                recoverPlayback("player playback position stopped advancing", true);
                return;
            }
        } else {
            // Live streams and some older player builds legitimately report position 0.
            lastPlaybackPosition = -1L;
            lastPlaybackProgressAt = now;
        }

        requestVisualSample();
        boolean companionStillLoading = previewState == 4;
        long sinceStart = startedAt > 0L ? now - startedAt : Long.MAX_VALUE;
        boolean surfaceConfirmedBlank = noDataPixelCopies >= 2
                || (successfulPixelCopies >= 2 && !visualContentSeen);
        if (!visualContentSeen && sinceStart >= BOOT_WARMUP_TIMEOUT_MS
                && (surfaceConfirmedBlank || !playing || companionStillLoading)) {
            maybeLaunchBootWarmup();
        }

        if (visualEvidenceAvailable) {
            if (visualContentSeen && now - lastVisualContentAt <= STALE_FRAME_TIMEOUT_MS) {
                if (playing && !companionStillLoading) {
                    markPlaybackHealthy("player+surface");
                    return;
                }
            } else if (!visualContentSeen && sinceStart >= FIRST_FRAME_TIMEOUT_MS) {
                recoverPlayback("Surface has no visible video pixels", true);
                return;
            } else if (visualContentSeen && now - lastVisualContentAt > STALE_FRAME_TIMEOUT_MS) {
                recoverPlayback("preview Surface frame became stale", true);
                return;
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !pixelCopyDisabled) {
            if (visualContentSeen && playing && !companionStillLoading) {
                markPlaybackHealthy("player+first-visible-sample");
                return;
            }
            if (sinceStart >= FIRST_FRAME_TIMEOUT_MS
                    && successfulPixelCopies > 0 && !visualContentSeen) {
                recoverPlayback("PixelCopy captured no visible video content", true);
                return;
            }
            if (playing && !companionStillLoading && sinceStart >= FIRST_FRAME_TIMEOUT_MS
                    && successfulPixelCopies == 0 && noDataPixelCopies == 0
                    && failedPixelCopies < 4) {
                return;
            }
        } else if (playing && !companionStillLoading) {
            markPlaybackHealthy("player-status");
            return;
        }

        if ((!playing || companionStillLoading) && sinceStart >= NO_PLAYING_TIMEOUT_MS) {
            playbackFailureCount++;
            if (playbackFailureCount == 1) {
                AppLog.w("Live preview did not enter playing state; issuing another startPreview");
                setLoadingText("直播尚未出画面，正在重新加载...");
                refreshPreview("playback-timeout-refresh");
            } else {
                recoverPlayback("player not playing after repeated startPreview", true);
            }
        }
    }

    /**
     * On a real boot only, briefly open Lemon TV's dedicated preview Activity after a
     * confirmed blank Surface, then let that Activity return to this launcher. Root is
     * used when available; otherwise the visible launcher starts the same exported Activity.
     */
    private void maybeLaunchBootWarmup() {
        if (bootWarmupAttempted || destroyed || !activityInForeground || !homePageVisible
                || !activity.isLivePreviewEnabled()) return;
        Intent launchIntent = activity.getIntent();
        if (launchIntent == null || !launchIntent.getBooleanExtra(BootReceiver.EXTRA_BOOT_ENTRY, false)) return;
        bootWarmupAttempted = true;
        AppLog.w("Live preview boot warm-up: confirmed blank Surface; launching companion preview once");
        setLoadingText("直播画面尚未加载，正在唤起 Lemon TV...");
        showLoading();

        Intent warmupIntent = new Intent();
        warmupIntent.setComponent(new ComponentName(PLAYER_PACKAGE, PLAYER_BOOTSTRAP_ACTIVITY));
        warmupIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        warmupIntent.putExtra(EXTRA_BOOTSTRAP_RETURN, true);

        Thread worker = new Thread(() -> {
            boolean launchedWithRoot = false;
            try {
                if (isRootAvailableCached()) {
                    String command = "am start -n " + PLAYER_PACKAGE + "/" + PLAYER_BOOTSTRAP_ACTIVITY
                            + " --ez " + EXTRA_BOOTSTRAP_RETURN + " true";
                    RootShell.Result result = RootShell.exec(command, 8000L);
                    launchedWithRoot = result.ok();
                    AppLog.i("Live preview boot warm-up root launch exit=%d output=%s error=%s",
                            result.code, result.output, result.error);
                }
            } catch (Exception error) {
                AppLog.w(error, "Live preview boot warm-up root launch failed; falling back to Activity launch");
            }
            if (!launchedWithRoot) {
                mainHandler.post(() -> {
                    if (destroyed || !activityInForeground || !homePageVisible) return;
                    try {
                        activity.startActivity(warmupIntent);
                    } catch (Exception error) {
                        AppLog.w(error, "Live preview boot warm-up Activity launch failed");
                    }
                });
            }
        }, "live-preview-boot-warmup");
        worker.setDaemon(true);
        worker.start();
    }

    private void markPlaybackHealthy(String source) {
        playbackFailureCount = 0;
        retryCount = 0;
        AppLog.d("Live preview healthy source=%s", source);
        hideLoading();
    }

    private void requestVisualSample() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || pixelCopyDisabled
                || surfaceView == null || !surfaceReady) return;
        long now = System.currentTimeMillis();
        if (pixelCopyInFlight) {
            if (now - lastVisualSampleAt > 5000L) {
                // A missing PixelCopy callback must not block all future health checks.
                // Treat the capture API as unavailable and use the companion status fallback.
                pixelCopyInFlight = false;
                pixelCopyDisabled = true;
                AppLog.w("Live preview PixelCopy callback timed out; using player status fallback");
            } else {
                return;
            }
        }
        if (now - lastVisualSampleAt < 1800L) return;

        int width = surfaceView.getWidth();
        int height = surfaceView.getHeight();
        if (width <= 0 || height <= 0) return;
        lastVisualSampleAt = now;

        try {
            if (frameBitmap == null || frameBitmapWidth != width || frameBitmapHeight != height) {
                if (frameBitmap != null) frameBitmap.recycle();
                frameBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                frameBitmapWidth = width;
                frameBitmapHeight = height;
            }
            final Bitmap captureBitmap = frameBitmap;
            pixelCopyInFlight = true;
            PixelCopyCompat.request(surfaceView, captureBitmap, result -> {
                pixelCopyInFlight = false;
                if (destroyed || !homePageVisible) return;
                if (result != PixelCopyCompat.SUCCESS) {
                    if (result == PixelCopyCompat.ERROR_SOURCE_NO_DATA) {
                        // Android reports SOURCE_NO_DATA while the Surface has not received
                        // a video frame yet. This is useful evidence of the exact blank-frame
                        // condition being monitored, so do not disable visual checking.
                        noDataPixelCopies++;
                        if (noDataPixelCopies >= 2) visualEvidenceAvailable = true;
                        AppLog.w("Live preview Surface has no video frame yet (PixelCopy no-data count=%d)",
                                noDataPixelCopies);
                    } else {
                        failedPixelCopies++;
                        if (failedPixelCopies >= 4 && successfulPixelCopies == 0
                                && noDataPixelCopies == 0) {
                            pixelCopyDisabled = true;
                            AppLog.w("Live preview PixelCopy unavailable result=%d; falling back to player status", result);
                        }
                    }
                    return;
                }

                successfulPixelCopies++;
                if (successfulPixelCopies >= 2) visualEvidenceAvailable = true;
                if (containsVisiblePixels(captureBitmap)) {
                    visualContentSeen = true;
                    lastVisualContentAt = System.currentTimeMillis();
                }
            }, mainHandler);
        } catch (Exception error) {
            pixelCopyInFlight = false;
            failedPixelCopies++;
            if (failedPixelCopies >= 4 && successfulPixelCopies == 0) {
                pixelCopyDisabled = true;
            }
            AppLog.w(error, "Live preview visual frame sampling failed");
        }
    }

    private boolean containsVisiblePixels(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()) return false;
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        if (width < 2 || height < 2) return false;

        int visible = 0;
        int sampled = 0;
        // Sample the middle 80% of the video area; card labels and edge decoration are
        // separate sibling views and therefore do not count as video content.
        for (int row = 1; row <= 5; row++) {
            int y = (height * row) / 6;
            for (int col = 1; col <= 5; col++) {
                int x = (width * col) / 6;
                int pixel = bitmap.getPixel(x, y);
                int luminance = (Color.red(pixel) * 299 + Color.green(pixel) * 587
                        + Color.blue(pixel) * 114) / 1000;
                sampled++;
                if (luminance > 22) visible++;
            }
        }
        return sampled > 0 && visible >= 2;
    }

    private void refreshPreview(String reason) {
        if (destroyed || !homePageVisible || !activity.isLivePreviewEnabled()
                || playerService == null || !serviceBound || !surfaceReady || surfaceView == null) return;
        Surface surface = surfaceView.getHolder().getSurface();
        if (surface == null || !surface.isValid()) return;

        showLoading("正在加载直播画面...");
        lastRefreshAt = System.currentTimeMillis();
        lastStartCommandAt = lastRefreshAt;
        resetVisualEvidence();
        AppLog.i("Live preview setSurface + startPreview reason=%s", reason);
        try {
            playerService.setSurface(surface);
            playerService.startPreview(null);
            pendingResume = false;
            startChecking();
        } catch (Exception error) {
            AppLog.e(error, "Live preview startPreview failed reason=%s", reason);
            handleServiceLost();
        }
    }

    private void resetVisualEvidence() {
        visualEvidenceAvailable = false;
        visualContentSeen = false;
        successfulPixelCopies = 0;
        failedPixelCopies = 0;
        noDataPixelCopies = 0;
        lastVisualContentAt = 0L;
        lastVisualSampleAt = 0L;
        lastPlaybackPosition = -1L;
        lastPlaybackProgressAt = System.currentTimeMillis();
    }

    private void recoverPlayback(String reason, boolean rebindService) {
        if (destroyed || !homePageVisible || !activity.isLivePreviewEnabled() || !surfaceReady) return;
        long now = System.currentTimeMillis();
        if (recoveryPending || now - lastRecoverAt < RECOVERY_DEBOUNCE_MS) return;
        lastRecoverAt = now;
        setLoadingText("直播画面异常，正在自动恢复...");
        showLoading();
        AppLog.w("Live preview recovery requested rebind=%s reason=%s", rebindService, reason);
        if (rebindService) {
            forceRecover(true);
        } else {
            refreshPreview("health-recovery:" + reason);
        }
    }

    private void updatePreviewInfo() {
        // Metadata is refreshed as part of the asynchronous health snapshot. Do not make
        // a synchronous Binder call from the launcher main thread here.
        if (playerService == null || !serviceBound) setPreviewTitle(null);
    }

    private void updatePreviewInfo(Bundle info) {
        if (previewInfoView == null) return;
        if (info == null) {
            setPreviewTitle(null);
            return;
        }
        try {
            String channel = info.getString("channel_name", "");
            setPreviewTitle(channel);
        } catch (Exception ignored) {
            setPreviewTitle(null);
        }
    }

    private void setPreviewTitle(String channelName) {
        if (previewInfoView == null) return;
        String channel = channelName == null ? "" : channelName.trim();
        if (channel.isEmpty()) {
            previewInfoView.setText(R.string.live_preview_title);
        } else {
            previewInfoView.setText(activity.getString(R.string.live_preview_channel_title, channel));
        }
    }

    public void setHomePageVisible(boolean visible) {
        if (destroyed || homePageVisible == visible) return;
        homePageVisible = visible;
        if (!visible) {
            stopChecking();
            cancelRetry();
            mainHandler.removeCallbacks(loadingCheckRunnable);
            pendingResume = false;
            hideLoading();
            releasePlayerConnection(true);
            if (surfaceView != null) surfaceView.setVisibility(View.GONE);
            surfaceReady = false;
            return;
        }

        if (surfaceView != null) {
            surfaceView.setVisibility(View.VISIBLE);
            surfaceView.post(() -> {
                if (destroyed || !homePageVisible || surfaceView == null) return;
                Surface surface = surfaceView.getHolder().getSurface();
                if (surface != null && surface.isValid()) {
                    surfaceReady = true;
                    lastStartCommandAt = 0L;
                    if (serviceBound && playerService != null) attachAndPlay(true);
                    else bootstrapPlayerServiceAndBind("home-page-visible");
                    startChecking();
                }
            });
        }
    }

    public void detachView() {
        stopChecking();
        hideLoading();
        cancelRetry();
        mainHandler.removeCallbacks(loadingCheckRunnable);
        releasePlayerConnection(true);

        if (surfaceView != null) {
            try { surfaceView.getHolder().removeCallback(this); } catch (Exception ignored) {}
        }
        if (frameBitmap != null) {
            frameBitmap.recycle();
            frameBitmap = null;
        }
        frameBitmapWidth = 0;
        frameBitmapHeight = 0;
        pixelCopyInFlight = false;
        container = null;
        surfaceView = null;
        loadingView = null;
        loadingTextView = null;
        previewInfoView = null;
        isLoading = false;
        retryCount = 0;
        playbackFailureCount = 0;
        rootBootstrapInProgress = false;
        recoveryPending = false;
        homePageVisible = true;
        resetVisualEvidence();
    }

    public void onStart() {
        activityInForeground = true;
        if (destroyed || !homePageVisible || !activity.isLivePreviewEnabled()) return;
        ensurePlaybackAfterForeground("activity-onStart");
    }

    public void onResume() {
        activityInForeground = true;
        if (destroyed || !homePageVisible || !activity.isLivePreviewEnabled()) return;
        ensurePlaybackAfterForeground("activity-onResume");
        startChecking();
    }

    private void ensurePlaybackAfterForeground(String reason) {
        if (surfaceView == null) return;
        Surface surface = surfaceView.getHolder().getSurface();
        if (surface != null && surface.isValid()) surfaceReady = true;
        if (!surfaceReady) return;

        if (serviceBound && playerService != null) {
            if (System.currentTimeMillis() - lastStartCommandAt >= START_COMMAND_DEBOUNCE_MS) {
                attachAndPlay(false);
            }
        } else if (!binding && !rootBootstrapInProgress) {
            AppLog.i("Live preview foreground recovery reason=%s", reason);
            bootstrapPlayerServiceAndBind(reason);
        }
    }

    public void onPause() {
        activityInForeground = false;
        stopChecking();
        mainHandler.removeCallbacks(loadingCheckRunnable);
        pendingResume = false;
        lastStartCommandAt = 0L;
        if (playerService != null) {
            try {
                playerService.pausePreview();
            } catch (Exception error) {
                AppLog.w(error, "Live preview pause failed during onPause");
            }
        }
    }

    public void onStop() {
        activityInForeground = false;
        if (destroyed || !homePageVisible) return;
        stopChecking();
        mainHandler.removeCallbacks(loadingCheckRunnable);
        pendingResume = false;
        // Do not immediately rebind from onStop. The old behavior restarted the companion
        // while the launcher was in the background, which competed with foreground apps.
        releasePlayerConnection(true);
        lastStartCommandAt = 0L;
    }

    public void onDestroy() {
        destroyed = true;
        detachView();
        healthExecutor.shutdownNow();
    }

    public void onMemoryCleanFinished() {
        if (destroyed || !activityInForeground || !activity.isLivePreviewEnabled()) return;
        mainHandler.post(() -> {
            if (destroyed || !activityInForeground || !homePageVisible || container == null || surfaceView == null
                    || surfaceView.getParent() != container || !container.isAttachedToWindow()
                    || !surfaceReady) {
                return;
            }
            Surface surface = surfaceView.getHolder().getSurface();
            if (surface == null || !surface.isValid()) {
                surfaceReady = false;
                return;
            }
            cancelRetry();
            mainHandler.removeCallbacks(loadingCheckRunnable);
            pendingResume = false;
            AppLog.i("Live preview: restart requested after memory cleanup");
            if (serviceBound && playerService != null) {
                playbackFailureCount = 0;
                refreshPreview("memory-clean-finished");
            } else {
                forceRecover(true);
            }
            startChecking();
        });
    }

    public void openPreviewSettings() {
        triggerAutoPlay();
    }

    public void openPreview() {
        openPlayerFullScreen();
    }

    public void onWindowFocusChanged() {
        if (destroyed || !activityInForeground || !homePageVisible || !activity.isLivePreviewEnabled()) return;
        ensurePlaybackAfterForeground("window-focus");
        if (surfaceReady && serviceBound && playerService != null) checkPlaybackHealth();
    }

    private void triggerAutoPlay() {
        if (destroyed || !activity.isLivePreviewEnabled()) return;
        if (playerService != null && serviceBound && surfaceReady) {
            playbackFailureCount = 0;
            refreshPreview("manual-preview-restart");
            activity.toast("正在重新加载直播频道");
        } else {
            forceRecover(true);
        }
    }

    private void openPlayerFullScreen() {
        try {
            Intent intent = activity.getPackageManager().getLaunchIntentForPackage(PLAYER_PACKAGE);
            if (intent == null) {
                intent = new Intent();
                intent.setComponent(new ComponentName(PLAYER_PACKAGE, PLAYER_MAIN_ACTIVITY));
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            activity.startActivity(intent);
        } catch (Exception error) {
            activity.toast("无法启动 Lemon TV，请确认已安装或检查应用版本");
            AppLog.e(error, "Unable to launch Lemon TV full-screen activity");
        }
    }

    private void attachAndPlay(boolean force) {
        if (destroyed || !homePageVisible || !activity.isLivePreviewEnabled()
                || playerService == null || surfaceView == null || !surfaceReady) return;
        long now = System.currentTimeMillis();
        if (!force && now - lastStartCommandAt < START_COMMAND_DEBOUNCE_MS) return;
        if (forceReloadOnNextAttach) {
            forceReloadOnNextAttach = false;
            refreshPreview("recovery-after-surface-attach");
            return;
        }

        Surface surface = surfaceView.getHolder().getSurface();
        if (surface == null || !surface.isValid()) return;
        showLoading("正在连接直播画面...");
        lastRefreshAt = now;
        lastStartCommandAt = now;
        resetVisualEvidence();
        try {
            // Surface recreation is not a channel change. Keep the same ExoPlayer and
            // HTTP/HLS session alive, only switch its output and resume if it was paused.
            playerService.setSurface(surface);
            playerService.resumePreview();
            pendingResume = false;
            startChecking();
        } catch (Exception error) {
            AppLog.e(error, "Live preview Surface re-attach failed");
            handleServiceLost();
        }
    }

    private void forceRecover() {
        forceRecover(false);
    }

    private void forceRecover(boolean bypassDebounce) {
        if (destroyed || !homePageVisible || !activity.isLivePreviewEnabled()) return;
        if (surfaceView == null || !surfaceReady) {
            ensureServiceStarted();
            return;
        }
        long now = System.currentTimeMillis();
        if (!bypassDebounce && now - lastRecoverAt < RECOVERY_DEBOUNCE_MS) return;
        if (recoveryPending || rootBootstrapInProgress) return;

        recoveryPending = true;
        lastRecoverAt = now;
        setLoadingText("直播播放器连接中断，正在重启...");
        showLoading();
        stopChecking();
        cancelRetry();
        mainHandler.removeCallbacks(loadingCheckRunnable);
        mainHandler.removeCallbacks(bindingTimeoutRunnable);

        releasePlayerConnection(true);
        retryCount = Math.max(0, retryCount - 1);
        playbackFailureCount = 0;
        resetVisualEvidence();
        pendingResume = true;
        forceReloadOnNextAttach = true;
        rootBootstrapInProgress = false;
        bootstrapPlayerServiceAndBind("force-recover");
        startChecking();
    }

    private void releasePlayerConnection(boolean pause) {
        cancelRetry();
        mainHandler.removeCallbacks(bindingTimeoutRunnable);
        if (playerService != null) {
            try { playerService.setSurface(null); } catch (Exception ignored) {}
            if (pause) {
                try { playerService.pausePreview(); } catch (Exception ignored) {}
            }
            try { playerService.unregisterCallback(playerCallback); } catch (Exception ignored) {}
        }
        unlinkDeath();
        if (serviceBound || binding) {
            try { activity.unbindService(serviceConnection); } catch (Exception ignored) {}
        }
        serviceBound = false;
        binding = false;
        playerService = null;
        playerBinder = null;
    }

    private final android.content.ServiceConnection serviceConnection = new android.content.ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            if (destroyed || !activityInForeground || !homePageVisible || !activity.isLivePreviewEnabled()) {
                try { activity.unbindService(this); } catch (Exception ignored) {}
                serviceBound = false;
                binding = false;
                recoveryPending = false;
                return;
            }
            mainHandler.removeCallbacks(bindingTimeoutRunnable);
            binding = false;
            recoveryPending = false;
            playerBinder = service;
            playerService = IPlayerService.Stub.asInterface(service);
            serviceBound = playerService != null;
            if (playerService == null) {
                AppLog.e("Live preview service returned an invalid AIDL binder component=%s", name);
                releasePlayerConnection(false);
                scheduleRetry();
                return;
            }
            AppLog.i("Live preview AIDL service connected component=%s", name);
            updatePreviewInfo();
            try {
                service.linkToDeath(deathRecipient, 0);
                playerService.registerCallback(playerCallback);
            } catch (Exception error) {
                AppLog.w(error, "Live preview callback registration failed");
            }
            if (surfaceReady) {
                pendingResume = false;
                attachAndPlay(true);
            } else {
                pendingResume = true;
                showLoading("播放器已连接，等待预览窗口...");
            }
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            handleServiceLost();
        }

        @Override public void onNullBinding(ComponentName name) {
            AppLog.w("Live preview service returned null binding component=%s", name);
            handleServiceLost();
        }

        @Override public void onBindingDied(ComponentName name) {
            AppLog.w("Live preview service binding died component=%s", name);
            handleServiceLost();
        }
    };

    private final IBinder.DeathRecipient deathRecipient = this::handleServiceLost;

    private void unlinkDeath() {
        if (playerBinder != null) {
            try { playerBinder.unlinkToDeath(deathRecipient, 0); } catch (Exception ignored) {}
        }
        playerBinder = null;
    }

    private void handleServiceLost() {
        mainHandler.post(() -> {
            if (destroyed || !homePageVisible || !activity.isLivePreviewEnabled()) return;
            AppLog.w("Live preview service lost; scheduling immediate reconnect");
            recoveryPending = false;
            releasePlayerConnection(false);
            setLoadingText("直播播放器已断开，正在重新连接...");
            showLoading();
            scheduleRetry();
        });
    }

    private void cancelRetry() {
        mainHandler.removeCallbacks(retryRunnable);
        retryPending = false;
    }

    private void scheduleRetry() {
        if (destroyed || !activityInForeground || !homePageVisible
                || !activity.isLivePreviewEnabled() || !surfaceReady
                || retryPending || binding || rootBootstrapInProgress) return;
        retryCount = Math.min(retryCount + 1, 20);
        long delay = Math.min(RETRY_MAX_DELAY_MS, RETRY_BASE_DELAY_MS * retryCount);
        setLoadingText("直播播放器连接失败，正在重试...");
        showLoading();
        retryPending = true;
        mainHandler.postDelayed(retryRunnable, delay);
        AppLog.w("Live preview retry scheduled count=%d delayMs=%d", retryCount, delay);
    }

    private final IPlayerCallback.Stub playerCallback = new IPlayerCallback.Stub() {
        @Override public void onPlayError(int errorCode, String errorMsg) {
            mainHandler.post(() -> {
                if (destroyed || !activityInForeground || !homePageVisible
                        || !activity.isLivePreviewEnabled() || !surfaceReady) return;
                AppLog.e("Live preview player error code=%d message=%s", errorCode, errorMsg);
                setLoadingText("直播播放异常，正在恢复...");
                showLoading();
                playbackFailureCount++;
                recoverPlayback("player callback error " + errorCode, true);
            });
        }

        @Override public void onPlayStateChanged(int state) {
            mainHandler.post(() -> {
                if (destroyed || !activityInForeground || !homePageVisible
                        || !activity.isLivePreviewEnabled() || !surfaceReady) return;
                AppLog.i("Live preview player state changed=%d", state);
                if (state == 1) {
                    // Do not hide the loading overlay solely because the service emitted a
                    // PLAYING state; the health loop also verifies actual Surface content.
                    checkPlaybackHealth();
                } else if (state == 3) {
                    setLoadingText("直播播放异常，正在恢复...");
                    showLoading();
                    recoverPlayback("player state error", true);
                }
            });
        }
    };

    @Override public void surfaceCreated(SurfaceHolder holder) {
        if (destroyed || !activityInForeground || !homePageVisible || !activity.isLivePreviewEnabled()) return;
        Surface surface = holder.getSurface();
        surfaceReady = surface != null && surface.isValid();
        AppLog.i("Live preview Surface created ready=%s", surfaceReady);
        if (!surfaceReady) {
            scheduleRetry();
            return;
        }
        if (serviceBound && playerService != null) {
            attachAndPlay(true);
        } else {
            bootstrapPlayerServiceAndBind("surface-created");
        }
        startChecking();
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (destroyed || !activityInForeground || !homePageVisible || !activity.isLivePreviewEnabled()) return;
        Surface surface = holder.getSurface();
        surfaceReady = surface != null && surface.isValid();
        if (surfaceReady) {
            if (serviceBound && playerService != null
                    && System.currentTimeMillis() - lastStartCommandAt > START_COMMAND_DEBOUNCE_MS) {
                attachAndPlay(false);
            } else if (!serviceBound && !binding && !rootBootstrapInProgress) {
                bootstrapPlayerServiceAndBind("surface-changed");
            }
            startChecking();
        }
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        if (destroyed) return;
        AppLog.i("Live preview Surface destroyed");
        surfaceReady = false;
        stopChecking();
        mainHandler.removeCallbacks(loadingCheckRunnable);
        pixelCopyInFlight = false;
        if (playerService != null) {
            try {
                playerService.setSurface(null);
                playerService.pausePreview();
            } catch (Exception ignored) {
            }
        }
        lastStartCommandAt = 0L;
    }

    /** Isolates API-24 PixelCopy references from the API-21 main class verifier. */
    private static final class PixelCopyCompat {
        static final int SUCCESS = android.view.PixelCopy.SUCCESS;
        static final int ERROR_SOURCE_NO_DATA = android.view.PixelCopy.ERROR_SOURCE_NO_DATA;

        static void request(SurfaceView source, Bitmap destination,
                            android.view.PixelCopy.OnPixelCopyFinishedListener listener,
                            Handler handler) {
            android.view.PixelCopy.request(source, destination, listener, handler);
        }
    }
}
