package com.midori.quadsplit;

import static com.midori.quadsplit.MainHook.log;

import android.app.ActivityManager.RunningTaskInfo;
import android.app.ActivityOptions;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Point;
import android.graphics.PointF;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.view.Display;
import android.view.SurfaceControl;
import android.window.TaskAppearedInfo;
import android.window.TaskCreationParams;
import android.window.TaskPropertiesRequest;
import android.window.WindowContainerToken;
import android.window.WindowContainerTransaction;

import java.io.PrintWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.github.libxposed.api.XposedInterface;

/** Runs in SystemUI: owns one fullscreen root task with four cells next to the stock split screen. */
final class SplitHost implements InvocationHandler, Divider.Listener {
    private static final int RECENTS_NOT_RUNNING = 1;
    private static final int RECENTS_ANIMATING = 4;
    private static final int MAX_CELLS = 4;
    private static final int WINDOWING_MODE_FULLSCREEN = 1;
    private static final int WINDOWING_MODE_MULTI_WINDOW = 6;
    private static final int TRANSIT_OPEN = 1;
    private static final int TRANSIT_CHANGE = 6;
    private static final int GAP_DP = 8;
    private static final float MIN_SHARE = 0.2f;
    private static final float[] SNAP_SHARES = {1 / 3f, 1 / 2f, 2 / 3f};
    private static final float SNAP_RANGE = 0.03f;
    private static final int SETTLE_MS = 400;
    private static final int START_SETTLE_MS = 2500;

    private static final class Cell {
        WindowContainerToken token;
        SurfaceControl leash;
        int taskId;
        final Map<Integer, RunningTaskInfo> children = new LinkedHashMap<>();
    }

    private final ClassLoader loader;
    private final Runnable settle = this::settle;

    private Object coordinator;
    private Context context;
    private Handler handler;
    private Object organizer;
    private Object transitions;
    private Object listener;
    private Object resizeHandler;
    private Method createTask;
    private Method startTransition;
    private BroadcastReceiver receiver;
    private List<Object> recentsListeners;
    private Object recentsListener;
    private boolean recentsOpen;

    private WindowContainerToken root;
    private SurfaceControl rootLeash;
    private RunningTaskInfo rootInfo;
    private Rect rootBounds = new Rect();
    private final List<Cell> cells = new ArrayList<>();
    private List<Cell> used = new ArrayList<>();
    private final Map<Integer, SurfaceControl> leashes = new HashMap<>();
    private long startedAt;

    private PointF split = new PointF(0.5f, 0.5f);
    private PointF dragStart = split;
    private boolean dragging;
    private Layout layout;
    private Divider vertical;
    private Divider horizontal;
    private final List<SurfaceControl> backgrounds = new ArrayList<>();

    /** The coordinator is given only after a hot reload, when SystemUI already has one. */
    SplitHost(XposedInterface xposed, ClassLoader loader, Object existing) throws ReflectiveOperationException {
        this.loader = loader;
        hookHandleMenu(xposed);
        HandleButton.install(xposed, loader);
        if (existing != null) {
            attach(existing);
            return;
        }
        Class<?> type = loader.loadClass("com.android.wm.shell.splitscreen.StageCoordinator");
        for (Constructor<?> constructor : type.getDeclaredConstructors()) {
            xposed.hook(constructor).intercept(chain -> {
                Object result = chain.proceed();
                if (coordinator == null) {
                    try {
                        attach(chain.getThisObject());
                    } catch (Throwable t) {
                        log("Cannot attach to the split screen code", t);
                    }
                }
                return result;
            });
        }
    }

