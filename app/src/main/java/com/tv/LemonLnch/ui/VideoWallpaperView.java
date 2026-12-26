package com.LemonLnch.ui;

import android.content.Context;
import android.net.Uri;
import android.view.TextureView;
import android.view.View;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;

import com.weekd.miracastreceiver.util.AppLog;

/**
 * Video wallpaper rendered inside the launcher's normal View hierarchy.
 * Media3 is used instead of platform VideoView/MediaPlayer so the launcher shares
 * the same playback engine already used by the receiver, while TextureView keeps
 * the wallpaper below icons, Dock and pages.
 */
final class VideoWallpaperView extends TextureView {
    private final Uri source;
    private ExoPlayer player;
    private boolean released;
    private boolean firstFrameRendered;

    private final Runnable delayedStart = this::startPlayback;
    private final Runnable firstFrameTimeout = () -> {
        if (!released && player != null && !firstFrameRendered) {
            fail("Timed out waiting for the first video wallpaper frame", null);
        }
    };

    VideoWallpaperView(Context context, Uri source) {
        super(context);
        this.source = source;
        setOpaque(false);
        setFocusable(false);
        setClickable(false);
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    /** Start after the home controls and Dock have rendered their first frame. */
    void startPlaybackDelayed(long delayMillis) {
        if (released) return;
        removeCallbacks(delayedStart);
        postDelayed(delayedStart, Math.max(0L, delayMillis));
    }

    private void startPlayback() {
        if (released || player != null || !isAttachedToWindow()) return;
        if (source == null) {
            fail("Video wallpaper source is empty", null);
            return;
        }

        ExoPlayer candidate = null;
        try {
            candidate = new ExoPlayer.Builder(getContext()).build();
            player = candidate;
            candidate.setVolume(0f);
            candidate.setRepeatMode(Player.REPEAT_MODE_ONE);
            candidate.setVideoScalingMode(C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING);
            candidate.addListener(new Player.Listener() {
                @Override
                public void onPlaybackStateChanged(int playbackState) {
                    if (playbackState == Player.STATE_READY) {
                        AppLog.i("Custom video wallpaper player is ready");
                    }
                }

                @Override
                public void onRenderedFirstFrame() {
                    firstFrameRendered = true;
                    removeCallbacks(firstFrameTimeout);
                    AppLog.i("Custom video wallpaper first frame rendered");
                }

                @Override
                public void onPlayerError(PlaybackException error) {
                    fail("ExoPlayer video wallpaper error: " + error.getErrorCodeName(), error);
                }
            });
            // ExoPlayer owns TextureView's SurfaceTextureListener after this call.
            candidate.setVideoTextureView(this);
            candidate.setMediaItem(MediaItem.fromUri(source));
            candidate.prepare();
            candidate.play();
            removeCallbacks(firstFrameTimeout);
            postDelayed(firstFrameTimeout, 30000L);
        } catch (Exception e) {
            if (candidate != null && player == candidate) releasePlayer();
            fail("Unable to initialize video wallpaper playback", e);
        }
    }

    private void fail(String message, Throwable error) {
        if (error != null) AppLog.e(error, message);
        else AppLog.w(message);
        releasePlayer();
        if (getVisibility() != View.GONE) setVisibility(View.GONE);
        if (!released && isAttachedToWindow()) {
            post(() -> Toast.makeText(getContext(),
                    "视频壁纸无法播放，请更换其他视频格式或编码", Toast.LENGTH_LONG).show());
        }
    }

    void stopPlayback() {
        released = true;
        removeCallbacks(delayedStart);
        removeCallbacks(firstFrameTimeout);
        releasePlayer();
    }

    private void releasePlayer() {
        ExoPlayer old = player;
        player = null;
        if (old == null) return;
        removeCallbacks(firstFrameTimeout);
        try { old.clearVideoTextureView(this); } catch (Exception ignored) {}
        try { old.stop(); } catch (Exception ignored) {}
        try { old.clearMediaItems(); } catch (Exception ignored) {}
        try { old.release(); } catch (Exception ignored) {}
    }

    boolean hasRenderedFirstFrame() {
        return firstFrameRendered;
    }
}
