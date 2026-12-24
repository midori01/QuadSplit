package com.midori.quadsplit;

import android.app.ActivityManager.RunningTaskInfo;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BlendMode;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.view.SurfaceControl;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.function.Consumer;

/** What is drawn over the app of one cell: round corners, the stock resize veil and the shade for the keyboard. */
final class CellDecor {
    private static final int LAYER = Integer.MAX_VALUE;
    /** The stock radius is made for two halves and takes too much away from four cells. */
    private static final int RADIUS_DP = 12;

    private final Object veil;
    private final Method drawVeil;
    private final Method fadeOut;
    private final Method resized;
    private final Method releaseVeil;
    private final SurfaceControl leash;
    private final SurfaceControl shade;
    private final SurfaceControl[] corners = new SurfaceControl[4];
    private final int radius;

    CellDecor(Context context, ClassLoader loader, Object iconProvider, Configuration configuration,
            SurfaceControl leash, int cornerColor) throws ReflectiveOperationException {
        this.leash = leash;
        Class<?> type = loader.loadClass("com.android.wm.shell.common.split.SplitDecorManager");
        Constructor<?> constructor = type.getDeclaredConstructor(Configuration.class,
                loader.loadClass("com.android.launcher3.icons.IconProvider"));
        constructor.setAccessible(true);
        veil = constructor.newInstance(configuration, iconProvider);
        drawVeil = Reflect.method(type, "drawNextVeilFrameForSwapAnimation", RunningTaskInfo.class, Rect.class,
                SurfaceControl.Transaction.class, boolean.class, SurfaceControl.class, float.class, float.class);
        fadeOut = Reflect.method(type, "fadeOutDecor", Runnable.class, boolean.class);
        resized = Reflect.method(type, "onResized", SurfaceControl.Transaction.class, Consumer.class);
        releaseVeil = Reflect.method(type, "release", SurfaceControl.Transaction.class);
        Reflect.method(type, "inflate", Context.class, SurfaceControl.class).invoke(veil, context, leash);

        radius = Math.round(RADIUS_DP * context.getResources().getDisplayMetrics().density);
        shade = colorLayer("QuadSplitShade", leash, Color.BLACK);
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            t.setLayer(shade, LAYER).setVisibility(shade, false);
            for (int i = 0; i < corners.length; i++) {
                corners[i] = new SurfaceControl.Builder().setName("QuadSplitCorner").setParent(leash).build();
                try (HardwareBuffer buffer = corner(i, cornerColor)) {
                    t.setBuffer(corners[i], buffer);
                }
                t.setLayer(corners[i], LAYER).setVisibility(corners[i], true);
            }
            t.apply();
        }
    }

    /** The outside of a round corner; 0 is top left, 1 top right, 2 bottom left, 3 bottom right. */
    private HardwareBuffer corner(int position, int color) {
        Bitmap bitmap = Bitmap.createBitmap(radius, radius, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(color);
        Paint hole = new Paint(Paint.ANTI_ALIAS_FLAG);
        hole.setBlendMode(BlendMode.CLEAR);
        canvas.drawCircle(position % 2 == 0 ? radius : 0, position < 2 ? radius : 0, radius, hole);
        Bitmap hardware = bitmap.copy(Bitmap.Config.HARDWARE, false);
        HardwareBuffer buffer = hardware.getHardwareBuffer();
        hardware.recycle();
        bitmap.recycle();
        return buffer;
    }

    static SurfaceControl colorLayer(String name, SurfaceControl parent, int color)
            throws ReflectiveOperationException {
        SurfaceControl.Builder builder = new SurfaceControl.Builder().setName(name).setParent(parent);
        Reflect.method(builder.getClass(), "setColorLayer").invoke(builder);
        SurfaceControl layer = builder.build();
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            Reflect.method(t.getClass(), "setColor", SurfaceControl.class, float[].class)
                    .invoke(t, layer, Color.valueOf(color).getComponents());
            t.setVisibility(layer, false).apply();
        }
        return layer;
    }

    void fit(SurfaceControl.Transaction t, int width, int height) {
        for (int i = 0; i < corners.length; i++) {
            t.setPosition(corners[i], i % 2 == 0 ? 0 : width - radius, i < 2 ? 0 : height - radius);
        }
    }

    void setCornersVisible(SurfaceControl.Transaction t, boolean visible) {
        for (SurfaceControl corner : corners) t.setVisibility(corner, visible);
    }

    void setShade(SurfaceControl.Transaction t, float alpha) {
        t.setAlpha(shade, alpha).setVisibility(shade, alpha > 0.001f);
    }

    /** Hides the app behind its icon and colour while its size does not fit the cell. */
    void drawVeil(SurfaceControl.Transaction t, RunningTaskInfo app, Rect cell, boolean behind)
            throws ReflectiveOperationException {
        if (app != null && app.taskDescription != null) {
            drawVeil.invoke(veil, app, cell, t, behind, leash, 0f, 0f);
        }
    }

    void fadeOutVeil() throws ReflectiveOperationException {
        fadeOut.invoke(veil, (Runnable) () -> { }, false);
    }

    void onResized(SurfaceControl.Transaction t) throws ReflectiveOperationException {
        resized.invoke(veil, t, null);
    }

    void release() {
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            releaseVeil.invoke(veil, t);
            t.reparent(shade, null);
            for (SurfaceControl corner : corners) t.reparent(corner, null);
            t.apply();
        } catch (ReflectiveOperationException e) {
            MainHook.log("Cannot release the resize veil", e);
        }
        shade.release();
        for (SurfaceControl corner : corners) corner.release();
    }
}
