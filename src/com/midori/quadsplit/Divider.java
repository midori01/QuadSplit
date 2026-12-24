package com.midori.quadsplit;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Region;
import android.view.MotionEvent;
import android.view.SurfaceControl;
import android.view.SurfaceControlViewHost;
import android.view.View;
import android.view.WindowManager.LayoutParams;
import android.window.InputTransferToken;

/** A draggable line between cells, attached to the grid's own surface so that it follows it. */
final class Divider extends View {
    interface Listener {
        void onDragStart();

        void onDrag(float dx, float dy);

        void onDragEnd();
    }

    private static final int TOUCH_DP = 12;
    private static final int HANDLE_LENGTH_DP = 40;
    private static final int HANDLE_WIDTH_DP = 4;
    private static final int CROSSING_DP = 32;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final boolean vertical;
    private final int crossing;
    private final int touch;
    private final Listener listener;
    private final SurfaceControlViewHost host;
    private final SurfaceControlViewHost.SurfacePackage surfacePackage;
    private final SurfaceControl surface;
    private boolean both;
    private float downX;
    private float downY;

    /** The crossing is measured from the start of the line, -1 if no other line crosses it. */
    Divider(Context context, SurfaceControl parent, Rect line, boolean vertical, int crossing, Listener listener)
            throws ReflectiveOperationException {
        super(context);
        this.vertical = vertical;
        this.crossing = crossing;
        this.listener = listener;
        touch = dp(TOUCH_DP);
        paint.setColor(0xFFFFFFFF);
        LayoutParams params = new LayoutParams(line.width() + (vertical ? 2 * touch : 0),
                line.height() + (vertical ? 0 : 2 * touch), LayoutParams.TYPE_APPLICATION,
                LayoutParams.FLAG_NOT_FOCUSABLE | LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT);
        params.setTitle("QuadSplitDivider");
        host = new SurfaceControlViewHost(context, context.getDisplay(), (InputTransferToken) null);
        Reflect.method(SurfaceControlViewHost.class, "setView", View.class, LayoutParams.class)
                .invoke(host, this, params);
        surfacePackage = host.getSurfacePackage();
        surface = surfacePackage.getSurfaceControl();
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            t.reparent(surface, parent).setLayer(surface, Integer.MAX_VALUE).setVisibility(surface, true);
            move(t, line);
            t.apply();
        }
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        getRootSurfaceControl().setTouchableRegion(touchRegion(width, height));
    }

    /** Only the gap, the handles and the crossing take touches, so that the app edges stay usable. */
    private Region touchRegion(int width, int height) {
        Region region = vertical
                ? new Region(touch, 0, width - touch, height)
                : new Region(0, touch, width, height - touch);
        int length = vertical ? height : width, across = vertical ? width : height;
        if (crossing < 0) {
            addTarget(region, length / 2, HANDLE_LENGTH_DP, across);
        } else {
            addTarget(region, crossing / 2, HANDLE_LENGTH_DP, across);
            addTarget(region, (crossing + length) / 2, HANDLE_LENGTH_DP, across);
            addTarget(region, crossing, CROSSING_DP, across);
        }
        return region;
    }

    private void addTarget(Region region, int center, int reachDp, int across) {
        int from = center - dp(reachDp), to = center + dp(reachDp);
        if (vertical) region.op(0, from, across, to, Region.Op.UNION);
        else region.op(from, 0, to, across, Region.Op.UNION);
    }

    void move(SurfaceControl.Transaction t, Rect line) {
        t.setPosition(surface, line.left - (vertical ? touch : 0), line.top - (vertical ? 0 : touch));
    }

    void setVisible(SurfaceControl.Transaction t, boolean visible) {
        t.setVisibility(surface, visible);
    }

    void release() {
        host.release();
        surfacePackage.release();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int length = vertical ? getHeight() : getWidth();
        if (crossing < 0) {
            drawHandle(canvas, length / 2f);
        } else {
            drawHandle(canvas, crossing / 2f);
            drawHandle(canvas, (crossing + length) / 2f);
        }
    }

    private void drawHandle(Canvas canvas, float center) {
        float half = dp(HANDLE_LENGTH_DP) / 2f, r = dp(HANDLE_WIDTH_DP) / 2f;
        if (vertical) {
            float x = getWidth() / 2f;
            canvas.drawRoundRect(x - r, center - half, x + r, center + half, r, r, paint);
        } else {
            float y = getHeight() / 2f;
            canvas.drawRoundRect(center - half, y - r, center + half, y + r, r, r, paint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                downX = event.getRawX();
                downY = event.getRawY();
                float along = vertical ? event.getY() : event.getX();
                both = crossing >= 0 && Math.abs(along - crossing) < dp(CROSSING_DP);
                listener.onDragStart();
            }
            case MotionEvent.ACTION_MOVE -> listener.onDrag(
                    vertical || both ? event.getRawX() - downX : 0,
                    !vertical || both ? event.getRawY() - downY : 0);
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> listener.onDragEnd();
            default -> { }
        }
        return true;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
