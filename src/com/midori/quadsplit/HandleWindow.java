package com.midori.quadsplit;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PointF;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.SurfaceControl;
import android.view.SurfaceControlViewHost;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager.LayoutParams;
import android.view.animation.PathInterpolator;
import android.window.InputTransferToken;

/** A small window over the lines, attached to the grid's own surface: drag to resize, double tap to swap. */
final class HandleWindow extends View {
    interface Listener {
        /** Returns false while another handle is held or the cells move. */
        boolean onDragStart();

        void onDrag(float dx, float dy);

        /** Speeds are in pixels per second. */
        /** The speed is null if the drag was interrupted. */
        void onDragEnd(PointF speed);

        void onDoubleTap(Layout.Handle handle);
    }

    private static final int REGION_LENGTH_DP = 80;
    private static final int REGION_WIDTH_DP = 48;
    private static final int LENGTH_DP = 40;
    private static final int WIDTH_DP = 4;
    private static final PathInterpolator TOUCH = new PathInterpolator(0.3f, 0f, 0.1f, 1f);
    private static final PathInterpolator RELEASE = new PathInterpolator(0.4f, 0f, 0.2f, 1f);

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Listener listener;
    private final SurfaceControlViewHost host;
    private final SurfaceControlViewHost.SurfacePackage surfacePackage;
    private final SurfaceControl surface;
    private final GestureDetector taps;
    private final int slop;
    private final int width;
    private final int height;
    private Layout.Handle handle;
    private VelocityTracker speed;
    private ValueAnimator resizing;
    private float length;
    private float downX;
    private float downY;
    private boolean moving;

    HandleWindow(Context context, SurfaceControl parent, Layout.Handle handle, Listener listener)
            throws ReflectiveOperationException {
        super(context);
        this.handle = handle;
        this.listener = listener;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        length = dp(LENGTH_DP);
        width = even(handle.grip() == Layout.Grip.HORIZONTAL ? REGION_LENGTH_DP : REGION_WIDTH_DP);
        height = even(handle.grip() == Layout.Grip.VERTICAL ? REGION_LENGTH_DP : REGION_WIDTH_DP);
        paint.setColor(0xFFFFFFFF);
        taps = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTapEvent(MotionEvent event) {
                if (!moving && event.getActionMasked() == MotionEvent.ACTION_UP) {
                    listener.onDoubleTap(HandleWindow.this.handle);
                }
                return true;
            }
        });
        LayoutParams params = new LayoutParams(width, height, LayoutParams.TYPE_APPLICATION,
                LayoutParams.FLAG_NOT_FOCUSABLE | LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT);
        params.setTitle("QuadSplitHandle");
        host = new SurfaceControlViewHost(context, context.getDisplay(), (InputTransferToken) null);
        Reflect.method(SurfaceControlViewHost.class, "setView", View.class, LayoutParams.class)
                .invoke(host, this, params);
        surfacePackage = host.getSurfacePackage();
        surface = surfacePackage.getSurfaceControl();
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            t.reparent(surface, parent).setLayer(surface, Integer.MAX_VALUE).apply();
        }
    }

    Layout.Grip grip() {
        return handle.grip();
    }

    void place(SurfaceControl.Transaction t, Layout.Handle next, int offsetX, int offsetY) {
        handle = next;
        t.setPosition(surface, next.center().x - width / 2f + offsetX, next.center().y - height / 2f + offsetY);
    }

    void setVisible(SurfaceControl.Transaction t, boolean visible) {
        t.setVisibility(surface, visible);
    }

    void release() {
        if (resizing != null) resizing.cancel();
        host.release();
        surfacePackage.release();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (handle.grip() == Layout.Grip.CROSSING) return;
        float x = getWidth() / 2f, y = getHeight() / 2f, half = length / 2, r = dp(WIDTH_DP) / 2f;
        if (handle.grip() == Layout.Grip.VERTICAL) canvas.drawRoundRect(x - r, y - half, x + r, y + half, r, r, paint);
        else canvas.drawRoundRect(x - half, y - r, x + half, y + r, r, r, paint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        taps.onTouchEvent(event);
        MotionEvent raw = MotionEvent.obtain(event);
        raw.setLocation(event.getRawX(), event.getRawY());
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                speed = VelocityTracker.obtain();
                speed.addMovement(raw);
                downX = raw.getX();
                downY = raw.getY();
                moving = false;
                animateLength(dp(LENGTH_DP) / 2f, 150, TOUCH);
            }
            case MotionEvent.ACTION_MOVE -> {
                if (speed == null) break;
                speed.addMovement(raw);
                float dx = handle.grip() == Layout.Grip.HORIZONTAL ? 0 : raw.getX() - downX;
                float dy = handle.grip() == Layout.Grip.VERTICAL ? 0 : raw.getY() - downY;
                if (!moving && Math.hypot(dx, dy) > slop) {
                    downX = raw.getX();
                    downY = raw.getY();
                    dx = dy = 0;
                    moving = listener.onDragStart();
                }
                if (moving) listener.onDrag(dx, dy);
            }
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                if (speed == null) break;
                speed.computeCurrentVelocity(1000);
                PointF end = new PointF(handle.grip() == Layout.Grip.HORIZONTAL ? 0 : speed.getXVelocity(),
                        handle.grip() == Layout.Grip.VERTICAL ? 0 : speed.getYVelocity());
                speed.recycle();
                speed = null;
                animateLength(dp(LENGTH_DP), 200, RELEASE);
                if (moving) listener.onDragEnd(event.getActionMasked() == MotionEvent.ACTION_UP ? end : null);
                moving = false;
            }
            default -> { }
        }
        raw.recycle();
        return true;
    }

    private void animateLength(float to, long duration, PathInterpolator interpolator) {
        if (resizing != null) resizing.cancel();
        resizing = ValueAnimator.ofFloat(length, to).setDuration(duration);
        resizing.setInterpolator(interpolator);
        resizing.addUpdateListener(a -> {
            length = (float) a.getAnimatedValue();
            invalidate();
        });
        resizing.start();
    }

    /** Keeps the middle on a whole pixel, so that the handle has sharp edges. */
    private int even(int value) {
        return dp(value) / 2 * 2;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
