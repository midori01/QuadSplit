package com.midori.quadsplit;

import static com.midori.quadsplit.MainHook.log;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.ActivityManager.RunningTaskInfo;
import android.app.ActivityOptions;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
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
import android.window.TransitionInfo;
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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import io.github.libxposed.api.XposedInterface;

/** Runs in SystemUI: owns one fullscreen root task with four cells next to the stock split screen. */
final class SplitHost implements InvocationHandler, Board.Owner, Keyboard.Grid {
    private static final int RECENTS_NOT_RUNNING = 1;
    private static final int RECENTS_ANIMATING = 4;
    private static final String PREFERENCES = "quadsplit";
    private static final int MAX_CELLS = 4;
    private static final int WINDOWING_MODE_FULLSCREEN = 1;
    private static final int WINDOWING_MODE_MULTI_WINDOW = 6;
    private static final int TRANSIT_OPEN = 1;
    private static final int TRANSIT_CLOSE = 2;
    private static final int TRANSIT_TO_BACK = 4;
    private static final int TRANSIT_CHANGE = 6;
    private static final int FADE_MS = 150;
    private static final int SETTLE_MS = 200;
    private static final int START_SETTLE_MS = 2500;

    private final ClassLoader loader;
    private final Runnable settle = this::settle;

    private Object coordinator;
    private Context context;
    private Handler handler;
    private Object organizer;
    private Object transitions;
    private Object listener;
    private Object transitionHandler;
    private Object captions;
    /** Transitions started here for new cell sizes and for apps sent away with Back. */
    private final Set<Object> resizes = new HashSet<>();
    private final Set<Object> closes = new HashSet<>();
    private final Map<Object, ValueAnimator> fades = new HashMap<>();
    private Method createTask;
    private Method startTransition;
    private BroadcastReceiver receiver;
    private List<Object> recentsListeners;
    private Object recentsListener;
    private Keyboard keyboard;
    private Board board;
    private Folded folded;

    private WindowContainerToken root;
    private SurfaceControl rootLeash;
    private RunningTaskInfo rootInfo;
    private Rect rootBounds = new Rect();
    private final List<Cell> cells = new ArrayList<>();
    private List<Cell> used = new ArrayList<>();
    private final Map<Integer, SurfaceControl> leashes = new HashMap<>();
    private long startedAt;
    private boolean ignoringKeyboard;

    /** The grid that was open when the device was folded. */
    private record Folded(int[] tasks, PointF split, boolean mirrored) {}

