package com.midori.quadsplit;

import android.app.ActivityManager.RunningTaskInfo;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.view.View;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Predicate;

import io.github.libxposed.api.XposedInterface;

/**
 * Runs in SystemUI: draws the stock app handles in the grid short and faint, at the very top of their cells,
 * and keeps them open to touch there.
 */
final class HandleLook {
    private static final float WIDTH = 0.35f;
    private static final float HEIGHT = 0.75f;
    private static final int ALPHA = 0x80;
    private static final int TOP_DP = 5;

    private HandleLook() {}

    static void install(XposedInterface xposed, ClassLoader loader, Predicate<RunningTaskInfo> inGrid)
            throws ReflectiveOperationException {
        Set<Object> small = Collections.newSetFromMap(new WeakHashMap<>());
        Class<?> holder = loader.loadClass("com.android.wm.shell.windowdecor.caption.apphandle.AppHandleViewHolder");
        Class<?> data = loader.loadClass(holder.getName() + "$HandleData");
        Class<?> controller = loader.loadClass("com.android.wm.shell.windowdecor.caption.apphandle.AppHandleController");
        for (Method m : controller.getDeclaredMethods()) {
            xposed.deoptimize(m);
            if (!m.getName().equals("getCurrentAppHandleTouchBounds")) continue;
            // The status bar lets touches through here. Stock knows only the places of its own two halves.
            xposed.hook(m).intercept(chain -> {
                Rect touch = (Rect) chain.proceed();
                RunningTaskInfo app = Reflect.get(chain.getThisObject(), "taskInfo");
                if (inGrid.test(app)) {
                    Rect cell = SplitHost.bounds(app);
                    touch.offset(cell.left, cell.top);
                }
                return touch;
            });
        }
        xposed.hook(Reflect.method(holder, "bindData", data)).intercept(chain -> {
            View handle = Reflect.get(chain.getThisObject(), "captionHandle");
            boolean change = inGrid.test(Reflect.get(chain.getArg(0), "taskInfo"))
                    ? small.add(handle) : small.remove(handle);
            if (change) handle.invalidate();
            return chain.proceed();
        });
        Class<?> view = loader.loadClass("com.android.wm.shell.windowdecor.common.DrawingHandle");
        xposed.hook(Reflect.method(view, "onDraw", Canvas.class)).intercept(chain -> {
            View handle = (View) chain.getThisObject();
            if (!small.contains(handle)) return chain.proceed();
            Canvas canvas = (Canvas) chain.getArg(0);
            float x = handle.getWidth() / 2f, y = handle.getHeight() / 2f;
            int saved = canvas.saveLayerAlpha(0, 0, handle.getWidth(), handle.getHeight(), ALPHA);
            canvas.translate(0, TOP_DP * handle.getResources().getDisplayMetrics().density - y);
            canvas.scale(WIDTH, HEIGHT, x, y);
            Object result = chain.proceed();
            canvas.restoreToCount(saved);
            return result;
        });
    }
}
