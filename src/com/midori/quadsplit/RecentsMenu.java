package com.midori.quadsplit;

import static com.midori.quadsplit.MainHook.log;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import android.widget.TextView;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.stream.Collectors;

import io.github.libxposed.api.XposedModule;

/** Runs in the launcher: adds the menu item in Recents and lets the user pick the apps. */
final class RecentsMenu {
    private static final long PICK_TIMEOUT_MS = 3000;
    private static final String VIEWS = "com.android.quickstep.views.";

    private final Set<Object> items = Collections.newSetFromMap(new WeakHashMap<>());
    private final Constructor<?> newItem;
    private final Object launcherEvent;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            int[] tasks = intent.getIntArrayExtra(MainHook.EXTRA_TASKS);
            if (tasks == null || tasks.length != 1) return;
            firstTask = tasks[0];
            firstTaskAt = SystemClock.uptimeMillis();
        }
    };
    private Application app;
    private Selection selection;
    private int firstTask = -1;
    private long firstTaskAt;

    RecentsMenu(XposedModule module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> taskView = loader.loadClass(VIEWS + "TaskView");
        Class<?> taskContainer = loader.loadClass(VIEWS + "TaskContainer");
        Class<?> container = loader.loadClass(VIEWS + "RecentsViewContainer");
        Class<?> recents = loader.loadClass(VIEWS + "RecentsView");
        Class<?> shortcut = loader.loadClass("com.android.launcher3.popup.SystemShortcut");
        Class<?> freeform = loader.loadClass("com.android.quickstep.TaskShortcutFactory$FreeformSystemShortcut");
        Class<?> split = loader.loadClass("com.android.quickstep.TaskShortcutFactory$SplitSelectSystemShortcut");
        Class<?> event = loader.loadClass("com.android.launcher3.logging.StatsLogManager$LauncherEvent");
        newItem = freeform.getDeclaredConstructor(int.class, int.class, container, taskContainer, event);
        newItem.setAccessible(true);
        launcherEvent = event.getEnumConstants()[0];

        Method label = Reflect.method(shortcut, "setIconAndLabelFor", View.class, TextView.class);
        Method click = Reflect.method(freeform, "onClick", View.class);
        Method pick = Reflect.method(taskView, "confirmSecondSplitSelectApp");
        Method shortcuts = Reflect.method(loader.loadClass("com.android.quickstep.TaskOverlayFactory"),
                "getEnabledShortcuts", taskView, taskContainer);
        for (Method m : loader.loadClass(VIEWS + "TaskMenuView").getDeclaredMethods()) {
            if (m.getName().equals("addMenuOption")) module.deoptimize(m);
        }
        module.deoptimize(Reflect.method(taskView, "onClick"));

        module.hook(shortcuts).intercept(chain -> {
            Object result = chain.proceed();
            try {
                return withItem((List<?>) result, chain.getArg(0), chain.getArg(1), split);
            } catch (Throwable t) {
                log("Cannot add the menu item", t);
                return result;
            }
        });
        module.hook(label).intercept(chain -> {
            if (!items.contains(chain.getThisObject())) return chain.proceed();
            View icon = (View) chain.getArg(0);
            icon.setBackground(new GridIcon(-1));
            ((TextView) chain.getArg(1)).setText(MainHook.strings(icon.getContext()).getString(R.string.menu_item));
            return null;
        });
        module.hook(Reflect.method(shortcut, "createAccessibilityAction", Context.class)).intercept(chain -> {
            AccessibilityAction action = (AccessibilityAction) chain.proceed();
            if (!items.contains(chain.getThisObject())) return action;
            return new AccessibilityAction(action.getId(),
                    MainHook.strings((Context) chain.getArg(0)).getString(R.string.menu_item));
        });
        module.hook(click).intercept(chain -> {
            Object item = chain.getThisObject();
            if (!items.contains(item)) return chain.proceed();
            Reflect.call(item, "dismissTaskMenuView");
            begin(Reflect.get(item, "mTarget"), Reflect.call(Reflect.get(item, "mTaskContainer"), "getTaskView"));
            return null;
        });
        module.hook(pick).intercept(chain -> {
            if (selection == null) return chain.proceed();
            try {
                selection.toggle((ViewGroup) chain.getThisObject());
            } catch (Throwable t) {
                log("Cannot pick the app", t);
                end();
            }
            return true;
        });
        for (Method m : recents.getDeclaredMethods()) {
            if (!m.getName().equals("reset") && !m.getName().equals("initiateSplitSelect")) continue;
            module.hook(m).intercept(chain -> {
                end();
                return chain.proceed();
            });
        }
        Class<?> state = loader.loadClass("com.android.launcher3.LauncherState");
        Object overview = Reflect.field(state, "OVERVIEW").get(null);
        module.hook(Reflect.method(loader.loadClass(VIEWS + "LauncherRecentsView"), "onStateTransitionComplete", state))
                .intercept(chain -> {
                    Object result = chain.proceed();
                    if (chain.getArg(0) == overview) beginWithFirstTask(chain.getThisObject());
                    return result;
                });
        // The application exists once the current message is done.
        handler.post(() -> {
            try {
                Application current = (Application) Class.forName("android.app.ActivityThread")
                        .getMethod("currentApplication").invoke(null);
                current.registerReceiver(receiver, new IntentFilter(MainHook.ACTION_PICK), MainHook.PERMISSION, handler,
                        Context.RECEIVER_EXPORTED);
                app = current;
            } catch (Throwable t) {
                log("Cannot listen for the handle menu", t);
            }
        });
        log("Ready in the launcher", null);
    }

    /** Recents was opened from the menu under an app's handle: that app is the first pick. */
    private void beginWithFirstTask(Object recents) {
        int task = firstTask;
        firstTask = -1;
        if (task < 0 || SystemClock.uptimeMillis() - firstTaskAt > PICK_TIMEOUT_MS) return;
        try {
            Object card = Reflect.method(recents.getClass(), "getTaskViewByTaskId", int.class).invoke(recents, task);
            if (card != null) begin(Reflect.call(recents, "getContainer"), card);
        } catch (Throwable t) {
            log("Cannot pick the first app", t);
            end();
        }
    }

    boolean shutDown() {
        return Threads.runAndWait(handler, () -> {
            end();
            if (app != null) app.unregisterReceiver(receiver);
        });
    }

    private List<?> withItem(List<?> shortcuts, Object taskView, Object container, Class<?> split)
            throws ReflectiveOperationException {
        if (!MainHook.fits(((View) taskView).getContext())) return shortcuts;
        int index = -1;
        for (int i = 0; i < shortcuts.size(); i++) if (split.isInstance(shortcuts.get(i))) index = i;
        if (index < 0) return shortcuts;
        Object target = Reflect.get(shortcuts.get(index), "mTarget");
        Object item = newItem.newInstance(android.R.drawable.ic_menu_view, android.R.string.ok,
                target, container, launcherEvent);
        items.add(item);
        List<Object> list = new ArrayList<>(shortcuts);
        list.add(index + 1, item);
        return list;
    }

    private void begin(Object target, Object card) throws ReflectiveOperationException {
        end();
        ViewGroup recents = Reflect.call(target, "getOverviewPanel");
        selection = new Selection(recents, MainHook.strings(recents.getContext()), () -> lastTasks(recents),
                tasks -> launch(target, recents, tasks),
                this::end);
        selection.toggle((ViewGroup) card);
    }

    private void end() {
        if (selection == null) return;
        Selection old = selection;
        selection = null;
        old.close();
    }

    /** Every task in Recents that can be split, with the app it belongs to. */
    private static Map<Integer, String> apps(View recents) throws ReflectiveOperationException {
        Map<Integer, String> apps = new LinkedHashMap<>();
        Method cardAt = Reflect.method(recents.getClass(), "getTaskViewAt", int.class);
        for (int i = 0; i < Reflect.<Integer>call(recents, "getTaskViewCount"); i++) {
            Object card = cardAt.invoke(recents, i);
            if (card == null) continue;
            for (Object container : Reflect.<List<?>>call(card, "getTaskContainers")) {
                Object task = Reflect.call(container, "getTask");
                Object key = Reflect.get(task, "key");
                ComponentName app = Reflect.call(key, "getComponent");
                if (app == null || !Reflect.<Boolean>get(task, "isDockable")) continue;
                apps.put(Reflect.get(key, "id"), Reflect.get(key, "userId") + "/" + app.flattenToShortString());
            }
        }
        return apps;
    }

    private static SharedPreferences preferences(View recents) {
        return recents.getContext().getSharedPreferences("quadsplit", Context.MODE_PRIVATE);
    }

    /** The apps of the last grid if all are still there: the same tasks, or else others of the same apps. */
    private static int[] lastTasks(View recents) {
        try {
            Map<Integer, String> apps = apps(recents);
            List<Integer> tasks = new ArrayList<>();
            for (String saved : preferences(recents).getString("tasks", "").split(" ")) {
                int colon = saved.indexOf(':');
                if (colon < 0) return null;
                int id = Integer.parseInt(saved.substring(0, colon));
                String app = saved.substring(colon + 1);
                Integer task = app.equals(apps.get(id)) ? Integer.valueOf(id) : apps.entrySet().stream()
                        .filter(e -> e.getValue().equals(app)).map(Map.Entry::getKey).findFirst().orElse(null);
                if (task == null) return null;
                apps.remove(task);
                tasks.add(task);
            }
            return tasks.stream().mapToInt(id -> id).toArray();
        } catch (ReflectiveOperationException e) {
            log("Cannot offer the last apps", e);
            return null;
        }
    }

    private static void remember(View recents, int[] tasks) {
        try {
            Map<Integer, String> apps = apps(recents);
            if (!Arrays.stream(tasks).allMatch(apps::containsKey)) return;
            preferences(recents).edit().remove("last").putString("tasks", Arrays.stream(tasks)
                    .mapToObj(id -> id + ":" + apps.get(id)).collect(Collectors.joining(" "))).apply();
        } catch (ReflectiveOperationException e) {
            log("Cannot remember the apps", e);
        }
    }

    /** Leaves Recents the way the stock freeform item does, then asks SystemUI to show the apps. */
    private void launch(Object target, View recents, int[] tasks) {
        remember(recents, tasks);
        end();
        Runnable send = () -> recents.getContext().sendBroadcast(new Intent(MainHook.ACTION_START)
                .setPackage("com.android.systemui")
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(MainHook.EXTRA_TASKS, tasks));
        Runnable home = guarded(() -> {
            Reflect.method(target.getClass(), "returnToHomescreenAfterFreeformShortcut").invoke(target);
            recents.post(send);
        });
        Runnable finish = guarded(() -> Reflect.method(recents.getClass(), "finishRecentsAnimation",
                boolean.class, boolean.class, Runnable.class).invoke(recents, true, false, home));
        guarded(() -> Reflect.method(recents.getClass(), "switchToScreenshot", Runnable.class)
                .invoke(recents, finish)).run();
    }

    private interface Action {
        void run() throws ReflectiveOperationException;
    }

    private static Runnable guarded(Action action) {
        return () -> {
            try {
                action.run();
            } catch (ReflectiveOperationException e) {
                log("Cannot leave Recents", e);
            }
        };
    }
}
