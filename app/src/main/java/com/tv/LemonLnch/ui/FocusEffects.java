package com.LemonLnch.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;

import java.util.Map;
import java.util.WeakHashMap;

/** Shared, high-contrast focus feedback for TV/DPAD navigation. */
final class FocusEffects {
    private static final Map<View, FocusOverlay> ACTIVE = new WeakHashMap<>();

    private FocusEffects() {
    }

    static void apply(View view, boolean hasFocus, float requestedScale, Context context) {
        if (view == null || context == null) return;
        float density = context.getResources().getDisplayMetrics().density;
        boolean stateChanged = false;

        synchronized (ACTIVE) {
            FocusOverlay existing = ACTIVE.get(view);
            if (hasFocus) {
                if (existing == null) {
                    FocusRingDrawable ring = new FocusRingDrawable(density);
                    View.OnLayoutChangeListener layoutListener = (v, left, top, right, bottom,
                                                                    oldLeft, oldTop, oldRight, oldBottom) ->
                            ring.setBounds(0, 0, v.getWidth(), v.getHeight());
                    existing = new FocusOverlay(ring, layoutListener);
                    ACTIVE.put(view, existing);
                    view.addOnLayoutChangeListener(layoutListener);
                    view.getOverlay().add(ring);
                    stateChanged = true;
                }
                existing.drawable.setBounds(0, 0, view.getWidth(), view.getHeight());
                view.invalidate();
            } else if (existing != null) {
                view.getOverlay().remove(existing.drawable);
                view.removeOnLayoutChangeListener(existing.layoutListener);
                ACTIVE.remove(view);
                view.invalidate();
                stateChanged = true;
            }
        }

        // Multiple focus callbacks can refer to the same view; animate only once per transition.
        if (stateChanged) {
            float targetScale = hasFocus ? Math.max(1.07f, requestedScale) : 1f;
            view.animate().cancel();
            view.animate()
                    .scaleX(targetScale)
                    .scaleY(targetScale)
                    .translationZ(hasFocus ? 22f * density : 0f)
                    .setDuration(hasFocus ? 190L : 145L)
                    .setInterpolator(hasFocus
                            ? new OvershootInterpolator(1.05f)
                            : new DecelerateInterpolator())
                    .start();
        }
    }

    private static final class FocusOverlay {
        final FocusRingDrawable drawable;
        final View.OnLayoutChangeListener layoutListener;

        FocusOverlay(FocusRingDrawable drawable, View.OnLayoutChangeListener layoutListener) {
            this.drawable = drawable;
            this.layoutListener = layoutListener;
        }
    }

    private static final class FocusRingDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;
        private final RectF rect = new RectF();

        FocusRingDrawable(float density) {
            this.density = density;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            if (bounds.width() <= 0 || bounds.height() <= 0) return;

            float radius = Math.min(18f * density, bounds.height() * 0.24f);
            rect.set(bounds.left + 1.5f * density, bounds.top + 1.5f * density,
                    bounds.right - 1.5f * density, bounds.bottom - 1.5f * density);

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(24, 255, 255, 255));
            canvas.drawRoundRect(rect, radius, radius, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(4f * density);
            paint.setColor(Color.rgb(45, 215, 255));
            canvas.drawRoundRect(rect, radius, radius, paint);

            float inset = 4f * density;
            rect.inset(inset, inset);
            paint.setStrokeWidth(1.5f * density);
            paint.setColor(Color.WHITE);
            canvas.drawRoundRect(rect, Math.max(2f * density, radius - inset),
                    Math.max(2f * density, radius - inset), paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
