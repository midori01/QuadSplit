package com.midori.quadsplit;

import android.app.ActivityManager.RunningTaskInfo;
import android.view.SurfaceControl;
import android.window.WindowContainerToken;

import java.util.LinkedHashMap;
import java.util.Map;

/** One place in the grid: a container task and the apps inside it. */
final class Cell {
    WindowContainerToken token;
    RunningTaskInfo info;
    SurfaceControl leash;
    CellDecor decor;
    final Map<Integer, RunningTaskInfo> children = new LinkedHashMap<>();

    /** The app on top, null if the cell is empty. */
    RunningTaskInfo app() throws ReflectiveOperationException {
        RunningTaskInfo last = null;
        for (RunningTaskInfo app : children.values()) {
            if (Reflect.<Boolean>get(app, "isVisible")) return app;
            last = app;
        }
        return last;
    }

    boolean contains(Object container) throws ReflectiveOperationException {
        if (token.equals(container)) return true;
        for (RunningTaskInfo app : children.values()) if (Reflect.get(app, "token").equals(container)) return true;
        return false;
    }

    void releaseDecor() {
        if (decor != null) decor.release();
        decor = null;
    }
}
