package com.midori.quadsplit;

import static com.midori.quadsplit.MainHook.log;

import android.app.ActivityManager.RunningTaskInfo;
import android.app.ActivityOptions;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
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

import io.github.libxposed.api.XposedInterface;

/** Runs in SystemUI: owns one fullscreen root task with four cells next to the stock split screen. */
final class SplitHost implements InvocationHandler {
    private static final int MAX_CELLS = 4;
    private static final int WINDOWING_MODE_FULLSCREEN = 1;
    private static final int WINDOWING_MODE_MULTI_WINDOW = 6;
    private static final int TRANSIT_OPEN = 1;
    private static final int TRANSIT_CHANGE = 6;
    private static final int MIN_WIDTH_DP = 600;
    private static final int GAP_DP = 8;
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
    private Method createTask;
    private Method startTransition;
    private BroadcastReceiver receiver;

    private WindowContainerToken root;
    private SurfaceControl rootLeash;
    private RunningTaskInfo rootInfo;
    private Rect rootBounds = new Rect();
    private final List<Cell> cells = new ArrayList<>();
    private List<Cell> used = new ArrayList<>();
    private final Map<Integer, SurfaceControl> leashes = new HashMap<>();
    private long startedAt;

    /** The coordinator is given only after a hot reload, when SystemUI already has one. */
    SplitHost(XposedInterface xposed, ClassLoader loader, Object existing) throws ReflectiveOperationException {
        this.loader = loader;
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
        startTransition = Reflect.method(transitions.getClass(), "startTransition", int.class,
                WindowContainerTransaction.class,
                loader.loadClass("com.android.wm.shell.transition.Transitions$TransitionHandler"));
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                int[] tasks = intent.getIntArrayExtra(MainHook.EXTRA_TASKS);
                if (tasks == null || tasks.length < 2 || tasks.length > MAX_CELLS) return;
                try {
                    start(tasks);
                } catch (Throwable t) {
                    log("Cannot start", t);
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
            used = new ArrayList<>();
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
        if (context.getResources().getConfiguration().smallestScreenWidthDp < MIN_WIDTH_DP) return;
        WindowContainerTransaction wct = new WindowContainerTransaction();
        ensureRoot(wct);
        for (Cell cell : cells) {
            for (Map.Entry<Integer, RunningTaskInfo> child : cell.children.entrySet()) {
                if (Arrays.stream(tasks).noneMatch(id -> id == child.getKey())) {
                    wct.reparent(token(child.getValue()), null, false);
                }
            }
        }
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
    private void arrange(WindowContainerTransaction wct, List<Cell> next) {
        for (Cell cell : used) wct.clearAdjacentRoots(cell.token);
        used = next;
        Rect[] rects = Layout.cells(rootBounds, used.size(), dp(GAP_DP));
        for (int i = 0; i < rects.length; i++) wct.setBounds(used.get(i).token, rects[i]);
        wct.setAdjacentRoots(used.stream().map(c -> c.token).toArray(WindowContainerToken[]::new));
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
        List<Cell> filled = used.stream().filter(c -> !c.children.isEmpty()).toList();
        if (filled.size() == used.size()) return;
        try {
            if (filled.size() < 2) {
                leave(filled.isEmpty() ? -1 : filled.get(0).children.keySet().iterator().next());
                return;
            }
            WindowContainerTransaction wct = new WindowContainerTransaction();
            arrange(wct, new ArrayList<>(filled));
            startTransition.invoke(transitions, TRANSIT_CHANGE, wct, null);
        } catch (Throwable t) {
            log("Cannot rearrange", t);
        }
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
        wct.reorder(root, false);
        startTransition.invoke(transitions, TRANSIT_CHANGE, wct, null);
        log("Leave, kept task " + keptTaskId, null);
    }

    private void onRootChanged(RunningTaskInfo info) throws ReflectiveOperationException {
        Rect old = new Rect(rootBounds);
        updateRoot(info);
        if (used.isEmpty() || old.equals(rootBounds)) return;
        if (Reflect.<Configuration>get(info, "configuration").smallestScreenWidthDp < MIN_WIDTH_DP) {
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
        for (Cell cell : cells) if (cell != parent) cell.children.remove(info.taskId);
        if (parent != null) parent.children.put(info.taskId, info);
    }

    private void onVanished(int taskId) {
        if (cellOf(taskId) != null || rootInfo != null && rootInfo.taskId == taskId) {
            root = null;
            rootInfo = null;
            cells.clear();
            used = new ArrayList<>();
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
                case "supportCompatUI" -> { return false; }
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
        return null;
    }

    private void dump(String prefix, PrintWriter out) {
        out.println(prefix + "QuadSplit bounds=" + rootBounds + " used=" + used.size());
        for (Cell cell : cells) out.println(prefix + "  cell task=" + cell.taskId + " apps=" + cell.children.keySet());
    }

    private SurfaceControl leashOf(int taskId) {
        for (Cell cell : cells) {
            if (cell.taskId == taskId) return cell.leash;
        }
        return leashes.getOrDefault(taskId, rootLeash);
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