    /** The coordinator is given only after a hot reload, when SystemUI already has one. */
    SplitHost(XposedInterface xposed, ClassLoader loader, Object existing) throws ReflectiveOperationException {
        this.loader = loader;
        hookHandleMenu(xposed);
        HandleButton.install(xposed, loader, this::isInGrid);
        HandleLook.install(xposed, loader, this::isCellApp);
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
                handler.post(() -> leaveWith(taskId));
                return null;
            });
        }
    }

    private boolean isCellApp(RunningTaskInfo app) {
        try {
            return cellOf(Reflect.get(app, "parentTaskId")) != null;
        } catch (ReflectiveOperationException e) {
            return false;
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
        captions = Reflect.<Optional<?>>get(target, "mWindowDecorViewModel").orElse(null);
        Class<?> listenerType = loader.loadClass("com.android.wm.shell.TaskListener");
        listener = Proxy.newProxyInstance(loader, new Class<?>[] {listenerType}, this);
        board = new Board(context, loader, Reflect.get(Reflect.get(target, "mMainStage"), "mIconProvider"), this);
        createTask = Reflect.method(organizer.getClass(), "createTask", TaskCreationParams.class, listenerType);
        Class<?> handlerType = loader.loadClass("com.android.wm.shell.transition.Transitions$TransitionHandler");
        transitionHandler = Proxy.newProxyInstance(loader, new Class<?>[] {handlerType}, this);
        Reflect.method(transitions.getClass(), "addHandler", handlerType).invoke(transitions, transitionHandler);
        startTransition = Reflect.method(transitions.getClass(), "startTransition", int.class,
                WindowContainerTransaction.class, handlerType);
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                int[] tasks = intent.getIntArrayExtra(MainHook.EXTRA_TASKS);
                if (tasks == null || tasks.length < 2 || tasks.length > MAX_CELLS) return;
                PendingIntent[] intents = intent.getParcelableArrayExtra(MainHook.EXTRA_INTENTS, PendingIntent.class);
                try {
                    start(tasks, intents, savedSplit(tasks.length), false);
                } catch (Throwable t) {
                    log("Cannot start", t);
                    clear();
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
            if (isVisible()) takeSnapshots(apps(-1));
            context.unregisterReceiver(receiver);
            handler.removeCallbacks(settle);
            if (recentsListeners != null) recentsListeners.remove(recentsListener);
            if (keyboard != null) keyboard.stop();
            Reflect.<List<?>>get(transitions, "mHandlers").remove(transitionHandler);
            clear();
            if (root == null) return;
            WindowContainerTransaction wct = new WindowContainerTransaction();
            for (Cell cell : cells) {
                wct.clearAdjacentRoots(cell.token);
                wct.reparentTasks(cell.token, null, null, null, false);
            }
            apply(wct);
            Method delete = Reflect.method(organizer.getClass(), "deleteTask", WindowContainerToken.class);
            for (Cell cell : cells) delete.invoke(organizer, cell.token);
            delete.invoke(organizer, root);
        });
    }

    private void clear() {
        used = new ArrayList<>();
        ignoringKeyboard = false;
        if (keyboard != null) keyboard.reset();
        board.clear();
    }

    private PointF savedSplit(int count) {
        SharedPreferences saved = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        return new PointF(saved.getFloat("x" + count, 0.5f), saved.getFloat("y" + count, 0.5f));
    }

    private void start(int[] tasks, PendingIntent[] intents, PointF split, boolean mirrored)
            throws ReflectiveOperationException {
        Configuration screen = rootInfo == null ? context.getResources().getConfiguration()
                : Reflect.get(rootInfo, "configuration");
        if (screen.smallestScreenWidthDp < MainHook.MIN_WIDTH_DP) return;
        WindowContainerTransaction wct = new WindowContainerTransaction();
        folded = null;
        ensureRoot(wct);
        watch();
        for (Cell cell : cells) {
            for (Map.Entry<Integer, RunningTaskInfo> child : cell.children.entrySet()) {
                if (Arrays.stream(tasks).noneMatch(id -> id == child.getKey())) {
                    wct.reparent(token(child.getValue()), null, false);
                }
            }
        }
        board.clear();
        arrange(wct, new ArrayList<>(cells.subList(0, tasks.length)), split, mirrored);
        for (int i = 0; i < tasks.length; i++) {
            Bundle options = launchOptions(used.get(i));
            if (tasks[i] != -1) wct.startTask(tasks[i], options);
            else wct.sendPendingIntent(intents[i], null, options);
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
            cell.info = info.getTaskInfo();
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
    private void arrange(WindowContainerTransaction wct, List<Cell> next, PointF split, boolean mirrored)
            throws ReflectiveOperationException {
        for (Cell cell : used) wct.clearAdjacentRoots(cell.token);
        used = next;
        keyboard.onArranged();
        ignoringKeyboard = false;
        wct.setExcludeImeInsets(root, false);
        Rect[] places = board.arrange(next, split, mirrored);
        for (int i = 0; i < used.size(); i++) {
            wct.setBounds(used.get(i).token, places[i]);
            wct.setScreenSizeDp(used.get(i).token, 0, 0);
        }
        wct.setAdjacentRoots(used.stream().map(c -> c.token).toArray(WindowContainerToken[]::new));
    }

    /** The first grid starts long after SystemUI has set up its Recents and keyboard code. */
    private void watch() throws ReflectiveOperationException {
        if (recentsListeners != null) return;
        keyboard = new Keyboard(loader, Reflect.get(coordinator, "mDisplayImeController"), this);
        Object recentTasks = Reflect.<Optional<?>>get(coordinator, "mRecentTasks").orElseThrow();
        List<Object> listeners = Reflect.get(Reflect.get(recentTasks, "mTransitionHandler"), "mStateListeners");
        recentsListener = Proxy.newProxyInstance(loader, new Class<?>[] {
                loader.loadClass("com.android.wm.shell.recents.RecentsTransitionStateListener")}, this);
        listeners.add(recentsListener);
        recentsListeners = listeners;
    }

    private void onRecentsState(int state) {
        switch (state) {
            case RECENTS_ANIMATING -> board.setRecentsOpen(true);
            case RECENTS_NOT_RUNNING -> board.setRecentsOpen(false);
            default -> takeSnapshots();
        }
    }

    /** Recents takes a picture of the focused app only, the other cards would stay empty. */
    private void takeSnapshots() {
        if (used.isEmpty() || !isVisible()) return;
        List<Integer> tasks = apps(-1);
        new Thread(() -> takeSnapshots(tasks), "QuadSplitSnapshots").start();
    }

    private List<Integer> apps(int except) {
        return cells.stream().flatMap(c -> c.children.keySet().stream()).filter(id -> id != except).toList();
    }

    /** Apps that leave need this first: outside the cell, the picture gets the wrong size. */
    private static void takeSnapshots(List<Integer> tasks) {
        try {
            Class<?> type = Class.forName("android.window.TaskSnapshotManager");
            Object manager = Reflect.method(type, "getInstance").invoke(null);
            Method take = Reflect.method(type, "takeSystemTaskSnapshot", int.class, boolean.class, boolean.class);
            for (int task : tasks) {
                Object picture = take.invoke(manager, task, true, false);
                // Only the copy the system keeps is needed.
                if (picture != null) Reflect.call(picture, "closeBuffer");
            }
        } catch (ReflectiveOperationException e) {
            log("Cannot take pictures for Recents", e);
        }
    }

    private boolean isVisible() {
        try {
            return rootInfo != null && Reflect.<Boolean>get(rootInfo, "isVisible");
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    @Override
    public void onArranged(List<Cell> next, PointF split, boolean mirrored) {
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            WindowContainerTransaction wct = new WindowContainerTransaction();
            arrange(wct, next, split, mirrored);
            board.show(t);
            t.apply();
            resizes.add(startTransition.invoke(transitions, TRANSIT_CHANGE, wct, transitionHandler));
            boolean wide = Layout.isWide(rootBounds);
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                    .putFloat("x" + next.size(), mirrored && wide ? 1 - split.x : split.x)
                    .putFloat("y" + next.size(), mirrored && !wide ? 1 - split.y : split.y).apply();
        } catch (Throwable e) {
            log("Cannot resize", e);
        }
    }

    /** The surfaces are in place already, only the veils still have to go. */
    private void finishResize(SurfaceControl.Transaction start, Object callback) {
        try {
            board.show(start);
            board.onResized(start);
            handler.post(this::liftAgain);
        } catch (ReflectiveOperationException e) {
            log("Cannot show the new sizes", e);
        }
        start.apply();
        finish(callback);
    }

    private void liftAgain() {
        try {
            if (!used.isEmpty()) keyboard.onResized();
        } catch (ReflectiveOperationException e) {
            log("Cannot move up for the keyboard", e);
        }
    }

    private static void finish(Object callback) {
        try {
            Reflect.method(callback.getClass(), "onTransitionFinished", WindowContainerTransaction.class)
                    .invoke(callback, (Object) null);
        } catch (ReflectiveOperationException e) {
            log("Cannot finish the transition", e);
        }
    }

    /** The stock animations would slide a closing app across its neighbours: let it fade in its cell instead. */
    private boolean closesApp(TransitionInfo info) throws ReflectiveOperationException {
        boolean closes = false;
        for (TransitionInfo.Change change : info.getChanges()) {
            RunningTaskInfo task = change.getTaskInfo();
            if (task == null || !isCellApp(task) && cellOf(task.taskId) == null) return false;
            if (!isClosing(change) && change.getMode() != TRANSIT_CHANGE) return false;
            closes |= isClosing(change);
        }
        return closes;
    }

    private static boolean isClosing(TransitionInfo.Change change) {
        return change.getMode() == TRANSIT_CLOSE || change.getMode() == TRANSIT_TO_BACK;
    }

    private void fadeOut(Object transition, TransitionInfo info, SurfaceControl.Transaction start, Object callback) {
        start.apply();
        List<SurfaceControl> leashes = info.getChanges().stream()
                .filter(c -> isClosing(c) && c.getTaskInfo() != null && cellOf(c.getTaskInfo().taskId) == null)
                .map(TransitionInfo.Change::getLeash).toList();
        ValueAnimator fade = ValueAnimator.ofFloat(1, 0).setDuration(FADE_MS);
        fade.addUpdateListener(a -> {
            try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
                for (SurfaceControl leash : leashes) t.setAlpha(leash, (float) a.getAnimatedValue());
                t.apply();
            }
        });
        fade.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (fades.remove(transition) == null) {
                    scheduleSettle();
                    return;
                }
                finish(callback);
                if (SystemClock.uptimeMillis() < startedAt + START_SETTLE_MS) scheduleSettle();
                else settle();
            }
        });
        fades.put(transition, fade);
        fade.start();
    }

    private void onResizeSkipped() throws ReflectiveOperationException {
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            board.onResized(t);
            t.apply();
        }
    }

    private Cell typedIn() throws ReflectiveOperationException {
        Object target = Reflect.method(organizer.getClass(), "getImeLayeringTarget", int.class)
                .invoke(organizer, Display.DEFAULT_DISPLAY);
        for (Cell cell : used) if (target != null && cell.contains(target)) return cell;
        return null;
    }

    @Override
    public int maxLift() throws ReflectiveOperationException {
        Cell cell = isVisible() ? typedIn() : null;
        return cell == null ? -1 : board.layout().maxLift(used.indexOf(cell));
    }

    @Override
    public void setIgnoreKeyboard(boolean ignore) {
        if (ignore == ignoringKeyboard || root == null || used.isEmpty() || ignore && !isVisible()) return;
        ignoringKeyboard = ignore;
        WindowContainerTransaction wct = new WindowContainerTransaction();
        wct.setExcludeImeInsets(root, ignore);
        apply(wct);
    }

    /** The configuration stays the same, so that the apps only move and do not lay out again. */
    @Override
    public void setLiftTarget(int lift) throws ReflectiveOperationException {
        WindowContainerTransaction wct = new WindowContainerTransaction();
        for (int i = 0; i < used.size(); i++) {
            Rect bounds = new Rect(board.layout().cells[i]);
            if (board.layout().isInRow(i)) bounds.offset(0, lift);
            Configuration now = Reflect.get(used.get(i).info, "configuration");
            wct.setBounds(used.get(i).token, bounds);
            wct.setScreenSizeDp(used.get(i).token, lift == 0 ? 0 : now.screenWidthDp, lift == 0 ? 0 : now.screenHeightDp);
        }
        apply(wct);
    }

    @Override
    public void onLift(int lift, float shade) throws ReflectiveOperationException {
        board.setLift(lift, shade, typedIn());
    }

    @Override
    public void onTyping(boolean typing) {
        board.setTyping(typing);
    }

    private void apply(WindowContainerTransaction wct) {
        try {
            Reflect.method(organizer.getClass(), "applyTransaction", WindowContainerTransaction.class)
                    .invoke(organizer, wct);
        } catch (ReflectiveOperationException e) {
            log("Cannot move the cells", e);
        }
    }

    private static Bundle launchOptions(Cell cell) throws ReflectiveOperationException {
        ActivityOptions options = ActivityOptions.makeBasic();
        Reflect.method(ActivityOptions.class, "setLaunchRootTask", WindowContainerToken.class)
                .invoke(options, cell.token);
        Reflect.method(ActivityOptions.class, "setDisallowEnterPictureInPictureWhileLaunching", boolean.class)
                .invoke(options, true);
        options.setPendingIntentBackgroundActivityStartMode(
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS);
        return options.toBundle();
    }

    /** Closes the gaps left by apps that are gone, or leaves split screen when one app is left. */
    private void settle() {
        handler.removeCallbacks(settle);
        if (used.isEmpty() || used.stream().noneMatch(c -> c.children.isEmpty())
                && cells.stream().allMatch(c -> c.children.isEmpty() || used.contains(c))) return;
        board.endAnimation();
        List<Cell> filled = Stream.concat(used.stream(), cells.stream().filter(c -> !used.contains(c)))
                .filter(c -> !c.children.isEmpty()).toList();
        if (filled.equals(used)) return;
        try {
            if (filled.size() < 2) {
                leave(filled.isEmpty() ? -1 : filled.get(0).app().taskId);
                return;
            }
            board.fill(filled, filled.size() == used.size() ? board.split() : savedSplit(filled.size()));
        } catch (Throwable t) {
            log("Cannot rearrange", t);
        }
    }

    private void leaveWith(int taskId) {
        try {
            if (isInGrid(taskId)) leave(taskId);
        } catch (Throwable t) {
            log("Cannot go fullscreen", t);
        }
    }

    /** Hands every app back to the system. The kept one stays in front if split screen was. */
    private void leave(int keptTaskId) throws ReflectiveOperationException {
        boolean visible = isVisible();
        if (visible) takeSnapshots(apps(keptTaskId));
        WindowContainerTransaction wct = new WindowContainerTransaction();
        RunningTaskInfo kept = null;
        for (Cell cell : cells) {
            for (RunningTaskInfo child : cell.children.values()) {
                if (child.taskId == keptTaskId) kept = child;
                else wct.reparent(token(child), null, false);
            }
        }
        if (kept != null) {
            wct.reparent(token(kept), null, visible);
            // The launcher learns only this way which app is in front now.
            if (visible) wct.reorder(token(kept), true);
        }
        for (Cell cell : used) wct.clearAdjacentRoots(cell.token);
        clear();
        wct.setExcludeImeInsets(root, false);
        wct.reorder(root, false);
        startTransition.invoke(transitions, TRANSIT_CHANGE, wct, null);
        log("Leave, kept task " + keptTaskId, null);
    }

    private void onRootChanged(RunningTaskInfo info) throws ReflectiveOperationException {
        Rect old = new Rect(rootBounds);
        updateRoot(info);
        if (old.equals(rootBounds)) return;
        boolean unfolded = Reflect.<Configuration>get(info, "configuration").smallestScreenWidthDp >= MainHook.MIN_WIDTH_DP;
        if (used.isEmpty()) {
            if (unfolded && folded != null) reopen();
            return;
        }
        if (!unfolded) {
            int[] tasks = new int[used.size()];
            for (int i = 0; i < tasks.length; i++) tasks[i] = used.get(i).children.isEmpty() ? -1 : used.get(i).app().taskId;
            Folded grid = new Folded(Arrays.stream(tasks).filter(id -> id != -1).toArray(), board.split(), board.mirrored());
            boolean visible = isVisible();
            leave(focusedChild());
            if (visible) folded = grid;
            return;
        }
        WindowContainerTransaction wct = new WindowContainerTransaction();
        arrange(wct, used, board.split(), board.mirrored());
        startTransition.invoke(transitions, TRANSIT_CHANGE, wct, null);
        onResizeSkipped();
        scheduleSettle();
    }

    /** Brings the grid back after unfolding, unless something else was opened meanwhile. */
    private void reopen() throws ReflectiveOperationException {
        Folded grid = folded;
        folded = null;
        RunningTaskInfo focused = Reflect.get(organizer, "mLastFocusedTaskInfo");
        if (focused == null || grid.tasks.length < 2
                || Arrays.stream(grid.tasks).noneMatch(id -> id == focused.taskId)) return;
        start(grid.tasks, null, grid.split, grid.mirrored);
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
        board.setRoot(rootLeash, rootBounds);
    }

    static Rect bounds(RunningTaskInfo info) throws ReflectiveOperationException {
        Object window = Reflect.field(Configuration.class, "windowConfiguration")
                .get(Reflect.get(info, "configuration"));
        return new Rect(Reflect.<Rect>call(window, "getBounds"));
    }

    private void onAppeared(RunningTaskInfo info, SurfaceControl leash) throws ReflectiveOperationException {
        Cell cell = cellOf(info.taskId);
        if (cell != null) {
            cell.info = info;
            cell.leash = leash;
        } else if (rootInfo != null && rootInfo.taskId == info.taskId) {
            rootLeash = leash;
            board.setRoot(rootLeash, rootBounds);
        } else {
            leashes.put(info.taskId, leash);
            track(info);
        }
    }

    private void onInfoChanged(RunningTaskInfo info) throws ReflectiveOperationException {
        Cell cell = cellOf(info.taskId);
        if (rootInfo != null && rootInfo.taskId == info.taskId) onRootChanged(info);
        else if (cell != null) cell.info = info;
        else {
            track(info);
            updateCaption("onTaskInfoChanged", info);
        }
    }

    /** An app can move from one cell to another without a vanish callback. */
    private void track(RunningTaskInfo info) throws ReflectiveOperationException {
        Cell parent = cellOf(Reflect.get(info, "parentTaskId"));
        for (Cell cell : cells) if (cell != parent && cell.children.remove(info.taskId) != null) scheduleSettle();
        if (parent == null) return;
        parent.children.put(info.taskId, info);
        if (!Reflect.<Boolean>get(info, "supportsMultiWindowWithoutConstraints")) {
            handler.post(() -> leaveWith(info.taskId));
        }
        if (!used.contains(parent)) scheduleSettle();
    }

    /** The stock listeners pass this on as well, it keeps the app handles in the middle. */
    private void updateCaption(String event, RunningTaskInfo app) throws ReflectiveOperationException {
        if (captions != null) Reflect.method(captions.getClass(), event, RunningTaskInfo.class).invoke(captions, app);
    }

    private void onVanished(RunningTaskInfo info) throws ReflectiveOperationException {
        int taskId = info.taskId;
        if (cellOf(taskId) != null || rootInfo != null && rootInfo.taskId == taskId) {
            clear();
            root = null;
            rootInfo = null;
            cells.clear();
            leashes.clear();
            return;
        }
        leashes.remove(taskId);
        for (Cell cell : cells) if (cell.children.remove(taskId) != null) scheduleSettle();
        updateCaption("onTaskVanished", info);
    }

    @Override
    public void onDismissed(List<Cell> gone) {
        try {
            sendAway(gone.stream().flatMap(c -> c.children.values().stream()).toList());
        } catch (ReflectiveOperationException e) {
            log("Cannot send the apps away", e);
        }
    }

    /** Back on the last screen of an app, or a line dragged to the edge: send the apps to the background. */
    private void sendAway(List<RunningTaskInfo> apps) throws ReflectiveOperationException {
        takeSnapshots(apps.stream().map(app -> app.taskId).toList());
        WindowContainerTransaction wct = new WindowContainerTransaction();
        for (RunningTaskInfo app : apps) wct.reparent(token(app), null, false);
        closes.add(startTransition.invoke(transitions, TRANSIT_CHANGE, wct, transitionHandler));
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        try {
            switch (method.getName()) {
                case "onTaskAppeared" -> onAppeared((RunningTaskInfo) args[0], (SurfaceControl) args[1]);
                case "onTaskInfoChanged" -> onInfoChanged((RunningTaskInfo) args[0]);
                case "onTaskVanished" -> onVanished((RunningTaskInfo) args[0]);
                case "onBackOnTaskRoot" -> sendAway(List.of((RunningTaskInfo) args[0]));
                case "attachChildSurfaceToTask" ->
                        ((SurfaceControl.Builder) args[1]).setParent(parentOf((int) args[0]));
                case "reparentChildSurfaceToTask" ->
                        ((SurfaceControl.Transaction) args[1]).reparent((SurfaceControl) args[2], parentOf((int) args[0]));
                case "onTransitionStateChanged" -> {
                    if ((int) args[1] == Display.DEFAULT_DISPLAY) onRecentsState((int) args[0]);
                }
                case "startAnimation" -> {
                    TransitionInfo info = (TransitionInfo) args[1];
                    if (resizes.remove(args[0])) {
                        finishResize((SurfaceControl.Transaction) args[2], args[4]);
                    } else if (closes.remove(args[0]) || closesApp(info)) {
                        fadeOut(args[0], info, (SurfaceControl.Transaction) args[2], args[4]);
                    } else {
                        return false;
                    }
                    return true;
                }
                case "onTransitionConsumed" -> {
                    closes.remove(args[0]);
                    if (resizes.remove(args[0])) onResizeSkipped();
                    ValueAnimator fade = fades.remove(args[0]);
                    if (fade != null) fade.cancel();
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
        for (Cell cell : cells) out.println(prefix + "  cell task=" + cell.info.taskId + " apps=" + cell.children.keySet());
    }

    @Override
    public SurfaceControl leashOf(int taskId) {
        Cell cell = cellOf(taskId);
        return cell != null ? cell.leash : leashes.get(taskId);
    }

    private SurfaceControl parentOf(int taskId) {
        SurfaceControl leash = leashOf(taskId);
        return leash == null ? rootLeash : leash;
    }

    private Cell cellOf(int taskId) {
        for (Cell cell : cells) if (cell.info.taskId == taskId) return cell;
        return null;
    }

    private static WindowContainerToken token(RunningTaskInfo info) throws ReflectiveOperationException {
        return Reflect.get(info, "token");
    }
}