    /** The stock menu under an app's handle knows only the two stock split screen halves. */
    private void hookHandleMenu(XposedInterface xposed) throws ReflectiveOperationException {
        Class<?> menu = loader.loadClass("com.android.wm.shell.windowdecor.HandleMenu");
        xposed.deoptimize(Reflect.method(menu, "updateHandleMenuPillPositions", int.class, int.class));
        Class<?> position = loader.loadClass("com.android.wm.shell.windowdecor.common.DesktopMenuPositionUtilityKt");
        for (Method m : position.getDeclaredMethods()) {
            if (!m.getName().equals("calculateMenuPosition")) continue;
            xposed.hook(m).intercept(chain -> {
                Point point = (Point) chain.proceed();
                RunningTaskInfo info = (RunningTaskInfo) chain.getArg(1);
                if (isInGrid(info.taskId) && !(boolean) chain.getArg(8)) {
                    Rect bounds = bounds(info);
                    int width = (int) chain.getArg(6);
                    point.offset(bounds.left, bounds.top);
                    point.x = Math.max(rootBounds.left, Math.min(rootBounds.right - width, point.x));
                }
                return point;
            });
        }
        Class<?> desktop = loader.loadClass("com.android.wm.shell.desktopmode.DesktopTasksController");
        for (Method m : desktop.getDeclaredMethods()) {
            if (!m.getName().equals("moveToFullscreen") || m.getParameterTypes()[0] != int.class) continue;
            xposed.hook(m).intercept(chain -> {
                int taskId = (int) chain.getArg(0);
                if (!isInGrid(taskId)) return chain.proceed();
                handler.post(() -> {
                    try {
                        leave(taskId);
                    } catch (Throwable t) {
                        log("Cannot go fullscreen", t);
                    }
                });
                return null;
            });
        }
    }

    private boolean isInGrid(int taskId) {
        return used.stream().anyMatch(c -> c.children.containsKey(taskId));
    }

    Object coordinator() {
        return coordinator;
    }

