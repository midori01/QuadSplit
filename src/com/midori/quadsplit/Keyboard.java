package com.midori.quadsplit;

import static com.midori.quadsplit.MainHook.log;

import android.view.Display;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;

/** Follows the keyboard the way the stock split screen does, so that a lower cell stays in view. */
final class Keyboard implements InvocationHandler {
    interface Grid {
        /** How far the grid may move up for the app that is typed in, -1 if that app is not in the grid. */
        int maxLift() throws ReflectiveOperationException;

        void setIgnoreKeyboard(boolean ignore);

        /** Tells the apps where they end up; the surfaces follow in {@link #onLift}. */
        void setLiftTarget(int lift) throws ReflectiveOperationException;

        void onLift(int lift, float shade) throws ReflectiveOperationException;

        void onTyping(boolean typing);
    }

    private static final float SHADE = 0.3f;

    private final Grid grid;
    private final Object controller;
    private final Object proxy;
    private boolean focused;
    private boolean shown;
    private boolean typing;
    private int startTop;
    private int endTop;
    private int lift;
    private int startLift;
    private int endLift;
    private float shade;
    private float startShade;
    private float endShade;

    Keyboard(ClassLoader loader, Object controller, Grid grid) throws ReflectiveOperationException {
        this.controller = controller;
        this.grid = grid;
        Class<?> type = loader.loadClass("com.android.wm.shell.common.DisplayImeController$ImePositionProcessor");
        proxy = Proxy.newProxyInstance(loader, new Class<?>[] {type}, this);
        Reflect.method(controller.getClass(), "addPositionProcessor", type).invoke(controller, proxy);
    }

    void stop() throws ReflectiveOperationException {
        List<?> processors = Reflect.get(controller, "mPositionProcessors");
        synchronized (processors) {
            processors.remove(proxy);
        }
    }

    /** The grid is laid out anew, without any lift; the keyboard may still be there. */
    void onArranged() {
        lift = startLift = endLift = 0;
    }

    /** The apps have the sizes of the new layout: move them up again if they need it. */
    void onResized() throws ReflectiveOperationException {
        int maxLift = typing ? grid.maxLift() : -1;
        if (maxLift < 0) return;
        lift = startLift = endLift = -Math.min(Math.abs(endTop - startTop), maxLift);
        if (lift != 0) grid.setLiftTarget(lift);
        grid.onLift(lift, shade);
    }

    void reset() {
        if (typing) grid.onTyping(false);
        focused = shown = typing = false;
        lift = startLift = endLift = 0;
        shade = startShade = endShade = 0;
    }

    private int start(int hiddenTop, int shownTop, boolean showing, boolean floating)
            throws ReflectiveOperationException {
        int maxLift = grid.maxLift();
        focused = maxLift >= 0;
        if (!focused && (showing || !shown)) {
            grid.setIgnoreKeyboard(false);
            return 0;
        }
        startTop = showing ? hiddenTop : shownTop;
        endTop = showing ? shownTop : hiddenTop;
        shown = showing;
        startShade = shade;
        endShade = showing ? SHADE : 0;
        startLift = lift;
        endLift = showing && !floating ? -Math.min(Math.abs(endTop - startTop), maxLift) : 0;
        if (endLift != startLift) grid.setLiftTarget(endLift);
        typing = showing && !floating;
        grid.onTyping(typing);
        if (showing) grid.setIgnoreKeyboard(false);
        return endLift != startLift ? 1 : 0;
    }

    private void progress(float share) throws ReflectiveOperationException {
        lift = Math.round(startLift + (endLift - startLift) * share);
        shade = startShade + (endShade - startShade) * share;
        grid.onLift(lift, shade);
    }

    @Override
    public Object invoke(Object self, Method method, Object[] args) {
        try {
            switch (method.getName()) {
                case "equals" -> { return self == args[0]; }
                case "hashCode" -> { return System.identityHashCode(this); }
                case "toString" -> { return "QuadSplitKeyboard"; }
                default -> { }
            }
            if ((int) args[0] == Display.DEFAULT_DISPLAY) {
                switch (method.getName()) {
                    case "onImeRequested" -> grid.setIgnoreKeyboard(true);
                    case "onImeStartPositioning" -> {
                        return start((int) args[1], (int) args[2], (boolean) args[3], (boolean) args[4]);
                    }
                    case "onImePositionChanged" -> {
                        if (moves() && endTop != startTop) {
                            progress(((int) args[1] - startTop) / (float) (endTop - startTop));
                        }
                    }
                    case "onImeEndPositioning" -> {
                        if ((boolean) args[1]) break;
                        if (moves()) progress(1);
                        if (shown) break;
                        startLift = 0;
                        startShade = 0;
                        grid.setIgnoreKeyboard(false);
                    }
                    case "onImeControlTargetChanged" -> {
                        if ((boolean) args[1]) break;
                        grid.setIgnoreKeyboard(false);
                        if (!shown && lift == 0 && shade == 0) break;
                        reset();
                        grid.setLiftTarget(0);
                        grid.onLift(0, 0);
                    }
                    default -> { }
                }
            }
        } catch (Throwable t) {
            log("Failed in " + method.getName(), t);
        }
        return method.getReturnType() == int.class ? 0 : null;
    }

    private boolean moves() {
        return focused && shown || !shown && (startLift != 0 || startShade != 0);
    }
}
