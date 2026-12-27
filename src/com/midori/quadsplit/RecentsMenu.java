package com.midori.quadsplit;

import static com.midori.quadsplit.MainHook.log;

import android.app.Application;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserHandle;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import android.widget.TextView;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import com.midori.quadsplit.Selection.App;

import io.github.libxposed.api.XposedModule;

/** Runs in the launcher: adds the menu item in Recents and lets the user pick the apps. */
final class RecentsMenu {
    private static final long PICK_TIMEOUT_MS = 3000;
    private static final int ITEM_TYPE_SHORTCUT = 6;
    private static final int WINDOWING_MODE_MULTI_WINDOW = 6;
    private static final String VIEWS = "com.android.quickstep.views.";

    private final XposedModule module;
    private final Class<?> appPair;
    private final Class<?> appInfo;
    private final Class<?> workspaceItem;
    private final Class<?> taskItem;
    private final Class<?> groupTask;
    private final Class<?> floatingView;
    private final Class<?> activityContext;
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
    private final GridCards cards;
    private Application app;
    /** Taps on the taskbar come on a thread of their own. */
    private volatile Selection selection;
    private Class<?> taskbarClick;
    private int intents;
    private int firstTask = -1;
    private long firstTaskAt;

    RecentsMenu(XposedModule module, ClassLoader loader) throws ReflectiveOperationException {
        this.module = module;
        appPair = loader.loadClass("com.android.launcher3.model.data.AppPairInfo");
        appInfo = loader.loadClass("com.android.launcher3.model.data.AppInfo");
        workspaceItem = loader.loadClass("com.android.launcher3.model.data.WorkspaceItemInfo");
        taskItem = loader.loadClass("com.android.launcher3.model.data.TaskItemInfo");
        groupTask = loader.loadClass("com.android.quickstep.util.GroupTask");
        floatingView = loader.loadClass("com.android.launcher3.AbstractFloatingView");
        activityContext = loader.loadClass("com.android.launcher3.views.ActivityContext");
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

        cards = new GridCards(module, loader, recents, () -> selection != null || firstPick() != -1);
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
            begin(Reflect.get(item, "mTarget"),
                    Selection.app(Reflect.call(Reflect.get(item, "mTaskContainer"), "getTask")).task());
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
        // Picking can begin before the launcher gets the windows, which would then cover the card.
        for (Method m : recents.getDeclaredMethods()) {
            if (!m.getName().equals("onGestureAnimationEnd")) continue;
            module.hook(m).intercept(chain -> {
                Object result = chain.proceed();
                View view = (View) chain.getThisObject();
                view.post(guarded(() -> {
                    if (selection != null && cards.isLive(view)) leaveApp(view, null);
                }));
                return result;
            });
        }
        Class<?> position = loader.loadClass("com.android.systemui.shared.recents.utilities.PreviewPositionHelper");
        for (Method m : position.getDeclaredMethods()) {
            if (!m.getName().equals("updateThumbnailMatrix")) continue;
            module.hook(m).intercept(chain -> {
                Object result = chain.proceed();
                fitCell(chain.getThisObject(), (Rect) chain.getArg(0), chain.getArg(1), (int) chain.getArg(2),
                        (int) chain.getArg(3));
                return result;
            });
        }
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

    /** Stock Recents fills the width of the card, which shows only a magnified part of an app from a narrow cell. */
    private static void fitCell(Object helper, Rect picture, Object data, int width, int height)
            throws ReflectiveOperationException {
        if (Reflect.<Integer>get(data, "windowingMode") != WINDOWING_MODE_MULTI_WINDOW || picture.isEmpty()
                || Reflect.get(helper, "mSplitBounds") != null
                || Reflect.<Boolean>call(helper, "isOrientationChanged")) return;
        float scale = Math.min((float) width / picture.width(), (float) height / picture.height());
        Matrix matrix = Reflect.get(helper, "mMatrix");
        matrix.setScale(scale, scale);
        matrix.postTranslate((width - scale * picture.width()) / 2, (height - scale * picture.height()) / 2);
    }

    private int firstPick() {
        return SystemClock.uptimeMillis() - firstTaskAt > PICK_TIMEOUT_MS ? -1 : firstTask;
    }

    /** Recents was opened from the menu under an app's handle: that app is the first pick. */
    private void beginWithFirstTask(Object recents) {
        int task = firstPick();
        if (task == -1) return;
        try {
            begin(Reflect.call(recents, "getContainer"), task);
        } catch (Throwable t) {
            log("Cannot pick the first app", t);
            end();
        }
        firstTask = -1;
    }

    boolean shutDown() {
        return Threads.runAndWait(handler, () -> {
            end();
            cards.clear();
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

    private void begin(Object target, int task) throws ReflectiveOperationException {
        end();
        ViewGroup recents = Reflect.call(target, "getOverviewPanel");
        Selection current = new Selection(target, recents, MainHook.strings(recents.getContext()),
                () -> lastTasks(recents), apps -> {
                    if (selection != null) launch(target, recents, apps);
                }, () -> cancel(recents));
        selection = current;
        Runnable first = guarded(() -> {
            if (selection != current) return;
            cards.reload(recents);
            View card = current.cardOf(task);
            if (card != null) current.toggle((ViewGroup) card);
        });
        if (cards.isLive(recents)) leaveApp(recents, first);
        else first.run();
        try {
            watchTaskbar(target, recents);
        } catch (ReflectiveOperationException | RuntimeException e) {
            log("Cannot pick from the taskbar", e);
        }
    }

    /** The taskbar, the app drawer opened from it and the search there share one click listener. */
    private void watchTaskbar(Object target, View recents) throws ReflectiveOperationException {
        if (taskbarClick != null) return;
        Object controllers = Reflect.get(Reflect.get(Reflect.call(target, "getTaskbarInteractor"),
                "taskbarUIController"), "mControllers");
        Class<?> type = Reflect.call(Reflect.get(controllers, "taskbarActivityContext"), "getItemOnClickListener")
                .getClass();
        Field owner = Arrays.stream(type.getDeclaredFields())
                .filter(f -> activityContext.isAssignableFrom(f.getType())).findFirst().orElseThrow();
        owner.setAccessible(true);
        module.hook(Reflect.method(type, "onClick", View.class)).intercept(chain -> {
            Selection current = selection;
            View icon = (View) chain.getArg(0);
            List<?> tapped = current == null ? List.of()
                    : apps(icon.getTag(), owner.get(chain.getThisObject()));
            if (tapped.isEmpty() || icon.getDisplay() != null
                    && icon.getDisplay().getDisplayId() != Display.DEFAULT_DISPLAY) return chain.proceed();
            int[] from = Selection.center(icon);
            Reflect.method(floatingView, "closeAllOpenViews", activityContext)
                    .invoke(null, owner.get(chain.getThisObject()));
            handler.post(() -> {
                if (selection != current) return;
                try {
                    pick(tapped, from);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    log("Cannot pick the app", e);
                }
            });
            return null;
        });
        taskbarClick = type;
    }

    /** The apps behind an icon in the taskbar or the app drawer, none for a folder or a search action. */
    private List<?> apps(Object tag, Object taskbar) throws ReflectiveOperationException {
        if (taskItem.isInstance(tag)) {
            Object running = Reflect.get(Reflect.get(taskbar, "mControllers"), "taskbarRecentAppsController");
            Object task = Reflect.method(running.getClass(), "getRunningTaskWithId", int.class)
                    .invoke(running, Reflect.<Integer>get(tag, "taskId"));
            if (task != null) return List.of(task);
        }
        if (groupTask.isInstance(tag)) return Reflect.call(tag, "getTasks");
        if (appPair.isInstance(tag)) return Reflect.call(tag, "getContents");
        return isItem(tag) ? List.of(tag) : List.of();
    }

    private boolean isItem(Object tag) {
        return appInfo.isInstance(tag) || workspaceItem.isInstance(tag);
    }

    /** Takes the tasks the apps already have, as the stock split screen does, or else starts the apps. */
    private void pick(List<?> apps, int[] from) throws ReflectiveOperationException {
        Selection current = selection;
        View recents = current.recents;
        Context context = recents.getContext();
        if (!current.hasRoomFor(apps.size())) return;
        if (!isItem(apps.get(0))) {
            for (Object task : apps) addTask(current, task, icon(context, task), from);
            return;
        }
        List<Object> targets = new ArrayList<>();
        for (Object app : apps) {
            if (Reflect.<Boolean>call(app, "isDisabled") || Reflect.<Boolean>call(app, "isNonResizeable")
                    || Reflect.<Boolean>call(app, "isArchived") || Reflect.<Integer>call(app, "getProgressLevel") < 100) {
                current.reject(R.string.unsupported);
                return;
            }
            targets.add(Reflect.call(app, "getResolvedTargetInfo"));
        }
        Set<Integer> picked = current.tasks();
        Predicate<Object> free = group -> {
            try {
                for (Object task : Reflect.<List<?>>call(group, "getTasks")) {
                    if (picked.contains(Selection.app(task).task())) return false;
                }
                return true;
            } catch (ReflectiveOperationException e) {
                return false;
            }
        };
        Consumer<Object[]> found = tasks -> {
            try {
                // Other apps can have been picked during the search.
                if (selection != current || !current.hasRoomFor(apps.size())) return;
                for (int i = 0; i < apps.size() && selection == current; i++) {
                    Object app = apps.get(i);
                    Object task = i < tasks.length && !isShortcut(app) ? tasks[i] : null;
                    Drawable icon = (Drawable) Reflect.method(app.getClass(), "newIcon", int.class, Context.class)
                            .invoke(app, 0, context);
                    if (task == null) addIntent(current, app, icon, from);
                    else addTask(current, task, icon, from);
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                log("Cannot pick the app", e);
            }
        };
        Object stock = Reflect.call(recents, "getSplitSelectController");
        Reflect.method(stock.getClass(), "findLastActiveTasksAndRunCallback", Predicate.class, List.class,
                boolean.class, Consumer.class).invoke(stock, free, targets, false, found);
    }

    private static boolean isShortcut(Object item) throws ReflectiveOperationException {
        return Reflect.<Integer>get(item, "itemType") == ITEM_TYPE_SHORTCUT;
    }

    private static void addTask(Selection selection, Object task, Drawable icon, int[] from)
            throws ReflectiveOperationException {
        if (!Reflect.<Boolean>get(task, "isDockable")) {
            selection.reject(R.string.unsupported);
            return;
        }
        App app = Selection.app(task);
        selection.add(app, icon, Reflect.get(task, "title"), selection.cardOf(app.task()), from);
    }

    private void addIntent(Selection selection, Object item, Drawable icon, int[] from)
            throws ReflectiveOperationException {
        Context context = selection.recents.getContext();
        UserHandle user = Reflect.get(item, "user");
        String name = null;
        PendingIntent start;
        if (isShortcut(item)) {
            start = context.getSystemService(LauncherApps.class).getShortcutIntent(
                    Reflect.call(item, "getTargetPackage"), Reflect.call(item, "getDeepShortcutId"), null, user);
        } else {
            name = Selection.name(Reflect.<Integer>call(user, "getIdentifier"), Reflect.call(item, "getTargetComponent"));
            boolean again = name != null && selection.has(name);
            if (again && !Reflect.<Boolean>call(item, "supportsMultiInstance")) {
                selection.reject(R.string.duplicate);
                return;
            }
            start = startOf(context, Reflect.call(item, "getIntent"), user, again);
        }
        if (start == null) selection.reject(R.string.unsupported);
        else selection.add(new App(-1, start, name), icon, Reflect.get(item, "title"), null, from);
    }

    private PendingIntent startOf(Context context, Intent app, UserHandle user, boolean again)
            throws ReflectiveOperationException {
        Intent intent = new Intent(app).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (again) intent.addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        // Without a code of its own, a second window would get the flags of the first.
        return (PendingIntent) Reflect.method(PendingIntent.class, "getActivityAsUser", Context.class, int.class,
                Intent.class, int.class, Bundle.class, UserHandle.class).invoke(null, context, ++intents, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_CANCEL_CURRENT, null, user);
    }

    private static Drawable icon(Context context, Object task) throws ReflectiveOperationException {
        Drawable icon = Reflect.get(task, "icon");
        if (icon != null && icon.getConstantState() != null) return icon.getConstantState().newDrawable();
        PackageManager packages = context.getPackageManager();
        try {
            return packages.getActivityIcon(Reflect.<ComponentName>call(Reflect.get(task, "key"), "getComponent"));
        } catch (PackageManager.NameNotFoundException e) {
            return packages.getDefaultActivityIcon();
        }
    }

    private void cancel(View recents) {
        end();
        guarded(() -> cards.reload(recents)).run();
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
        // Buttons can stand between the cards.
        for (int i = 0; i < ((ViewGroup) recents).getChildCount(); i++) {
            Object card = cardAt.invoke(recents, i);
            if (card == null) continue;
            for (Object container : Reflect.<List<?>>call(card, "getTaskContainers")) {
                Object task = Reflect.call(container, "getTask");
                App app = Selection.app(task);
                if (app.name() != null && Reflect.<Boolean>get(task, "isDockable")) apps.put(app.task(), app.name());
            }
        }
        return apps;
    }

    private static SharedPreferences preferences(View recents) {
        return recents.getContext().getSharedPreferences("quadsplit", Context.MODE_PRIVATE);
    }

    /** The apps of the last grid if all are still installed: the same tasks, others of the same apps, or a new start. */
    private List<App> lastTasks(View recents) {
        try {
            Map<Integer, String> apps = apps(recents);
            List<App> last = new ArrayList<>();
            String[] all = preferences(recents).getString("tasks", "").split(" ");
            // A window that is still there goes to its own cell, not to that of a closed one of the same app.
            Set<Integer> kept = apps.entrySet().stream().filter(e -> List.of(all).contains(e.getKey() + ":" + e.getValue()))
                    .map(Map.Entry::getKey).collect(Collectors.toSet());
            for (String saved : all) {
                int colon = saved.indexOf(':');
                if (colon < 0) return null;
                int id = Integer.parseInt(saved.substring(0, colon));
                String app = saved.substring(colon + 1);
                Integer task = kept.contains(id) ? Integer.valueOf(id) : apps.entrySet().stream()
                        .filter(e -> e.getValue().equals(app) && !kept.contains(e.getKey())).map(Map.Entry::getKey).findFirst().orElse(null);
                PendingIntent start = null;
                if (task == null) {
                    start = startOf(recents.getContext(), app, last.stream().anyMatch(a -> a.name().equals(app))
                            || kept.stream().anyMatch(k -> app.equals(apps.get(k))));
                    if (start == null) return null;
                }
                apps.remove(task);
                last.add(new App(task == null ? -1 : task, start, app));
            }
            return last;
        } catch (ReflectiveOperationException | RuntimeException e) {
            log("Cannot offer the last apps", e);
            return null;
        }
    }

    /** Null if the app is gone. */
    private PendingIntent startOf(Context context, String name, boolean again) throws ReflectiveOperationException {
        int slash = name.indexOf('/');
        ComponentName component = ComponentName.unflattenFromString(name.substring(slash + 1));
        UserHandle user = (UserHandle) Reflect.method(UserHandle.class, "of", int.class)
                .invoke(null, Integer.parseInt(name.substring(0, slash)));
        LauncherApps launcher = context.getSystemService(LauncherApps.class);
        List<LauncherActivityInfo> activities = launcher.getActivityList(component.getPackageName(), user);
        if (activities.isEmpty()) return null;
        ComponentName main = activities.stream().map(LauncherActivityInfo::getComponentName)
                .filter(component::equals).findFirst().orElse(activities.get(0).getComponentName());
        return startOf(context, Intent.makeMainActivity(main), user, again);
    }

    private static void remember(View recents, List<App> apps) {
        boolean known = apps.stream().allMatch(app -> app.name() != null);
        preferences(recents).edit().remove("last").putString("tasks", !known ? "" : apps.stream()
                .map(app -> app.task() + ":" + app.name()).collect(Collectors.joining(" "))).apply();
    }

    /** Leaves Recents the way the stock freeform item does, then asks SystemUI to show the apps. */
    private void launch(Object target, View recents, List<App> apps) {
        remember(recents, apps);
        end();
        Runnable send = () -> recents.getContext().sendBroadcast(new Intent(MainHook.ACTION_START)
                .setPackage("com.android.systemui")
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(MainHook.EXTRA_TASKS, apps.stream().mapToInt(App::task).toArray())
                .putExtra(MainHook.EXTRA_INTENTS, apps.stream().map(App::intent).toArray(PendingIntent[]::new)));
        Runnable home = guarded(() -> {
            Reflect.method(target.getClass(), "returnToHomescreenAfterFreeformShortcut").invoke(target);
            recents.post(send);
        });
        guarded(() -> leaveApp(recents, home)).run();
    }

    /** Shows the picture of the app in use on its card and lets go of its window. */
    private static void leaveApp(Object recents, Runnable then) throws ReflectiveOperationException {
        Runnable finish = guarded(() -> Reflect.method(recents.getClass(), "finishRecentsAnimation",
                boolean.class, boolean.class, Runnable.class).invoke(recents, true, false, then));
        Reflect.method(recents.getClass(), "switchToScreenshot", Runnable.class).invoke(recents, finish);
    }

    private interface Action {
        void run() throws ReflectiveOperationException;
    }

    private static Runnable guarded(Action action) {
        return () -> {
            try {
                action.run();
            } catch (ReflectiveOperationException | RuntimeException e) {
                log("Cannot change Recents", e);
            }
        };
    }
}