    private void attach(Object target) throws ReflectiveOperationException {
        context = Reflect.get(target, "mContext");
        handler = Reflect.get(target, "mMainHandler");
        organizer = Reflect.get(target, "mTaskOrganizer");
        transitions = Reflect.get(target, "mTransitions");
        Class<?> listenerType = loader.loadClass("com.android.wm.shell.TaskListener");
        listener = Proxy.newProxyInstance(loader, new Class<?>[] {listenerType}, this);
        createTask = Reflect.method(organizer.getClass(), "createTask", TaskCreationParams.class, listenerType);
        Class<?> handlerType = loader.loadClass("com.android.wm.shell.transition.Transitions$TransitionHandler");
        resizeHandler = Proxy.newProxyInstance(loader, new Class<?>[] {handlerType}, this);
        startTransition = Reflect.method(transitions.getClass(), "startTransition", int.class,
                WindowContainerTransaction.class, handlerType);
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                int[] tasks = intent.getIntArrayExtra(MainHook.EXTRA_TASKS);
                if (tasks == null || tasks.length < 2 || tasks.length > MAX_CELLS) return;
                try {
                    start(tasks);
                } catch (Throwable t) {
                    log("Cannot start", t);
                    used = new ArrayList<>();
                    releaseDividers();
                }
            }
        };
        context.registerReceiver(receiver, new IntentFilter(MainHook.ACTION_START), MainHook.PERMISSION, handler,
                Context.RECEIVER_EXPORTED);
        coordinator = target;
        log("Ready in SystemUI", null);
    }

    /** Hands all apps back and removes everything this instance registered. */
    boolean shutDown() {
        if (coordinator == null) return true;
        return Threads.runAndWait(handler, () -> {
            context.unregisterReceiver(receiver);
            handler.removeCallbacks(settle);
            if (recentsListeners != null) recentsListeners.remove(recentsListener);
            used = new ArrayList<>();
            releaseDividers();
            removeBackgrounds();
            if (root == null) return;
            WindowContainerTransaction wct = new WindowContainerTransaction();
            for (Cell cell : cells) {
                wct.clearAdjacentRoots(cell.token);
                wct.reparentTasks(cell.token, null, null, null, false);
            }
            Reflect.method(organizer.getClass(), "applyTransaction", WindowContainerTransaction.class)
                    .invoke(organizer, wct);
            Method delete = Reflect.method(organizer.getClass(), "deleteTask", WindowContainerToken.class);
            for (Cell cell : cells) delete.invoke(organizer, cell.token);
            delete.invoke(organizer, root);
        });
    }

    private void start(int[] tasks) throws ReflectiveOperationException {
        if (context.getResources().getConfiguration().smallestScreenWidthDp < MainHook.MIN_WIDTH_DP) return;
        WindowContainerTransaction wct = new WindowContainerTransaction();
        watchRecents();
        ensureRoot(wct);
        for (Cell cell : cells) {
            for (Map.Entry<Integer, RunningTaskInfo> child : cell.children.entrySet()) {
                if (Arrays.stream(tasks).noneMatch(id -> id == child.getKey())) {
                    wct.reparent(token(child.getValue()), null, false);
                }
            }
        }
        split = new PointF(0.5f, 0.5f);
        arrange(wct, new ArrayList<>(cells.subList(0, tasks.length)));
        for (int i = 0; i < tasks.length; i++) {
            wct.startTask(tasks[i], launchOptions(used.get(i)));
        }
        wct.reorder(root, true);
        startTransition.invoke(transitions, TRANSIT_OPEN, wct, null);
        startedAt = SystemClock.uptimeMillis();
        scheduleSettle();
        log("Start " + Arrays.toString(tasks) + " in " + rootBounds, null);
    }

    /** Apps that just started get time to arrive, even if others leave meanwhile. */
    private void scheduleSettle() {
        long now = SystemClock.uptimeMillis();
        handler.removeCallbacks(settle);
        handler.postDelayed(settle, Math.max(SETTLE_MS, startedAt + START_SETTLE_MS - now));
    }

    private void ensureRoot(WindowContainerTransaction wct) throws ReflectiveOperationException {
        if (root == null) {
            TaskAppearedInfo info = create(new TaskCreationParams.Builder()
                    .setName("QuadRoot").setDisplayId(0).setOnTop(false)
                    .setWindowingMode(WINDOWING_MODE_FULLSCREEN)
                    .setTaskPropertiesRequest(new TaskPropertiesRequest().setForceOpaque(true)));
            rootLeash = info.getLeash();
            updateRoot(info.getTaskInfo());
            root = token(rootInfo);
        }
        while (cells.size() < MAX_CELLS) {
            TaskAppearedInfo info = create(new TaskCreationParams.Builder()
                    .setName("QuadCell" + cells.size()).setDisplayId(0).setParentContainer(root)
                    .setWindowingMode(WINDOWING_MODE_MULTI_WINDOW));
            Cell cell = new Cell();
            cell.token = token(info.getTaskInfo());
            cell.taskId = info.getTaskInfo().taskId;
            cell.leash = info.getLeash();
            cells.add(cell);
            wct.setDisallowOverrideBoundsForChildren(cell.token, true);
            wct.setDisallowOverrideWindowingModeForChildren(cell.token, true);
            wct.setInterceptBackPressedOnTaskRoot(cell.token, true);
        }
    }

    private TaskAppearedInfo create(TaskCreationParams.Builder params) throws ReflectiveOperationException {
        TaskAppearedInfo info = (TaskAppearedInfo) createTask.invoke(organizer, params.build(), listener);
        if (info == null) throw new IllegalStateException("createTask failed");
        return info;
    }

    /** Gives the listed cells their places and lets them all stay resumed side by side. */
    private void arrange(WindowContainerTransaction wct, List<Cell> next) throws ReflectiveOperationException {
        for (Cell cell : used) wct.clearAdjacentRoots(cell.token);
        used = next;
        removeBackgrounds();
        place(wct);
        wct.setAdjacentRoots(used.stream().map(c -> c.token).toArray(WindowContainerToken[]::new));
    }

    private void place(WindowContainerTransaction wct) throws ReflectiveOperationException {
        layout = new Layout(rootBounds, used.size(), dp(GAP_DP), split);
        for (int i = 0; i < used.size(); i++) wct.setBounds(used.get(i).token, layout.cells[i]);
        releaseDividers();
        Rect v = layout.vertical, h = layout.horizontal;
        boolean cross = used.size() == MAX_CELLS;
        if (v != null) {
            vertical = new Divider(context, rootLeash, v, true, cross ? h.centerY() - v.top : -1, this);
        }
        if (h != null) {
            horizontal = new Divider(context, rootLeash, h, false, cross ? v.centerX() - h.left : -1, this);
        }
        if (recentsOpen) showDividers(false);
    }

    /** The first grid starts long after SystemUI has set up its Recents code. */
    private void watchRecents() throws ReflectiveOperationException {
        if (recentsListeners != null) return;
        Object recentTasks = Reflect.<Optional<?>>get(coordinator, "mRecentTasks").orElseThrow();
        List<Object> listeners = Reflect.get(Reflect.get(recentTasks, "mTransitionHandler"), "mStateListeners");
        recentsListener = Proxy.newProxyInstance(loader, new Class<?>[] {
                loader.loadClass("com.android.wm.shell.recents.RecentsTransitionStateListener")}, this);
        listeners.add(recentsListener);
        recentsListeners = listeners;
    }

    private void onRecentsState(int state) {
        if (state != RECENTS_ANIMATING && state != RECENTS_NOT_RUNNING) return;
        recentsOpen = state == RECENTS_ANIMATING;
        showDividers(!recentsOpen);
    }

    private void showDividers(boolean visible) {
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            if (vertical != null) vertical.setVisible(t, visible);
            if (horizontal != null) horizontal.setVisible(t, visible);
            t.apply();
        }
    }

    private void releaseDividers() {
        dragging = false;
        if (vertical != null) vertical.release();
        if (horizontal != null) horizontal.release();
        vertical = null;
        horizontal = null;
    }

    @Override
    public void onDragStart() {
        dragging = true;
        dragStart = split;
        removeBackgrounds();
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            showLayout(t);
            for (Cell cell : used) addBackground(t, cell);
            t.apply();
        } catch (ReflectiveOperationException e) {
            log("Cannot add backgrounds", e);
        }
    }

    /** Fills the part of a growing cell that its app does not cover until the drag ends. */
    private void addBackground(SurfaceControl.Transaction t, Cell cell) throws ReflectiveOperationException {
        if (cell.children.isEmpty()) return;
        RunningTaskInfo app = topApp(cell);
        int color = app.taskDescription == null ? Color.BLACK : app.taskDescription.getBackgroundColor();
        SurfaceControl.Builder builder = new SurfaceControl.Builder().setName("QuadSplitBackground").setParent(cell.leash);
        Reflect.method(builder.getClass(), "setColorLayer").invoke(builder);
        SurfaceControl layer = builder.build();
        backgrounds.add(layer);
        Reflect.method(t.getClass(), "setColor", SurfaceControl.class, float[].class)
                .invoke(t, layer, Color.valueOf(color).getComponents());
        t.setLayer(layer, -1).setVisibility(layer, true);
    }

    private void removeBackgrounds() {
        if (backgrounds.isEmpty()) return;
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            for (SurfaceControl layer : backgrounds) t.reparent(layer, null);
            t.apply();
        }
        backgrounds.forEach(SurfaceControl::release);
        backgrounds.clear();
    }

    @Override
    public void onDrag(float dx, float dy) {
        if (!dragging) return;
        split = new PointF(clamp(dragStart.x + dx / rootBounds.width()), clamp(dragStart.y + dy / rootBounds.height()));
        layout = new Layout(rootBounds, used.size(), dp(GAP_DP), split);
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            showLayout(t);
            if (vertical != null) vertical.move(t, layout.vertical);
            if (horizontal != null) horizontal.move(t, layout.horizontal);
            t.apply();
        } catch (ReflectiveOperationException e) {
            log("Cannot preview the new sizes", e);
        }
    }

    @Override
    public void onDragEnd() {
        if (!dragging) return;
        dragging = false;
        split = new PointF(snap(split.x), snap(split.y));
        handler.post(() -> {
            if (used.isEmpty() || dragging) return;
            try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
                WindowContainerTransaction wct = new WindowContainerTransaction();
                place(wct);
                showLayout(t);
                t.apply();
                startTransition.invoke(transitions, TRANSIT_CHANGE, wct, resizeHandler);
            } catch (Throwable e) {
                log("Cannot resize", e);
            }
        });
    }

    private void showLayout(SurfaceControl.Transaction t) throws ReflectiveOperationException {
        Method crop = Reflect.method(t.getClass(), "setWindowCrop", SurfaceControl.class, int.class, int.class);
        for (int i = 0; i < used.size(); i++) {
            Rect rect = layout.cells[i];
            t.setPosition(used.get(i).leash, rect.left - rootBounds.left, rect.top - rootBounds.top);
            crop.invoke(t, used.get(i).leash, rect.width(), rect.height());
        }
    }

    private static float clamp(float share) {
        return Math.max(MIN_SHARE, Math.min(1 - MIN_SHARE, share));
    }

    private static float snap(float share) {
        for (float s : SNAP_SHARES) if (Math.abs(share - s) < SNAP_RANGE) return s;
        return share;
    }

    /** The drag already showed the new sizes, so there is nothing left to animate. */
    private void finishResize(SurfaceControl.Transaction start, Object callback) throws ReflectiveOperationException {
        if (!used.isEmpty()) showLayout(start);
        start.apply();
        if (!dragging) removeBackgrounds();
        Reflect.method(callback.getClass(), "onTransitionFinished", WindowContainerTransaction.class)
                .invoke(callback, (Object) null);
    }

    private static Bundle launchOptions(Cell cell) throws ReflectiveOperationException {
        ActivityOptions options = ActivityOptions.makeBasic();
        Reflect.method(ActivityOptions.class, "setLaunchRootTask", WindowContainerToken.class)
                .invoke(options, cell.token);
        Reflect.method(ActivityOptions.class, "setDisallowEnterPictureInPictureWhileLaunching", boolean.class)
                .invoke(options, true);
        return options.toBundle();
    }

    /** Closes the gaps left by apps that are gone, or leaves split screen when one app is left. */
    private void settle() {
        handler.removeCallbacks(settle);
        if (used.isEmpty()) return;
        List<Cell> filled = cells.stream().filter(c -> !c.children.isEmpty()).toList();
        if (filled.equals(used)) return;
        try {
            if (filled.size() < 2) {
                leave(filled.isEmpty() ? -1 : topApp(filled.get(0)).taskId);
                return;
            }
            WindowContainerTransaction wct = new WindowContainerTransaction();
            arrange(wct, filled);
            startTransition.invoke(transitions, TRANSIT_CHANGE, wct, null);
        } catch (Throwable t) {
            log("Cannot rearrange", t);
        }
    }

    private static RunningTaskInfo topApp(Cell cell) throws ReflectiveOperationException {
        RunningTaskInfo last = null;
        for (RunningTaskInfo app : cell.children.values()) {
            if (Reflect.<Boolean>get(app, "isVisible")) return app;
            last = app;
        }
        return last;
    }

    /** Hands every app back to the system. The kept one stays in front if split screen was. */
    private void leave(int keptTaskId) throws ReflectiveOperationException {
        boolean visible = rootInfo != null && (boolean) Reflect.get(rootInfo, "isVisible");
        WindowContainerTransaction wct = new WindowContainerTransaction();
        RunningTaskInfo kept = null;
        for (Cell cell : cells) {
            for (RunningTaskInfo child : cell.children.values()) {
                if (child.taskId == keptTaskId) kept = child;
                else wct.reparent(token(child), null, false);
            }
        }
        if (kept != null) wct.reparent(token(kept), null, visible);
        for (Cell cell : used) wct.clearAdjacentRoots(cell.token);
        used = new ArrayList<>();
        releaseDividers();
        removeBackgrounds();
        wct.reorder(root, false);
        startTransition.invoke(transitions, TRANSIT_CHANGE, wct, null);
        log("Leave, kept task " + keptTaskId, null);
    }

    private void onRootChanged(RunningTaskInfo info) throws ReflectiveOperationException {
        Rect old = new Rect(rootBounds);
        updateRoot(info);
        if (used.isEmpty() || old.equals(rootBounds)) return;
        if (Reflect.<Configuration>get(info, "configuration").smallestScreenWidthDp < MainHook.MIN_WIDTH_DP) {
            leave(focusedChild());
            return;
        }
        WindowContainerTransaction wct = new WindowContainerTransaction();
        arrange(wct, used);
        startTransition.invoke(transitions, TRANSIT_CHANGE, wct, null);
    }

    private int focusedChild() throws ReflectiveOperationException {
        RunningTaskInfo focused = Reflect.get(organizer, "mLastFocusedTaskInfo");
        int first = -1;
        for (Cell cell : used) {
            for (int id : cell.children.keySet()) {
                if (focused != null && focused.taskId == id) return id;
                if (first == -1) first = id;
            }
        }
        return first;
    }

    private void updateRoot(RunningTaskInfo info) throws ReflectiveOperationException {
        rootInfo = info;
        rootBounds = bounds(info);
    }

    private static Rect bounds(RunningTaskInfo info) throws ReflectiveOperationException {
        Object window = Reflect.field(Configuration.class, "windowConfiguration")
                .get(Reflect.get(info, "configuration"));
        return new Rect(Reflect.<Rect>call(window, "getBounds"));
    }

    private void onAppeared(RunningTaskInfo info, SurfaceControl leash) throws ReflectiveOperationException {
        Cell cell = cellOf(info.taskId);
        if (cell != null) {
            cell.leash = leash;
        } else if (rootInfo != null && rootInfo.taskId == info.taskId) {
            rootLeash = leash;
        } else {
            leashes.put(info.taskId, leash);
            track(info);
        }
    }

    private void onInfoChanged(RunningTaskInfo info) throws ReflectiveOperationException {
        if (rootInfo != null && rootInfo.taskId == info.taskId) onRootChanged(info);
        else if (cellOf(info.taskId) == null) track(info);
    }

    /** An app can move from one cell to another without a vanish callback. */
    private void track(RunningTaskInfo info) throws ReflectiveOperationException {
        Cell parent = cellOf(Reflect.get(info, "parentTaskId"));
        for (Cell cell : cells) if (cell != parent && cell.children.remove(info.taskId) != null) scheduleSettle();
        if (parent == null) return;
        parent.children.put(info.taskId, info);
        if (!used.contains(parent)) scheduleSettle();
    }

    private void onVanished(int taskId) {
        if (cellOf(taskId) != null || rootInfo != null && rootInfo.taskId == taskId) {
            root = null;
            rootInfo = null;
            cells.clear();
            used = new ArrayList<>();
            releaseDividers();
            removeBackgrounds();
            leashes.clear();
            return;
        }
        leashes.remove(taskId);
        for (Cell cell : cells) if (cell.children.remove(taskId) != null) scheduleSettle();
    }

    /** Back on the last screen of an app: send that app to the background. */
    private void onBack(RunningTaskInfo info) throws ReflectiveOperationException {
        WindowContainerTransaction wct = new WindowContainerTransaction();
        wct.reparent(token(info), null, false);
        startTransition.invoke(transitions, TRANSIT_CHANGE, wct, null);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        try {
            switch (method.getName()) {
                case "onTaskAppeared" -> onAppeared((RunningTaskInfo) args[0], (SurfaceControl) args[1]);
                case "onTaskInfoChanged" -> onInfoChanged((RunningTaskInfo) args[0]);
                case "onTaskVanished" -> onVanished(((RunningTaskInfo) args[0]).taskId);
                case "onBackOnTaskRoot" -> onBack((RunningTaskInfo) args[0]);
                case "attachChildSurfaceToTask" ->
                        ((SurfaceControl.Builder) args[1]).setParent(leashOf((int) args[0]));
                case "reparentChildSurfaceToTask" ->
                        ((SurfaceControl.Transaction) args[1]).reparent((SurfaceControl) args[2], leashOf((int) args[0]));
                case "onTransitionStateChanged" -> {
                    if ((int) args[1] == Display.DEFAULT_DISPLAY) onRecentsState((int) args[0]);
                }
                case "startAnimation" -> {
                    finishResize((SurfaceControl.Transaction) args[2], args[4]);
                    return true;
                }
                case "onTransitionConsumed" -> {
                    if (!dragging) removeBackgrounds();
                }
                case "onNewTaskListenerDetected" -> { return true; }
                case "equals" -> { return proxy == args[0]; }
                case "hashCode" -> { return System.identityHashCode(this); }
                case "toString" -> { return "QuadSplit"; }
                default -> {
                    if (method.getName().startsWith("dump")) dump((String) args[0], (PrintWriter) args[1]);
                }
            }
        } catch (Throwable t) {
            log("Failed in " + method.getName(), t);
        }
        return method.getReturnType() == boolean.class ? false : null;
    }

    private void dump(String prefix, PrintWriter out) {
        out.println(prefix + "QuadSplit bounds=" + rootBounds + " used=" + used.size());
        for (Cell cell : cells) out.println(prefix + "  cell task=" + cell.taskId + " apps=" + cell.children.keySet());
    }

    private SurfaceControl leashOf(int taskId) {
        Cell cell = cellOf(taskId);
        return cell != null ? cell.leash : leashes.getOrDefault(taskId, rootLeash);
    }

    private Cell cellOf(int taskId) {
        for (Cell cell : cells) if (cell.taskId == taskId) return cell;
        return null;
    }

    private static WindowContainerToken token(RunningTaskInfo info) throws ReflectiveOperationException {
        return Reflect.get(info, "token");
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
